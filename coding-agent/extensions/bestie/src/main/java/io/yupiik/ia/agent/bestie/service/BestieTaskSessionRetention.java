/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessionTiming;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTranscriptPurge;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Bounded TASK-only routine expiry, not a learner or a general session cleaner.
 * Creation age never slides with reads/append/close. The gate covers selection, holds, fences and
 * every controlled rewrite. Expiry receipts survive interruption, restart, rollback and cap raises.
 * Later source-policy narrowing can shorten, but never extend, the admitted creation deadline.
 * Source/provenance blobs, selected knowledge and independent safety receipts are not purged.
 * Children inherit the earlier root creation deadline, but need their OWN closed descriptor proof.
 */
public final class BestieTaskSessionRetention {
    private static final Pattern COPY =
            Pattern.compile("\\.jsonl(?:\\.gz)?(?:\\.bak|\\.tmp--?[0-9]+|\\.redact-[0-9a-f-]{36})?");
    private static final int LIMIT = 8 * 1024 * 1024;
    private final KnowledgeRecords records;
    private final LearningSources sources;
    private final FileSessionStore store;
    private final ServiceAdmissionGate gate;
    private final JsonMapper mapper;
    private final Clock clock;
    private final Supplier<Holds> holds;
    private int cursor;
    private int compressionCursor;

    public BestieTaskSessionRetention(
            final KnowledgeRecords records,
            final LearningSources sources,
            final FileSessionStore store,
            final ServiceAdmissionGate gate,
            final JsonMapper mapper,
            final Clock clock,
            final Supplier<Holds> holds) {
        this.records = Objects.requireNonNull(records);
        this.sources = Objects.requireNonNull(sources);
        this.store = Objects.requireNonNull(store);
        this.gate = Objects.requireNonNull(gate);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.holds = Objects.requireNonNull(holds);
        require(store.dir().toAbsolutePath().normalize().startsWith(gate.home()), "Private task store required");
    }

    /** Holds are authenticated, revision-bound invocation identities allowed by the controller.
     * Missing/unknown run, unsettled resources, pins, accounting or safety means NOT allowed.
     */
    public record Holds(long revision, Set<String> allowedInvocations) {
        public Holds {
            allowedInvocations = Set.copyOf(allowedInvocations);
        }
    }

    public record Result(int examined, int redacted, int held, String status, int rewritten) {}

    public Result maintain(final RetentionRules rules, final int maximum) {
        return maintain(rules, maximum, 250);
    }

    /** Shared maintenance rewrite allowance; candidate selection and TASK retention policy are unchanged. */
    public Result maintain(final RetentionRules rules, final int maximum, final int rewriteMaximum) {
        return maintain(rules, maximum, rewriteMaximum, new BestieRetentionPass());
    }

    Result maintain(
            final RetentionRules rules, final int maximum, final int rewriteMaximum, final BestieRetentionPass pass) {
        return sweep(rules, maximum, rewriteMaximum, false, pass);
    }

    void compressRetained(final RetentionRules rules) {
        compressRetained(rules, new BestieRetentionPass());
    }

    void compressRetained(final RetentionRules rules, final BestieRetentionPass pass) {
        sweep(rules, 128, 250, true, pass);
    }

