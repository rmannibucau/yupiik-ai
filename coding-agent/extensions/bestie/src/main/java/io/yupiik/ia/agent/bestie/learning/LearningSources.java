/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;
import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/** Trusted source registry and bounded read-only discovery. Never creates a FileSessionStore. */
public final class LearningSources {
    /** Reserved trusted lineage namespace, distinct from a reusable named disclosure policy. */
    public static final String SOURCE_BINDING_PREFIX = "learning-source:";

    private static final String KIND = "learning-source";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(-----BEGIN .*PRIVATE" + " KEY|(?:api[_-]?key|password|authorization)\\s*[:=]|sk-[A-Za-z0-9]{16,})");
    private final KnowledgeRecords records;
    private final JsonMapper mapper;

    public LearningSources(final KnowledgeRecords records, final JsonMapper mapper) {
        this.records = records;
        this.mapper = mapper;
    }

    /** Owner callback only. Does not make event summaries eligible human/protocol evidence.
     * Caller holds the same home gate through this publication and the exact append.
     */
    public void invocation(
            final SessionEntry entry,
            final String sourceId,
            final String logicalParent,
            final String childSession,
            final KnowledgePolicy policy,
            final Exposure exposure) {
        final var source = Objects.requireNonNull(get(sourceId), "Missing invocation owner");
        require(
                !source.historical()
                        && source.purpose() != Purpose.HISTORICAL
                        && source.session().equals(entry.others().get("sessionId")),
                "Invocation owner mismatch");
        final var dependencies = new HashSet<String>();
        dependencies.add(sourceId);
        final var policies = new ArrayList<KnowledgePolicy>();
        policies.add(source.policy());
        policies.add(policy);
        final var child = records.latest("child-session-origin", KnowledgeCatalog.claimDigest(childSession), Map.class)
                .orElse(null);
        if (child != null) {
            require(
                    Objects.equals(child.get("parent"), logicalParent)
                            && Objects.equals(child.get("turn"), entry.others().get("subagentId")),
                    "Invocation child origin mismatch");
            final var derived =
                    Objects.requireNonNull(get((String) child.get("source")), "Missing invocation child source");
            require(
                    derived.session().equals(child.get("session"))
                            && derived.root().equals(source.root())
                            && !derived.historical(),
                    "Invocation child source mismatch");
            dependencies.add(derived.id());
            policies.add(derived.policy());
        }
        policies.stream()
                .flatMap(p -> p.bindings().stream())
                .map(KnowledgePolicy.Binding::policyId)
                .filter(id -> id.startsWith(SOURCE_BINDING_PREFIX))
                .map(id -> id.substring(SOURCE_BINDING_PREFIX.length()))
                .forEach(dependencies::add);
        final var references = new HashSet<>(exposure.catalogVersions());
        references.addAll(exposure.inheritedReferences());
        // Freeze the input versions NOW. Later registrations for the same source are not
        // retroactive authority to delete an unrelated earlier event.
        final var inputDigests = new BestieKnowledgeService(records).provenance(references, dependencies);
        require(inputDigests.size() <= 4096, "Invocation dependency capacity exhausted");
        final var digest = recordDigest("event-v1", mapper.toString(entry));
        final var locator = new InvocationLocator(
                2,
                KnowledgeCatalog.claimDigest(source.root()),
                source.session(),
                digest,
                inputDigests.stream().sorted().toList(),
                KnowledgeCatalog.claimDigest(mapper.toString(policy)),
                KnowledgeCatalog.claimDigest(mapper.toString(exposure)));
        require(records.entries("invocation-cleanup").size() < 4096, "Invocation cleanup capacity exhausted");
        // Independent non-content publication survives source exclusion/checkpoint/restart.
        records.commit(KnowledgeRecords.transaction(), records.revision(), "invocation-cleanup", digest, locator);
    }

    /** Version two sources are frozen canonical/source input digests, never live source IDs. */
    @JsonModel
    public record InvocationLocator(
            int version,
            String rootDigest,
            String session,
            String eventDigest,
            List<String> sources,
            String policyDigest,
            String contextDigest) {
        public InvocationLocator {
            sources = List.copyOf(sources);
        }
    }

