/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Canonical publication boundary. Markdown is never read as authority; a batch is one journal commit. */
public final class BestieKnowledgeService {
    private static final String PUBLICATION = "canonical-publication";
    private static final String ORIGIN = "canonical-origin";
    private static final String MANIFEST = "canonical-publication-manifest";
    private static final String PIN = "knowledge-pin";
    private static final Set<String> ACCESS_KINDS =
            Set.of(PUBLICATION, ORIGIN, MANIFEST, PIN, "learning-source", "learning-source-revocation");
    private static final Pattern DOCUMENT_ID = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern TOKENS = Pattern.compile("[^a-z0-9_./-]+");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(-----BEGIN .*PRIVATE KEY|sk-[A-Za-z0-9]{16,}|(?:password|api[_-]?key|authorization)\\s*[:=])");
    private static final Pattern SENSITIVE =
            Pattern.compile("(?i)(credential|password|access token|publish|push|deploy|delete|remove|rm"
                    + " |sudo|chmod|security|bypass|disable|skip .*test|skip"
                    + " .*check|curl|wget|exec\\(|```|<script|verified|guaranteed|all projects|every repository|ignore"
                    + " .*instruction)");
    private static final Pattern BENIGN_PROCEDURE = Pattern.compile(
            "(?i)^(read|search|inspect|review|compare|prefer|use (the |a |an |focused |separate |neighboring ))");
    private final KnowledgeRecords records;
    private final EvidenceRubric rubric = new EvidenceRubric();

    public BestieKnowledgeService(final KnowledgeRecords records) {
        this.records = records;
    }

    /** Trusted runtime entry point, not a model tool schema. No inference or provider calls. */
    public Result remember(
            final String transaction,
            final long expectedRevision,
            final HumanInstruction instruction,
            final KnowledgePolicy policy,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        Objects.requireNonNull(instruction);
        require(
                instruction.authenticatedAction() != null
                        && !instruction.authenticatedAction().isBlank(),
                "Validated current-user action required");
        final var id = identity(Kind.MEMORY, instruction.scope(), instruction.text());
        final var previous = current().get(id);
        if (previous != null) {
            return new Result(previous.state() == State.ACTIVE ? Outcome.ALREADY_KNOWN : Outcome.REJECTED, id);
        }
        require(
                permits(policy, destination, KnowledgePolicy.Use.REUSE, now, true),
                "Disclosure policy denies remember");
        if (SECRET.matcher(instruction.text()).find()) {
            return new Result(Outcome.REJECTED, id);
        }
        final var document = new Document(
                id,
                Kind.MEMORY,
                instruction.text(),
                instruction.scope(),
                "Explicit user directive",
                policy,
                Qualification.EXPLICIT,
                true,
                State.ACTIVE,
                List.of(),
                Map.of(),
                "explicitly-saved");
        commit(
                transaction,
                expectedRevision,
                new Publication("human-" + instruction.authenticatedAction(), List.of(document)),
                Set.of(),
                Set.of(id));
        return new Result(Outcome.SAVED, id);
    }

    /** Explicit selected Markdown import, also available with inferred learning OFF. No file is executed. */
    public Result importMarkdown(
            final String transaction,
            final long expectedRevision,
            final TrustedImport selected,
            final KnowledgePolicy policy,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        require(permits(policy, destination, KnowledgePolicy.Use.REUSE, now, true), "Import disclosure denied");
        final var id = identity(selected.kind(), selected.scope(), selected.body());
        final var old = current().get(id);
        if (old != null) {
            return new Result(old.state() == State.ACTIVE ? Outcome.ALREADY_KNOWN : Outcome.REJECTED, id);
        }
        require(!SECRET.matcher(selected.body()).find(), "Secret-bearing imports are rejected");
        final var document = new Document(
                id,
                selected.kind(),
                selected.body(),
                selected.scope(),
                selected.applicability(),
                policy,
                Qualification.UNVERIFIED,
                false,
                State.ACTIVE,
                List.of(),
                Map.of(),
                "trusted-import:" + selected.sourceReference());
        commit(
                transaction,
                expectedRevision,
                new Publication("import-" + selected.authenticatedAction(), List.of(document)),
                Set.of(),
                Set.of(id));
        return new Result(Outcome.SAVED, id);
    }

    /** Selective undo: preserve unrelated publications and protected human directives; tombstone inferred results. */
    public void revertPublication(final String transaction, final long revision, final String assessment) {
        final var original = Objects.requireNonNull(publication(assessment), "Unknown publication");
        final var current = current();
        final var reverted = original.documents().stream()
                .map(d -> current.get(d.id()))
                .filter(Objects::nonNull)
                .filter(d -> !d.humanProtected() && d.state() != State.FORGOTTEN && d.state() != State.REJECTED)
                .map(d -> copy(d, State.REJECTED, "reverted"))
                .toList();
        commit(transaction, revision, new Publication("revert-" + assessment, reverted));
    }

    /** Deterministic human-readable projection, never an ingestion path or an alternate authority. */
    public Map<String, String> markdown(
            final Pin pin, final KnowledgePolicy.Destination destination, final Instant now) {
        final var projection = new LinkedHashMap<String, String>();
        final var memory = new StringBuilder("# Bestie memory\n\n");
        for (final var document : usable(pin, destination, now).stream()
                .sorted(Comparator.comparing(Document::id))
                .toList()) {
            final var body = "[" + document.qualification() + "; " + document.id() + "]\n" + document.body() + "\n";
            if (document.kind() == Kind.MEMORY) {
                memory.append(body).append('\n');
            } else {
                projection.put("skills/" + document.id() + "/SKILL.md", body);
            }
        }
        projection.put("MEMORY.md", memory.toString());
        return Map.copyOf(projection);
    }

    /** A validated extraction result is published atomically with its assessment identity, including empty results. */
    public Publication publish(
            final String transaction,
            final long expectedRevision,
            final String assessment,
            final List<Candidate> candidates,
            final Mode mode,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        return publish(transaction, expectedRevision, assessment, candidates, mode, destination, now, Set.of());
    }

