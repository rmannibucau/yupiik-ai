/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetention;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetentions;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Model-free owner of bounded terminal summary/checkpoint retention metadata.
 * Not a scheduler, privacy purge, worker reconciler or whole-snapshot deletion authority.
 *
 * Controller maintenance imports only terminal identities persisted in the authoritative coordinator
 * commit and derives holds at the same journal revision as selection. All cooperating readers use
 * CoordinatorRecords. Never backfill age from admission, observation, mtime or lease expiry.
 *
 * CoordinatorRecords separates new summary/checkpoint bytes from independent safety snapshots.
 * Explicit v2 run-content PUTs can be reclaimed. Known historical inline snapshots can be replaced
 * by independently protected safety archives before exclusion. Mixed envelopes transfer unselected
 * output to source/owner-bound copies with independent non-content lineage, never to a safety archive.
 * Latest/opaque/missing ownership and earlier separated references remain visible holds.
 * No whole-run isolation is inferred from a successful transfer.
 * Evidence, artifact references, admitted specifications and all safety/accounting receipts remain.
 * Only runs first introduced through v2 qualify for direct separated-content deletion; upgrading a
 * legacy run does not confer isolation. Unversioned predicate calls can fence reads but never
 * delete content. Production deletion requires revision-bound Holds. A batch examines at most 128
 * expired candidates and deletes at most 256 blobs, with at most 1000 terminal metadata records.
 * Fences survive restart and clock rollback. If rollback occurs between fencing and purge intent,
 * bytes stay unreadable and physical cleanup waits for the admitted expiry again; an interrupted
 * durable purge intent is always completed by journal recovery, regardless of the current clock.
 * Byte counts are actual unlinked blob sizes after namespace synchronization, not redaction estimates.
 */
public final class BestieRunRetention {
    private static final Set<String> HOLD_KINDS = Set.of("inbox-content", RunBudgetLedger.stateKind());
    private static final Set<String> RETENTION_KINDS = Set.of("run-retention");
    private static final Set<String> MAINTENANCE_KINDS =
            Set.of("run-retention", "inbox-content", RunBudgetLedger.stateKind());
    private static final Set<String> RUN_CONTENT_KINDS = Set.of("run-content", "coordinator-retention-content");
    private static final int ARCHIVE_BATCH = 32;
    private static final int ARCHIVE_METADATA_LIMIT = 10000;
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final CoordinatorRecords records;
    private final Clock clock;
    private final int maxRecords;
    // Advisory fairness only; restart repeats checks and never grants authority from this cursor.
    private final AtomicInteger selectionOffset = new AtomicInteger();
    private final AtomicInteger archiveOffset = new AtomicInteger();

