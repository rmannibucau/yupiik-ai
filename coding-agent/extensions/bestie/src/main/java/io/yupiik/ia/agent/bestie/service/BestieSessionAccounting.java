/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessionTiming;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Bounded read-only creation/closure/source qualification for foreground transcript byte plans.
 * Complex descendant groups and TASK histories remain explicit holds until their owner joins them.
 * Never uses mtime, admission age or a missing process as proof of closure.
 */
public final class BestieSessionAccounting {
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final Pattern COPY =
            Pattern.compile("\\.jsonl(?:\\.gz)?(?:\\.bak|\\.tmp--?[0-9]+|\\.redact-[0-9a-f-]{36})?");
    private final FileSessionStore store;
    private final JsonMapper mapper;

    public BestieSessionAccounting(final FileSessionStore store, final JsonMapper mapper) {
        this.store = Objects.requireNonNull(store);
        this.mapper = Objects.requireNonNull(mapper);
    }

    public Map<String, Object> plan(
            final BestieJournal.Inspection inspection, final RetentionRules rules, final Instant asOf) {
        final var state = inspection.snapshot();
        final var sources = latest(inspection, "learning-source", LearningSources.Registration.class);
        final var timings = latest(inspection, "foreground-transcript-time", BestieForegroundSessionTiming.class);
        final var owners = latest(inspection, "foreground-transcript-owner", BestieOwnedSessionPurge.Ownership.class);
        final var deadlines = latest(inspection, "foreground-retention-deadline", Map.class);
        final var expirations = latest(inspection, "foreground-retention-expired", Map.class);
        final var foregrounds = latest(inspection, "foreground", Map.class);
        final var closures = latest(inspection, "foreground-closure", Long.class);
        final var children = latest(inspection, "child-transcript-owner", BestieOwnedSessionPurge.ChildOwnership.class);
        final var reasons = new LinkedHashMap<String, Long>();
        long reclaimable = 0;
        long remaining = 0;
        long pending = 0;
        long examined = 0;
        final var byteBudget = new long[] {32L * 1024 * 1024};
        for (final var item : timings.entrySet()) {
            if (examined++ >= 128) {
                reasons.merge("candidate-capacity-held", (long) timings.size() - 128, Long::sum);
                break;
            }
            final var session = item.getKey();
            final var timing = item.getValue();
            var reason = "source-ownership-held";
            try {
                final var owner = owners.get(session);
                final var source = sources.get(timing.owner().sourceId());
                require(owner != null
                        && owner.equals(timing.owner())
                        && source != null
                        && !source.historical()
                        && source.purpose() == LearningSources.Purpose.FOREGROUND
                        && source.session().equals(session)
                        && source.root().equals(store.dir().toString())
                        && owner.rootDigest()
                                .equals(KnowledgeCatalog.claimDigest(store.dir().toString())));
                final var created = Instant.parse(timing.createdAt());
                var deadline = List.of(
                                Instant.parse(timing.expiresAt()),
                                created.plus(rules.effectiveAge(null)),
                                source.policy().retainUntil())
                        .stream()
                        .min(Instant::compareTo)
                        .orElseThrow();
                final var prior = deadlines.get(session);
                if (prior != null
                        && prior.get("expiresAt") instanceof String text
                        && Instant.parse(text).isBefore(deadline)) {
                    deadline = Instant.parse(text);
                }
                final var expired = !asOf.isBefore(deadline) || expirations.containsKey(session);
                if (!expired) {
                    reasons.merge("session-retained", 1L, Long::sum);
                    continue;
                }
                pending++;
                reason = "live-idle-or-resource-unknown";
                final var foreground = foregrounds.get(session);
                final var closure = closures.get(session);
                require(timing.closedAt() != null
                        && timing.generation() > 0
                        && foreground != null
                        && "closed".equals(foreground.get("state"))
                        && foreground.get("generation") instanceof Number generation
                        && generation.longValue() == timing.generation()
                        && closure != null
                        && closure == timing.generation());
                reason = "descendant-lineage-held";
                require(children.values().stream().noneMatch(child -> session.equals(child.foreground())));
                require(sources.values().stream()
                        .noneMatch(r -> !r.id().equals(source.id())
                                && r.policy().bindings().stream()
                                        .anyMatch(b -> b.policyId()
                                                .equals(LearningSources.SOURCE_BINDING_PREFIX + source.id()))));
                reason = "import-alias-or-source-held";
                require(sources.values().stream()
                        .filter(r -> session.equals(r.session()))
                        .allMatch(r -> !r.historical()
                                && r.id().equals(source.id())
                                && r.root().equals(store.dir().toString())
                                && r.purpose() == LearningSources.Purpose.FOREGROUND));
                reason = "explicit-session-hold";
                require(state.entries().stream()
                        .noneMatch(e -> e.operation() == BestieJournal.Operation.PUT
                                && e.kind().equals("session-retention-hold")
                                && (e.entityId().equals(session) || e.entityId().equals(source.id()))));
                reason = "controlled-representation-held";
                final var digests = digests(session, byteBudget);
                final var allowance = (int) Math.min(LIMIT, byteBudget[0]);
                byteBudget[0] -= allowance; // Charge failures too; unsupported gzip copies cannot reset the budget.
                final var preview =
                        store.previewClosedSessionRedaction(session, owner.directoryKey(), digests, allowance);
                byteBudget[0] += allowance - preview.decodedBytes();
                reclaimable = Math.addExact(reclaimable, Math.max(0, preview.beforeBytes() - preview.afterBytes()));
                remaining = Math.addExact(remaining, preview.afterBytes());
                reasons.merge("session-expired-qualified", 1L, Long::sum);
            } catch (final IOException | RuntimeException held) {
                reasons.merge(reason, 1L, Long::sum);
            }
        }
        final var taskCount = state.entries().stream()
                .filter(e ->
                        e.operation() == BestieJournal.Operation.PUT && e.kind().equals("task-transcript-time"))
                .map(BestieJournal.Entry::entityId)
                .distinct()
                .count();
        if (taskCount > 0) {
            reasons.put("task-safety-owner-join-required", taskCount);
        }
        return Map.of(
                "reclaimableBytes",
                reclaimable,
                "retainedShellBytes",
                remaining,
                "pendingCleanupSessions",
                pending,
                "examined",
                Math.min(examined, 128),
                "reasons",
                reasons,
                "basis",
                "qualified-controlled-file-length-delta; gzip-reencoded; metadata-and-shells-preserved",
                "status",
                "partial");
    }