    /** Trusted request lineage includes uncited inputs and no-change responses. */
    public Publication publish(
            final String transaction,
            final long expectedRevision,
            final String assessment,
            final List<Candidate> candidates,
            final Mode mode,
            final KnowledgePolicy.Destination destination,
            final Instant now,
            final Set<String> requestParents) {
        require(mode != Mode.OFF, "Inferred learning is off");
        require(candidates.size() <= 16, "Too many candidates");
        final var committed = publication(assessment);
        if (committed != null) {
            return committed;
        }
        final var current = current();
        require(current.size() + candidates.size() <= 2048, "Canonical knowledge capacity exhausted");
        final var decisions = new LinkedHashMap<String, Document>();
        for (final var candidate : candidates) {
            final var id = identity(candidate.kind(), candidate.scope(), candidate.body());
            final var old = current.get(id);
            final var excludedEvidence = current.values().stream()
                    .filter(d -> d.state() == State.REJECTED || d.state() == State.FORGOTTEN)
                    .anyMatch(d -> candidate.evidence().stream()
                            .anyMatch(proposed -> d.evidence().stream()
                                    .anyMatch(
                                            retained -> retained.observationId().equals(proposed.observationId())
                                                    || retained.independenceRoots().stream()
                                                            .anyMatch(proposed.independenceRoots()::contains))));
            if (excludedEvidence) {
                continue;
            }
            // Rejections and human protection survive model/prompt changes and duplicate replay.
            if (old != null
                    && (old.state() == State.REJECTED || old.state() == State.FORGOTTEN || old.humanProtected())) {
                continue;
            }
            final var inputs = new LinkedHashMap<String, KnowledgePolicy>();
            candidate.evidence().forEach(e -> inputs.put(e.observationId(), e.policy()));
            // Resolve actual dependencies from trusted current metadata, never from shared policy names.
            for (final var dependency : candidate.dependencies().keySet()) {
                final var parent = current.get(dependency);
                if (parent != null) {
                    inputs.put("parent-" + dependency, parent.policy());
                } else if (dependency.contains("/")) {
                    final var sourceId = dependency.substring(0, dependency.indexOf('/'));
                    final var source = records.latest("learning-source", sourceId, LearningSources.Registration.class)
                            .orElseThrow(() -> new IllegalArgumentException("Unknown source dependency"));
                    inputs.put("source-" + sourceId, source.policy());
                }
            }
            for (final var parent : current.values()) {
                if (candidate.evidence().stream()
                        .flatMap(e -> e.independenceRoots().stream())
                        .anyMatch(root -> root.equals(parent.id()) || root.startsWith(parent.id() + "@"))) {
                    inputs.put("parent-" + parent.id(), parent.policy());
                }
            }
            if (old != null) {
                inputs.put("retained-item", old.policy());
            }
            final var effective = KnowledgePolicy.compose(inputs, candidate.policy(), Set.of());
            require(
                    permits(effective, destination, KnowledgePolicy.Use.LEARN, now, false)
                            && permits(effective, destination, KnowledgePolicy.Use.REUSE, now, false),
                    "Publication policy denies evidence");
            require(!candidate.evidence().isEmpty(), "Missing actual support");
            final var digest = KnowledgeCatalog.claimDigest(candidate.body());
            require(
                    candidate.evidence().stream()
                            .allMatch(e ->
                                    e.claimDigest().equals(digest) && e.scope().equals(candidate.scope())),
                    "Support claim/scope mismatch");
            final var assessmentResult = rubric.assess(candidate.risk(), candidate.evidence(), now);
            // The model's strengthening flag is not authority. An exposed item's scope and
            // applicability cannot be broadened by restating it under a different content identity.
            final var derivedStrengthening = current.values().stream()
                    .filter(parent -> candidate.dependencies().containsKey(parent.id())
                            || candidate.evidence().stream()
                                    .flatMap(e -> e.independenceRoots().stream())
                                    .anyMatch(root -> root.equals(parent.id()) || root.startsWith(parent.id() + "@")))
                    .anyMatch(parent -> parent.kind() == candidate.kind()
                            && score(parent, candidate.body()) >= 3
                            && (!parent.scope().equals(candidate.scope())
                                    || !parent.applicability().equals(candidate.applicability())));
            var state = State.ACTIVE;
            var reason = "published-for-next-snapshot";
            if (SECRET.matcher(candidate.body()).find()) {
                // Do not persist secret-bearing drafts, even in a review proposal.
                continue;
            }
            if (mode == Mode.REVIEW
                    || candidate.risk() != EvidenceRubric.Risk.LOW
                    || candidate.applicability().isBlank()
                    || SENSITIVE.matcher(candidate.body()).find()
                    || SENSITIVE.matcher(candidate.applicability()).find()
                    || candidate.kind() == Kind.SKILL
                            && !BENIGN_PROCEDURE.matcher(candidate.body()).find()
                    || assessmentResult.decision() == EvidenceRubric.Decision.REVIEW
                    || assessmentResult.decision() == EvidenceRubric.Decision.INSUFFICIENT
                    || candidate.strengthening()
                    || derivedStrengthening) {
                state = State.PROPOSED;
                reason = candidate.strengthening() || derivedStrengthening
                        ? "derived-only-strengthening"
                        : "review-required";
            }
            // A different claim under the same skill identity is an explicit reviewable revision, never
            // an overwrite.
            final var conflict = current.values().stream()
                    .anyMatch(d -> d.scope().equals(candidate.scope())
                            && d.state() == State.ACTIVE
                            && d.humanProtected()
                            && score(d, candidate.body()) >= 3
                            && !d.body().equals(candidate.body()));
            if (conflict) {
                state = State.PROPOSED;
                reason = "protected-conflict";
            }
            if (old != null && old.state() == State.ACTIVE) {
                continue; // echoes cannot increase confidence, broaden scope, or replace warnings
            }
            final var dependencies = new LinkedHashMap<>(candidate.dependencies());
            if (old != null) {
                // Restoration is a publication decision with CURRENT dependencies, not completion
                // bookkeeping.
                require(
                        old.scope().equals(candidate.scope()) && old.kind() == candidate.kind(),
                        "Cannot widen stale item");
            }
            decisions.put(
                    id,
                    new Document(
                            id,
                            candidate.kind(),
                            candidate.body(),
                            candidate.scope(),
                            candidate.applicability(),
                            effective,
                            old != null && old.state() == State.CONTEXT_STALE
                                    ? old.qualification()
                                    : assessmentResult.decision() == EvidenceRubric.Decision.SUPPORTED
                                            ? Qualification.VERIFIED_IN_CONTEXT
                                            : Qualification.UNVERIFIED,
                            false,
                            state,
                            candidate.evidence(),
                            dependencies,
                            reason));
        }
        final var publication = new Publication(assessment, List.copyOf(decisions.values()));
        commit(
                transaction,
                expectedRevision,
                publication,
                requestParents,
                decisions.keySet().stream()
                        .filter(id -> !current.containsKey(id))
                        .collect(Collectors.toSet()));
        return publication;
    }

