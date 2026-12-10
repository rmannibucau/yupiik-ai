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
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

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
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final CoordinatorRecords records;
    private final Clock clock;
    private final int maxRecords;
    // Advisory fairness only; restart repeats checks and never grants authority from this cursor.
    private final AtomicInteger selectionOffset = new AtomicInteger();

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
        final var snapshot = journal.snapshot();
        require(snapshot.revision() == expectedRevision, "stale-revision", "Reload before recording retention");
        final var loaded = records.read();
        require(loaded.revision() == expectedRevision, "stale-revision", "Coordinator changed");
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
        final var metadata = new HashMap<>(records.retention(snapshot));
        final var previous = metadata.get(runId);
        if (previous != null) {
            require(
                    previous.generation() == generation && previous.terminalAt().equals(next.terminalAt()),
                    "invalid-definition",
                    "Terminal retention identity was reused");
            return expectedRevision;
        }
        // Fences are safety receipts, not an evictable LRU. Full means stop affected admission.
        require(metadata.size() < maxRecords, "capacity-exhausted", "Terminal retention receipts are full");
        metadata.put(runId, next);
        return write(expectedRevision, metadata);
    }

    /** Controller-owned bounded maintenance. Legacy unknown transition times are never backfilled. */
    public Result maintain(final RetentionRules rules, final int maxRuns) {
        Objects.requireNonNull(rules);
        require(maxRuns > 0 && maxRuns <= 128, "invalid-definition", "Invalid retention batch bound");
        final var snapshot = journal.snapshot();
        final var loaded = records.read();
        require(loaded.revision() == snapshot.revision(), "stale-revision", "Coordinator changed");
        final var metadata = new HashMap<>(records.retention(snapshot));
        boolean changed = false;
        for (final var entry : loaded.terminals().entrySet()) {
            final var run = loaded.state().runs().get(entry.getKey());
            final var terminal = entry.getValue();
            final var previous = metadata.get(entry.getKey());
            require(
                    previous == null
                            || previous.generation() == terminal.generation()
                                    && previous.terminalAt().equals(terminal.terminalAt()),
                    "reconciliation-required",
                    "Terminal retention identity changed");
            if (previous != null || !safe(run) || run.generation() != terminal.generation()) {
                continue;
            }
            require(metadata.size() < maxRecords, "capacity-exhausted", "Terminal retention receipts are full");
            final var time = Instant.parse(terminal.terminalAt());
            final var expiry = expiry(rules, time, null);
            metadata.put(
                    entry.getKey(), new ContentRetention(terminal.generation(), terminal.terminalAt(), expiry, false));
            changed = true;
        }
        if (changed) {
            write(snapshot.revision(), metadata);
        }
        final var holds = currentHolds();
        return retain(rules, holds, maxRuns);
    }

    /** No status-only safety: claims, unsettled accounting, references and delivery debt remain held. */
    public Holds currentHolds() {
        final var snapshot = journal.snapshot();
        final var loaded = records.read();
        require(loaded.revision() == snapshot.revision(), "stale-revision", "Coordinator changed");
        final var held = new HashSet<String>();
        final var ledger = new RunBudgetLedger(journal, clock);
        for (final var run : loaded.state().runs().values()) {
            final var outcome = run.outcome();
            final var usage = ledger.state(run.id());
            if (!safe(run)
                    || !loaded.terminals().containsKey(run.id())
                    || usage != null && usage.requests().values().stream().anyMatch(value -> !value.settled())
                    || outcome != null
                            && (!outcome.artifacts().isEmpty()
                                    || !outcome.evidence().isEmpty()
                                    || outcome.checkpoint() != null)
                    || !delivered(snapshot, run)) {
                held.add(run.id());
            }
            // Admitted policy/content pins themselves are preserved, not disposable checkpoint bytes.
            // Cross-run pins are conservative content dependencies with no implicit release by age.
            loaded.state().runs().values().stream()
                    .filter(other -> other.spec().pins().containsValue(run.id()))
                    .findAny()
                    .ifPresent(other -> held.add(run.id()));
        }
        snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && (entry.kind().contains("hold")
                                || entry.kind().contains("pin")
                                || entry.kind().contains("effect")))
                .forEach(entry -> held.add(entry.entityId()));
        require(journal.snapshot().revision() == snapshot.revision(), "stale-revision", "Holds changed");
        return new Holds(snapshot.revision(), held);
    }

    private boolean delivered(final BestieJournal.Snapshot snapshot, final Run run) {
        final var id = PrivateArtifacts.transactionKey("run-inbox", run.id());
        final var entry = snapshot.entries().reversed().stream()
                .filter(value -> value.operation() == BestieJournal.Operation.PUT
                        && value.kind().equals("inbox-content")
                        && value.entityId().equals(id))
                .findFirst()
                .orElse(null);
        if (entry == null || snapshot.exclusions().contains(entry.digests().getFirst())) {
            return false; // Unknown/purged delivery versions cannot assert a terminal delivery receipt.
        }
        final var content = mapper.fromBytes(
                        InboxService.Stored.class,
                        journal.readBlob(entry.digests().getFirst()))
                .content();
        final var summary = run.outcome() == null ? null : run.outcome().summary();
        return content.runId().equals(run.id())
                && content.outcome().equals(run.status().toJsonString())
                && (summary == null || summary.equals(content.summary()));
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
        final var snapshot = journal.snapshot();
        require(holdsRevision < 0 || snapshot.revision() == holdsRevision, "stale-revision", "Holds changed");
        final var loaded = records.read();
        require(loaded.revision() == snapshot.revision(), "stale-revision", "Coordinator changed");
        final var metadata = new HashMap<>(records.retention(snapshot));
        final var now = clock.instant();
        int fenced = 0;
        int blocked = 0;
        boolean changed = false;
        for (final var entry : Map.copyOf(metadata).entrySet()) {
            final var value = entry.getValue();
            if (value.redacted()) {
                continue;
            }
            final var terminalAt = Instant.parse(value.terminalAt());
            final var lowered = Instant.parse(expiry(rules, terminalAt, null));
            final var admitted = Instant.parse(value.expiresAt());
            final var expiry = lowered.isBefore(admitted) ? lowered : admitted;
            if (lowered.isBefore(admitted)) {
                metadata.put(
                        entry.getKey(),
                        new ContentRetention(value.generation(), value.terminalAt(), expiry.toString(), false));
                changed = true;
            }
        }
        final var candidates = metadata.entrySet().stream()
                .filter(entry -> holdsRevision >= 0
                        || !entry.getValue().redacted()
                        || snapshot.entries().stream()
                                .anyMatch(content -> content.operation() == BestieJournal.Operation.PUT
                                        && content.kind().equals("run-content")
                                        && content.entityId().equals(entry.getKey())
                                        && !snapshot.exclusions()
                                                .contains(content.digests().getFirst())))
                .sorted(Comparator.<Map.Entry<String, ContentRetention>, Instant>comparing(
                                item -> Instant.parse(item.getValue().terminalAt()))
                        .thenComparing(Map.Entry::getKey))
                .toList();
        final var offset = candidates.isEmpty() ? 0 : Math.floorMod(selectionOffset.get(), candidates.size());
        int selected = 0;
        int scanned = 0;
        final var reclaimable = new HashSet<String>();
        final var qualified = new HashSet<String>();
        while (scanned < candidates.size() && selected < maxRuns) {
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
            if (holdsRevision >= 0 && loaded.isolatedRuns().contains(entry.getKey())) {
                reclaimable.add(entry.getKey());
            }
            if (holdsRevision >= 0) {
                qualified.add(entry.getKey());
            }
            if (!value.redacted()) {
                metadata.put(
                        entry.getKey(),
                        new ContentRetention(value.generation(), value.terminalAt(), value.expiresAt(), true));
                fenced++;
                changed = true;
            }
        }
        final var revision = changed ? write(snapshot.revision(), metadata) : snapshot.revision();
        if (holdsRevision >= 0) {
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
        final var targets = new ArrayList<BestieJournal.RetentionTarget>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !(entry.kind().equals("run-content") && reclaimable.contains(entry.entityId())
                            || entry.kind().equals("coordinator-retention-content")
                                    && qualified.contains(entry.entityId()))
                    || snapshot.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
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
        final var remainingRuns = snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && (entry.kind().equals("run-content") && reclaimable.contains(entry.entityId())
                                || entry.kind().equals("coordinator-retention-content")
                                        && qualified.contains(entry.entityId()))
                        && !snapshot.exclusions().contains(entry.digests().getFirst())
                        && !cleanup.deleted().contains(entry.digests().getFirst()))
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
        final var holds = currentHolds();
        require(holds.revision() == result.revision(), "stale-revision", "Holds changed before migration");
        final var eligible = new HashSet<>(selected);
        eligible.removeAll(holds.runs());
        final var snapshot = journal.snapshot();
        require(snapshot.revision() == holds.revision(), "stale-revision", "Migration source changed");
        final var current = records.read();
        require(current.revision() == snapshot.revision(), "stale-revision", "Migration ownership changed");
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
        final var metadata = records.retention(snapshot);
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
        final var metadata = new HashMap<String, ContentRetention>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && entry.kind().equals("run-retention")) {
                mapper.fromBytes(
                                ContentRetentions.class,
                                inspection.readBlob(entry.digests().getFirst()))
                        .runs()
                        .forEach((id, value) -> metadata.merge(id, value, (a, b) -> {
                            require(
                                    a.generation() == b.generation()
                                            && a.terminalAt().equals(b.terminalAt()),
                                    "reconciliation-required",
                                    "Retention identity changed");
                            return new ContentRetention(
                                    a.generation(),
                                    a.terminalAt(),
                                    Instant.parse(a.expiresAt()).isBefore(Instant.parse(b.expiresAt()))
                                            ? a.expiresAt()
                                            : b.expiresAt(),
                                    a.redacted() || b.redacted());
                        }));
            }
        }
        final var ledger = new RunBudgetLedger(journal, clock);
        for (final var entry : snapshot.entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !(entry.kind().equals("run-content") || entry.kind().equals("coordinator-retention-content"))
                    || snapshot.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
            final var run = state.runs().get(entry.entityId());
            final var terminal = state.terminals().get(entry.entityId());
            var value = metadata.get(entry.entityId());
            if (value == null && terminal != null) {
                final var time = Instant.parse(terminal.terminalAt());
                value = new ContentRetention(
                        terminal.generation(), terminal.terminalAt(), expiry(rules, time, null), false);
            }
            if (value == null
                    || terminal == null
                    || run == null
                    || value.generation() != run.generation()
                    || terminal.generation() != value.generation()
                    || !terminal.terminalAt().equals(value.terminalAt())) {
                continue;
            }
            final var current = Instant.parse(expiry(rules, Instant.parse(value.terminalAt()), null));
            final var admitted = Instant.parse(value.expiresAt());
            final var deadline = current.isBefore(admitted) ? current : admitted;
            final var expired = !asOf.isBefore(deadline);
            final var usage = ledger.inspectState(inspection, run.id());
            final var outcome = run.outcome();
            final var delivery = snapshot.entries().reversed().stream()
                    .filter(e -> e.operation() == BestieJournal.Operation.PUT
                            && e.kind().equals("inbox-content")
                            && e.entityId().equals(PrivateArtifacts.transactionKey("run-inbox", run.id())))
                    .findFirst()
                    .orElse(null);
            boolean delivered = false;
            if (delivery != null
                    && !snapshot.exclusions().contains(delivery.digests().getFirst())) {
                final var content = mapper.fromBytes(
                                InboxService.Stored.class,
                                inspection.readBlob(delivery.digests().getFirst()))
                        .content();
                final var digest = state.contents().get(run.id());
                final var summary = digest == null || snapshot.exclusions().contains(digest) || value.redacted()
                        ? null
                        : mapper.fromBytes(CoordinatorRecords.RunContent.class, inspection.readBlob(digest))
                                .summary();
                delivered = run.id().equals(content.runId())
                        && run.status().toJsonString().equals(content.outcome())
                        && (summary == null || summary.equals(content.summary()));
            }
            final var held = !safe(run)
                    || !delivered
                    || usage != null && usage.requests().values().stream().anyMatch(r -> !r.settled())
                    || outcome != null
                            && (!outcome.artifacts().isEmpty()
                                    || !outcome.evidence().isEmpty()
                                    || outcome.checkpoint() != null)
                    || state.runs().values().stream()
                            .anyMatch(r -> r.spec().pins().containsValue(run.id()))
                    || snapshot.entries().stream()
                            .anyMatch(e -> e.operation() == BestieJournal.Operation.PUT
                                    && (e.kind().contains("hold")
                                            || e.kind().contains("pin")
                                            || e.kind().contains("effect"))
                                    && e.entityId().equals(run.id()));
            final var isolated = entry.kind().equals("coordinator-retention-content")
                    || state.isolatedRuns().contains(run.id());
            final var disposition = !isolated
                    ? RetentionAccounting.Disposition.UNKNOWN
                    : held || !expired
                            ? RetentionAccounting.Disposition.PROTECTED
                            : RetentionAccounting.Disposition.RECLAIMABLE;
            result.add(new RetentionAccounting.Claim(
                    entry.transactionId(),
                    disposition,
                    expired,
                    deadline.toString(),
                    !isolated
                            ? "legacy-isolation-held"
                            : held ? "run-safety-pin-delivery-held" : expired ? "run-expired" : "run-retained"));
        }
        return List.copyOf(result);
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