    /** Setup must be authenticated by the owning application. This API does not imply spending consent. */
    public String registerRealSession(
            final String transaction,
            final long revision,
            final Setup setup,
            final Path root,
            final String session,
            final String project,
            final Purpose purpose,
            final Exposure inherited) {
        require(
                purpose == Purpose.FOREGROUND || purpose == Purpose.TASK || purpose == Purpose.SUBAGENT,
                "Only real new foreground/task/subagent sessions can be registered");
        return register(transaction, revision, setup, root, session, project, purpose, false, inherited);
    }

    /** An explicit historical selection, never automatic discovery of unregistered old sessions. */
    public String importHistorical(
            final String transaction,
            final long revision,
            final Setup setup,
            final Path root,
            final String session,
            final String project) {
        require(setup.historicalUncertaintyAcknowledged(), "Historical opt-out uncertainty must be acknowledged");
        return register(
                transaction,
                revision,
                setup,
                root,
                session,
                project,
                Purpose.HISTORICAL,
                true,
                new Exposure(List.of(), List.of(), session, "historical", false));
    }

    private String register(
            final String transaction,
            final long revision,
            final Setup setup,
            final Path root,
            final String session,
            final String project,
            final Purpose purpose,
            final boolean historical,
            final Exposure inherited) {
        return register(transaction, revision, setup, root, session, project, purpose, historical, inherited, true);
    }

    /** Trusted creation-only lifecycle trace for privacy cleanup, never learning consent or eligibility. */
    public String registerOwnedTaskTrace(
            final String transaction,
            final long revision,
            final Path root,
            final String session,
            final String project,
            final KnowledgePolicy policy,
            final Exposure inherited) {
        return register(
                transaction,
                revision,
                new Setup("owned-tasks", "tracking-only", policy, true, false),
                root,
                session,
                project,
                Purpose.TASK,
                false,
                inherited,
                false);
    }
    /** Creation-only foreground trace, or its child. Neither can acquire learning eligibility later. */
    public String registerForegroundTrace(
            final String transaction,
            final long revision,
            final Path root,
            final String session,
            final String project,
            final Purpose purpose,
            final KnowledgePolicy policy,
            final Exposure inherited) {
        require(purpose == Purpose.FOREGROUND || purpose == Purpose.SUBAGENT, "Invalid foreground trace purpose");
        return register(
                transaction,
                revision,
                new Setup("owned-foreground", "tracking-only", policy, true, false),
                root,
                session,
                project,
                purpose,
                false,
                inherited,
                false);
    }

    private String register(
            final String transaction,
            final long revision,
            final Setup setup,
            final Path root,
            final String session,
            final String project,
            final Purpose purpose,
            final boolean historical,
            final Exposure inherited,
            final boolean eligible) {
        require(setup.enabled(), "Learning source setup is not enabled");
        require(ID.matcher(session).matches(), "Invalid session identity");
        require(project != null && !project.isBlank() && project.length() <= 256, "Missing trusted project binding");
        require(root.isAbsolute() && root.normalize().equals(root), "Root must be absolute and normalized");
        final var sourceId = KnowledgeCatalog.claimDigest(setup.rootId() + "\n" + session);
        final var view = records.readView(Set.of(KIND, "learning-source-expired", "learning-source-revocation"));
        // Keep revision validation at commitDependent: its exact pending-lineage retry can
        // legitimately advance the journal by one before publishing this registration.
        final var expired = new HashSet<String>();
        view.entries("learning-source-expired").forEach(entry -> expired.add(entry.entityId()));
        require(!expired.contains(sourceId), "Source expired permanently");
        final var registrations = registrationView(view, expired);
        final var previous = registrations.stream()
                .filter(r -> r.id().equals(sourceId))
                .findFirst()
                .orElse(null);
        require(previous == null, "Source is already registered; change eligibility explicitly");
        require(
                !eligible
                        || (setup.policy().bindings().stream().noneMatch(LearningSources::trackingMarker)
                                && registrations.stream()
                                        .noneMatch(r -> r.trackingOnly()
                                                && r.root().equals(root.toString())
                                                && r.session().equals(session))),
                "Tracking-only transcript lineage cannot become eligible");
        require(
                registrations.stream()
                        .noneMatch(r -> r.root().equals(root.toString())
                                && r.session().equals(session)
                                && expired.contains(r.id())),
                "Physical source expired permanently");
        require(registrations.size() < 512, "Source registry capacity exhausted");
        commitRegistration(
                transaction,
                revision,
                KIND,
                sourceId,
                new Registration(
                        sourceId,
                        setup.rootId(),
                        root.toString(),
                        session,
                        project,
                        purpose,
                        setup.authorizationRevision(),
                        sourcePolicy(sourceId, setup.policy(), !eligible && purpose != Purpose.TASK),
                        eligible,
                        historical,
                        inherited,
                        Map.of()));
        return sourceId;
    }