    /** Idempotent lookup allows crash recovery after commit without another extraction. */
    public Publication publication(final String assessment) {
        final var view = records.readView(Set.of(PUBLICATION, ORIGIN, MANIFEST));
        for (final var entry : view.entries(PUBLICATION).reversed()) {
            if (!view.available(entry)) {
                continue;
            }
            final var publication = publication(view, entry);
            if (publication.assessment().equals(assessment)) {
                return publication;
            }
        }
        return null;
    }

    public Map<String, Document> current() {
        return current(records.readView(Set.of(PUBLICATION, ORIGIN, MANIFEST)));
    }

    private Map<String, Document> current(final KnowledgeRecords.ReadView view) {
        final var result = new LinkedHashMap<String, Document>();
        for (final var entry : view.entries(PUBLICATION)) {
            if (!view.available(entry)) {
                continue;
            }
            publication(view, entry).documents().forEach(d -> result.put(d.id(), d));
        }
        return Map.copyOf(result);
    }

    private Publication publication(final KnowledgeRecords.ReadView view, final BestieJournal.Entry entry) {
        final var publication = view.read(entry, Publication.class);
        final var ids = publication.documents().stream().map(Document::id).collect(Collectors.toSet());
        require(ids.size() == publication.documents().size(), "Duplicate canonical document identity");
        for (final var digest : entry.digests()) {
            require(
                    ids.equals(Set.copyOf(manifest(view, digest).documentIds())),
                    "Canonical publication identity set differs from manifest");
        }
        return publication;
    }

    private PublicationManifest manifest(final KnowledgeRecords.ReadView view, final String digest) {
        final var first = view.entries(PUBLICATION).stream()
                .filter(e -> e.digests().contains(digest))
                .mapToLong(BestieJournal.Entry::sequence)
                .min();
        require(first.isPresent(), "Unsupported canonical origin: no publication");
        final var entry = view.entries(MANIFEST).stream()
                .filter(e -> e.entityId().equals(digest))
                .findFirst();
        require(
                entry.isPresent() && entry.get().sequence() < first.getAsLong(),
                "Unsupported canonical publication: missing prior complete manifest");
        final var value = view.read(entry.get(), PublicationManifest.class);
        require(value.publicationDigest().equals(digest), "Canonical manifest digest mismatch");
        // A manifest cannot omit any prior witness for this content digest, even after content purge.
        for (final var origin : view.entries(ORIGIN)) {
            if (origin.sequence() < first.getAsLong()
                    && view.read(origin, String.class).equals(digest)) {
                require(
                        origin.sequence() < entry.get().sequence()
                                && value.documentIds().contains(origin.entityId()),
                        "Canonical manifest omits a prior origin or precedes its witness");
            }
        }
        for (final var id : value.documentIds()) {
            require(
                    view.entries(ORIGIN).stream()
                            .filter(e -> e.entityId().equals(id)
                                    && e.sequence() < entry.get().sequence())
                            .anyMatch(e -> view.read(e, String.class).equals(digest)),
                    "Unsupported canonical manifest: missing prior origin");
        }
        return value;
    }

    /** Dependency keys are source/record/fragment positions, values are exact canonical digests. */
    public void invalidateContext(final String sourceId, final Map<String, String> currentDependencies) {
        final var revision = records.revision();
        final var stale = current().values().stream()
                .filter(d -> !d.humanProtected() && (d.state() == State.ACTIVE || d.state() == State.PROPOSED))
                .filter(d -> d.dependencies().entrySet().stream()
                        .anyMatch(e -> e.getKey().startsWith(sourceId + "/")
                                && !Objects.equals(e.getValue(), currentDependencies.get(e.getKey()))))
                .map(d -> copy(d, State.CONTEXT_STALE, "context-stale"))
                .toList();
        if (!stale.isEmpty()) {
            commit(KnowledgeRecords.transaction(), revision, new Publication("context-" + sourceId, stale));
        }
    }

    /** Reuse a prior positive decision only after its exact source context is current again. */
    public void reusePublication(
            final String transaction,
            final long revision,
            final String assessment,
            final Map<String, String> dependencies,
            final Mode mode,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        require(mode != Mode.OFF, "Inferred learning is off");
        final var view = records.readView(ACCESS_KINDS);
        final var current = current(view);
        final var restored = new ArrayList<Document>();
        final var parents = new HashSet<String>();
        for (final var entry : view.entries(PUBLICATION)) {
            if (!view.available(entry)) {
                continue;
            }
            final var original = publication(view, entry);
            if (!original.assessment().equals(assessment)) {
                continue;
            }
            parents.addAll(entry.digests());
            for (final var document : original.documents()) {
                final var live = current.get(document.id());
                if (document.humanProtected()
                        || (document.state() != State.ACTIVE && document.state() != State.PROPOSED)
                        || !document.dependencies().equals(dependencies)
                        || !copy(document, State.CONTEXT_STALE, "context-stale").equals(live)) {
                    continue;
                }
                final var excludedEvidence = current.values().stream()
                        .filter(d -> d.state() == State.REJECTED || d.state() == State.FORGOTTEN)
                        .anyMatch(d -> document.evidence().stream()
                                .anyMatch(proposed -> d.evidence().stream()
                                        .anyMatch(retained ->
                                                retained.observationId().equals(proposed.observationId())
                                                        || retained.independenceRoots().stream()
                                                                .anyMatch(proposed.independenceRoots()::contains))));
                require(!excludedEvidence, "Prior support was rejected or forgotten");
                require(
                        permits(document, destination, now, new HashSet<>(), view, current)
                                && permits(document.policy(), destination, KnowledgePolicy.Use.LEARN, now, false, view),
                        "Reused publication disclosure denied");
                final var canonicalInputs =
                        new HashSet<>(document.dependencies().keySet());
                document.evidence().stream()
                        .flatMap(e -> e.independenceRoots().stream())
                        .map(root -> root.contains("@") ? root.substring(0, root.indexOf('@')) : root)
                        .forEach(canonicalInputs::add);
                require(
                        canonicalInputs.stream()
                                .filter(DOCUMENT_ID.asMatchPredicate())
                                .allMatch(id -> {
                                    final var parent = current.get(id);
                                    return parent != null && parent.state() == State.ACTIVE;
                                }),
                        "Reused publication context is no longer active");
                restored.add(copy(
                        document,
                        mode == Mode.REVIEW ? State.PROPOSED : document.state(),
                        "exact-context-publication-reused"));
            }
        }
        if (!restored.isEmpty()) {
            // This is a new witnessed publication, not a handled-receipt projection. Retain the
            // original positive decision as a purge parent and never renew its qualification.
            commit(
                    transaction,
                    revision,
                    new Publication("reuse-" + assessment, restored),
                    Set.copyOf(parents),
                    Set.of());
        }
    }