    public BestieRunRetention(
            final BestieJournal journal, final JsonMapper mapper, final Clock clock, final int maxRecords) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.records = new CoordinatorRecords(journal, mapper);
        this.clock = Objects.requireNonNull(clock);
        require(maxRecords > 0 && maxRecords <= 1000, "invalid-definition", "Invalid terminal retention bound");
        this.maxRecords = maxRecords;
    }

    /**
     * Trusted internal producer call, not worker/model input. The supplied time must be the persisted
     * terminal transition time. This assertion does not itself establish termination or release claims.
     * Existing metadata is immutable; retry does not reset age or extend the admitted expiry.
     */
    public long recordTerminal(
            final long expectedRevision,
            final String runId,
            final long generation,
            final Instant committedTerminalAt,
            final RetentionRules rules,
            final Duration shorterAge) {
        Objects.requireNonNull(committedTerminalAt);
        final var observation = observe(RETENTION_KINDS, expectedRevision);
        final var loaded = observation.loaded();
        final var run = loaded.state().runs().get(runId);
        require(
                safe(run) && run.generation() == generation,
                "reconciliation-required",
                "Only qualified terminal runs can own routine retention");
        final var terminal = loaded.terminals().get(runId);
        require(
                terminal == null
                        || terminal.generation() == generation
                                && terminal.terminalAt().equals(committedTerminalAt.toString()),
                "invalid-definition",
                "Terminal retention must match the committed transition");
        require(
                !committedTerminalAt.isAfter(clock.instant())
                        && !committedTerminalAt.isBefore(
                                Instant.parse(run.spec().admittedAt())),
                "invalid-definition",
                "Invalid committed terminal time");
        final var expiry = expiry(rules, committedTerminalAt, shorterAge);
        final var next = new ContentRetention(generation, committedTerminalAt.toString(), expiry, false);
        final var metadata = retention(observation.snapshot(), observation::read);
        final var previous = metadata.get(runId);
        if (previous != null) {
            require(
                    previous.generation() == generation && previous.terminalAt().equals(next.terminalAt()),
                    "invalid-definition",
                    "Terminal retention identity was reused");
            return expectedRevision;
        }
        require(
                activeRecords(loaded, metadata) < maxRecords,
                "capacity-exhausted",
                "Terminal retention receipts are full");
        return write(expectedRevision, Map.of(runId, next));
    }

    /** Controller-owned bounded maintenance. Legacy unknown transition times are never backfilled. */
    public Result maintain(final RetentionRules rules, final int maxRuns) {
        return maintain(rules, maxRuns, new BestieRetentionPass());
    }

    Result maintain(final RetentionRules rules, final int maxRuns, final BestieRetentionPass pass) {
        Objects.requireNonNull(rules);
        require(maxRuns > 0 && maxRuns <= 128, "invalid-definition", "Invalid retention batch bound");
        final var initial = observe(MAINTENANCE_KINDS, -1);
        final var loaded = initial.loaded();
        final var metadata = retention(initial.snapshot(), initial::read);
        var active = activeRecords(loaded, metadata);
        final var imported = new HashMap<String, ContentRetention>();
        for (final var entry : new TreeMap<>(loaded.terminals()).entrySet()) {
            final var run = loaded.state().runs().get(entry.getKey());
            final var terminal = entry.getValue();
            final var previous = metadata.get(entry.getKey());
            require(
                    previous == null
                            || previous.generation() == terminal.generation()
                                    && previous.terminalAt().equals(terminal.terminalAt()),
                    "reconciliation-required",
                    "Terminal retention identity changed");
            if (previous != null || active >= maxRecords || !safe(run) || run.generation() != terminal.generation()) {
                continue;
            }
            final var time = Instant.parse(terminal.terminalAt());
            final var expiry = expiry(rules, time, null);
            imported.put(
                    entry.getKey(), new ContentRetention(terminal.generation(), terminal.terminalAt(), expiry, false));
            active++;
        }
        // A metadata import changes the revision; do not rebase onto an intervening writer.
        final var current = imported.isEmpty()
                ? initial
                : observe(MAINTENANCE_KINDS, write(initial.snapshot().revision(), imported));
        return retain(rules, holds(current).runs()::contains, maxRuns, true, current, pass);
    }

    private long activeRecords(final CoordinatorRecords.Loaded loaded, final Map<String, ContentRetention> metadata) {
        return loaded.state().runs().keySet().stream()
                .filter(metadata::containsKey)
                .count();
    }

    /**
     * Fence and reclaim disposable content for the supplied task's current, isolated terminal runs.
     * Returns only unheld owners with a matching durable fence and no live run-content PUTs, including
     * owners already in that state. Explicit task deletion waives the age gate, not the safety holds.
     * This bounded pass is not retirement authority; the caller must revalidate at the revision used
     * to retire an owner. Lost journal races fail with stale-revision, without rebasing.
     */
    public Set<String> expireTask(
            final String taskId, final Set<String> candidates, final RetentionRules rules, final boolean deletion) {
        require(taskId != null && !taskId.isBlank(), "invalid-definition", "Task identity is required");
        Objects.requireNonNull(rules);
        final var requested = Set.copyOf(candidates);
        if (requested.isEmpty()) {
            return Set.of();
        }

        var current = observe(MAINTENANCE_KINDS, -1);
        final var metadata = retention(current.snapshot(), current::read);
        final var eligible = taskCandidates(current, taskId, requested, rules, deletion, metadata);
        final var fences = new HashMap<String, ContentRetention>();
        var active = activeRecords(current.loaded(), metadata);
        for (final var entry : new TreeMap<>(eligible).entrySet()) {
            final var id = entry.getKey();
            final var value = entry.getValue();
            if (value.redacted()) {
                continue;
            }
            if (!metadata.containsKey(id)) {
                if (active >= maxRecords) {
                    eligible.remove(id);
                    continue;
                }
                active++;
            }
            fences.put(id, new ContentRetention(value.generation(), value.terminalAt(), value.expiresAt(), true));
        }
        if (eligible.isEmpty()) {
            return Set.of();
        }
        if (!fences.isEmpty()) {
            current = observe(MAINTENANCE_KINDS, write(current.snapshot().revision(), fences));
        }
        var qualified = fencedTaskCandidates(current, taskId, eligible.keySet(), rules, deletion);
        final var targets = new ArrayList<BestieJournal.RetentionTarget>();
        for (final var entry : current.snapshot().entries()) {
            final var fence = qualified.get(entry.entityId());
            if (fence != null && RUN_CONTENT_KINDS.contains(entry.kind()) && livePut(current.snapshot(), entry)) {
                final var terminalAt = Instant.parse(fence.terminalAt());
                final var expiry = Instant.parse(fence.expiresAt());
                targets.add(new BestieJournal.RetentionTarget(
                        entry.transactionId(),
                        RetentionRules.Category.ROUTINE_HISTORY,
                        terminalAt,
                        Duration.between(terminalAt, expiry),
                        expiry,
                        false,
                        false));
            }
        }
        if (!targets.isEmpty() && targets.size() <= 10000) {
            final var cleanup = journal.retainRunContent(
                    UUID.randomUUID().toString(),
                    current.snapshot().revision(),
                    rules,
                    clock.instant(),
                    targets,
                    256,
                    deletion);
            current = observe(MAINTENANCE_KINDS, cleanup.revision());
            qualified = fencedTaskCandidates(current, taskId, qualified.keySet(), rules, deletion);
        }
        for (final var entry : current.snapshot().entries()) {
            if (RUN_CONTENT_KINDS.contains(entry.kind()) && livePut(current.snapshot(), entry)) {
                qualified.remove(entry.entityId());
            }
        }
        return Set.copyOf(qualified.keySet());
    }

    private Map<String, ContentRetention> fencedTaskCandidates(
            final Observation observation,
            final String taskId,
            final Set<String> candidates,
            final RetentionRules rules,
            final boolean deletion) {
        final var eligible = taskCandidates(
                observation, taskId, candidates, rules, deletion, retention(observation.snapshot(), observation::read));
        eligible.values().removeIf(value -> !value.redacted());
        return eligible;
    }

    private Map<String, ContentRetention> taskCandidates(
            final Observation observation,
            final String taskId,
            final Set<String> candidates,
            final RetentionRules rules,
            final boolean deletion,
            final Map<String, ContentRetention> metadata) {
        final var eligible = new HashMap<String, ContentRetention>();
        final var loaded = observation.loaded();
        final var state = loaded.state();
        final var now = clock.instant();
        final var pending = new HashSet<String>();
        state.schedules().values().forEach(schedule -> {
            if (schedule.pendingOccurrence() != null) {
                pending.add(schedule.pendingOccurrence());
            }
        });
        for (final var id : candidates) {
            final var run = state.runs().get(id);
            final var terminal = loaded.terminals().get(id);
            final var previous = metadata.get(id);
            if (!safe(run)
                    || !id.equals(run.id())
                    || !taskId.equals(run.spec().taskId())
                    || !loaded.isolatedRuns().contains(id)
                    || pending.contains(run.intent())
                    || terminal == null
                    || terminal.generation() != run.generation()
                    || (previous != null
                            && (previous.generation() != terminal.generation()
                                    || !previous.terminalAt().equals(terminal.terminalAt())))) {
                continue;
            }
            final var ceiling = Instant.parse(expiry(rules, Instant.parse(terminal.terminalAt()), null));
            final var admitted = previous == null ? ceiling : Instant.parse(previous.expiresAt());
            final var deadline = ceiling.isBefore(admitted) ? ceiling : admitted;
            if (deletion || !now.isBefore(deadline)) {
                eligible.put(
                        id,
                        new ContentRetention(
                                terminal.generation(),
                                terminal.terminalAt(),
                                deadline.toString(),
                                previous != null && previous.redacted()));
            }
        }
        if (eligible.isEmpty()) {
            return eligible;
        }
        eligible.keySet().removeAll(holds(observation).runs());
        if (eligible.isEmpty()) {
            return eligible;
        }
        return journal.readSelected(Set.of("coordinator", "report"), (snapshot, read) -> {
            require(
                    snapshot.revision() == observation.snapshot().revision(),
                    "stale-revision",
                    "Retirement inputs changed");
            final var source = snapshot.entries().reversed().stream()
                    .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && entry.kind().equals("coordinator"))
                    .findFirst()
                    .orElseThrow();
            final var raw = read.apply(source.digests().getFirst());
            final var decoded = mapper.fromBytes(CoordinatorRecords.SeparatedCommit.class, raw);
            final var referenced = reportOwners(snapshot, read);
            if (!canonicalCoordinator(raw).equals(canonicalCoordinator(mapper.toBytes(decoded)))
                    || referenced == null) {
                eligible.clear();
            } else if (!deletion) {
                eligible.keySet().removeAll(referenced);
            }
            return eligible;
        });
    }

    /** The hot coordinator may retire at most one fully retained owner at this exact revision. */
    public String rolloverCandidate(final long expectedRevision, final Predicate<String> freesCapacity) {
        return rolloverCandidate(expectedRevision, freesCapacity, false);
    }

    public String rolloverCandidate(
            final long expectedRevision, final Predicate<String> freesCapacity, final boolean deletion) {
        final var observation = observe(MAINTENANCE_KINDS, expectedRevision);
        final var snapshot = observation.snapshot();
        final var loaded = observation.loaded();
        final var metadata = retention(snapshot, observation::read);
        final var held = new HashSet<>(holds(observation).runs());
        final var now = clock.instant();
        for (final var entry : snapshot.entries()) {
            if (livePut(snapshot, entry) && RUN_CONTENT_KINDS.contains(entry.kind())) {
                held.add(entry.entityId());
            }
        }
        final var candidates = loaded.isolatedRuns().stream()
                .filter(id -> !held.contains(id) && freesCapacity.test(id))
                .filter(id -> {
                    final var run = loaded.state().runs().get(id);
                    final var terminal = loaded.terminals().get(id);
                    final var fence = metadata.get(id);
                    return safe(run)
                            && terminal != null
                            && fence != null
                            && fence.redacted()
                            && terminal.generation() == run.generation()
                            && fence.generation() == terminal.generation()
                            && fence.terminalAt().equals(terminal.terminalAt())
                            && (deletion || !now.isBefore(Instant.parse(fence.expiresAt())))
                            && loaded.state().schedules().values().stream()
                                    .noneMatch(schedule -> schedule.pendingOccurrence() != null
                                            && schedule.pendingOccurrence().equals(run.intent()));
                })
                .sorted(Comparator.<String, Instant>comparing(
                                id -> Instant.parse(metadata.get(id).terminalAt()))
                        .thenComparing(Comparator.naturalOrder()))
                .toList();
        if (candidates.isEmpty()) {
            return null;
        }
        return journal.readSelected(Set.of("coordinator", "report"), (current, read) -> {
            require(current.revision() == expectedRevision, "stale-revision", "Report references changed");
            final var source = current.entries().reversed().stream()
                    .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && entry.kind().equals("coordinator"))
                    .findFirst()
                    .orElseThrow();
            final var raw = read.apply(source.digests().getFirst());
            final var state = mapper.fromBytes(CoordinatorRecords.SeparatedCommit.class, raw);
            if (!canonicalCoordinator(raw).equals(canonicalCoordinator(mapper.toBytes(state)))) {
                return null;
            }
            final var referenced = reportOwners(current, read);
            return referenced == null
                    ? null
                    : candidates.stream()
                            .filter(id -> !referenced.contains(id))
                            .findFirst()
                            .orElse(null);
        });
    }

    private Set<String> reportOwners(final BestieJournal.Snapshot snapshot, final Function<String, byte[]> read) {
        final var referenced = new HashSet<String>();
        for (final var entry : snapshot.entries()) {
            if (!livePut(snapshot, entry) || !entry.kind().equals("report")) {
                continue;
            }
            try {
                final var envelope = ByteBuffer.wrap(read.apply(entry.digests().getFirst()));
                final var length = envelope.getInt();
                if (length < 1 || length > 16384 || length > envelope.remaining()) {
                    return null;
                }
                final var bytes = new byte[length];
                envelope.get(bytes);
                final var report = mapper.fromBytes(ReportService.Metadata.class, bytes);
                if (!entry.entityId().equals(report.reportId()) || report.publishedBytes() != envelope.remaining()) {
                    return null;
                }
                referenced.add(Objects.requireNonNull(report.context().runId()));
            } catch (final RuntimeException unavailable) {
                return null; // Unreadable report ownership is not proof of no reference.
            }
        }
        return referenced;
    }

    /** Reclaim redundant preparations or replace one expired replay payload per pass. */
    public BestieJournal.CleanupResult reclaimTerminalArchives(final RetentionRules rules) {
        final var observation = observe(MAINTENANCE_KINDS, -1);
        final var snapshot = observation.snapshot();
        final var archiveKind = BestieJournal.TERMINAL_ARCHIVE_KIND;
        final var latest = new HashMap<String, BestieJournal.Entry>();
        final var predecessors = new HashMap<String, BestieJournal.Entry>();
        final var candidates = new ArrayList<BestieJournal.Entry>();
        final var anchors = new ArrayList<BestieJournal.Entry>();
        int examined = 0;
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() != BestieJournal.Operation.PUT) {
                continue;
            }
            if ((entry.kind().equals(archiveKind) || entry.kind().equals("report"))
                    && ++examined > ARCHIVE_METADATA_LIMIT) {
                return new BestieJournal.CleanupResult(snapshot.revision(), Set.of(), Set.of(), 0);
            }
            if (entry.kind().equals(archiveKind)) {
                final var owner = entry.entityId();
                final var anchor = latest.putIfAbsent(owner, entry) == null;
                if (!anchor) {
                    predecessors.putIfAbsent(owner, entry);
                }
                if (livePut(snapshot, entry)) {
                    (anchor ? anchors : candidates).add(entry);
                }
            }
        }
        candidates.addAll(anchors);
        if (candidates.isEmpty()) {
            return new BestieJournal.CleanupResult(snapshot.revision(), Set.of(), Set.of(), 0);
        }
        final var state = observation.loaded().state();
        final var index = holdIndex(snapshot, state.runs());
        final var metadata = retention(snapshot, observation::read);
        final var usage = new RunBudgetLedger(journal, clock).projectStates(snapshot, observation::read);
        final var hotReceiptOwners = new HashSet<String>();
        state.receipts().values().forEach(receipt -> hotReceiptOwners.add(receipt.runId()));
        final var now = clock.instant();
        final var offset = Math.floorMod(archiveOffset.get(), candidates.size());
        final var count = Math.min(ARCHIVE_BATCH, candidates.size());
        final var qualified = journal.readSelected(Set.of(archiveKind, "coordinator", "report"), (current, read) -> {
            require(current.revision() == snapshot.revision(), "stale-revision", "Terminal archive inputs changed");
            final Set<BestieJournal.Entry> selected = new HashSet<>();
            ReplayExpiry expiry = null;
            final var authority = current.entries().reversed().stream()
                    .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && entry.kind().equals("coordinator")
                            && entry.entityId().equals("runtime"))
                    .findFirst()
                    .orElse(null);
            if (authority == null || !livePut(current, authority)) {
                return new ArchiveCandidates(selected, null);
            }
            final var raw = read.apply(authority.digests().getFirst());
            final var decoded = mapper.fromBytes(CoordinatorRecords.SeparatedCommit.class, raw);
            if (!Integer.valueOf(2).equals(decoded.contentVersion())
                    || !canonicalCoordinator(raw).equals(canonicalCoordinator(mapper.toBytes(decoded)))) {
                return new ArchiveCandidates(selected, null);
            }
            final var reports = reportOwners(current, read);
            if (reports == null) {
                return new ArchiveCandidates(selected, null);
            }
            for (int i = 0; i < count; i++) {
                final var entry = candidates.get((offset + i) % candidates.size());
                final var owner = entry.entityId();
                final var anchor = latest.get(owner);
                final var fence = metadata.get(owner);
                if (state.runs().containsKey(owner)
                        || hotReceiptOwners.contains(owner)
                        || index.pins().contains(owner)
                        || index.journalHolds().contains(owner)
                        || reports.contains(owner)
                        || !livePut(current, anchor)
                        || fence == null
                        || !fence.redacted()
                        || (now.isBefore(Instant.parse(fence.expiresAt()))
                                && now.isBefore(Instant.parse(expiry(rules, Instant.parse(fence.terminalAt()), null))))
                        || unsettled(usage.apply(owner))) {
                    continue;
                }
                final var anchorBytes = read.apply(anchor.digests().getFirst());
                final CoordinatorRecords.TerminalReplayTombstone tombstone;
                try {
                    tombstone = records.terminalReplayTombstone(owner, anchorBytes);
                } catch (final RuntimeException unknown) {
                    continue; // An unsupported successor is not evidence that the source can be removed.
                }
                final var source = tombstone == null ? anchor : predecessors.get(owner);
                if (source == null
                        || !livePut(current, source)
                        || (tombstone != null
                                && !tombstone
                                        .sourceDigest()
                                        .equals(source.digests().getFirst()))) {
                    continue;
                }
                final var retained = records.qualifiedTerminalArchive(
                        owner,
                        source.equals(anchor)
                                ? anchorBytes
                                : read.apply(source.digests().getFirst()));
                if (retained == null) {
                    continue;
                }
                final var run = retained.runs().get(owner);
                final var terminal = retained.terminals().get(owner);
                if (terminal.generation() == fence.generation()
                        && terminal.terminalAt().equals(fence.terminalAt())
                        && !hasReferences(run)
                        && state.schedules().values().stream()
                                .noneMatch(schedule -> schedule.pendingOccurrence() != null
                                        && schedule.pendingOccurrence().equals(run.intent()))
                        && delivered(snapshot, index, observation::read, run, () -> null)) {
                    if (entry.equals(anchor)) {
                        if (expiry == null
                                && !now.isBefore(
                                        Instant.parse(terminal.terminalAt()).plus(RetentionRules.TERMINAL_REPLAY_AGE))
                                && current.entries().stream()
                                        .noneMatch(content -> livePut(current, content)
                                                && RUN_CONTENT_KINDS.contains(content.kind())
                                                && owner.equals(content.entityId()))) {
                            final var replacement = new CoordinatorRecords.TerminalReplayTombstone(
                                    1,
                                    source.digests().getFirst(),
                                    retained.receipts().keySet().stream()
                                            .sorted()
                                            .toList());
                            if (tombstone == null || tombstone.equals(replacement)) {
                                expiry = new ReplayExpiry(
                                        offset + i,
                                        source,
                                        tombstone == null ? mapper.toBytes(replacement) : anchorBytes);
                            }
                        }
                    } else if (tombstone == null) {
                        final var old = records.qualifiedTerminalArchive(
                                owner, read.apply(entry.digests().getFirst()));
                        if (old != null
                                && retained.runs().equals(old.runs())
                                && retained.terminals().equals(old.terminals())
                                && retained.receipts()
                                        .entrySet()
                                        .containsAll(old.receipts().entrySet())) {
                            selected.add(entry);
                        }
                    }
                }
            }
            return new ArchiveCandidates(selected, expiry);
        });
        var result = qualified.preparations().isEmpty()
                ? new BestieJournal.CleanupResult(snapshot.revision(), Set.of(), Set.of(), 0)
                : journal.reclaimTerminalPreparations(snapshot.revision(), qualified.preparations());
        final var expiry = qualified.expiry();
        int nextOffset = offset + count;
        if (result.deleted().isEmpty() && expiry != null) {
            final var expired = journal.expireTerminalReplay(snapshot.revision(), expiry.source(), expiry.tombstone());
            final var blocked = new HashSet<>(result.blocked());
            blocked.addAll(expired.blocked());
            blocked.removeAll(expired.deleted());
            result = new BestieJournal.CleanupResult(
                    expired.revision(), expired.deleted(), blocked, expired.deletedBytes());
            nextOffset = expiry.position() + 1; // A blocked latest payload must not starve others in its window.
        }
        // Deleting shrinks the list. Revisit the window once after a successful deletion.
        archiveOffset.set(result.deleted().isEmpty() ? nextOffset : offset);
        return result;
    }

    private record ReplayExpiry(int position, BestieJournal.Entry source, byte[] tombstone) {}

    private record ArchiveCandidates(Set<BestieJournal.Entry> preparations, ReplayExpiry expiry) {}

    private Map<?, ?> canonicalCoordinator(final byte[] bytes) {
        final var value = new HashMap<>((Map<?, ?>) mapper.fromBytes(Object.class, bytes));
        if (value.get("isolatedRuns") instanceof List<?> ids && ids.stream().allMatch(String.class::isInstance)) {
            // Set iteration order can differ between a writer and a restarted controller.
            final Map<Object, Object> canonical = new HashMap<>(value);
            canonical.put(
                    "isolatedRuns",
                    ids.stream().map(String.class::cast).sorted().toList());
            return canonical;
        }
        return value;
    }

    /** No status-only safety: claims, unsettled accounting, references and delivery debt remain held. */
    public Holds currentHolds() {
        return holds(observe(HOLD_KINDS, -1));
    }

    private Holds holds(final Observation observation) {
        final var snapshot = observation.snapshot();
        final var loaded = observation.loaded();
        final var index = holdIndex(snapshot, loaded.state().runs());
        final var held = new HashSet<>(index.journalHolds());
        final var usage = new RunBudgetLedger(journal, clock).projectStates(snapshot, observation::read);
        for (final var run : loaded.state().runs().values()) {
            final var accounting = usage.apply(run.id());
            if (!safe(run)
                    || !loaded.terminals().containsKey(run.id())
                    || unsettled(accounting)
                    || hasReferences(run)
                    || index.pins().contains(run.id())
                    || !delivered(
                            snapshot,
                            index,
                            observation::read,
                            run,
                            () -> run.outcome() == null ? null : run.outcome().summary())) {
                held.add(run.id());
            }
        }
        return new Holds(snapshot.revision(), held);
    }

    private boolean delivered(
            final BestieJournal.Snapshot snapshot,
            final HoldIndex index,
            final Function<BestieJournal.Entry, byte[]> read,
            final Run run,
            final Supplier<String> summaryLookup) {
        final var entry = index.deliveries().get(PrivateArtifacts.transactionKey("run-inbox", run.id()));
        if (index.privacy().contains(run.id())
                || entry == null
                || snapshot.exclusions().contains(entry.digests().getFirst())) {
            return false; // Unknown/purged delivery versions cannot assert a terminal delivery receipt.
        }
        final var content =
                mapper.fromBytes(InboxService.Stored.class, read.apply(entry)).content();
        final var summary = summaryLookup.get();
        return run.id().equals(content.runId())
                && run.status().toJsonString().equals(content.outcome())
                && (summary == null || summary.equals(content.summary()));
    }

    private HoldIndex holdIndex(final BestieJournal.Snapshot snapshot, final Map<String, Run> runs) {
        final var deliveries = new HashMap<String, BestieJournal.Entry>();
        final var journalHolds = new HashSet<String>();
        final var privacy = new HashSet<String>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT) {
                continue;
            }
            final var kind = entry.kind();
            if (kind.equals("inbox-content")) {
                // Index before applying exclusions: a revoked latest receipt never revives an older one.
                deliveries.put(entry.entityId(), entry);
            }
            if (kind.contains("hold") || kind.contains("pin") || kind.contains("effect")) {
                journalHolds.add(entry.entityId());
            }
            if (kind.equals("run-privacy-fence")) {
                privacy.add(entry.entityId());
            }
        }
        // Cross-run pins conservatively hold content, even after delivery or expiry.
        final var pins = new HashSet<String>();
        runs.values().forEach(run -> pins.addAll(run.spec().pins().values()));
        return new HoldIndex(deliveries, journalHolds, privacy, pins);
    }

    /**
     * Bounded selection, oldest terminal time first. Holds must include pending delivery, references,
     * pins and unresolved content needs; publish changes in the same journal so CAS detects races.
     * A stale revision is returned to the caller, never retried against potentially different holds.
     */
    public Result retain(final RetentionRules rules, final Predicate<String> held, final int maxRuns) {
        return retain(rules, held, maxRuns, -1);
    }

    public Result retain(final RetentionRules rules, final Holds holds, final int maxRuns) {
        Objects.requireNonNull(holds);
        return retain(rules, holds.runs()::contains, maxRuns, holds.revision());
    }

    private Result retain(
            final RetentionRules rules, final Predicate<String> held, final int maxRuns, final long holdsRevision) {
        Objects.requireNonNull(rules);
        Objects.requireNonNull(held);
        require(maxRuns > 0 && maxRuns <= 128, "invalid-definition", "Invalid retention batch bound");
        final var revisionBound = holdsRevision >= 0;
        final var observation = observe(revisionBound ? MAINTENANCE_KINDS : RETENTION_KINDS, holdsRevision);
        final var current = revisionBound ? holds(observation).runs() : Set.<String>of();
        return retain(
                rules,
                id -> held.test(id) || current.contains(id),
                maxRuns,
                revisionBound,
                observation,
                new BestieRetentionPass());
    }

    private Result retain(
            final RetentionRules rules,
            final Predicate<String> held,
            final int maxRuns,
            final boolean revisionBound,
            final Observation observation,
            final BestieRetentionPass pass) {
        final var snapshot = observation.snapshot();
        final var loaded = observation.loaded();
        final var metadata = retention(snapshot, observation::read);
        final var now = clock.instant();
        int fenced = 0;
        int blocked = 0;
        final var updates = new HashMap<String, ContentRetention>();
        for (final var entry : Map.copyOf(metadata).entrySet()) {
            if (!loaded.state().runs().containsKey(entry.getKey())) {
                continue; // Historical receipts still fence old content, but do not consume sweep slots.
            }
            final var value = entry.getValue();
            final var admitted = Instant.parse(value.expiresAt());
            if (value.redacted()) {
                if (now.isBefore(admitted)) {
                    pass.wakeBy(admitted);
                }
                continue;
            }
            final var terminalAt = Instant.parse(value.terminalAt());
            final var lowered = Instant.parse(expiry(rules, terminalAt, null));
            final var expiry = lowered.isBefore(admitted) ? lowered : admitted;
            if (now.isBefore(expiry)) {
                pass.wakeBy(expiry);
            }
            if (lowered.isBefore(admitted)) {
                final var loweredReceipt =
                        new ContentRetention(value.generation(), value.terminalAt(), expiry.toString(), false);
                metadata.put(entry.getKey(), loweredReceipt);
                updates.put(entry.getKey(), loweredReceipt);
            }
        }
        final var liveContentOwners = new HashSet<String>();
        if (!revisionBound) {
            for (final var entry : snapshot.entries()) {
                if (livePut(snapshot, entry) && entry.kind().equals("run-content")) {
                    liveContentOwners.add(entry.entityId());
                }
            }
        }
        final var candidates = metadata.entrySet().stream()
                .filter(entry -> loaded.state().runs().containsKey(entry.getKey()))
                .filter(entry ->
                        revisionBound || !entry.getValue().redacted() || liveContentOwners.contains(entry.getKey()))
                .sorted(Comparator.<Map.Entry<String, ContentRetention>, Instant>comparing(
                                item -> Instant.parse(item.getValue().terminalAt()))
                        .thenComparing(Map.Entry::getKey))
                .toList();
        final var offset = candidates.isEmpty() ? 0 : Math.floorMod(selectionOffset.get(), candidates.size());
        int selected = 0;
        int scanned = 0;
        final var reclaimable = new HashSet<String>();
        final var qualified = new HashSet<String>();
        final var limit = pass.limit(candidates.size());
        while (scanned < limit && selected < maxRuns) {
            final var entry = candidates.get((offset + scanned++) % candidates.size());
            final var value = entry.getValue();
            if (now.isBefore(Instant.parse(value.expiresAt()))) {
                continue;
            }
            selected++;
            final var run = loaded.state().runs().get(entry.getKey());
            if (!safe(run) || run.generation() != value.generation() || held.test(entry.getKey())) {
                blocked++;
                continue;
            }
            if (revisionBound && loaded.isolatedRuns().contains(entry.getKey())) {
                reclaimable.add(entry.getKey());
            }
            if (revisionBound) {
                qualified.add(entry.getKey());
            }
            if (!value.redacted()) {
                final var fence = new ContentRetention(value.generation(), value.terminalAt(), value.expiresAt(), true);
                metadata.put(entry.getKey(), fence);
                updates.put(entry.getKey(), fence);
                fenced++;
            }
        }
        final var revision = updates.isEmpty() ? snapshot.revision() : write(snapshot.revision(), updates);
        if (!qualified.isEmpty()) {
            // Even our own fence write invalidates the old revision-bound hold check.
            final var fresh = currentHolds();
            require(fresh.revision() == revision, "stale-revision", "Holds changed after fencing");
            reclaimable.removeAll(fresh.runs());
            qualified.removeAll(fresh.runs());
            final var currentTime = clock.instant();
            reclaimable.removeIf(
                    id -> currentTime.isBefore(Instant.parse(metadata.get(id).expiresAt())));
            qualified.removeIf(
                    id -> currentTime.isBefore(Instant.parse(metadata.get(id).expiresAt())));
        }
        selectionOffset.set(offset + scanned - fenced);
        pass.visited(scanned, candidates.size());
        final var content = new ArrayList<BestieJournal.Entry>();
        final var targets = new ArrayList<BestieJournal.RetentionTarget>();
        for (final var entry : snapshot.entries()) {
            if (!livePut(snapshot, entry)
                    || !(entry.kind().equals("run-content") && reclaimable.contains(entry.entityId())
                            || entry.kind().equals("coordinator-retention-content")
                                    && qualified.contains(entry.entityId()))) {
                continue;
            }
            content.add(entry);
            final var value = metadata.get(entry.entityId());
            // All generations and orphan preparations are disposable only after the owning run
            // has a trusted terminal identity and current revision-bound holds have been checked.
            targets.add(new BestieJournal.RetentionTarget(
                    entry.transactionId(),
                    RetentionRules.Category.ROUTINE_HISTORY,
                    Instant.parse(value.terminalAt()),
                    Duration.between(Instant.parse(value.terminalAt()), Instant.parse(value.expiresAt())),
                    Instant.parse(value.expiresAt()),
                    false,
                    false));
        }
        if (targets.isEmpty()) {
            return migrateHistory(
                    new Result(revision, fenced, blocked, 0, "shared-coordinator-content-reclamation-blocked"),
                    qualified,
                    256);
        }
        if (targets.size() > 10000) {
            return new Result(revision, fenced, blocked + reclaimable.size(), 0, "content-manifest-capacity-held");
        }
        // Journal retains protected aliases/dependents and all missing/unknown metadata. Exclusions
        // are forced before unlink, and completion follows durable blob-directory synchronization.
        final var cleanup =
                journal.retain(UUID.randomUUID().toString(), revision, rules, clock.instant(), targets, 256);
        final var remainingRuns = content.stream()
                .filter(entry -> !cleanup.deleted().contains(entry.digests().getFirst()))
                .map(BestieJournal.Entry::entityId)
                .distinct()
                .count();
        return migrateHistory(
                new Result(
                        cleanup.revision(),
                        fenced,
                        blocked + Math.toIntExact(remainingRuns),
                        cleanup.deletedBytes(),
                        remainingRuns == 0
                                ? "separated-content-reclaimed-legacy-held"
                                : "separated-content-pending-or-held"),
                qualified,
                256 - cleanup.deleted().size());
    }

    private Result migrateHistory(final Result result, final Set<String> selected, final int maxBlobs) {
        if (selected.isEmpty() || maxBlobs == 0) {
            return result;
        }
        final var observation = observe(MAINTENANCE_KINDS, result.revision());
        final var eligible = new HashSet<>(selected);
        eligible.removeAll(holds(observation).runs());
        final var snapshot = observation.snapshot();
        final var current = observation.loaded();
        // Migration never certifies that all historical copies of a legacy run were isolated.
        // Report these runs as still physically held even when one qualified inline source is removed.
        final var legacyHeld = Math.toIntExact(selected.stream()
                .filter(id -> !current.isolatedRuns().contains(id))
                .count());
        final var reported = new Result(
                result.revision(),
                result.fencedRuns(),
                result.heldRuns() + legacyHeld,
                result.reclaimedBytes(),
                result.storageStatus());
        final var metadata = retention(snapshot, observation::read);
        final var now = clock.instant();
        eligible.removeIf(id -> metadata.get(id) == null
                || !metadata.get(id).redacted()
                || now.isBefore(Instant.parse(metadata.get(id).expiresAt()))
                || !safe(current.state().runs().get(id))
                || current.state().runs().get(id).generation()
                        != metadata.get(id).generation());
        if (snapshot.entries().stream()
                        .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                                && (entry.kind().equals("coordinator")
                                        || entry.kind().equals("run-content")))
                        .count()
                > 10000) {
            return new Result(
                    result.revision(),
                    result.fencedRuns(),
                    reported.heldRuns(),
                    result.reclaimedBytes(),
                    "content-manifest-capacity-held");
        }
        // One source per invocation. No earlier source/hold check is reused after a journal mutation.
        String heldReason = null;
        for (final var source : snapshot.entries()) {
            if (source.operation() != BestieJournal.Operation.PUT
                    || !source.kind().equals("coordinator")
                    || !source.entityId().equals("runtime")
                    || snapshot.exclusions().contains(source.digests().getFirst())) {
                continue;
            }
            final var migration = records.historicalMigration(
                    journal.readBlob(source.digests().getFirst()),
                    eligible,
                    current.state().runs());
            if (migration.safety() == null) {
                if ((legacyHeld > 0 && heldReason == null)
                        || migration.status().equals("legacy-surviving-content-transfer-required")) {
                    heldReason = migration.status();
                }
                continue;
            }
            final var cleanup = journal.migrateHistoricalCoordinator(
                    snapshot.revision(), source, migration.safety(), migration.transfers(), maxBlobs);
            if (!cleanup.deleted().isEmpty()) {
                return new Result(
                        cleanup.revision(),
                        result.fencedRuns(),
                        reported.heldRuns(),
                        result.reclaimedBytes() + cleanup.deletedBytes(),
                        "known-inline-history-reclaimed-other-legacy-held");
            }
            heldReason = "legacy-current-authority-alias-or-dependent-held";
        }
        return heldReason == null
                ? reported
                : new Result(
                        reported.revision(),
                        reported.fencedRuns(),
                        reported.heldRuns(),
                        reported.reclaimedBytes(),
                        heldReason);
    }

    private boolean safe(final Run run) {
        return run != null && run.status().terminal() && !run.claimsHeld();
    }

    /** Current owner classification only. No metadata backfill, fences, migration or cleanup. */
    public List<RetentionAccounting.Claim> planRetention(
            final BestieJournal.Inspection inspection, final RetentionRules rules, final Instant asOf) {
        final var snapshot = inspection.snapshot();
        final var result = new ArrayList<RetentionAccounting.Claim>();
        final var latest = snapshot.entries().reversed().stream()
                .filter(e ->
                        e.operation() == BestieJournal.Operation.PUT && e.kind().equals("coordinator"))
                .findFirst()
                .orElse(null);
        if (latest == null) {
            return result;
        }
        final var bytes = inspection.readBlob(latest.digests().getFirst());
        final var state = mapper.fromBytes(CoordinatorRecords.SeparatedCommit.class, bytes);
        // Do not decode away future safety fields or infer legacy isolation from a new observation.
        if (!Integer.valueOf(2).equals(state.contentVersion())
                || !mapper.fromBytes(Object.class, bytes)
                        .equals(mapper.fromBytes(Object.class, mapper.toBytes(state)))) {
            return result;
        }
        result.add(new RetentionAccounting.Claim(
                latest.transactionId(),
                RetentionAccounting.Disposition.PROTECTED,
                false,
                null,
                "protected-safety-authority"));
        final Function<BestieJournal.Entry, byte[]> read =
                entry -> inspection.readBlob(entry.digests().getFirst());
        final var metadata = retention(snapshot, read);
        final var usage = new RunBudgetLedger(journal, clock).projectStates(snapshot, read);
        final var index = holdIndex(snapshot, state.runs());
        final var runPlans = new HashMap<String, RunPlan>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !(entry.kind().equals("run-content") || entry.kind().equals("coordinator-retention-content"))
                    || snapshot.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
            final var plan = runPlans.computeIfAbsent(
                    entry.entityId(), id -> planRun(inspection, rules, state, metadata, usage, index, read, id));
            if (plan.deadline() == null) {
                continue;
            }
            final var expired = !asOf.isBefore(plan.deadline());
            final var held = plan.held();
            final var isolated = entry.kind().equals("coordinator-retention-content")
                    || state.isolatedRuns().contains(entry.entityId());
            final var disposition = !isolated
                    ? RetentionAccounting.Disposition.UNKNOWN
                    : held || !expired
                            ? RetentionAccounting.Disposition.PROTECTED
                            : RetentionAccounting.Disposition.RECLAIMABLE;
            result.add(new RetentionAccounting.Claim(
                    entry.transactionId(),
                    disposition,
                    expired,
                    plan.deadline().toString(),
                    !isolated
                            ? "legacy-isolation-held"
                            : held ? "run-safety-pin-delivery-held" : expired ? "run-expired" : "run-retained"));
        }
        return List.copyOf(result);
    }

    private RunPlan planRun(
            final BestieJournal.Inspection inspection,
            final RetentionRules rules,
            final CoordinatorRecords.SeparatedCommit state,
            final Map<String, ContentRetention> metadata,
            final Function<String, RunBudgetLedger.State> usage,
            final HoldIndex index,
            final Function<BestieJournal.Entry, byte[]> read,
            final String id) {
        final var run = state.runs().get(id);
        final var terminal = state.terminals().get(id);
        var value = metadata.get(id);
        if (value == null && terminal != null) {
            value = new ContentRetention(
                    terminal.generation(),
                    terminal.terminalAt(),
                    expiry(rules, Instant.parse(terminal.terminalAt()), null),
                    false);
        }
        if (value == null
                || terminal == null
                || run == null
                || !id.equals(run.id())
                || value.generation() != run.generation()
                || terminal.generation() != value.generation()
                || !terminal.terminalAt().equals(value.terminalAt())) {
            return new RunPlan(null, true);
        }
        final var current = Instant.parse(expiry(rules, Instant.parse(value.terminalAt()), null));
        final var admitted = Instant.parse(value.expiresAt());
        final var snapshot = inspection.snapshot();
        final var digest = state.contents().get(run.id());
        final var compareSummary =
                !value.redacted() && digest != null && !snapshot.exclusions().contains(digest);
        final var accounting = usage.apply(run.id());
        final var held = !safe(run)
                || unsettled(accounting)
                || hasReferences(run)
                || index.pins().contains(run.id())
                || index.journalHolds().contains(run.id())
                || !delivered(
                        snapshot,
                        index,
                        read,
                        run,
                        () -> compareSummary
                                ? mapper.fromBytes(CoordinatorRecords.RunContent.class, inspection.readBlob(digest))
                                        .summary()
                                : null);
        return new RunPlan(current.isBefore(admitted) ? current : admitted, held);
    }

    private boolean unsettled(final RunBudgetLedger.State usage) {
        return usage != null && usage.requests().values().stream().anyMatch(value -> !value.settled());
    }

    private boolean hasReferences(final Run run) {
        final var outcome = run.outcome();
        return outcome != null
                && (!outcome.artifacts().isEmpty() || !outcome.evidence().isEmpty() || outcome.checkpoint() != null);
    }

    private boolean livePut(final BestieJournal.Snapshot snapshot, final BestieJournal.Entry entry) {
        return entry.operation() == BestieJournal.Operation.PUT
                && !snapshot.exclusions().contains(entry.digests().getFirst());
    }

    private Observation observe(final Set<String> kinds, final long expectedRevision) {
        // Use the ordinary validating/recovering read path, not the non-repairing accounting inspection.
        final var view = journal.readView(kinds);
        final var snapshot = view.snapshot();
        require(
                expectedRevision < 0 || snapshot.revision() == expectedRevision,
                "stale-revision",
                "Retention inputs changed");
        final var loaded = records.read();
        require(loaded.revision() == snapshot.revision(), "stale-revision", "Coordinator changed");
        return new Observation(snapshot, loaded, view.content());
    }

    private Map<String, ContentRetention> retention(
            final BestieJournal.Snapshot snapshot, final Function<BestieJournal.Entry, byte[]> read) {
        final var metadata = new HashMap<String, ContentRetention>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals("run-retention")) {
                mapper.fromBytes(ContentRetentions.class, read.apply(entry))
                        .runs()
                        .forEach((id, value) -> metadata.merge(id, value, (previous, next) -> {
                            require(
                                    previous.generation() == next.generation()
                                            && previous.terminalAt().equals(next.terminalAt()),
                                    "reconciliation-required",
                                    "Retention identity changed");
                            return new ContentRetention(
                                    previous.generation(),
                                    previous.terminalAt(),
                                    Instant.parse(previous.expiresAt()).isBefore(Instant.parse(next.expiresAt()))
                                            ? previous.expiresAt()
                                            : next.expiresAt(),
                                    previous.redacted() || next.redacted());
                        }));
            }
        }
        return metadata;
    }

    private record RunPlan(Instant deadline, boolean held) {}

    private record HoldIndex(
            Map<String, BestieJournal.Entry> deliveries,
            Set<String> journalHolds,
            Set<String> privacy,
            Set<String> pins) {}

    private record Observation(
            BestieJournal.Snapshot snapshot,
            CoordinatorRecords.Loaded loaded,
            Map<BestieJournal.Entry, byte[]> content) {
        private byte[] read(final BestieJournal.Entry entry) {
            if (snapshot.exclusions().contains(entry.digests().getFirst())) {
                throw new BestieJournal.JournalException("revoked", "Retention input was purged");
            }
            final var bytes = content.get(entry);
            if (bytes == null) {
                throw new BestieJournal.JournalException("not-ready", "Retention input is unavailable");
            }
            return bytes;
        }
    }

    private String expiry(final RetentionRules rules, final Instant terminalAt, final Duration shorterAge) {
        final var age = rules.effectiveAge(shorterAge);
        require(
                shorterAge == null || shorterAge.compareTo(RetentionRules.DEFAULT_MAX_AGE) <= 0,
                "invalid-definition",
                "Run retention cannot exceed seven days");
        return terminalAt
                .plus(age.compareTo(RetentionRules.DEFAULT_MAX_AGE) > 0 ? RetentionRules.DEFAULT_MAX_AGE : age)
                .toString();
    }

    private long write(final long revision, final Map<String, ContentRetention> metadata) {
        return journal.commit(
                        UUID.randomUUID().toString(),
                        revision,
                        "run-retention",
                        "terminal-content",
                        mapper.toBytes(new ContentRetentions(metadata)))
                .sequence();
    }

    private void require(final boolean condition, final String code, final String message) {
        if (!condition) {
            throw new BestieJournal.JournalException(code, message);
        }
    }

    public record Result(long revision, int fencedRuns, int heldRuns, long reclaimedBytes, String storageStatus) {}

    public record Holds(long revision, Set<String> runs) {
        public Holds {
            runs = Set.copyOf(runs);
        }
    }
}
