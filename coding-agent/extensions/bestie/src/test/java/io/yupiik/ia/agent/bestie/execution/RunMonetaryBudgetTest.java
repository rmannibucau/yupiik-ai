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
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunMonetaryBudgetTest {
    private static final Instant NOW = Instant.parse("2026-11-27T00:00:00Z");
    private static final String EXPIRY = "2026-12-01T00:00:00Z";

    @TempDir
    Path directory;

    @Test
    void reservationAndSettlementEnforceRunAndSharedDailyCeilings() {
        final var ledger = ledger(NOW);
        open(ledger, "a", 100, 120);
        open(ledger, "b", 100, 120);
        ledger.reserveRequest("reserve-a", "a", "one", 30, 10); // 80 micros.
        assertDenied(ledger, "a", 11, 0);
        assertDenied(ledger, "b", 21, 0);
        ledger.settleRequest("settle-a", "a", "one", 10, 5); // Trusted usage releases 50 micros.
        ledger.settleRequest("settle-a", "a", "one", 10, 5);
        ledger.reserveRequest("reserve-b", "b", "one", 40, 5); // Exactly 120 total.
        assertDenied(ledger, "a", 1, 0);
        assertEquals(1, ledger.state("a").requests().size());
    }

    @Test
    void uncertainMoneySurvivesRestartRolloverAndClockRollback() {
        final var ledger = ledger(NOW);
        open(ledger, "a", 200, 100);
        open(ledger, "b", 200, 100);
        ledger.reserveRequest("reserve-a", "a", "one", 40, 10);
        final var tomorrow = ledger(NOW.plusSeconds(86400));
        assertDenied(tomorrow, "b", 1, 0);
        tomorrow.settleRequest("settle-a", "a", "one", 40, 10);
        tomorrow.reserveRequest("reserve-b", "b", "one", 40, 10);
        final var rollback = ledger(NOW);
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> rollback.reserveRequest("rollback", "a", "two", 1, 0))
                        .code());
    }

    @Test
    void expiredQualificationAndUnpricedHistoryFailBeforeReservation() {
        final var ledger = ledger(NOW);
        open(ledger, "a", 100, 100);
        final var expired = ledger(Instant.parse(EXPIRY));
        assertEquals(
                "expired",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> expired.reserveRequest("expired", "a", "one", 1, 0))
                        .code());
        final var latePrice = new RunBudgetLedger.MonetaryLimits("USD", 100, 100, 2, EXPIRY, "qualified-route");
        ledger.open("open-old", "old", limits());
        ledger.beginInvocation("begin-old", "old");
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("unpriced", "old", "one", 1, 0))
                        .code());
        assertEquals(0, ledger.state("old").requests().size());
        ledger.pinMonetaryLimits("price-old", "old", latePrice);
        ledger.reserveRequest("priced", "old", "one", 1, 0);
    }

    @Test
    void historyCannotBeRetroactivelyRepricedAndPriceCannotBeWidened() {
        final var ledger = ledger(NOW);
        ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 100, Long.MAX_VALUE, Long.MAX_VALUE));
        ledger.open("open-old", "old", limits());
        ledger.beginInvocation("begin-old", "old");
        ledger.reserveRequest("reserve-old", "old", "one", 1, 1);
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.pinMonetaryLimits("price-old", "old", price(100, 100)))
                        .code());
        open(ledger, "a", 100, 100);
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> ledger.reserveRequest("new", "a", "one", 1, 1))
                        .code());
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.pinMonetaryLimits("widen", "a", price(101, 100)))
                        .code());
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.pinMonetaryLimits("widen-daily", "b", price(100, 101)))
                        .code());
    }

    @Test
    void dailyCashEditsKeepPinnedPricesAndPriorDebt() {
        final var ledger = ledger(NOW);
        open(ledger, "a", 200, 100);
        open(ledger, "b", 200, 100);
        ledger.reserveRequest("reserve-a", "a", "one", 30, 0); // 60 micros.
        ledger.reserveRequest("reserve-b", "b", "one", 10, 0); // 20 micros.
        ledger.settleRequest("settle-b", "b", "one", 5, 0); // 10 micros on the original day.
        ledger.configureDailyLimits("lower", current -> current, new RunBudgetLedger.DailyMoney("USD", 50));
        final var restarted = ledger(NOW);
        assertDenied(restarted, "b", 1, 0);
        assertThrows(
                BestieJournal.JournalException.class,
                () -> restarted.configureDailyLimits(
                        "currency", current -> current, new RunBudgetLedger.DailyMoney("EUR", 90)));

        final var tomorrow = ledger(NOW.plusSeconds(86400));
        assertDenied(tomorrow, "b", 1, 0); // Unsettled 60 micros still consumes the new day's allowance.
        tomorrow.configureDailyLimits("raise", current -> current, new RunBudgetLedger.DailyMoney("USD", 80));
        tomorrow.configureDailyLimits("lower", current -> current, new RunBudgetLedger.DailyMoney("USD", 50));
        tomorrow.configureDailyLimits("omitted", current -> current, null);
        assertDenied(tomorrow, "b", 11, 0);
        tomorrow.reserveRequest("after-raise", "b", "two", 10, 0);
        tomorrow.settleRequest("settle-a", "a", "one", 30, 0);
        tomorrow.reserveRequest("after-late-receipt", "b", "three", 30, 0);
    }

    @Test
    void overflowAndConcurrentReservationsNeverExceedTheCeiling() throws Exception {
        final var ledger = ledger(NOW);
        open(ledger, "a", 100, 100);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var futures = IntStream.range(0, 8)
                    .mapToObj(i -> executor.submit(() -> {
                        try {
                            ledger.reserveRequest("request-" + i, "a", "op-" + i, 10, 0);
                            return true;
                        } catch (final BestieJournal.JournalException failure) {
                            assertEquals("budget-exhausted", failure.code());
                            return false;
                        }
                    }))
                    .toList();
            int admitted = 0;
            for (final var future : futures) {
                if (future.get()) {
                    admitted++;
                }
            }
            assertEquals(5, admitted);
        }
        final var other = ledger(NOW);
        other.open("open-huge", "huge", new RunBudgetLedger.Limits(EXPIRY, 1, 2, Long.MAX_VALUE, Long.MAX_VALUE, 0));
        other.beginInvocation("begin-huge", "huge");
        other.pinMonetaryLimits("price-huge", "huge", price(Long.MAX_VALUE, 100));
        assertDenied(other, "huge", Long.MAX_VALUE, 0);
        assertEquals(0, other.state("huge").requests().size());
    }

    private RunBudgetLedger ledger(final Instant now) {
        return new RunBudgetLedger(new BestieJournal(directory.resolve("journal")), Clock.fixed(now, ZoneOffset.UTC));
    }

    private void open(final RunBudgetLedger ledger, final String id, final long run, final long daily) {
        ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 100, Long.MAX_VALUE, Long.MAX_VALUE));
        ledger.open("open-" + id, id, limits());
        ledger.beginInvocation("begin-" + id, id);
        ledger.pinMonetaryLimits("price-" + id, id, price(run, daily));
    }

    private RunBudgetLedger.MonetaryLimits price(final long run, final long daily) {
        return new RunBudgetLedger.MonetaryLimits("USD", run, daily, 2, EXPIRY, "qualified-route");
    }

    private RunBudgetLedger.Limits limits() {
        return new RunBudgetLedger.Limits(EXPIRY, 2, 100, Long.MAX_VALUE, Long.MAX_VALUE, 0);
    }

    private void assertDenied(final RunBudgetLedger ledger, final String run, final long input, final long output) {
        assertEquals(
                "budget-exhausted",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest(
                                        "denied-" + run + "-" + input + "-" + output, run, "denied", input, output))
                        .code());
    }
}