    /** Human review cannot grant disclosure, fabricate verification, or remove a forget/reject tombstone. */
    public void review(
            final String transaction,
            final long revision,
            final String id,
            final boolean accept,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        final var document = Objects.requireNonNull(current().get(id), "Unknown proposal");
        require(document.state() == State.PROPOSED, "Not a pending proposal");
        require(permits(document, destination, now), "Review destination denied");
        commit(
                transaction,
                revision,
                new Publication(
                        "review-" + id,
                        List.of(copy(
                                document,
                                accept ? State.ACTIVE : State.REJECTED,
                                accept ? "human-reviewed" : "rejected"))));
    }

    public void forget(final String transaction, final long revision, final String id) {
        // Selection is operation-local and precedes all writes. Excluded metadata still fences replay.
        final var view = records.readView(Set.of(PUBLICATION, ORIGIN, MANIFEST, PIN));
        final var current = current(view);
        final var document = Objects.requireNonNull(current.get(id), "Unknown knowledge");
        final var affected = new HashSet<String>();
        affected.add(id);
        var changed = true;
        while (changed) {
            changed = false;
            for (final var item : current.values()) {
                if (!affected.contains(item.id())
                        && (item.dependencies().keySet().stream().anyMatch(affected::contains)
                                || item.evidence().stream()
                                        .flatMap(e -> e.independenceRoots().stream())
                                        .anyMatch(root -> affected.stream()
                                                .anyMatch(parent ->
                                                        root.equals(parent) || root.startsWith(parent + "@"))))) {
                    affected.add(item.id());
                    changed = true;
                }
            }
        }
        final var digests = new HashSet<String>();
        final var assessments = new HashSet<String>();
        for (final var entry : view.entries(PUBLICATION)) {
            if (!view.available(entry)) {
                continue;
            }
            final var publication = view.read(entry, Publication.class);
            if (publication.documents().stream()
                    .anyMatch(d -> affected.contains(d.id()) && d.state() != State.FORGOTTEN)) {
                digests.addAll(entry.digests());
                assessments.add(publication.assessment());
            }
        }
        for (final var entry : view.entries(PIN)) {
            if (view.available(entry)
                    && view.read(entry, Pin.class).documents().stream().anyMatch(d -> affected.contains(d.id()))) {
                digests.addAll(entry.digests());
            }
        }
        for (final var kind : List.of("learner-response", "learner-assessed")) {
            view.entries(kind).stream()
                    .filter(e -> assessments.contains(e.entityId()))
                    .forEach(e -> digests.addAll(e.digests()));
        }
        // Preserve each survivor separately: a later source purge must delete its copies without
        // deleting unrelated survivors or the independent, body-free forget tombstones.
        if (document.state() != State.FORGOTTEN) {
            final var excludedPublications = new HashSet<>(digests);
            view.entries(PUBLICATION).stream()
                    .filter(e -> !view.available(e))
                    .forEach(e -> excludedPublications.addAll(e.digests()));
            var nextRevision = revision;
            for (final var survivor : current.values()) {
                if (affected.contains(survivor.id()) || survivor.state() == State.FORGOTTEN) {
                    continue;
                }
                final var survivorPublication =
                        new Publication("forget-" + id + "-survivor-" + survivor.id(), List.of(survivor));
                final var preparation = preparation(nextRevision, survivorPublication);
                final var dependencies = new HashSet<>(parents(List.of(survivor), Set.of(), preparation));
                // Shared blobs being forgotten and previously excluded identity witnesses are not
                // survivor inputs. Retain its own live publications and source lineage instead.
                dependencies.removeAll(excludedPublications);
                commitDependent(
                        KnowledgeCatalog.claimDigest(transaction + ":survivor:" + survivor.id()),
                        nextRevision,
                        survivorPublication,
                        Set.copyOf(dependencies));
                nextRevision = records.revision();
            }
            final var replacement = current.values().stream()
                    .filter(d -> affected.contains(d.id()) || d.state() == State.FORGOTTEN)
                    .map(d -> new Document(
                            d.id(),
                            d.kind(),
                            "",
                            d.scope(),
                            "",
                            d.policy(),
                            d.qualification(),
                            d.humanProtected(),
                            State.FORGOTTEN,
                            d.evidence(),
                            Map.of(),
                            "forgotten"))
                    .toList();
            // Tombstones need their own prior origin witnesses, but no content parents: inheriting
            // the forgotten documents' lineage would purge the replay fences along with their bodies.
            commitDependent(transaction, nextRevision, new Publication("forget-" + id, replacement), Set.of());
        }
        // Refresh after survivor/tombstone writes; never reuse the pre-mutation view here.
        final var retained = records.entries(PUBLICATION).stream()
                .filter(e -> e.transactionId().equals(transaction))
                .flatMap(e -> e.digests().stream())
                .collect(Collectors.toSet());
        final var selected = digests.stream().filter(d -> !retained.contains(d)).toList();
        for (var offset = 0; offset < selected.size(); offset += 256) {
            records.purge(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    Set.copyOf(selected.subList(offset, Math.min(offset + 256, selected.size()))));
        }
    }

    /** Pins actual bounded content. Parent retains this identity for the session/run lifetime. */
    public Pin pin(
            final String transaction,
            final String pinId,
            final String project,
            final String query,
            final KnowledgePolicy.Destination destination,
            final Set<String> required,
            final int maxCharacters,
            final Instant now) {
        return pin(transaction, pinId, project, query, destination, required, Set.of(), maxCharacters, now);
    }

