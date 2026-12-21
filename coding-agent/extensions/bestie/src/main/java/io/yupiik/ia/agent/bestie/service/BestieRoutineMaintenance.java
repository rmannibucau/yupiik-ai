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
    private final BestieRetentionPass runPass = new BestieRetentionPass();
    private final BestieRetentionPass taskExpiry = new BestieRetentionPass();
    private final BestieRetentionPass foregroundExpiry = new BestieRetentionPass();
    private final BestieRetentionPass taskCompression = new BestieRetentionPass();
    private final BestieRetentionPass foregroundCompression = new BestieRetentionPass();
    private final List<BestieRetentionPass> passes =
            List.of(runPass, taskExpiry, foregroundExpiry, taskCompression, foregroundCompression);
    private Instant completed;
    private Instant deadline = Instant.MIN;
    private Instant heldUntil = Instant.MIN;
    private Instant storageDue = Instant.MIN;
    private Instant compactionDue = Instant.MIN;
    private Instant reportDue = Instant.MAX;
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
            if (hasCoordinatorHistory) {
                if (!now.isBefore(compactionDue)) {
                    compactHistory();
                }
            } else {
                compactionDue = Instant.MIN;
            }
            final var reportsReady = changed || !now.isBefore(reportDue);
            final var storageReady = changed || !now.isBefore(storageDue);
            final var batchReady = changed || !now.isBefore(batchDue);
            final var ownersReady = batchReady || passes.stream().anyMatch(pass -> !now.isBefore(pass.expiry()));
            if (reportsReady) {
                reports.retain();
                reportDue = hasLiveReport(before) ? observeReportDeadline(now) : Instant.MAX;
            }
            if (ownersReady) {
                if (ready(runPass, now, changed, batchReady)) {
                    runs.maintain(currentRules, 128, runPass);
                }
                maintainSessions(before, currentRules, now, changed, batchReady);
                if (passes.stream().anyMatch(BestieRetentionPass::pending)) {
                    batchDue = batchReady ? now.plus(INTERVAL) : earlier(batchDue, now.plus(INTERVAL));
                } else {
                    batchDue = Instant.MAX;
                }
            }
            if (storageReady) {
                sweepStorage(currentRules, now);
            }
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
                if (!journal.snapshot().equals(before)) {
                    next = earlier(next, now.plus(INTERVAL));
                }
                completed = now;
            }
            swept = before;
            sweptAge = age;
            deadline = next;
        } catch (final BestieJournal.JournalException failure) {
            if (maintenanceHold(failure)) {
                LOGGER.warning("RETENTION_HELD: routine maintenance deferred");
                // Force a new observation without busy-looping on a persistently damaged store.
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

    private void sweepStorage(final RetentionRules currentRules, final Instant now) {
        try {
            // Unjournaled preparations still need periodic reconciliation.
            final var storage = journal.sweepStorage(currentRules, now, 128);
            if (storage.preparations().blocked().isEmpty()) {
                storageDue = earlier(storage.nextBackupExpiry(), now.plus(PREPARATION_INTERVAL));
                return;
            }
        } catch (final BestieJournal.JournalException held) {
            if (!maintenanceHold(held)) {
                throw held;
            }
        }
        LOGGER.warning("STORAGE_RETENTION_HELD: physical cleanup deferred");
        storageDue = now.plus(INTERVAL);
    }

    private boolean maintenanceHold(final BestieJournal.JournalException failure) {
        return "not-ready".equals(failure.code()) || "reconciliation-required".equals(failure.code());
    }

    private void compactHistory() {
        final long reclaimed;
        try {
            reclaimed = journal.compactCoordinatorHistory(COMPACTION_BATCH);
        } catch (final BestieJournal.JournalException held) {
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
                    .filter(expiry -> expiry.isAfter(now))
                    .reduce(Instant.MAX, BestieRoutineMaintenance::earlier));
        } catch (final BestieJournal.JournalException unavailable) {
            // The read-only hint is bounded independently of the authoritative sweep.
            return now.plus(INTERVAL);
        }
    }

    private boolean hasLiveReport(final BestieJournal.Snapshot snapshot) {
        return snapshot.entries().stream()
                .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("report")
                        && !snapshot.exclusions().contains(entry.digests().getFirst()));
    }

    private boolean hasCoordinatorHistory(final BestieJournal.Snapshot snapshot) {
        return snapshot.entries().stream()
                .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && "coordinator".equals(entry.kind())
                        && "runtime".equals(entry.entityId())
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

    private void maintainSessions(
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
        if (ready(taskCompression, now, changed, batchReady)
                && hasCandidates(before, "task-transcript-time", taskCompression)) {
            sessions.compressRetained(currentRules, taskCompression);
        }
        if (ready(foregroundCompression, now, changed, batchReady)
                && hasCandidates(before, "foreground", foregroundCompression)) {
            foreground.compressRetained(currentRules, foregroundCompression);
        }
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
