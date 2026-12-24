/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Explicit controller-owned housekeeping; never starts a timer or infers safety holds from timestamps. */
public final class BestieRoutineMaintenance implements Runnable {
    private static final Logger LOGGER = Logger.getLogger(BestieRoutineMaintenance.class.getName());
    private static final Duration INTERVAL = Duration.ofMinutes(1);
    private static final Duration PREPARATION_INTERVAL = Duration.ofHours(1);
    private static final Duration COMPACTION_RECHECK = Duration.ofMinutes(5);
    private static final int COMPACTION_BATCH = 32;
    private final BestieJournal journal;
    private final ReportService reports;
    private final BestieRunRetention runs;
    private final BestieTaskSessionRetention sessions;
    private final BestieForegroundSessionRetention foreground;
    private final Clock clock;
    private final Supplier<RetentionRules> rules;
    private final ReentrantLock lock = new ReentrantLock();
    private final TaskRunCleanup cleanup;
    private final BestieRetentionPass taskExpiry = new BestieRetentionPass();
    private final BestieRetentionPass foregroundExpiry = new BestieRetentionPass();
    private final BestieRetentionPass taskCompression = new BestieRetentionPass();
    private final BestieRetentionPass foregroundCompression = new BestieRetentionPass();
    private final List<BestieRetentionPass> passes =
            List.of(taskExpiry, foregroundExpiry, taskCompression, foregroundCompression);
    private Instant completed;
    private Instant deadline = Instant.MIN;
    private Instant heldUntil = Instant.MIN;
    private Instant storageDue = Instant.MIN;
    private Instant compactionDue = Instant.MIN;
    private Instant reportDue = Instant.MAX;
    private ReportRevisions sweptReports;
    private Instant batchDue = Instant.MAX;
    private BestieJournal.Snapshot swept;
    private Duration sweptAge;
    private boolean foregroundFirst;

    public BestieRoutineMaintenance(
            final BestieJournal journal,
            final ReportService reports,
            final BestieRunRetention runs,
            final BestieTaskSessionRetention sessions,
            final BestieForegroundSessionRetention foreground,
            final Clock clock,
            final Supplier<RetentionRules> rules) {
        this(journal, reports, runs, sessions, foreground, clock, rules, null);
    }

    public BestieRoutineMaintenance(
            final BestieJournal journal,
            final ReportService reports,
            final BestieRunRetention runs,
            final BestieTaskSessionRetention sessions,
            final BestieForegroundSessionRetention foreground,
            final Clock clock,
            final Supplier<RetentionRules> rules,
            final TaskRunCleanup cleanup) {
        this.cleanup = cleanup;
        this.journal = Objects.requireNonNull(journal);
        this.reports = Objects.requireNonNull(reports);
        this.runs = Objects.requireNonNull(runs);
        this.sessions = Objects.requireNonNull(sessions);
        this.foreground = Objects.requireNonNull(foreground);
        this.clock = Objects.requireNonNull(clock);
        this.rules = Objects.requireNonNull(rules);
    }

    public Instant nextDeadline() {
        lock.lock();
        try {
            return deadline;
        } finally {
            lock.unlock();
        }
    }