    private Result sweep(
            final RetentionRules rules,
            final int maximum,
            final int rewriteMaximum,
            final boolean compress,
            final BestieRetentionPass pass) {
        require(maximum > 0 && maximum <= 250, "Task retention batch must be at most 250");
        require(rewriteMaximum > 0 && rewriteMaximum <= 250, "Task rewrite allowance must be at most 250");
        try (final var _ = gate.exclusive()) {
            // Bounds apply before decoding histories; overflow holds rather than truncating alias
            // evidence.
            if (records.entries("learning-source").size() > 8192
                    || records.entries("task-transcript-time").size() > 16384
                    || records.entries("child-transcript-owner").size() > 1024) {
                pass.visited(0, 0);
                return new Result(0, 0, 1, "capacity-held", 0);
            }
            final var revision = records.revision();
            var expected = revision;
            final var registrations = records.readEntries("learning-source", LearningSources.Registration.class)
                    .values();
            final var latest = new LinkedHashMap<String, BestieTaskSessionTiming>();
            records.readEntries("task-transcript-time", BestieTaskSessionTiming.class)
                    .forEach((entry, value) -> latest.put(entry.entityId(), value));
            final var children =
                    records.readEntries("child-transcript-owner", BestieOwnedSessionPurge.ChildOwnership.class);
            final var currentHolds = holds.get();
            require(
                    revision == records.revision() && revision == currentHolds.revision(),
                    "Task retention holds changed");
            final var locators = registrations.stream()
                    .map(r -> new BestieOwnedSessionPurge.Locator(
                            r.id(),
                            KnowledgeCatalog.claimDigest(r.root()),
                            r.session(),
                            "retention",
                            List.of(),
                            r.historical(),
                            r.purpose()))
                    .toList();
            final var tasks = new BestieTaskTranscriptPurge(records, store, gate);
            final var candidates = latest.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .toList();
            final var start =
                    candidates.isEmpty() ? 0 : Math.floorMod(compress ? compressionCursor : cursor, candidates.size());
            final var compression = new BestieTranscriptCompression(store, sources, registrations, clock);
            int examined = 0;
            int redacted = 0;
            int held = 0;
            int rewritten = 0;
            final var limit = pass.limit(Math.min(maximum, candidates.size()));
            while (examined < limit && (!compress || compression.hasAllowance())) {
                final var candidate = candidates.get((start + examined++) % candidates.size());
                final var session = candidate.getKey();
                final var timing = candidate.getValue();
                var rewriting = false;
                try {
                    require(
                            timing.owner()
                                    .equals(records.latest(
                                                    "task-transcript-owner",
                                                    session,
                                                    BestieTaskTranscriptPurge.Ownership.class)
                                            .orElseThrow()),
                            "Timing creation identity changed");
                    final var source = sources.get(timing.owner().sourceId());
                    require(
                            source != null
                                    && source.session().equals(session)
                                    && source.root().equals(store.dir().toString())
                                    && !source.historical()
                                    && source.purpose() == LearningSources.Purpose.TASK,
                            "Unknown task source");
                    final var now = clock.instant();
                    final var created = Instant.parse(timing.createdAt());
                    final var expiry = List.of(
                                    Instant.parse(timing.expiresAt()),
                                    created.plus(rules.effectiveAge(null)),
                                    source.policy().retainUntil())
                            .stream()
                            .min(Instant::compareTo)
                            .orElseThrow();
                    final var previous = records.latest("task-retention-deadline", session, Map.class)
                            .orElse(Map.of());
                    final var deadline = previous.get("expiresAt") instanceof String text
                                    && Instant.parse(text).isBefore(expiry)
                            ? Instant.parse(text)
                            : expiry;
                    if (!compress && !deadline.toString().equals(previous.get("expiresAt"))) {
                        expected = records.commit(
                                        KnowledgeRecords.transaction(),
                                        expected,
                                        "task-retention-deadline",
                                        session,
                                        Map.of("expiresAt", deadline.toString()))
                                .sequence();
                    }
                    final var observed = records.latest("task-retention-expired", session, Map.class)
                            .isPresent();
                    if (!compress && !observed && now.isBefore(deadline)) {
                        pass.wakeBy(deadline);
                    }
                    if (compress == (observed || !now.isBefore(deadline))) {
                        continue;
                    }
                    if (!compress && !observed) {
                        expected = records.commit(
                                        KnowledgeRecords.transaction(),
                                        expected,
                                        "task-retention-expired",
                                        session,
                                        Map.of("expiresAt", deadline.toString(), "observedAt", now.toString()))
                                .sequence();
                    }
                    require(timing.closedAt() != null, "Missing actual closure time");
                    final var root = locators.stream()
                            .filter(l -> l.session().equals(session)
                                    && l.sourceId().equals(timing.owner().sourceId()))
                            .findFirst()
                            .orElseThrow();
                    final var owner = tasks.requireClosed(root, locators);
                    require(
                            timing.owner()
                                    .equals(records.latest(
                                                    "task-transcript-closed",
                                                    session,
                                                    BestieTaskTranscriptPurge.Ownership.class)
                                            .orElseThrow()),
                            "Timing owner changed");
                    final var group = new LinkedHashMap<String, BestieOwnedSessionPurge.Ownership>();
                    group.put(session, owner);
                    for (final var child : children.entrySet()) {
                        final var value = child.getValue();
                        if (!session.equals(value.foreground())) {
                            continue;
                        }
                        require(
                                value.generation() == 0
                                        && value.equals(records.latest(
                                                        "child-transcript-closed",
                                                        child.getKey().entityId(),
                                                        BestieOwnedSessionPurge.ChildOwnership.class)
                                                .orElse(null)),
                                "Child descriptor closure unresolved");
                        final var origin = records.latest("child-session-origin", value.origin(), Map.class)
                                .orElseThrow();
                        require(
                                child.getKey().entityId().equals(origin.get("session"))
                                        && value.transcript().sourceId().equals(origin.get("source")),
                                "Child origin changed");
                        group.put(child.getKey().entityId(), value.transcript());
                    }
                    require(group.size() <= 250, "Task descendant capacity held");
                    require(
                            registrations.stream()
                                    .filter(r -> r.policy().bindings().stream()
                                            .anyMatch(b -> b.policyId()
                                                    .equals(LearningSources.SOURCE_BINDING_PREFIX + owner.sourceId())))
                                    .allMatch(r -> group.containsKey(r.session())),
                            "Unproven descendant held");
                    for (final var member : group.entrySet()) {
                        require(
                                locators.stream()
                                        .anyMatch(l -> l.session().equals(member.getKey())
                                                && l.sourceId()
                                                        .equals(member.getValue()
                                                                .sourceId())),
                                "Missing source locator");
                        require(
                                locators.stream()
                                        .filter(l -> l.session().equals(member.getKey()))
                                        .allMatch(l -> !l.imported()
                                                && l.sourceId()
                                                        .equals(member.getValue()
                                                                .sourceId())
                                                && l.rootDigest().equals(owner.rootDigest())
                                                && l.purpose()
                                                        == (member.getKey().equals(session)
                                                                ? LearningSources.Purpose.TASK
                                                                : LearningSources.Purpose.SUBAGENT)),
                                "Aliased source held");
                    }
                    require(
                            currentHolds
                                    .allowedInvocations()
                                    .contains(timing.owner().invocation()),
                            "Safety or pin hold");
                    require(
                            group.entrySet().stream()
                                    .noneMatch(member -> records.entries("session-retention-hold").stream()
                                            .anyMatch(e -> e.entityId().equals(member.getKey())
                                                    || e.entityId()
                                                            .equals(member.getValue()
                                                                    .sourceId()))),
                            "Explicit session hold");
                    if (compress) {
                        require(expected == records.revision(), "Task retention authority changed");
                        compression.compress(group, deadline);
                        continue;
                    }
                    // Fence before ANY parsing or mutation. An interrupted rewrite is still permanently
                    // ineligible.
                    for (final var member : group.values()) {
                        expected = sources.expire(expected, member.sourceId(), now);
                    }
                    rewriting = true;
                    final var digests = new LinkedHashMap<String, Set<String>>();
                    for (final var member : group.keySet()) {
                        digests.put(member, contentDigests(member));
                    }
                    final var revalidated = holds.get();
                    require(
                            revalidated.revision() == expected
                                    && expected == records.revision()
                                    && revalidated
                                            .allowedInvocations()
                                            .contains(timing.owner().invocation()),
                            "Holds changed");
                    if (rewritten + group.size() > rewriteMaximum) {
                        pass.retry();
                        held++;
                        continue;
                    }
                    rewritten += group.size();
                    for (final var member : group.entrySet()) {
                        store.redactClosedSession(
                                member.getKey(), member.getValue().directoryKey(), digests.get(member.getKey()));
                    }
                    redacted++;
                } catch (final IOException
                        | IllegalArgumentException
                        | IllegalStateException
                        | NoSuchElementException pending) {
                    if (rewriting) {
                        pass.retry();
                    } else {
                        pass.retryOnFailure(pending);
                    }
                    // Do not persist parser diagnostics, paths or raw expired text in a receipt.
                    held++;
                }
            }
            if (compress) {
                compressionCursor = start + examined;
                if (!compression.hasAllowance()) {
                    pass.retry();
                }
            } else {
                cursor = start + examined;
            }
            pass.visited(examined, candidates.size());
            return new Result(examined, redacted, held, "task-only-foreground-legacy-protected", rewritten);
        }
    }

