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
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Explicit controller-owned housekeeping; never starts a timer or infers safety holds from timestamps. */
public final class BestieRoutineMaintenance implements Runnable {
    private static final Duration INTERVAL = Duration.ofMinutes(1);
    private final BestieJournal journal;
    private final ReportService reports;
    private final BestieRunRetention runs;
    private final BestieTaskSessionRetention sessions;
    private final BestieForegroundSessionRetention foreground;
    private final Clock clock;
    private final Supplier<RetentionRules> rules;
    private final ReentrantLock lock = new ReentrantLock();
    private Instant completed;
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
            return completed == null ? Instant.MIN : completed.plus(INTERVAL);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void run() {
        lock.lock();
        try {
            final var now = clock.instant();
            if (completed != null && now.isBefore(completed.plus(INTERVAL))) {
                return;
            }
            final var currentRules = Objects.requireNonNull(rules.get());
            reports.retain();
            runs.maintain(currentRules, 128);
            // These are the only candidate kinds for the two session sweepers. This fresh
            // observation can prove both sweeps empty, but never authorizes session work.
            // If either kind exists, keep the full owner checks and their own fresh views.
            if (journal.snapshot().entries().stream()
                    .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && (entry.kind().equals("task-transcript-time")
                                    || entry.kind().equals("foreground")))) {
                maintainSessions(currentRules);
                // Expiry gets the first pass; a retained transcript may then change representation.
                sessions.compressRetained(currentRules);
                foreground.compressRetained(currentRules);
            }
            // With an empty owner manifest every ordinary PUT remains protected. Storage owns
            // backup expiry metadata itself, including durable exclusions after clock rollback.
            // Never guess eligibility for sessions, knowledge, runs, or safety/accounting receipts.
            final var preparations = journal.maintainStorage(currentRules, now, 128);
            if (!preparations.blocked().isEmpty()) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Controlled preparation cleanup is held");
            }
            completed = now;
            foregroundFirst = !foregroundFirst;
        } finally {
            lock.unlock();
        }
    }

    private void maintainSessions(final RetentionRules currentRules) {
        // Alternate priority so a full closed descendant group cannot permanently starve
        // the other category. Both charge attempted/reserved writes, including interruptions.
        if (foregroundFirst) {
            final var remaining = 250 - foreground.maintain(currentRules, 250).rewritten();
            if (remaining > 0) {
                sessions.maintain(currentRules, 128, remaining);
            }
        } else {
            final var remaining =
                    250 - sessions.maintain(currentRules, 128, 250).rewritten();
            if (remaining > 0) {
                foreground.maintain(currentRules, remaining);
            }
        }
    }
}
