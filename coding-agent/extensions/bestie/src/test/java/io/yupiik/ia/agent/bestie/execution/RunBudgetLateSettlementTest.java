/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunBudgetLateSettlementTest {
    @TempDir
    Path root;

    @Test
    void lateReceiptAcrossPinnedTimezoneDayDoesNotMoveReservationOrRefundRequestCount() {
        try (final var support = new ArtifactTestSupport(root)) {
            final var start = Instant.parse("2026-11-28T04:59:00Z"); // Before midnight in New York.
            support.clock().set(start.toEpochMilli());
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("America/New_York", 1, 100, 20));
            reserve(ledger, "old", start.plusSeconds(30));
            support.clock().set(start.plusSeconds(120).toEpochMilli());
            ledger.settleRequest("late", "old", "old-operation", 10, 5);
            // A late receipt belongs to its original day, not the receipt's day.
            reserve(ledger, "new", start.plusSeconds(3600));
            assertEquals(1, ledger.state("old").requests().size());
            assertEquals(1, ledger.state("new").requests().size());
            assertThrows(RuntimeException.class, () -> ledger.reserveRequest("extra", "new", "extra-operation", 0, 0));
            assertThrows(
                    RuntimeException.class, () -> ledger.reserveRequest("expired", "old", "expired-operation", 0, 0));
            assertEquals(
                    new RunBudgetLedger.Reservation(10, 5, true),
                    ledger.state("old").requests().get("old-operation"));
        }
    }

    @Test
    void rollbackAndExhaustionStillPermitOnlyExactIdempotentSettlement() {
        try (final var support = new ArtifactTestSupport(root)) {
            final var start = Instant.parse("2026-11-28T12:00:00Z");
            support.clock().set(start.toEpochMilli());
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 1, 100, 20));
            reserve(ledger, "run", start.plusSeconds(30));
            support.clock().set(start.plusSeconds(60).toEpochMilli());
            ledger.settleRequest("receipt", "run", "run-operation", 10, 5);
            support.clock().set(start.minusSeconds(86400).toEpochMilli());
            ledger.settleRequest("duplicate", "run", "run-operation", 10, 5);
            assertThrows(RuntimeException.class, () -> ledger.settleRequest("rewrite", "run", "run-operation", 0, 0));
            ledger.open("other-open", "other", limits(start.plusSeconds(3600)));
            ledger.beginInvocation("other-invocation", "other");
            assertThrows(
                    RuntimeException.class,
                    () -> ledger.reserveRequest("other-request", "other", "other-operation", 1, 1));
            assertEquals(
                    new RunBudgetLedger.Reservation(10, 5, true),
                    ledger.state("run").requests().get("run-operation"));
            assertTrue(ledger.state("other").requests().isEmpty());
        }
    }

    @Test
    void expiredPartialMalformedAndUnknownReceiptsRetainMaximumDebtWithoutInventingReservations() {
        try (final var support = new ArtifactTestSupport(root)) {
            final var start = Instant.parse("2026-11-28T12:00:00Z");
            support.clock().set(start.toEpochMilli());
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            reserve(ledger, "run", start.plusSeconds(30));
            support.clock().set(start.plusSeconds(60).toEpochMilli());
            assertThrows(RuntimeException.class, () -> ledger.settleRequest("negative", "run", "run-operation", -1, 5));
            assertThrows(
                    RuntimeException.class, () -> ledger.settleRequest("overbound", "run", "run-operation", 101, 5));
            assertThrows(
                    RuntimeException.class, () -> ledger.settleRequest("unknown", "run", "unknown-operation", 0, 0));
            assertThrows(
                    RuntimeException.class, () -> ledger.settleRequest("transfer", "other", "run-operation", 0, 0));
            assertEquals(
                    new RunBudgetLedger.Reservation(100, 20, false),
                    ledger.state("run").requests().get("run-operation"));
            assertEquals(1, ledger.state("run").requests().size());
            assertNull(ledger.state("other"));
        }
    }

    private void reserve(final RunBudgetLedger ledger, final String run, final Instant expiry) {
        ledger.open(run + "-open", run, limits(expiry));
        ledger.beginInvocation(run + "-invocation", run);
        ledger.reserveRequest(run + "-request", run, run + "-operation", 100, 20);
    }

    private RunBudgetLedger.Limits limits(final Instant expiry) {
        return new RunBudgetLedger.Limits(expiry.toString(), 1, 1, 100, 20, 1);
    }
}