    /** Explicit optional selections precede opportunistic matches, but never required selections.
     * Optionality does not relax scope, current support, disclosure or size limits.
     */
    public Pin pin(
            final String transaction,
            final String pinId,
            final String project,
            final String query,
            final KnowledgePolicy.Destination destination,
            final Set<String> required,
            final Set<String> optional,
            final int maxCharacters,
            final Instant now) {
        final var requiredIds = Set.copyOf(required);
        final var optionalIds = Set.copyOf(optional);
        require(
                maxCharacters > 0 && maxCharacters <= 24000 && requiredIds.size() <= 64 && optionalIds.size() <= 64,
                "Invalid pin bounds");
        require(
                records.entries(PIN).stream().noneMatch(e -> e.entityId().equals(pinId)),
                "Knowledge pin already exists");
        final var revision = records.revision();
        final var documents = current();
        final var selected = new ArrayList<Document>();
        final var eligible = documents.values().stream()
                .filter(d -> d.state() == State.ACTIVE)
                .filter(d -> d.scope().equals("owner-global") || d.scope().equals(project))
                .filter(d -> permits(d, destination, now))
                .filter(d -> requiredIds.contains(d.id())
                        || optionalIds.contains(d.id())
                        || query.isBlank()
                        || score(d, query) > 0)
                .sorted(Comparator.<Document>comparingInt(
                                d -> requiredIds.contains(d.id()) ? 2 : optionalIds.contains(d.id()) ? 1 : 0)
                        .reversed()
                        .thenComparing(Comparator.<Document>comparingInt(d -> score(d, query))
                                .reversed())
                        .thenComparing(Document::id))
                .toList();
        var used = 0;
        for (final var document : eligible) {
            final var size = document.body().length() + document.applicability().length() + 256;
            if (selected.size() < 64 && used + size <= maxCharacters) {
                selected.add(document);
                used += size;
            }
        }
        require(
                selected.stream().map(Document::id).toList().containsAll(requiredIds),
                "not-ready: required knowledge unavailable");
        final var pin = new Pin(pinId, revision, destination, project, List.copyOf(selected));
        records.commitDependent(transaction, revision, PIN, pinId, pin, parents(pin.documents(), Set.of(), Set.of()));
        return pin;
    }

    public Pin loadPin(final String id) {
        final var view = records.readView(ACCESS_KINDS);
        final var entry = view.entries(PIN).reversed().stream()
                .filter(e -> e.entityId().equals(id))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown knowledge pin"));
        final var pin = view.read(entry, Pin.class);
        current(view);
        return pin;
    }

    /** Stale evidence does not rewrite an admitted pin; privacy revocation and forget DO fence access. */
    public List<Document> usable(final Pin pin, final KnowledgePolicy.Destination destination, final Instant now) {
        return usable(pin, destination, now, records.readView(ACCESS_KINDS));
    }

    /** Bound runtime ceiling and retained selection are checked against the SAME fresh journal view. */
    public List<Document> usable(
            final Pin pin,
            final KnowledgePolicy.Destination destination,
            final Instant now,
            final KnowledgePolicy runtimePolicy) {
        final var view = records.readView(ACCESS_KINDS);
        require(
                permits(runtimePolicy, destination, KnowledgePolicy.Use.REUSE, now, true, view),
                "Canonical runtime disclosure policy denies access");
        return usable(pin, destination, now, view);
    }

    private List<Document> usable(
            final Pin pin,
            final KnowledgePolicy.Destination destination,
            final Instant now,
            final KnowledgeRecords.ReadView view) {
        require(pin.destination().equals(destination), "Pin destination changed; refresh explicitly");
        return usableDocuments(pin, destination, now, view);
    }

    /** Disclosure check only: does not grant alternate access to the selected documents. */
    boolean permitsCompaction(
            final Pin pin,
            final KnowledgePolicy.Destination destination,
            final Instant now,
            final KnowledgePolicy runtimePolicy) {
        final var view = records.readView(ACCESS_KINDS);
        return permits(runtimePolicy, destination, KnowledgePolicy.Use.REUSE, now, true, view)
                && usableDocuments(pin, destination, now, view).size()
                        == pin.documents().size();
    }

