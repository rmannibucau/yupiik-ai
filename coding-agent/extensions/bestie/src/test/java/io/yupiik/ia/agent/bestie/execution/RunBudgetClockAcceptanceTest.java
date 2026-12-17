/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunBudgetClockAcceptanceTest {
    @TempDir
    private Path root;

    @Test
    void settledDailyAllowanceRollsForwardButSameDayRollbackDeniesDispatch() {
        final var first = ledger("2026-11-28T12:00:00Z");
        first.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 2, 1000, 1000));
        openRun(first, "first");
        first.reserveRequest("first-request", "first", "request", 10, 10);
        first.settleRequest("first-receipt", "first", "request", 3, 2);

        final var tomorrow = ledger("2026-11-29T12:00:00Z");
        openRun(tomorrow, "tomorrow");
        tomorrow.reserveRequest("tomorrow-request", "tomorrow", "request", 10, 10);
        tomorrow.settleRequest("tomorrow-receipt", "tomorrow", "request", 3, 2);

        // The new day has one slot left. Moving back one second must deny dispatch, not exhaust it.
        final var rollback = ledger("2026-11-29T11:59:59Z");
        openRun(rollback, "rollback");
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> rollback.reserveRequest("rollback-request", "rollback", "request", 10, 10))
                        .code());
        assertTrue(rollback.state("rollback").requests().isEmpty());
        tomorrow.reserveRequest("rollback-request", "rollback", "request", 10, 10);
    }

    @Test
    void restartAndSameDayRollbackCannotResurrectExpiredPriceButCanSettleDebt() {
        final var ledger = ledger("2026-11-28T12:00:00Z");
        ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 1000));
        ledger.open("open", "run", new RunBudgetLedger.Limits("2099-01-01T00:00:00Z", 2, 10, 1000, 1000, 10));
        ledger.pinMonetaryLimits(
                "money",
                "run",
                new RunBudgetLedger.MonetaryLimits("USD", 1000, 1000, 2, "2026-11-28T13:00:00Z", "synthetic"));
        ledger.beginInvocation("invocation", "run");
        ledger.reserveRequest("first", "run", "first", 10, 10);
        // A later trusted accounting operation durably observes an instant after price expiry.
        ledger("2026-11-28T14:00:00Z").reserveToolCall("tool", "run");
        new BestieJournal(root).checkpoint();
        final var restarted = ledger("2026-11-28T12:30:00Z");
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> restarted.reserveRequest("rollback", "run", "second", 10, 10))
                        .code());
        restarted.settleRequest("settle", "run", "first", 3, 2);
        assertEquals(
                new RunBudgetLedger.Reservation(3, 2, true),
                restarted.state("run").requests().get("first"));
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger("2026-11-28T14:00:00Z").reserveRequest("expired", "run", "second", 10, 10))
                        .code());
        assertEquals(1, restarted.state("run").requests().size());
    }

    @Test
    void concurrentDuplicateSettlementsAcrossIndependentLedgersDoNotRefundTwice() throws Exception {
        final var ledger = ledger("2026-11-28T12:00:00Z");
        ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 1000));
        ledger.open("open", "run", new RunBudgetLedger.Limits("2099-01-01T00:00:00Z", 1, 10, 1000, 1000, 10));
        ledger.pinMonetaryLimits(
                "money",
                "run",
                new RunBudgetLedger.MonetaryLimits("USD", 50, 50, 2, "2099-01-01T00:00:00Z", "synthetic"));
        ledger.beginInvocation("invocation", "run");
        ledger.reserveRequest("first", "run", "first", 10, 10);
        final var start = new CountDownLatch(1);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var first = executor.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return ledger("2026-11-28T12:00:00Z").settleRequest("settle-a", "run", "first", 3, 2);
            });
            final var duplicate = executor.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return ledger("2026-11-28T12:00:00Z").settleRequest("settle-b", "run", "first", 3, 2);
            });
            start.countDown();
            assertEquals(first.get(5, TimeUnit.SECONDS), duplicate.get(5, TimeUnit.SECONDS));
        }
        // Exact remaining cash is 40 micros, not 70 from a repeated refund.
        ledger.reserveRequest("second", "run", "second", 10, 10);
        assertEquals(
                "budget-exhausted",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("third", "run", "third", 1, 0))
                        .code());
        assertEquals(
                new RunBudgetLedger.Reservation(3, 2, true),
                ledger.state("run").requests().get("first"));
    }

    private void openRun(final RunBudgetLedger ledger, final String run) {
        ledger.open("open-" + run, run, new RunBudgetLedger.Limits("2099-01-01T00:00:00Z", 1, 2, 100, 100, 0));
        ledger.beginInvocation("begin-" + run, run);
    }

    private RunBudgetLedger ledger(final String instant) {
        return new RunBudgetLedger(new BestieJournal(root), Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }
}