    /** Latest-live reduction confined to one operation-local coherent view. */
    private List<Registration> registrationView(final KnowledgeRecords.ReadView view, final Set<String> expired) {
        final var ineligible = new HashSet<>(expired);
        // Excluded fence content still contributes its durable PUT identity.
        view.entries("learning-source-revocation").forEach(entry -> ineligible.add(entry.entityId()));
        final var latest = new LinkedHashMap<String, Registration>();
        for (final var entry : view.entries(KIND)) {
            if (!view.available(entry)) {
                continue;
            }
            final var r = view.read(entry, Registration.class);
            latest.put(
                    entry.entityId(),
                    ineligible.contains(r.id())
                            ? new Registration(
                                    r.id(),
                                    r.rootId(),
                                    r.root(),
                                    r.session(),
                                    r.project(),
                                    r.purpose(),
                                    r.authorizationRevision(),
                                    r.policy(),
                                    false,
                                    r.historical(),
                                    r.inherited(),
                                    r.boundaries())
                            : r);
        }
        return List.copyOf(latest.values());
    }

    public void eligibility(
            final String transaction,
            final long revision,
            final String sourceId,
            final boolean eligible,
            final String authorizationRevision,
            final KnowledgePolicy policy) {
        final var old = Objects.requireNonNull(get(sourceId), "Unknown source");
        require(!expired(sourceId), "Source expired permanently");
        require(!old.trackingOnly(), "Tracking-only source eligibility cannot be changed");
        final var effective = KnowledgePolicy.compose(Map.of("retained", old.policy()), policy, Set.of());
        commitRegistration(
                transaction,
                revision,
                KIND,
                sourceId,
                new Registration(
                        old.id(),
                        old.rootId(),
                        old.root(),
                        old.session(),
                        old.project(),
                        old.purpose(),
                        authorizationRevision,
                        sourcePolicy(sourceId, effective, false),
                        eligible,
                        old.historical(),
                        old.inherited(),
                        old.boundaries()));
    }

    /** Called at evidence append boundaries by trusted runtime code; model-authored metadata is ignored. */
    public void exposure(
            final String transaction,
            final long revision,
            final String sourceId,
            final String recordDigest,
            final Exposure exposure,
            final KnowledgePolicy evidencePolicy) {
        final var view = records.readView(Set.of(KIND, "learning-source-expired", "learning-source-revocation"));
        final var expired = new HashSet<String>();
        view.entries("learning-source-expired").forEach(entry -> expired.add(entry.entityId()));
        final var old = Objects.requireNonNull(
                registrationView(view, expired).stream()
                        .filter(r -> r.id().equals(sourceId))
                        .findFirst()
                        .orElse(null),
                "Unknown source");
        require(!expired.contains(sourceId), "Source expired permanently");
        final var boundaries = new LinkedHashMap<>(old.boundaries());
        require(boundaries.size() < 4096 || boundaries.containsKey(recordDigest), "Exposure capacity exhausted");
        final var merged = Exposure.inherit(boundaries.getOrDefault(recordDigest, old.inherited()), exposure);
        boundaries.put(recordDigest, merged);
        commitRegistration(
                transaction,
                revision,
                KIND,
                sourceId,
                new Registration(
                        old.id(),
                        old.rootId(),
                        old.root(),
                        old.session(),
                        old.project(),
                        old.purpose(),
                        old.authorizationRevision(),
                        sourcePolicy(
                                sourceId,
                                KnowledgePolicy.compose(Map.of("retained", old.policy()), evidencePolicy, Set.of()),
                                old.trackingOnly()),
                        old.eligible(),
                        old.historical(),
                        old.inherited(),
                        boundaries));
    }

    public Registration get(final String id) {
        return all().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }

    /** Routine expiry is not revocation of selected knowledge and never cascades through provenance. */
    public long expire(final long revision, final String sourceId, final Instant observedAt) {
        require(records.revision() == revision, "Source expiry revision changed");
        require(get(sourceId) != null, "Unknown source");
        if (!expired(sourceId)) {
            return records.commit(
                            KnowledgeRecords.transaction(),
                            revision,
                            "learning-source-expired",
                            sourceId,
                            Map.of("sourceId", sourceId, "observedAt", observedAt.toString()))
                    .sequence();
        }
        return revision;
    }