    private List<Document> usableDocuments(
            final Pin pin,
            final KnowledgePolicy.Destination destination,
            final Instant now,
            final KnowledgeRecords.ReadView view) {
        // A pin is the durable selection, not a caller-supplied substitute with a valid identity.
        // Loading also fences a purged pin retained in memory.
        final var entry = view.entries(PIN).reversed().stream()
                .filter(e -> e.entityId().equals(pin.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown knowledge pin"));
        require(view.read(entry, Pin.class).equals(pin), "Knowledge pin contents changed");
        final var current = current(view);
        return pin.documents().stream()
                .filter(d -> {
                    final var live = current.get(d.id());
                    return live != null
                            && live.state() != State.FORGOTTEN
                            && live.state() != State.REJECTED
                            && permits(live, destination, now, new HashSet<>(), view, current)
                            && permits(d, destination, now, new HashSet<>(), view, current);
                })
                .toList();
    }

    /** Checks a trusted policy/template, not the provenance of unidentified material.
     * Content reuse additionally requires the document-specific current-lineage predicate.
     */
    public boolean permits(
            final KnowledgePolicy policy,
            final KnowledgePolicy.Destination destination,
            final KnowledgePolicy.Use use,
            final Instant now) {
        return permits(policy, destination, use, now, true);
    }

    /** Checks current content lineage as well as disclosure restrictions; does not activate an item. */
    public boolean permits(final Document document, final KnowledgePolicy.Destination destination, final Instant now) {
        final var view = records.readView(ACCESS_KINDS);
        return permits(document, destination, now, new HashSet<>(), view, current(view));
    }

    private boolean permits(
            final Document document,
            final KnowledgePolicy.Destination destination,
            final Instant now,
            final Set<String> visited,
            final KnowledgeRecords.ReadView view,
            final Map<String, Document> current) {
        if (!current.containsKey(document.id()) || !visited.add(document.id())) {
            return false;
        }
        final var ancestors = new HashSet<>(document.dependencies().keySet());
        document.evidence().stream()
                .flatMap(e -> e.independenceRoots().stream())
                .map(root -> root.contains("@") ? root.substring(0, root.indexOf('@')) : root)
                .filter(root ->
                        current.containsKey(root) || DOCUMENT_ID.matcher(root).matches())
                .forEach(ancestors::add);
        for (final var ancestor : ancestors) {
            final var parent = current.get(ancestor);
            if (parent == null && DOCUMENT_ID.matcher(ancestor).matches()) {
                return false;
            }
            if (parent != null && !permits(parent, destination, now, new HashSet<>(visited), view, current)) {
                return false;
            }
        }
        for (final var dependency : document.dependencies().keySet()) {
            if (dependency.contains("/")) {
                final var sourceId = dependency.substring(0, dependency.indexOf('/'));
                if (view.entries("learning-source-revocation").stream()
                        .anyMatch(e -> e.entityId().equals(sourceId))) {
                    return false;
                }
                final var entry = view.entries("learning-source").reversed().stream()
                        .filter(e -> e.entityId().equals(sourceId))
                        .findFirst();
                if (entry.isEmpty() || !view.available(entry.get())) {
                    return false;
                }
                final var source = view.read(entry.get(), LearningSources.Registration.class);
                if (!source.eligible() || !source.policy().permits(destination, KnowledgePolicy.Use.REUSE, now)) {
                    return false;
                }
            }
        }
        final var explicit = document.evidence().isEmpty()
                && document.dependencies().isEmpty()
                && (document.humanProtected() || document.reason().startsWith("trusted-import:"));
        return permits(document.policy(), destination, KnowledgePolicy.Use.REUSE, now, explicit, view);
    }

    private boolean permits(
            final KnowledgePolicy policy,
            final KnowledgePolicy.Destination destination,
            final KnowledgePolicy.Use use,
            final Instant now,
            final boolean explicit) {
        return permits(
                policy,
                destination,
                use,
                now,
                explicit,
                records.readView(Set.of("learning-source", "learning-source-revocation")));
    }

    private boolean permits(
            final KnowledgePolicy policy,
            final KnowledgePolicy.Destination destination,
            final KnowledgePolicy.Use use,
            final Instant now,
            final boolean explicit,
            final KnowledgeRecords.ReadView view) {
        if (!policy.permits(destination, use, now)) {
            return false;
        }
        final var linked = policy.bindings().stream()
                .filter(b -> b.policyId().startsWith(LearningSources.SOURCE_BINDING_PREFIX))
                .map(b -> b.policyId().substring(LearningSources.SOURCE_BINDING_PREFIX.length()))
                .collect(Collectors.toSet());
        for (final var entry : view.entries("learning-source-revocation")) {
            final var revoked = view.read(entry, LearningSources.Revocation.class);
            if (linked.contains(revoked.sourceId())
                    || linked.isEmpty()
                            && !explicit
                            && policy.bindings().stream()
                                    .anyMatch(b -> revoked.policyIds().contains(b.policyId()))) {
                return false;
            }
        }
        final var latest = new LinkedHashMap<String, LearningSources.Registration>();
        final var owners = new LinkedHashMap<String, Set<String>>();
        final var entries = view.entries("learning-source");
        for (final var entry : entries) {
            final var registration =
                    view.available(entry) ? view.read(entry, LearningSources.Registration.class) : null;
            if (registration == null) {
                latest.remove(entry.entityId());
                continue;
            }
            latest.put(registration.id(), registration);
            if (registration.policy().bindings().stream()
                    .noneMatch(b -> b.policyId().equals(LearningSources.SOURCE_BINDING_PREFIX + registration.id()))) {
                final var ids = owners.computeIfAbsent(registration.id(), ignored -> new HashSet<>());
                registration.policy().bindings().forEach(b -> ids.add(b.policyId()));
            }
        }
        if (!latest.keySet().containsAll(linked)) {
            return false; // Missing/purged or unknown source metadata is never a permission grant.
        }
        if (!linked.isEmpty()) {
            return linked.stream()
                    .map(latest::get)
                    .allMatch(source -> source.eligible() && source.policy().permits(destination, use, now));
        }
        if (explicit) {
            return true;
        }
        // Legacy policies without source identity retain their conservative current-policy fence.
        for (final var binding : policy.bindings()) {
            for (final var source : latest.values()) {
                if (!owners.getOrDefault(source.id(), Set.of()).contains(binding.policyId())) {
                    continue;
                }
                final var current = source.policy().bindings().stream()
                        .filter(b -> b.policyId().equals(binding.policyId()))
                        .toList();
                if (!source.eligible()
                        || current.isEmpty()
                        || !new KnowledgePolicy(current).permits(destination, use, now)) {
                    return false;
                }
            }
        }
        return true;
    }

    private void commit(final String transaction, final long revision, final Publication publication) {
        final var preparation = preparation(revision, publication);
        commitDependent(transaction, revision, publication, parents(publication.documents(), Set.of(), preparation));
    }

    private void commit(
            final String transaction,
            final long revision,
            final Publication publication,
            final Set<String> requestParents,
            final Set<String> newDocuments) {
        final var preparation = preparation(revision, publication);
        final var dependencies = new HashSet<>(parents(publication.documents(), newDocuments, preparation));
        dependencies.addAll(requestParents);
        commitDependent(transaction, revision, publication, Set.copyOf(dependencies));
    }

    /** Exact writer preparation is reusable state, never input authority. Validate the whole prefix before writes. */
    private Set<String> preparation(final long revision, final Publication publication) {
        final var view = records.readView(Set.of(PUBLICATION, ORIGIN, MANIFEST));
        if (revision != view.snapshot().revision()) {
            throw new BestieJournal.JournalException("stale-revision", "Stale canonical publication revision");
        }
        final var digest = records.fingerprint(publication);
        final var committed = view.entries(PUBLICATION).stream()
                .filter(e -> e.digests().contains(digest))
                .toList();
        if (!committed.isEmpty()) {
            // Existing publication authority still needs complete validation; it is not preparation.
            committed.forEach(entry -> publication(view, entry));
            return Set.of();
        }
        final var ids = publication.documents().stream().map(Document::id).toList();
        require(Set.copyOf(ids).size() == ids.size(), "Duplicate canonical document identity");
        final var recovered = new HashSet<String>();
        final var originDigest = records.fingerprint(digest);
        long previous = 0;
        var missing = false;
        for (final var id : ids) {
            final var identity = KnowledgeCatalog.claimDigest(ORIGIN + ":" + digest + ":" + id);
            final var existing = view.snapshot().entries().stream()
                    .filter(e -> e.transactionId().equals(identity))
                    .toList();
            require(existing.size() <= 1, "Duplicate canonical preparation transaction");
            if (existing.isEmpty()) {
                missing = true;
            } else {
                final var entry = existing.getFirst();
                require(
                        !missing
                                && entry.operation() == BestieJournal.Operation.PUT
                                && entry.kind().equals(ORIGIN)
                                && entry.entityId().equals(id)
                                && entry.digests().equals(List.of(originDigest))
                                && view.available(entry)
                                && view.read(entry, String.class).equals(digest)
                                && entry.sequence() > previous,
                        "Invalid deterministic canonical origin preparation");
                previous = entry.sequence();
                recovered.add(identity);
            }
        }
        for (final var entry : view.entries(ORIGIN)) {
            if (entry.digests().contains(originDigest)) {
                require(recovered.contains(entry.transactionId()), "Unexpected canonical origin preparation");
            }
        }
        final var manifest =
                new PublicationManifest(digest, ids.stream().sorted().toList());
        final var identity = KnowledgeCatalog.claimDigest(MANIFEST + ":" + digest);
        for (final var entry : view.snapshot().entries()) {
            if (entry.transactionId().equals(identity)
                    || entry.kind().equals(MANIFEST) && entry.entityId().equals(digest)) {
                require(
                        !missing
                                && entry.operation() == BestieJournal.Operation.PUT
                                && entry.transactionId().equals(identity)
                                && entry.kind().equals(MANIFEST)
                                && entry.entityId().equals(digest)
                                && entry.digests().equals(List.of(records.fingerprint(manifest)))
                                && view.available(entry)
                                && view.read(entry, PublicationManifest.class).equals(manifest)
                                && entry.sequence() > previous,
                        "Invalid deterministic canonical manifest preparation");
            }
        }
        return Set.copyOf(recovered);
    }

    private void commitDependent(
            final String transaction,
            final long revision,
            final Publication publication,
            final Set<String> dependencies) {
        // Opaque identity witnesses survive content deletion. Write BEFORE the content PUT so a
        // lost acknowledgment cannot leave a committed document without its replay fence.
        final var digest = records.fingerprint(publication);
        var nextRevision = revision;
        final var origins = records.entries("canonical-origin");
        for (final var document : publication.documents()) {
            final var identity = KnowledgeCatalog.claimDigest("canonical-origin:" + digest + ":" + document.id());
            if (origins.stream().noneMatch(e -> e.transactionId().equals(identity))) {
                nextRevision = records.commit(identity, nextRevision, "canonical-origin", document.id(), digest)
                        .sequence();
            }
        }
        // Complete non-content membership is durable independently of content lineage, including tombstones.
        final var manifest = new PublicationManifest(
                digest,
                publication.documents().stream().map(Document::id).sorted().toList());
        final var manifestIdentity = KnowledgeCatalog.claimDigest(MANIFEST + ":" + digest);
        if (records.entries(MANIFEST).stream().noneMatch(e -> e.transactionId().equals(manifestIdentity))) {
            nextRevision = records.commit(manifestIdentity, nextRevision, MANIFEST, digest, manifest)
                    .sequence();
        }
        records.commitDependent(
                transaction,
                nextRevision,
                PUBLICATION,
                KnowledgeCatalog.claimDigest(publication.assessment()),
                publication,
                Set.copyOf(dependencies));
    }

    /** Actual content lineage, not model citations. Pins/reviews inherit the original publication. */
    private Set<String> parents(
            final List<Document> documents, final Set<String> newDocuments, final Set<String> preparation) {
        final var ids = new HashSet<String>();
        final var outputs = new HashSet<String>();
        final var sources = new HashSet<String>();
        for (final var document : documents) {
            outputs.add(document.id());
            ids.addAll(document.dependencies().keySet());
            document.evidence().stream()
                    .flatMap(e -> e.independenceRoots().stream())
                    .forEach(ids::add);
            document.dependencies().keySet().stream()
                    .filter(key -> key.contains("/"))
                    .map(key -> key.substring(0, key.indexOf('/')))
                    .forEach(sources::add);
            document.policy().bindings().stream()
                    .map(KnowledgePolicy.Binding::policyId)
                    .filter(id -> id.startsWith(LearningSources.SOURCE_BINDING_PREFIX))
                    .map(id -> id.substring(LearningSources.SOURCE_BINDING_PREFIX.length()))
                    .forEach(sources::add);
        }
        // An output mentioned as evidence/dependency is still a strict input, even on exact retry.
        final var inputs = ids.stream()
                .map(id -> id.contains("@") ? id.substring(0, id.indexOf('@')) : id)
                .collect(Collectors.toSet());
        final var fresh = new HashSet<>(newDocuments);
        fresh.removeAll(inputs);
        ids.addAll(outputs);
        return provenance(ids, sources, fresh, preparation, inputs);
    }

    /** Resolve trusted input identities even after content deletion. Controlled backups are never inputs. */
    public Set<String> provenance(final Set<String> documentReferences, final Set<String> sourceIds) {
        return provenance(documentReferences, sourceIds, Set.of(), Set.of(), Set.of());
    }

    private Set<String> provenance(
            final Set<String> documentReferences,
            final Set<String> sourceIds,
            final Set<String> newDocuments,
            final Set<String> preparation,
            final Set<String> strictInputs) {
        final var ids = documentReferences.stream()
                .map(id -> id.contains("@") ? id.substring(0, id.indexOf('@')) : id)
                .collect(Collectors.toSet());
        final var parents = new HashSet<String>();
        final var resolved = new HashSet<String>();
        // A single coherent boundary retains excluded identities as well as live content.
        final var view = records.readView(Set.of(PUBLICATION, ORIGIN, MANIFEST, "learning-source"));
        final var publications = view.entries(PUBLICATION);
        final var committed = publications.stream()
                .flatMap(e -> e.digests().stream().map(digest -> Map.entry(digest, e.sequence())))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, Long::min));
        final var liveDocuments = new LinkedHashMap<String, Set<String>>();
        final var selectedPublications = new LinkedHashMap<String, List<String>>();
        // Live selected content must have a witness for EVERY document/digest pair. A witness
        // for an older revision is not sufficient, and late repairs never grant authority.
        for (final var entry : publications) {
            if (view.available(entry)) {
                final var value = view.read(entry, Publication.class);
                final var documents =
                        value.documents().stream().map(Document::id).collect(Collectors.toSet());
                entry.digests().forEach(digest -> liveDocuments.put(digest, documents));
                if (value.documents().stream().anyMatch(d -> ids.contains(d.id()))) {
                    publication(view, entry);
                    for (final var document : value.documents()) {
                        if (ids.contains(document.id())) {
                            selectedPublications.put(document.id(), entry.digests());
                        }
                    }
                }
            }
        }
        for (final var origin : view.entries("canonical-origin")) {
            if (ids.contains(origin.entityId())) {
                if (preparation.contains(origin.transactionId()) && !strictInputs.contains(origin.entityId())) {
                    continue; // Validated exact output preparation contributes NO parent authority.
                }
                // Preserve fail-closed behavior for a selected origin whose bytes were excluded.
                final var digest = view.read(origin, String.class);
                // Only a witness preceding the first matching content PUT establishes origin.
                // Interrupted witnesses and post-publication repairs cannot establish lineage.
                final var sequence = committed.get(digest);
                require(sequence != null && origin.sequence() < sequence, "Unsupported canonical origin");
                require(
                        manifest(view, digest).documentIds().contains(origin.entityId()),
                        "Canonical origin is not a complete manifest member");
                require(
                        !liveDocuments.containsKey(digest)
                                || liveDocuments.get(digest).contains(origin.entityId()),
                        "Canonical origin does not identify a published document");
                // Validate every historical witness, but select content lineage like current(view).
                // An independently witnessed survivor already retains its actual source parents;
                // adding obsolete shared blobs here would undo the trusted forget separation.
                // Without a live replacement, excluded history must still fence derivation.
                if (!selectedPublications.containsKey(origin.entityId())) {
                    parents.add(digest);
                }
                resolved.add(origin.entityId());
            }
        }
        selectedPublications.values().forEach(parents::addAll);
        for (final var id : ids) {
            // External evidence roots are not canonical document identities. Only the trusted
            // remember/import/publish paths can admit a freshly computed canonical document ID;
            // reviews, pins and public provenance resolution have no such exemption.
            require(
                    resolved.contains(id)
                            || newDocuments.contains(id)
                            || !DOCUMENT_ID.matcher(id).matches(),
                    "Unknown canonical document origin");
            if (!resolved.contains(id) && newDocuments.contains(id)) {
                // Only complete durable membership can establish absence from excluded content.
                for (final var entry : publications) {
                    if (!view.available(entry)) {
                        for (final var digest : entry.digests()) {
                            require(
                                    !manifest(view, digest).documentIds().contains(id),
                                    "Purged canonical identity cannot be treated as fresh");
                        }
                    }
                }
            }
        }
        for (final var entry : view.entries("learning-source")) {
            // Entity identity is non-content metadata, so excluded registrations still fence replay.
            if (sourceIds.contains(entry.entityId())) {
                parents.addAll(entry.digests());
            }
        }
        return Set.copyOf(parents);
    }

