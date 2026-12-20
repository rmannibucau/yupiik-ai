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
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessionTiming;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionStorageLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Creation-aged, inactive FOREGROUND history only. Never terminates a runtime or purges knowledge.
 * The home gate covers selection, permanent source expiry and all controlled physical rewrites.
 * Unassessed histories can expire; source expiry is independent of privacy/provenance exclusions.
 */
public final class BestieForegroundSessionRetention {
    private static final Pattern COPY =
            Pattern.compile("\\.jsonl(?:\\.gz)?(?:\\.bak|\\.tmp--?[0-9]+|\\.redact-[0-9a-f-]{36})?");
    private static final int LIMIT = 8 * 1024 * 1024;
    private final KnowledgeRecords records;
    private final LearningSources sources;
    private final FileSessionStore store;
    private final ServiceAdmissionGate gate;
    private final JsonMapper mapper;
    private final Clock clock;
    private int cursor;
    private int compressionCursor;

    public BestieForegroundSessionRetention(
            final KnowledgeRecords records,
            final LearningSources sources,
            final FileSessionStore store,
            final ServiceAdmissionGate gate,
            final JsonMapper mapper,
            final Clock clock) {
        this.records = Objects.requireNonNull(records);
        this.sources = Objects.requireNonNull(sources);
        this.store = Objects.requireNonNull(store);
        this.gate = Objects.requireNonNull(gate);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        require(store.dir().toAbsolutePath().normalize().startsWith(gate.home()), "Private foreground store required");
    }

    public record Result(int examined, int rewritten, Map<String, Integer> held) {
        public Result {
            held = Map.copyOf(held);
        }
    }

    public Result maintain(final RetentionRules rules, final int maximum) {
        return maintain(rules, maximum, new BestieRetentionPass());
    }

    Result maintain(final RetentionRules rules, final int maximum, final BestieRetentionPass pass) {
        return sweep(rules, maximum, false, pass);
    }

    void compressRetained(final RetentionRules rules) {
        compressRetained(rules, new BestieRetentionPass());
    }

    void compressRetained(final RetentionRules rules, final BestieRetentionPass pass) {
        sweep(rules, 128, true, pass);
    }