    public boolean expired(final String sourceId) {
        return records.entries("learning-source-expired").stream()
                .anyMatch(e -> e.entityId().equals(sourceId));
    }

    private void commitRegistration(
            final String transaction,
            final long revision,
            final String kind,
            final String sourceId,
            final Registration registration) {
        final var references = new HashSet<>(registration.inherited().catalogVersions());
        references.addAll(registration.inherited().inheritedReferences());
        for (final var exposure : registration.boundaries().values()) {
            references.addAll(exposure.catalogVersions());
            references.addAll(exposure.inheritedReferences());
        }
        // A child's source inherits trusted source bindings, not just document exposures.
        // Keep these physical dependencies across every exposure/eligibility replacement so
        // purging a parent also excludes descendants and their controlled transcript copies.
        final var sourceIds = new HashSet<String>();
        sourceIds.add(sourceId);
        registration.policy().bindings().stream()
                .map(KnowledgePolicy.Binding::policyId)
                .filter(id -> id.startsWith(SOURCE_BINDING_PREFIX))
                .map(id -> id.substring(SOURCE_BINDING_PREFIX.length()))
                .forEach(sourceIds::add);
        final var parents = new BestieKnowledgeService(records).provenance(references, sourceIds);
        records.commitDependent(transaction, revision, kind, sourceId, registration, parents);
    }