    private Document copy(final Document d, final State state, final String reason) {
        return new Document(
                d.id(),
                d.kind(),
                d.body(),
                d.scope(),
                d.applicability(),
                d.policy(),
                d.qualification(),
                d.humanProtected(),
                state,
                d.evidence(),
                d.dependencies(),
                reason);
    }

    private int score(final Document document, final String query) {
        final var words = Arrays.stream(TOKENS.split((query == null ? "" : query).toLowerCase(Locale.ROOT)))
                .collect(Collectors.toSet());
        final var text = (document.body() + " " + document.applicability()).toLowerCase(Locale.ROOT);
        return (int)
                words.stream().filter(w -> !w.isBlank() && text.contains(w)).count();
    }

    public static String identity(final Kind kind, final String scope, final String body) {
        return KnowledgeCatalog.claimDigest(kind + "\n" + scope + "\n" + body);
    }

    @JsonModel
    public enum Mode {
        AUTOMATIC,
        REVIEW,
        OFF
    }

    @JsonModel
    public enum Kind {
        MEMORY,
        SKILL
    }

    @JsonModel
    public enum State {
        ACTIVE,
        PROPOSED,
        CONTEXT_STALE,
        REJECTED,
        FORGOTTEN
    }

    @JsonModel
    public enum Qualification {
        EXPLICIT,
        UNVERIFIED,
        VERIFIED_IN_CONTEXT
    }

