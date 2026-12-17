/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static java.util.stream.Collectors.toSet;

import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Explicit controller-owned housekeeping; never starts a timer or infers safety holds from timestamps. */
public final class BestieRoutineMaintenance implements Runnable {
    private static final Duration INTERVAL = Duration.ofMinutes(1);
    private static final Duration RECONCILIATION_INTERVAL = Duration.ofHours(1);
    private final BestieJournal journal;
    private final ReportService reports;
    private final BestieRunRetention runs;
    private final BestieTaskSessionRetention sessions;
    private final BestieForegroundSessionRetention foreground;
    private final Clock clock;
    private final Supplier<RetentionRules> rules;
    private final ReentrantLock lock = new ReentrantLock();
    private Instant completed;
    private Instant deadline = Instant.MIN;
    private Instant sweepDue = Instant.MIN;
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

    @Override
    public void run() {
        lock.lock();
        try {
            final var now = clock.instant();
            if (now.isBefore(deadline) && now.isBefore(completed.plus(INTERVAL))) {
                // A wake during the write throttle must not be lost until the hourly check.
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
            if (!retrying && now.isBefore(sweepDue) && before.equals(swept) && age.equals(sweptAge)) {
                deadline = sweepDue;
                return;
            }
            sweepDue = now.plus(RECONCILIATION_INTERVAL);
            reports.retain();
            final var runResult = runs.maintain(currentRules, 128);
            var pending = runResult.heldRuns() >= 128;
            // These are the only candidate kinds for the two session sweepers. This fresh
            // observation can prove both sweeps empty, but never authorizes session work.
            // If either kind exists, keep the full owner checks and their own fresh views.
            if (journal.snapshot().entries().stream()
                    .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && (entry.kind().equals("task-transcript-time")
                                    || entry.kind().equals("foreground")))) {
                pending |= maintainSessions(currentRules);
                // Expiry gets the first pass; a retained transcript may then change representation.
                pending |= retry(sessions.compressRetained(currentRules, this::wakeBy), 250);
                pending |= retry(foreground.compressRetained(currentRules, this::wakeBy), 128);
            }
            // With an empty owner manifest every ordinary PUT remains protected. Storage owns
            // backup expiry metadata itself, including durable exclusions after clock rollback.
            // Never guess eligibility for sessions, knowledge, runs, or safety/accounting receipts.
            final var preparations = journal.maintainStorage(currentRules, now, 128);
            if (!preparations.blocked().isEmpty()) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Controlled preparation cleanup is held");
            }
            final var after = journal.snapshot();
            // A revision observed after the pass need not have been seen by every owner.
            // Treat our own writes the same way: there may be another bounded batch to drain.
            if (pending || !after.equals(before)) {
                wakeBy(now.plus(INTERVAL));
            }
            wakeBy(observeDeadline(after, currentRules, now));
            deadline = sweepDue;
            swept = before;
            sweptAge = age;
            completed = now;
            foregroundFirst = !foregroundFirst;
        } finally {
            lock.unlock();
        }
    }

    private Instant observeDeadline(
            final BestieJournal.Snapshot snapshot, final RetentionRules currentRules, final Instant now) {
        final var kinds = snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && !snapshot.exclusions().contains(entry.digests().getFirst()))
                .map(BestieJournal.Entry::kind)
                .collect(toSet());
        // Storage owns backup metadata and does not expose a wake deadline. Preserve its
        // former cadence while there is a live backup rather than guessing its expiry.
        final var fallback = kinds.contains("storage-backup") ? now.plus(INTERVAL) : Instant.MAX;
        final var hasReports = kinds.contains("report");
        final var hasRuns = kinds.contains("run-content") || kinds.contains("coordinator-retention-content");
        if (!hasReports && !hasRuns) {
            return fallback;
        }
        try {
            return journal.inspect(inspection -> {
                final var reportClaims = hasReports
                        ? reports.planRetention(inspection, now).claims().stream()
                        : Stream.<RetentionAccounting.Claim>empty();
                final var runClaims = hasRuns
                        ? runs.planRetention(inspection, currentRules, now).stream()
                        : Stream.<RetentionAccounting.Claim>empty();
                return Stream.concat(reportClaims, runClaims)
                        .filter(claim -> claim.expiresAt() != null)
                        .map(claim -> Instant.parse(claim.expiresAt()))
                        .filter(expiry -> expiry.isAfter(now))
                        .reduce(fallback, BestieRoutineMaintenance::earlier);
            });
        } catch (final BestieJournal.JournalException unavailable) {
            // The read-only hint is bounded independently of the authoritative sweep.
            return now.plus(INTERVAL);
        }
    }

    private void wakeBy(final Instant expiry) {
        sweepDue = earlier(sweepDue, expiry);
    }

    private static Instant earlier(final Instant first, final Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private boolean maintainSessions(final RetentionRules currentRules) {
        // Alternate priority so a full closed descendant group cannot permanently starve
        // the other category. Both charge attempted/reserved writes, including interruptions.
        if (foregroundFirst) {
            final var result = foreground.maintain(currentRules, 250);
            final var remaining = 250 - result.rewritten();
            return remaining == 0
                    || retry(sessions.maintain(currentRules, 128, remaining), remaining)
                    || retry(result, 250);
        } else {
            final var result = sessions.maintain(currentRules, 128, 250);
            final var remaining = 250 - result.rewritten();
            return remaining == 0
                    || retry(foreground.maintain(currentRules, remaining), remaining)
                    || retry(result, 250);
        }
    }

    private boolean retry(final BestieTaskSessionRetention.Result result, final int limit) {
        return result.examined() == 128 || result.rewritten() == limit || (result.held() > 0 && result.rewritten() > 0);
    }

    private boolean retry(final BestieForegroundSessionRetention.Result result, final int limit) {
        return result.examined() == limit
                || result.rewritten() == limit
                || result.held().containsKey("sweep-rewrite-capacity-held")
                || result.held().containsKey("controlled-representation-held");
    }
}