    private Set<String> contentDigests(final String session) throws IOException {
        final var result = new HashSet<String>();
        int copies = 0;
        int bytesRead = 0;
        for (final var directory : List.of(store.sessionDir(session), store.dir())) {
            require(directory.toRealPath().equals(directory), "Aliased transcript directory");
            try (final var paths = Files.list(directory)) {
                for (final var path : paths.filter(
                                p -> p.getFileName().toString().startsWith(session + "."))
                        .toList()) {
                    final var suffix = path.getFileName().toString().substring(session.length());
                    require(COPY.matcher(suffix).matches() && ++copies <= 32, "Unknown transcript copy");
                    require(
                            path.toRealPath().equals(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS),
                            "Aliased copy");
                    if (suffix.contains(".redact-")) {
                        continue;
                    }
                    final byte[] bytes;
                    try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
                            final var decoded = suffix.startsWith(".jsonl.gz") ? new GZIPInputStream(input) : input) {
                        bytes = decoded.readNBytes(LIMIT + 1);
                    }
                    bytesRead += bytes.length;
                    require(
                            bytesRead <= LIMIT && (bytes.length == 0 || bytes[bytes.length - 1] == '\n'),
                            "Transcript limit");
                    final var text = new String(bytes, StandardCharsets.UTF_8);
                    require(Arrays.equals(bytes, text.getBytes(StandardCharsets.UTF_8)), "Invalid transcript encoding");
                    for (final var line : text.lines().filter(l -> !l.isBlank()).toList()) {
                        require(line.length() <= 65536 && result.size() < 4096, "Transcript record limit");
                        final var entry = mapper.fromString(SessionEntry.class, line);
                        require(entry.role() != null && entry.content() instanceof String, "Unsupported content held");
                        result.add(LearningSources.recordDigest(entry.role(), (String) entry.content()));
                    }
                }
            }
        }
        return result;
    }
}