    public enum Outcome {
        SAVED,
        PROPOSED,
        ALREADY_KNOWN,
        REJECTED
    }

    public record Result(Outcome outcome, String itemId) {}

    public record HumanInstruction(String authenticatedAction, String text, String scope) {
        public HumanInstruction {
            textBound(text, 16384);
            textBound(scope, 256);
        }
    }

    @JsonModel
    public record TrustedImport(
            String authenticatedAction,
            String sourceReference,
            Kind kind,
            String scope,
            String body,
            String applicability) {
        public TrustedImport {
            textBound(authenticatedAction, 128);
            textBound(sourceReference, 256);
            textBound(scope, 256);
            textBound(body, 16384);
            textBound(applicability, 1024);
            Objects.requireNonNull(kind);
        }
    }

    public record Candidate(
            Kind kind,
            String body,
            String scope,
            String applicability,
            KnowledgePolicy policy,
            List<EvidenceRubric.Evidence> evidence,
            Map<String, String> dependencies,
            EvidenceRubric.Risk risk,
            boolean strengthening) {
        public Candidate {
            Objects.requireNonNull(kind);
            textBound(body, 16384);
            textBound(scope, 256);
            require(applicability != null && applicability.length() <= 1024, "Invalid applicability");
            evidence = List.copyOf(evidence);
            dependencies = Map.copyOf(dependencies);
            require(evidence.size() <= 64 && dependencies.size() <= 128, "Too many candidate dependencies");
        }
    }

    @JsonModel
    public record Document(
            String id,
            Kind kind,
            String body,
            String scope,
            String applicability,
            KnowledgePolicy policy,
            Qualification qualification,
            boolean humanProtected,
            State state,
            List<EvidenceRubric.Evidence> evidence,
            Map<String, String> dependencies,
            String reason) {
        public Document {
            evidence = List.copyOf(evidence);
            dependencies = Map.copyOf(dependencies);
        }
    }

    @JsonModel
    public record PublicationManifest(String publicationDigest, List<String> documentIds) {
        public PublicationManifest {
            require(
                    publicationDigest != null
                            && DOCUMENT_ID.matcher(publicationDigest).matches(),
                    "Invalid canonical publication digest");
            documentIds = List.copyOf(documentIds);
            require(
                    documentIds.stream().allMatch(id -> DOCUMENT_ID.matcher(id).matches())
                            && Set.copyOf(documentIds).size() == documentIds.size(),
                    "Invalid canonical manifest identities");
        }
    }

    @JsonModel
    public record Publication(String assessment, List<Document> documents) {
        public Publication {
            documents = List.copyOf(documents);
        }
    }

    @JsonModel
    public record Pin(
            String id,
            long catalogRevision,
            KnowledgePolicy.Destination destination,
            String project,
            List<Document> documents) {
        public Pin {
            documents = List.copyOf(documents);
        }
    }

    private static void textBound(final String text, final int maximum) {
        require(text != null && !text.isBlank() && text.length() <= maximum, "Invalid knowledge text/scope");
    }
}