    private KnowledgePolicy sourcePolicy(
            final String sourceId, final KnowledgePolicy policy, final boolean trackingOnly) {
        final var marker = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                SOURCE_BINDING_PREFIX + sourceId,
                "1",
                policy.bindings().getFirst().destinations(),
                !trackingOnly,
                true,
                Long.MAX_VALUE)));
        return KnowledgePolicy.compose(Map.of("source", policy), marker, Set.of());
    }

    /**
     * Runtime-only projection. A tracking marker carries cleanup lineage, not learning consent.
     * Retain its restrictions while leaving canonical document/source authorization unchanged.
     * Callers must still validate the live runtime owner and use the original policy for lineage.
     */
    public KnowledgePolicy runtimePolicy(final KnowledgePolicy policy) {
        final var traces = policy.bindings().stream()
                .filter(LearningSources::trackingMarker)
                .map(b -> b.policyId().substring(SOURCE_BINDING_PREFIX.length()))
                .collect(toSet());
        if (traces.isEmpty()) {
            return policy;
        }
        final var view = records.readView(Set.of(KIND, "learning-source-expired", "learning-source-revocation"));
        require(
                Stream.concat(
                                view.entries("learning-source-expired").stream(),
                                view.entries("learning-source-revocation").stream())
                        .noneMatch(e -> traces.contains(e.entityId())),
                "Tracking-only source expired or was revoked");
        for (final var source : traces) {
            final var latest = view.entries(KIND).reversed().stream()
                    .filter(e -> source.equals(e.entityId()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Missing tracking-only source"));
            require(
                    view.available(latest)
                            && view.read(latest, Registration.class).trackingOnly(),
                    "Tracking-only source is unavailable");
        }
        return new KnowledgePolicy(policy.bindings().stream()
                .map(b -> trackingMarker(b)
                        ? new KnowledgePolicy.Binding(
                                "foreground-tracking-only",
                                b.revision(),
                                b.destinations(),
                                false,
                                b.reusable(),
                                b.retainUntilEpochMilli())
                        : b)
                .toList());
    }

    private static boolean trackingMarker(final KnowledgePolicy.Binding binding) {
        return binding.policyId().startsWith(SOURCE_BINDING_PREFIX) && !binding.learningAllowed();
    }

    /** Permanent non-content fence. Re-registration or an eligibility edit cannot undo revocation. */
    public void revoke(final String transaction, final long revision, final String sourceId) {
        final var registrations = records.entries(KIND).stream()
                .filter(e -> e.entityId().equals(sourceId) && records.available(e))
                .map(e -> records.read(e, Registration.class))
                .toList();
        require(!registrations.isEmpty(), "Unknown source");
        final var marker = SOURCE_BINDING_PREFIX + sourceId;
        // Named disclosure policies are retained only to fence unidentified legacy inference.
        // Current source-bound documents and independent explicit directives are distinguished by
        // BestieKnowledgeService; a shared name is never proof of physical deletion lineage.
        final var policyIds = Stream.concat(
                        Stream.of(marker),
                        registrations.stream()
                                .flatMap(r -> r.policy().bindings().stream())
                                .map(KnowledgePolicy.Binding::policyId))
                .distinct()
                .sorted()
                .toList();
        records.commit(
                transaction, revision, "learning-source-revocation", sourceId, new Revocation(sourceId, policyIds));
    }

    @JsonModel
    public record Revocation(String sourceId, List<String> policyIds) {
        public Revocation {
            policyIds = List.copyOf(policyIds);
        }
    }

    public List<Registration> all() {
        final var view = records.readView(Set.of(KIND, "learning-source-expired", "learning-source-revocation"));
        final var expired = new HashSet<String>();
        view.entries("learning-source-expired").forEach(entry -> expired.add(entry.entityId()));
        return registrationView(view, expired);
    }

    public Discovery discover(final Instant now, final Duration idleGrace) {
        require(!idleGrace.isNegative(), "Negative idle grace");
        final var snapshots = new ArrayList<Snapshot>();
        final var issues = new ArrayList<Issue>();
        for (final var registration : all()) {
            if (!registration.eligible()
                    || registration.purpose() == Purpose.SYNTHETIC
                    || !now.isBefore(registration.policy().retainUntil())) {
                continue;
            }
            try {
                final var snapshot = read(registration, now, idleGrace);
                if (snapshot != null) {
                    snapshots.add(snapshot);
                }
            } catch (final SourceException exception) {
                issues.add(new Issue(registration.id(), exception.getMessage()));
            } catch (final IOException exception) {
                issues.add(new Issue(registration.id(), "source-unavailable"));
            }
        }
        return new Discovery(snapshots, issues);
    }

    /** Bounded revalidation immediately before disclosure/publication, without scanning other sessions. */
    public Snapshot currentSnapshot(final String sourceId, final Instant now, final Duration idleGrace) {
        final var registration = Objects.requireNonNull(get(sourceId), "Unknown source");
        require(
                registration.eligible()
                        && registration.purpose() != Purpose.SYNTHETIC
                        && now.isBefore(registration.policy().retainUntil())
                        && registration.policy().bindings().stream().allMatch(b -> b.learningAllowed() && b.reusable()),
                "Source selection revoked");
        try {
            return read(registration, now, idleGrace);
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private Snapshot read(final Registration registration, final Instant now, final Duration grace) throws IOException {
        final var root = Path.of(registration.root());
        requireSafe(root);
        final var session = registration.session();
        final var candidates = List.of(
                root.resolve(session).resolve(session + ".jsonl"),
                root.resolve(session).resolve(session + ".jsonl.gz"),
                root.resolve(session + ".jsonl"),
                root.resolve(session + ".jsonl.gz"));
        List<Record> selected = null;
        for (final var path : candidates) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            requireSafe(path);
            final var before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || before.size() > 8 * 1024 * 1024) {
                throw new SourceException("source-size-limit");
            }
            if (before.lastModifiedTime().toInstant().plus(grace).isAfter(now)) {
                throw new SourceException("waiting-for-stable-source");
            }
            final byte[] bytes;
            try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
                    final var decoded = path.toString().endsWith(".gz") ? new GZIPInputStream(input) : input) {
                bytes = decoded.readNBytes(8 * 1024 * 1024 + 1);
            }
            if (bytes.length > 8 * 1024 * 1024) {
                throw new SourceException("decompression-limit");
            }
            final var after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!Objects.equals(before.fileKey(), after.fileKey())
                    || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())) {
                throw new SourceException("source-changed-during-read");
            }
            final var parsed = parse(bytes, registration);
            if (selected != null && !selected.equals(parsed)) {
                throw new SourceException("conflicting-source-copies");
            }
            selected = parsed;
        }
        return selected == null ? null : new Snapshot(registration, selected);
    }

    private List<Record> parse(final byte[] bytes, final Registration registration) {
        // A final newline is the producer's complete-record boundary. Do not assess a partial tail.
        if (bytes.length > 0 && bytes[bytes.length - 1] != '\n') {
            throw new SourceException("incomplete-trailing-jsonl");
        }
        final var text = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes, text.getBytes(StandardCharsets.UTF_8))) {
            throw new SourceException("invalid-encoding");
        }
        final var result = new ArrayList<Record>();
        for (final var line : text.lines().toList()) {
            if (line.isBlank()) {
                continue;
            }
            if (line.length() > 65536 || result.size() >= 4096) {
                throw new SourceException("record-limit");
            }
            final SessionEntry entry;
            try {
                entry = mapper.fromString(SessionEntry.class, line);
            } catch (final RuntimeException exception) {
                throw new SourceException("malformed-interior-jsonl");
            }
            if (!(entry.content() instanceof final String content)
                    || entry.event() != null
                    || entry.toolCallId() != null
                    || entry.name() != null
                    || entry.toolCalls() != null && !entry.toolCalls().isEmpty()
                    || !("user".equals(entry.role()) || "assistant".equals(entry.role()))
                    || entry.others() != null && !entry.others().isEmpty()
                    || content.isBlank()
                    || SECRET.matcher(content).find()) {
                continue;
            }
            final var digest = recordDigest(entry.role(), content);
            result.add(new Record(
                    result.size(),
                    entry.role(),
                    content,
                    digest,
                    registration.boundaries().getOrDefault(digest, registration.inherited())));
        }
        return List.copyOf(result);
    }

    public static String recordDigest(final String role, final String text) {
        return KnowledgeCatalog.claimDigest(role + "\n" + text);
    }

    private void requireSafe(final Path path) throws IOException {
        if (!path.toRealPath().equals(path)) {
            throw new SourceException("symbolic-source-path");
        }
    }

    @JsonModel
    public enum Purpose {
        FOREGROUND,
        TASK,
        SUBAGENT,
        HISTORICAL,
        SYNTHETIC
    }

    public record Setup(
            String rootId,
            String authorizationRevision,
            KnowledgePolicy policy,
            boolean enabled,
            boolean historicalUncertaintyAcknowledged) {
        public Setup {
            require(rootId != null && ID.matcher(rootId).matches(), "Invalid authorized root identity");
            require(
                    authorizationRevision != null && !authorizationRevision.isBlank(),
                    "Missing authorization revision");
            Objects.requireNonNull(policy);
        }
    }

    @JsonModel
    public record Exposure(
            List<String> catalogVersions,
            List<String> inheritedReferences,
            String session,
            String turn,
            boolean independentWitness) {
        public Exposure {
            catalogVersions = List.copyOf(catalogVersions);
            inheritedReferences = List.copyOf(inheritedReferences);
            require(
                    catalogVersions.size() <= 64 && inheritedReferences.size() <= 64,
                    "Exposure manifest exceeds bounds");
            require(session != null && turn != null, "Missing producing identity");
        }

        public static Exposure inherit(final Exposure parent, final Exposure child) {
            final var catalog = new ArrayList<>(parent.catalogVersions());
            catalog.addAll(child.catalogVersions());
            final var references = new ArrayList<>(parent.inheritedReferences());
            references.addAll(child.inheritedReferences());
            return new Exposure(
                    catalog.stream().distinct().toList(),
                    references.stream().distinct().toList(),
                    child.session(),
                    child.turn(),
                    parent.independentWitness()
                            && child.independentWitness()
                            && catalog.isEmpty()
                            && references.isEmpty());
        }
    }

    @JsonModel
    public record Registration(
            String id,
            String rootId,
            String root,
            String session,
            String project,
            Purpose purpose,
            String authorizationRevision,
            KnowledgePolicy policy,
            boolean eligible,
            boolean historical,
            Exposure inherited,
            Map<String, Exposure> boundaries) {
        public Registration {
            boundaries = Map.copyOf(boundaries);
        }

        public boolean trackingOnly() {
            return !eligible
                    && policy.bindings().stream()
                            .anyMatch(b -> b.policyId().equals(SOURCE_BINDING_PREFIX + id) && trackingMarker(b));
        }
    }

    public record Record(int order, String role, String text, String digest, Exposure exposure) {}

    public record Snapshot(Registration registration, List<Record> records) {
        public Snapshot {
            records = List.copyOf(records);
        }
    }

    public record Issue(String sourceId, String reason) {}

    public record Discovery(List<Snapshot> snapshots, List<Issue> issues) {
        public Discovery {
            snapshots = List.copyOf(snapshots);
            issues = List.copyOf(issues);
        }
    }

    private static final class SourceException extends IllegalStateException {
        private SourceException(final String reason) {
            super(reason);
        }
    }
}