    private Set<String> digests(final String session, final long[] budget) throws IOException {
        final var result = new HashSet<String>();
        int copies = 0;
        int bytesRead = 0;
        for (final var directory : List.of(store.sessionDir(session), store.dir())) {
            require(directory.toRealPath().equals(directory));
            try (final var paths = Files.list(directory)) {
                final var entries = paths.limit(1001).toList();
                require(entries.size() <= 1000);
                for (final var path : entries) {
                    if (!path.getFileName().toString().startsWith(session + ".")) {
                        continue;
                    }
                    final var suffix = path.getFileName().toString().substring(session.length());
                    require(COPY.matcher(suffix).matches()
                            && ++copies <= 32
                            && path.toRealPath().equals(path)
                            && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
                    if (suffix.contains(".redact-")) {
                        continue;
                    }
                    require(budget[0] > 0);
                    final byte[] bytes;
                    try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
                            final var decoded = suffix.startsWith(".jsonl.gz") ? new GZIPInputStream(input) : input) {
                        bytes = decoded.readNBytes((int) Math.min(LIMIT + 1L, budget[0] + 1));
                    }
                    bytesRead += bytes.length;
                    budget[0] -= bytes.length;
                    require(bytesRead <= LIMIT
                            && budget[0] >= 0
                            && (bytes.length == 0 || bytes[bytes.length - 1] == '\n'));
                    final var text = new String(bytes, StandardCharsets.UTF_8);
                    require(Arrays.equals(bytes, text.getBytes(StandardCharsets.UTF_8)));
                    for (final var line : text.lines().filter(l -> !l.isBlank()).toList()) {
                        require(line.length() <= 65536 && result.size() < 4096);
                        final var entry = mapper.fromString(SessionEntry.class, line);
                        require(entry.role() != null && entry.content() instanceof String);
                        result.add(LearningSources.recordDigest(entry.role(), (String) entry.content()));
                    }
                }
            }
        }
        return result;
    }

    private <T> Map<String, T> latest(
            final BestieJournal.Inspection inspection, final String kind, final Class<T> type) {
        final var result = new LinkedHashMap<String, T>();
        for (final var entry : inspection.snapshot().entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT
                    && entry.kind().equals(kind)
                    && !inspection
                            .snapshot()
                            .exclusions()
                            .contains(entry.digests().getFirst())) {
                result.put(
                        entry.entityId(),
                        mapper.fromBytes(
                                type, inspection.readBlob(entry.digests().getFirst())));
            }
        }
        return result;
    }

    private void require(final boolean condition) {
        if (!condition) {
            throw new IllegalStateException("Session accounting held");
        }
    }
}