    /** One bounded pass before serving; the normal maintenance deadline drives continuation. */
    public void compactOnStartup() {
        lock.lock();
        try {
            if (Instant.MIN.equals(compactionDue)) {
                compactHistory();
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void run() {
        lock.lock();
        try {
            final var now = clock.instant();
            if (now.isBefore(heldUntil)) {
                return;
            }
            if (completed != null && now.isBefore(deadline) && now.isBefore(completed.plus(INTERVAL))) {
                // A change wake during the write throttle must be reobserved afterwards.
                if (!now.isBefore(completed)) {
                    deadline = earlier(deadline, completed.plus(INTERVAL));
                }
                return;
            }
            final var retrying = deadline.equals(Instant.MIN);
            deadline = Instant.MIN; // Do not acknowledge failures, even after a previous success.
            final var currentRules = Objects.requireNonNull(rules.get());
            final var age = currentRules.effectiveAge(null);
            final var before = journal.snapshot();
            final var changed = retrying || !before.equals(swept) || !age.equals(sweptAge);
            final var hasCoordinatorHistory = hasCoordinatorHistory(before);
            var otherWritesPossible = false;
            if (hasCoordinatorHistory) {
                if (!now.isBefore(compactionDue)) {
                    if (before.entries().stream()
                            .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                                    && BestieJournal.TERMINAL_ARCHIVE_KIND.equals(entry.kind()))) {
                        runs.reclaimTerminalArchives(currentRules);
                        otherWritesPossible = true;
                    }
                    compactHistory();
                }
            } else {
                compactionDue = Instant.MIN;
            }
            final var reportRevisions = reportRevisions(before);
            final var reportsReady = retrying
                    || !age.equals(sweptAge)
                    || !reportRevisions.equals(sweptReports)
                    || !now.isBefore(reportDue);
            final var storageReady = changed || !now.isBefore(storageDue);
            final var batchReady = changed || !now.isBefore(batchDue);
            final var ownersReady = batchReady || passes.stream().anyMatch(pass -> !now.isBefore(pass.expiry()));
            if (reportsReady) {
                sweepReports(reportRevisions, now);
                otherWritesPossible |= reportRevisions.lastPut() != 0;
            }
            if (ownersReady) {
                final var pending = cleanup != null && resumeCleanup(before, currentRules);
                otherWritesPossible |=
                        maintainSessions(before, currentRules, now, changed, batchReady) || cleanup != null;
                if (pending || passes.stream().anyMatch(BestieRetentionPass::pending)) {
                    batchDue = batchReady ? now.plus(INTERVAL) : earlier(batchDue, now.plus(INTERVAL));
                } else {
                    batchDue = Instant.MAX;
                }
            }
            // Reuse the initial observation unless another owner may have changed journal authority.
            final var storageObservation = otherWritesPossible ? journal.snapshot() : before;
            final var storageChanged = storageReady && sweepStorage(storageObservation, currentRules, now);
            var next = earlier(storageDue, earlier(reportDue, batchDue));
            if (hasCoordinatorHistory) {
                next = earlier(next, compactionDue);
            }
            for (final var pass : passes) {
                next = earlier(next, pass.expiry());
            }
            if (reportsReady || ownersReady || storageReady) {
                // Do not acknowledge concurrent or maintenance writes that another owner may not
                // have seen. A follow-up observes them even without another external wake.
                if (storageChanged || !storageObservation.equals(before)) {
                    next = earlier(next, now.plus(INTERVAL));
                }
                completed = now;
            }
            swept = before;
            sweptAge = age;
            deadline = next;
        } catch (final BestieJournal.JournalException failure) {
            if ("busy".equals(failure.code()) || maintenanceHold(failure)) {
                if (!"busy".equals(failure.code())) {
                    LOGGER.warning("RETENTION_HELD: routine maintenance deferred");
                }
                // Force a new observation without busy-looping on contention or a damaged store.
                swept = null;
                deadline = heldUntil = clock.instant().plus(INTERVAL);
            } else if ("stale-revision".equals(failure.code())) {
                // Retry a concurrent invalidation from a fresh snapshot on the next tick.
                deadline = Instant.MIN;
            } else {
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean resumeCleanup(final BestieJournal.Snapshot before, final RetentionRules currentRules) {
        try {
            return cleanup.resume(before, currentRules);
        } catch (final RuntimeException failure) {
            LOGGER.warning("TASK_RETENTION_HELD: owner cleanup deferred");
            return true;
        }
    }

    private boolean sweepStorage(
            final BestieJournal.Snapshot observed, final RetentionRules currentRules, final Instant now) {
        try {
            // Unjournaled preparations still need periodic reconciliation.
            final var storage = journal.sweepStorage(observed, currentRules, now, 128);
            if (storage.preparations().blocked().isEmpty()) {
                storageDue = earlier(
                        storage.nextBackupExpiry(), now.plus(storage.pending() ? INTERVAL : PREPARATION_INTERVAL));
            } else {
                LOGGER.warning("STORAGE_RETENTION_HELD: physical cleanup deferred");
                storageDue = earlier(storage.nextBackupExpiry(), now.plus(INTERVAL));
            }
            return observed.revision() != storage.preparations().revision();
        } catch (final BestieJournal.JournalException held) {
            if ("busy".equals(held.code())) {
                storageDue = now.plus(INTERVAL);
                return false;
            }
            if (!maintenanceHold(held)) {
                throw held;
            }
        }
        LOGGER.warning("STORAGE_RETENTION_HELD: physical cleanup deferred");
        storageDue = now.plus(INTERVAL);
        return false;
    }

    private void sweepReports(final ReportRevisions revisions, final Instant now) {
        sweptReports = revisions;
        if (revisions.lastPut() == 0) {
            reportDue = Instant.MAX;
            return;
        }
        try {
            // Excluded reports can still have an interrupted projection cleanup to finish.
            reports.retain();
            reportDue = earlier(observeReportDeadline(now), now.plus(PREPARATION_INTERVAL));
        } catch (final BestieJournal.JournalException failure) {
            if (!maintenanceHold(failure)
                    && !"observability-failed".equals(failure.code())
                    && !"stale-revision".equals(failure.code())) {
                throw failure;
            }
            LOGGER.warning("REPORT_RETENTION_HELD: report cleanup deferred");
            reportDue = now.plus(INTERVAL);
        }
    }

    private ReportRevisions reportRevisions(final BestieJournal.Snapshot snapshot) {
        long lastPut = 0;
        int excluded = 0;
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT && "report".equals(entry.kind())) {
                lastPut = entry.sequence();
                if (snapshot.exclusions().contains(entry.digests().getFirst())) {
                    excluded++;
                }
            }
        }
        return new ReportRevisions(lastPut, excluded);
    }

    private record ReportRevisions(long lastPut, int excluded) {}

    private boolean maintenanceHold(final BestieJournal.JournalException failure) {
        return switch (failure.code()) {
            case "not-ready", "reconciliation-required", "capacity-exhausted" -> true;
            default -> false;
        };
    }

    private void compactHistory() {
        final long reclaimed;
        try {
            reclaimed = journal.compactCoordinatorHistory(COMPACTION_BATCH);
        } catch (final BestieJournal.JournalException held) {
            if ("busy".equals(held.code())) {
                compactionDue = clock.instant().plus(INTERVAL);
                return;
            }
            if (!maintenanceHold(held)) {
                throw held;
            }
            // Compaction is optional, not authority to delete unverifiable content. Do not
            // log paths, digests or causes, or bypass the independent retention checks.
            LOGGER.warning("COORDINATOR_HISTORY_COMPACTION_HELD: physical cleanup deferred");
            compactionDue = clock.instant().plus(COMPACTION_RECHECK);
            return;
        }
        // Physical compaction leaves the revision unchanged. Even zero can mean a later batch
        // remains, so always retain a time-based continuation, slower when no bytes were freed.
        compactionDue = clock.instant().plus(reclaimed > 0 ? INTERVAL : COMPACTION_RECHECK);
    }

    private Instant observeReportDeadline(final Instant now) {
        try {
            return journal.inspect(inspection -> reports.planRetention(inspection, now).claims().stream()
                    .filter(claim -> claim.expiresAt() != null)
                    .map(claim -> Instant.parse(claim.expiresAt()))
                    .map(expiry -> expiry.isAfter(now) ? expiry : now.plus(INTERVAL))
                    .reduce(Instant.MAX, BestieRoutineMaintenance::earlier));
        } catch (final BestieJournal.JournalException unavailable) {
            // The read-only hint is bounded independently of the authoritative sweep.
            return now.plus(INTERVAL);
        }
    }

    private boolean hasCoordinatorHistory(final BestieJournal.Snapshot snapshot) {
        return snapshot.entries().stream()
                .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && (("coordinator".equals(entry.kind()) && "runtime".equals(entry.entityId()))
                                || BestieJournal.TERMINAL_ARCHIVE_KIND.equals(entry.kind()))
                        && !snapshot.exclusions().contains(entry.digests().getFirst()));
    }

    private static Instant earlier(final Instant first, final Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private boolean ready(
            final BestieRetentionPass pass, final Instant now, final boolean changed, final boolean batchReady) {
        if (changed || !now.isBefore(pass.expiry())) {
            pass.reset();
            return true;
        }
        return batchReady && pass.pending();
    }

    private boolean maintainSessions(
            final BestieJournal.Snapshot before,
            final RetentionRules currentRules,
            final Instant now,
            final boolean changed,
            final boolean batchReady) {
        final var taskReady = ready(taskExpiry, now, changed, batchReady)
                && hasCandidates(before, "task-transcript-time", taskExpiry);
        final var foregroundReady = ready(foregroundExpiry, now, changed, batchReady)
                && hasCandidates(before, "foreground", foregroundExpiry);
        // Alternate priority so a full closed descendant group cannot permanently starve
        // the other category. Both charge attempted/reserved writes, including interruptions.
        if (foregroundFirst && foregroundReady) {
            final var remaining = 250
                    - foreground.maintain(currentRules, 250, foregroundExpiry).rewritten();
            if (taskReady && remaining > 0) {
                sessions.maintain(currentRules, 128, remaining, taskExpiry);
            }
        } else if (taskReady) {
            final var remaining =
                    250 - sessions.maintain(currentRules, 128, 250, taskExpiry).rewritten();
            if (foregroundReady && remaining > 0) {
                foreground.maintain(currentRules, remaining, foregroundExpiry);
            }
        } else if (foregroundReady) {
            foreground.maintain(currentRules, 250, foregroundExpiry);
        }
        if (taskReady || foregroundReady) {
            foregroundFirst = !foregroundFirst;
        }
        // Expiry gets the first pass; compression is representation-only and rechecks its own authority.
        final var compressTask = ready(taskCompression, now, changed, batchReady)
                && hasCandidates(before, "task-transcript-time", taskCompression);
        if (compressTask) {
            sessions.compressRetained(currentRules, taskCompression);
        }
        final var compressForeground = ready(foregroundCompression, now, changed, batchReady)
                && hasCandidates(before, "foreground", foregroundCompression);
        if (compressForeground) {
            foreground.compressRetained(currentRules, foregroundCompression);
        }
        return taskReady || foregroundReady || compressTask || compressForeground;
    }

    private boolean hasCandidates(
            final BestieJournal.Snapshot snapshot, final String kind, final BestieRetentionPass pass) {
        // A negative observation can skip the owner; a positive one grants no authority.
        if (snapshot.entries().stream()
                .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals(kind))) {
            return true;
        }
        pass.visited(0, 0);
        return false;
    }
}