    private Result sweep(
            final RetentionRules rules, final int maximum, final boolean compress, final BestieRetentionPass pass) {
        require(maximum > 0 && maximum <= 250, "Foreground retention batch must be at most 250");
        try (final var ignored = gate.exclusive()) {
            if (records.entries("learning-source").size() > 8192
                    || records.entries("foreground").size() > 16384
                    || records.entries("foreground-closure").size() > 16384
                    || records.entries("child-transcript-owner").size() > 1024) {
                pass.visited(0, 0);
                return new Result(0, 0, Map.of("capacity-held", 1));
            }
            var expected = records.revision();
            final var registrations = records.readEntries("learning-source", LearningSources.Registration.class)
                    .values();
            final var latest = new LinkedHashMap<String, Map>();
            records.readEntries("foreground", Map.class).forEach((entry, state) -> latest.put(entry.entityId(), state));
            final var children = new LinkedHashMap<String, BestieOwnedSessionPurge.ChildOwnership>();
            records.readEntries("child-transcript-owner", BestieOwnedSessionPurge.ChildOwnership.class)
                    .forEach((entry, child) -> children.put(entry.entityId(), child));
            final var closures = records.readEntries("foreground-closure", Long.class);
            final var candidates = latest.keySet().stream().sorted().toList();
            final var start =
                    candidates.isEmpty() ? 0 : Math.floorMod(compress ? compressionCursor : cursor, candidates.size());
            final var compression = new BestieTranscriptCompression(store, sources, registrations, clock);
            final var held = new LinkedHashMap<String, Integer>();
            int examined = 0;
            int rewritten = 0;
            final var limit = pass.limit(Math.min(maximum, candidates.size()));
            while (examined < limit && (!compress || compression.hasAllowance())) {
                final var session = candidates.get((start + examined++) % candidates.size());
                var reason = "missing-trusted-timing";
                try {
                    final var timing = records.latest(
                                    "foreground-transcript-time", session, BestieForegroundSessionTiming.class)
                            .orElseThrow(() -> new IllegalStateException("Unknown timing"));
                    require(
                            timing.createdAt() != null && timing.expiresAt() != null && timing.generation() > 0,
                            "Incomplete trusted timing");
                    reason = "creation-or-source-ownership-held";
                    final var owner = records.latest(
                                    "foreground-transcript-owner", session, BestieOwnedSessionPurge.Ownership.class)
                            .orElseThrow();
                    require(
                            owner.equals(timing.owner())
                                    && SessionStorageLayout.isGeneratedSessionId(session)
                                    && owner.rootDigest()
                                            .equals(KnowledgeCatalog.claimDigest(
                                                    store.dir().toString())),
                            "Unknown owner");
                    final var source = sources.get(owner.sourceId());
                    require(
                            source != null
                                    && source.session().equals(session)
                                    && source.root().equals(store.dir().toString())
                                    && !source.historical()
                                    && source.purpose() == LearningSources.Purpose.FOREGROUND,
                            "Unknown source");
                    final var created = Instant.parse(timing.createdAt());
                    var deadline = List.of(
                                    Instant.parse(timing.expiresAt()),
                                    created.plus(rules.effectiveAge(null)),
                                    source.policy().retainUntil())
                            .stream()
                            .min(Instant::compareTo)
                            .orElseThrow();
                    final var previous = records.latest("foreground-retention-deadline", session, Map.class)
                            .orElse(Map.of());
                    if (previous.get("expiresAt") instanceof String text
                            && Instant.parse(text).isBefore(deadline)) {
                        deadline = Instant.parse(text);
                    }
                    if (!compress && !deadline.toString().equals(previous.get("expiresAt"))) {
                        expected = records.commit(
                                        KnowledgeRecords.transaction(),
                                        expected,
                                        "foreground-retention-deadline",
                                        session,
                                        Map.of("expiresAt", deadline.toString()))
                                .sequence();
                    }
                    final var now = clock.instant();
                    final var observed = records.latest("foreground-retention-expired", session, Map.class)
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
                                        "foreground-retention-expired",
                                        session,
                                        Map.of("expiresAt", deadline.toString(), "observedAt", now.toString()))
                                .sequence();
                    }
                    reason = "live-idle-or-resource-unknown";
                    final var state = latest.get(session);
                    require(
                            timing.closedAt() != null
                                    && "closed".equals(state.get("state"))
                                    && state.get("generation") instanceof Number generation
                                    && generation.longValue() == timing.generation()
                                    && gate.foregroundGenerationClosed(session, timing.generation()),
                            "Generation not closed");
                    reason = "child-closure-or-lineage-held";
                    final var group = new LinkedHashMap<String, BestieOwnedSessionPurge.Ownership>();
                    group.put(session, owner);
                    for (final var child : children.entrySet()) {
                        final var value = child.getValue();
                        if (!session.equals(value.foreground())) {
                            continue;
                        }
                        require(
                                value.generation() > 0
                                        && value.generation() <= timing.generation()
                                        && value.equals(records.latest(
                                                        "child-transcript-closed",
                                                        child.getKey(),
                                                        BestieOwnedSessionPurge.ChildOwnership.class)
                                                .orElse(null))
                                        && closures.entrySet().stream()
                                                .anyMatch(closure -> closure.getKey()
                                                                .entityId()
                                                                .equals(session)
                                                        && closure.getValue() == value.generation()),
                                "Child remains unknown");
                        final var origin = records.latest("child-session-origin", value.origin(), Map.class)
                                .orElseThrow();
                        require(
                                child.getKey().equals(origin.get("session"))
                                        && value.transcript().sourceId().equals(origin.get("source")),
                                "Child origin changed");
                        group.put(child.getKey(), value.transcript());
                    }
                    require(
                            registrations.stream()
                                    .filter(r -> r.policy().bindings().stream()
                                            .anyMatch(b -> b.policyId()
                                                    .equals(LearningSources.SOURCE_BINDING_PREFIX + owner.sourceId())))
                                    .allMatch(r -> group.containsKey(r.session())),
                            "Unproven descendant");
                    reason = "import-alias-or-source-held";
                    for (final var member : group.entrySet()) {
                        require(
                                member.getValue().rootDigest().equals(owner.rootDigest())
                                        && SessionStorageLayout.isGeneratedSessionId(member.getKey())
                                        && registrations.stream()
                                                .anyMatch(r -> r.id().equals(member.getValue()
                                                                .sourceId())
                                                        && r.session().equals(member.getKey())),
                                "Missing locator");
                        require(
                                registrations.stream()
                                        .filter(r -> r.session().equals(member.getKey()))
                                        .allMatch(r -> !r.historical()
                                                && r.id().equals(member.getValue()
                                                        .sourceId())
                                                && r.root().equals(store.dir().toString())
                                                && r.purpose()
                                                        == (member.getKey().equals(session)
                                                                ? LearningSources.Purpose.FOREGROUND
                                                                : LearningSources.Purpose.SUBAGENT)),
                                "Aliased source");
                    }
                    // No age-based cancellation, no requirement that the learner assessed this history.
                    // Expiry is non-content and permanent even if physical cleanup is interrupted/held.
                    if (!compress) {
                        for (final var member : group.values()) {
                            expected = sources.expire(expected, member.sourceId(), now);
                        }
                    }
                    reason = "explicit-session-hold";
                    require(
                            group.entrySet().stream()
                                    .noneMatch(member -> records.entries("session-retention-hold").stream()
                                            .anyMatch(e -> e.entityId().equals(member.getKey())
                                                    || e.entityId()
                                                            .equals(member.getValue()
                                                                    .sourceId()))),
                            "Explicit hold");
                    if (compress) {
                        require(expected == records.revision(), "Foreground retention authority changed");
                        compression.compress(group, deadline);
                        continue;
                    }
                    reason = "sweep-rewrite-capacity-held";
                    if (group.size() <= 250 && rewritten + group.size() > maximum) {
                        pass.retry();
                    }
                    require(rewritten + group.size() <= maximum, "Sweep rewrite bound");
                    reason = "controlled-representation-held";
                    final var digests = new LinkedHashMap<String, Set<String>>();
                    for (final var member : group.keySet()) {
                        digests.put(member, contentDigests(member));
                    }
                    reason = "authority-revision-held";
                    require(expected == records.revision(), "Foreground retention authority changed");
                    reason = "controlled-representation-held";
                    // Charge attempted writes too: partial physical failures cannot reset the budget.
                    for (final var member : group.entrySet()) {
                        rewritten++;
                        store.redactClosedSession(
                                member.getKey(), member.getValue().directoryKey(), digests.get(member.getKey()));
                    }
                } catch (final IOException
                        | IllegalArgumentException
                        | IllegalStateException
                        | NoSuchElementException
                        | DateTimeException pending) {
                    if (reason.equals("controlled-representation-held")) {
                        pass.retry();
                    } else {
                        pass.retryOnFailure(pending);
                    }
                    held.merge(reason, 1, Integer::sum);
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
            return new Result(examined, rewritten, held);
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
