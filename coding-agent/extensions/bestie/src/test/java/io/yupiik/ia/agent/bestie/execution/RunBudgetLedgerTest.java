/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;

import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RunBudgetLedgerTest {
    @TempDir
    Path directory;

    private final Instant now = Instant.parse("2026-11-26T23:59:30Z");

    @Test
    void estimatedTargetsKeepRequestSlotsAndSurviveRestartWithoutInventingUsage() {
        final var home = directory.resolve("estimated");
        final var clock = Clock.fixed(now, ZoneOffset.UTC);
        final var ledger = new RunBudgetLedger(new BestieJournal(home), clock);
        ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 2, Long.MAX_VALUE, Long.MAX_VALUE));
        final var limits = new RunBudgetLedger.Limits(now.plusSeconds(60).toString(), 2, 4, 10, 10, 1, false, true);
        ledger.open("open", "estimated", limits);
        ledger.beginInvocation("invocation", "estimated");
        assertThrows(
                BestieJournal.JournalException.class,
                () -> ledger.reserveRequest("invent", "estimated", "invented", 1, 0));
        ledger.reserveRequest("first", "estimated", "unknown", 0, 0);
        ledger.reserveRequest("second", "estimated", "observed", 0, 0);
        final var restored = new RunBudgetLedger(new BestieJournal(home), clock);
        assertEquals(limits, restored.open("open", "estimated", limits).limits());
        assertEquals(
                new RunBudgetLedger.Reservation(0, 0, false),
                restored.state("estimated").requests().get("unknown"));
        assertEquals(
                "daily-request-limit",
                assertThrows(
                                RunBudgetLedger.BudgetDenied.class,
                                () -> restored.reserveRequest("third", "estimated", "third", 0, 0))
                        .limit());
        restored.settleRequest("receipt", "estimated", "observed", 11, 2);
        assertFalse(restored.state("estimated").tokenBudgetRemaining());
        assertThrows(BestieJournal.JournalException.class, () -> restored.beginInvocation("next", "estimated"));
    }

    @Test
    void estimatedAccountingNeverBypassesNewOrExistingHardCeilings() {
        final var clock = Clock.fixed(now, ZoneOffset.UTC);
        final var ledger = new RunBudgetLedger(new BestieJournal(directory.resolve("estimated-policy")), clock);
        final var expires = now.plusSeconds(60).toString();
        final var estimated = new RunBudgetLedger.Limits(expires, 2, 4, 10, 10, 1, false, true);
        final var strict = new RunBudgetLedger.Limits(expires, 2, 4, 10, 10, 1);
        final var hardDaily = new RunBudgetLedger.DailyLimits("UTC", 10, 100, Long.MAX_VALUE);
        final var noTokenCeiling = new RunBudgetLedger.DailyLimits("UTC", 10, Long.MAX_VALUE, Long.MAX_VALUE);
        ledger.pinDailyLimits("daily", hardDaily);
        assertEquals(
                "unsupported-capability",
                assertThrows(BestieJournal.JournalException.class, () -> ledger.open("open", "estimated", estimated))
                        .code());
        ledger.configureDailyLimits("relax", old -> noTokenCeiling, null);
        ledger.open("open", "estimated", estimated);
        assertThrows(BestieJournal.JournalException.class, () -> ledger.open("switch", "estimated", strict));
        ledger.beginInvocation("invocation", "estimated");
        ledger.reserveRequest("first", "estimated", "first", 0, 0);
        ledger.configureDailyLimits("tighten", old -> hardDaily, null);
        assertEquals(
                "unsupported-capability",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("next", "estimated", "next", 0, 0))
                        .code());
        ledger.settleRequest("receipt", "estimated", "first", 8, 2);
        ledger.open("strict-open", "strict", strict);
        ledger.beginInvocation("strict-invoke", "strict");
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("strict-request", "strict", "strict", 1, 1))
                        .code());
        ledger.configureDailyLimits("cash", old -> noTokenCeiling, new RunBudgetLedger.DailyMoney("USD", 10));
        ledger.pinMonetaryLimits(
                "strict-price", "strict", new RunBudgetLedger.MonetaryLimits("USD", 10, 10, 1, expires, "qualified"));
        assertEquals(
                "unsupported-capability",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("next", "estimated", "next", 0, 0))
                        .code());
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("strict-request", "strict", "strict", 1, 1))
                        .code());
    }

    @Test
    void softObservationsSurviveReloadAndStopSubsequentWorkWithoutConsumingHardDailyBudgets() {
        final var home = directory.resolve("soft-state");
        final var clock = Clock.fixed(now, ZoneOffset.UTC);
        final var ledger = new RunBudgetLedger(new BestieJournal(home), clock);
        ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 3, 10, 10));
        final var hard = new RunBudgetLedger.Limits(now.plusSeconds(60).toString(), 1, 3, 10, 10, 1);
        ledger.open("hard-open", "hard", hard);
        ledger.pinMonetaryLimits(
                "money",
                "hard",
                new RunBudgetLedger.MonetaryLimits(
                        "USD", 20, 20, 1, now.plusSeconds(60).toString(), "qualified"));
        final var soft = new RunBudgetLedger.Limits(now.plusSeconds(60).toString(), 2, 4, 50001, 2001, 1, true);
        ledger.open("soft-open", "soft", soft);
        ledger.beginInvocation("soft-invoke", "soft");
        ledger.reserveRequest("soft-first", "soft", "first", 0, 0);
        ledger.settleRequest("observed", "soft", "first", 50000, 2000);
        final var reloaded = new RunBudgetLedger(new BestieJournal(home), clock);
        assertEquals(soft, reloaded.state("soft").limits());
        assertEquals(
                new RunBudgetLedger.Reservation(50000, 2000, true),
                reloaded.state("soft").requests().get("first"));
        reloaded.reserveToolCall("soft-tool", "soft");
        assertThrows(BestieJournal.JournalException.class, () -> reloaded.reserveToolCall("soft-tool-again", "soft"));
        reloaded.reserveRequest("soft-second", "soft", "second", 0, 0);
        // The authorized request finishes even though its receipt crosses both cumulative targets.
        reloaded.settleRequest("crossed", "soft", "second", 2, 2);
        final var crossed = new RunBudgetLedger(new BestieJournal(home), clock);
        assertEquals(
                new RunBudgetLedger.Reservation(2, 2, true),
                crossed.state("soft").requests().get("second"));
        assertEquals(
                "budget-exhausted",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> crossed.reserveRequest("soft-third", "soft", "third", 0, 0))
                        .code());
        assertEquals(
                "budget-exhausted",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> crossed.beginInvocation("soft-continue", "soft"))
                        .code());
        final var expired =
                new RunBudgetLedger(new BestieJournal(home), Clock.fixed(now.plusSeconds(61), ZoneOffset.UTC));
        assertEquals(
                "expired",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> expired.reserveRequest("expired", "soft", "late", 0, 0))
                        .code());
        reloaded.beginInvocation("hard-invoke", "hard");
        // Soft observations do not consume the daily hard token/money budget; their slots still count.
        reloaded.reserveRequest("hard-first", "hard", "first", 10, 10);
        assertThrows(
                BestieJournal.JournalException.class,
                () -> reloaded.reserveRequest("hard-second", "hard", "second", 0, 0));
        assertThrows(
                BestieJournal.JournalException.class,
                () -> reloaded.settleRequest("hard-over", "hard", "first", 11, 10));
        assertThrows(
                BestieJournal.JournalException.class, () -> reloaded.settleRequest("unknown", "soft", "unknown", 1, 1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eitherSoftTokenTargetStopsRequestsAndContinuationsAtEquality(final boolean inputTarget) {
        final var clock = Clock.fixed(now, ZoneOffset.UTC);
        final var home = directory.resolve("exact-target");
        final var ledger = new RunBudgetLedger(new BestieJournal(home), clock);
        ledger.open(
                "open", "soft", new RunBudgetLedger.Limits(now.plusSeconds(60).toString(), 3, 5, 100, 100, 1, true));
        ledger.beginInvocation("invoke", "soft");
        ledger.reserveRequest("first", "soft", "first", 0, 0);
        ledger.settleRequest("first-observed", "soft", "first", 40, 40);
        ledger.beginInvocation("continue", "soft");
        ledger.reserveRequest("second", "soft", "second", 0, 0);
        ledger.settleRequest("second-observed", "soft", "second", inputTarget ? 60 : 1, inputTarget ? 1 : 60);
        final var reloaded = new RunBudgetLedger(new BestieJournal(home), clock);
        assertFalse(reloaded.state("soft").tokenBudgetRemaining());
        final var limit = inputTarget ? "run-input-token-limit" : "run-output-token-limit";
        assertDenial(limit, 100L, 100L, null, () -> reloaded.reserveRequest("third", "soft", "third", 0, 0));
        assertDenial(limit, 100L, 100L, null, () -> reloaded.beginInvocation("continue-again", "soft"));
        assertEquals(2, reloaded.state("soft").requests().size());
        assertEquals(2, reloaded.state("soft").invocations());
    }

    @Test
    void overflowingObservedTotalsRetainReceiptsAndDenyFurtherRequests() {
        final var ledger = new RunBudgetLedger(
                new BestieJournal(directory.resolve("overflow-target")), Clock.fixed(now, ZoneOffset.UTC));
        ledger.open(
                "open",
                "soft",
                new RunBudgetLedger.Limits(
                        now.plusSeconds(60).toString(), 2, 4, Long.MAX_VALUE, Long.MAX_VALUE, 1, true));
        ledger.beginInvocation("invoke", "soft");
        ledger.reserveRequest("first", "soft", "first", 0, 0);
        ledger.settleRequest("first-observed", "soft", "first", Long.MAX_VALUE - 1, 0);
        ledger.reserveRequest("second", "soft", "second", 0, 0);
        ledger.settleRequest("second-observed", "soft", "second", 2, 0);
        assertEquals(
                new RunBudgetLedger.Reservation(2, 0, true),
                ledger.state("soft").requests().get("second"));
        assertFalse(ledger.state("soft").tokenBudgetRemaining());
        assertDenial(
                "run-input-token-limit",
                null,
                Long.MAX_VALUE,
                null,
                () -> ledger.reserveRequest("third", "soft", "third", 0, 0));
    }

    @Test
    void versionThreeAccountingDefaultsToHardCostEnforcement() throws Exception {
        final var journal = new BestieJournal(directory.resolve("legacy-state"));
        journal.commit("stored-reserve", 0, "run-budget", "stored", accountingBytes(3));
        final var ledger = new RunBudgetLedger(journal, Clock.fixed(now, ZoneOffset.UTC));
        assertFalse(ledger.state("stored").limits().costBudgetDisabled());
        assertThrows(BestieJournal.JournalException.class, () -> ledger.settleRequest("over", "stored", "op", 81, 40));
    }

    @Test
    void legacyHardOpenReceiptsRemainReplayable() throws Exception {
        final var journal = new BestieJournal(directory.resolve("legacy-open"));
        final var binding = "open|Limits[expiresAt=2026-12-01T00:00:00Z, maxInvocations=2, maxRequests=10, "
                + "maxInputTokens=1000, maxOutputTokens=500, maxToolCalls=10]";
        journal.commit("old-open", 0, "run-budget", "stored", accountingBytes(3, binding));
        final var ledger = new RunBudgetLedger(journal, Clock.fixed(now, ZoneOffset.UTC));
        final var original = ledger.state("stored");
        assertEquals(original, ledger.open("old-open", "stored", original.limits()));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 99})
    void unsupportedAccountingRequiresReconciliationForLoadAndReceiptBinding(final int version) throws Exception {
        assertAccountingRequiresReconciliation(accountingBytes(version));
        final var journal = new BestieJournal(directory.resolve("state"));
        final var before = journal.snapshot();
        final var ledger = new RunBudgetLedger(journal, Clock.fixed(now, ZoneOffset.UTC));
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("stored-reserve", "stored", "op", 79, 40))
                        .code());
        assertEquals(before, journal.snapshot());
        assertArrayEquals(
                accountingBytes(version),
                journal.readBlob(before.entries().getFirst().digests().getFirst()));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 3, 4, 5, -1})
    void truncatedVersionThreeRequiresReconciliationForLoadAndReceipt(final int length) throws Exception {
        final var bytes = accountingBytes(3);
        assertAccountingRequiresReconciliation(Arrays.copyOf(bytes, length < 0 ? bytes.length - 1 : length));
    }

    private void assertAccountingRequiresReconciliation(final byte[] bytes) {
        final var journal = new BestieJournal(directory.resolve("state"));
        journal.commit("stored-reserve", 0, "run-budget", "stored", bytes);
        final var before = journal.snapshot();
        final var ledger =
                new RunBudgetLedger(new BestieJournal(directory.resolve("state")), Clock.fixed(now, ZoneOffset.UTC));
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> ledger.state("stored"))
                        .code());
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("new-reserve", "stored", "other", 1, 1))
                        .code());
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("stored-reserve", "stored", "op", 80, 40))
                        .code());
        assertEquals(before, journal.snapshot());
        assertArrayEquals(
                bytes, journal.readBlob(before.entries().getFirst().digests().getFirst()));
    }

    private byte[] accountingBytes(final int version) throws Exception {
        return accountingBytes(version, "request|op|80|40");
    }

    private byte[] accountingBytes(final int version, final String binding) throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(bytes)) {
            output.writeInt(version);
            output.writeUTF(binding);
            output.writeUTF("stored");
            output.writeUTF("2026-12-01T00:00:00Z");
            output.writeInt(2);
            output.writeInt(10);
            output.writeLong(1000);
            output.writeLong(500);
            output.writeLong(10);
            output.writeInt(1);
            output.writeLong(0);
            output.writeInt(1);
            output.writeUTF("op");
            output.writeLong(80);
            output.writeLong(40);
            output.writeBoolean(false);
            if (version >= 2) {
                output.writeUTF("");
                output.writeUTF("");
            }
            if (version >= 3) {
                output.writeUTF(now.toString());
            }
        }
        return bytes.toByteArray();
    }

    @Test
    void dailyOverflowFailsClosedAcrossDifferentLogicalRuns() {
        final var ledger = dailyLedger(now, "UTC", Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
        ledger.open(
                "open-a",
                "a",
                new RunBudgetLedger.Limits("2026-12-01T00:00:00Z", 1, 1, Long.MAX_VALUE, Long.MAX_VALUE, 0));
        ledger.beginInvocation("begin-a", "a");
        ledger.reserveRequest("reserve-a", "a", "op", Long.MAX_VALUE, Long.MAX_VALUE);
        openDailyRun(ledger, "b");
        assertDenial(
                "daily-input-token-limit",
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                1L,
                () -> ledger.reserveRequest("reserve-b", "b", "op", 1, 0));
        assertDenial(
                "daily-output-token-limit",
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                1L,
                () -> ledger.reserveRequest("reserve-b", "b", "op", 0, 1));
        assertEquals(0, ledger.state("b").requests().size());
    }

    @Test
    void invalidDailyPoliciesAndCrossOperationIdentityReuseAreRejected() {
        final var ledger =
                new RunBudgetLedger(new BestieJournal(directory.resolve("state")), Clock.fixed(now, ZoneOffset.UTC));
        for (final var policy : List.of(
                new RunBudgetLedger.DailyLimits("Not/AZone", 1, 1, 1),
                new RunBudgetLedger.DailyLimits("UTC", -1, 1, 1),
                new RunBudgetLedger.DailyLimits("UTC", 1, -1, 1),
                new RunBudgetLedger.DailyLimits("UTC", 1, 1, -1))) {
            assertEquals(
                    "invalid-definition",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> ledger.pinDailyLimits("bad-policy", policy))
                            .code());
        }
        openDailyRun(ledger, "a");
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.pinDailyLimits("open-a", new RunBudgetLedger.DailyLimits("UTC", 1, 1, 1)))
                        .code());
        ledger.pinDailyLimits("zero", new RunBudgetLedger.DailyLimits("UTC", 0, 0, 0));
        assertDailyDenied(ledger, "a", 0, 0);
    }

    @Test
    void dailyBudgetIsSharedByRunsAndSettlementRetriesDoNotRefundTwice() {
        final var ledger = dailyLedger(now, "UTC", 3, 100, 50);
        openDailyRun(ledger, "a");
        openDailyRun(ledger, "b");
        ledger.reserveRequest("reserve-a", "a", "op", 80, 40);
        assertDenial(
                "daily-input-token-limit", 80L, 100L, 21L, () -> ledger.reserveRequest("reserve-b", "b", "op", 21, 0));
        assertDenial(
                "daily-output-token-limit", 40L, 50L, 11L, () -> ledger.reserveRequest("reserve-b", "b", "op", 0, 11));
        ledger.settleRequest("settle-a", "a", "op", 50, 20);
        ledger.reserveRequest("reserve-b", "b", "op", 50, 30);
        ledger.settleRequest("settle-a", "a", "op", 50, 20);
        ledger.settleRequest("settle-again", "a", "op", 50, 20);
        openDailyRun(ledger, "c");
        assertDailyDenied(ledger, "c", 1, 0);
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.settleRequest("rewrite", "a", "op", 49, 20))
                        .code());
        assertDailyDenied(ledger, "c", 1, 0);
        ledger.reserveRequest("reserve-c", "c", "op", 0, 0);
        openDailyRun(ledger, "d");
        assertDenial("daily-request-limit", 3L, 3L, 1L, () -> ledger.reserveRequest("reserve-d", "d", "op", 0, 0));
    }

    @Test
    void uncertainRequestsSurviveRestartExpiryAndRolloverUntilTrustedSettlement() {
        final var ledger = dailyLedger(now, "UTC", 1, 100, 50);
        ledger.open(
                "open-a", "a", new RunBudgetLedger.Limits(now.plusSeconds(10).toString(), 1, 1, 100, 50, 0));
        ledger.beginInvocation("begin-a", "a");
        ledger.reserveRequest("reserve-a", "a", "op", 80, 40);
        final var nextDay = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")), Clock.fixed(now.plusSeconds(86400), ZoneOffset.UTC));
        openDailyRun(nextDay, "b");
        assertDailyDenied(nextDay, "b", 0, 0);
        assertFalse(nextDay.state("a").requests().get("op").settled());
        nextDay.settleRequest("late-usage", "a", "op", 70, 30);
        nextDay.reserveRequest("reserve-b", "b", "op", 100, 50);
        nextDay.settleRequest("late-usage", "a", "op", 70, 30);
        openDailyRun(nextDay, "c");
        assertDailyDenied(nextDay, "c", 0, 0);
    }

    @Test
    void rolloverUsesPinnedTimezoneAndRollbackCannotReopenAnAllowance() {
        // Paris is already on November 27 while the clock's own zone is UTC.
        final var ledger = dailyLedger(now, "Europe/Paris", 1, 100, 50);
        openDailyRun(ledger, "a");
        ledger.reserveRequest("reserve-a", "a", "op", 100, 50);
        ledger.settleRequest("settle-a", "a", "op", 10, 5);
        final var afterUtcMidnight = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")),
                Clock.fixed(now.plusSeconds(60), ZoneOffset.ofHours(-8)));
        openDailyRun(afterUtcMidnight, "b");
        assertDailyDenied(afterUtcMidnight, "b", 0, 0);
        final var afterParisMidnight = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")),
                Clock.fixed(Instant.parse("2026-11-27T23:00:00Z"), ZoneOffset.UTC));
        afterParisMidnight.reserveRequest("reserve-b", "b", "op", 100, 50);
        afterParisMidnight.settleRequest("settle-b", "b", "op", 10, 5);
        // Even a rollback by several days keeps the latest successfully observed accounting day.
        final var rollback = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")), Clock.fixed(now.minusSeconds(86400), ZoneOffset.UTC));
        openDailyRun(rollback, "c");
        assertDailyDenied(rollback, "c", 0, 0);
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> rollback.pinDailyLimits(
                                        "change-zone", new RunBudgetLedger.DailyLimits("UTC", 1, 100, 50)))
                        .code());
    }

    @Test
    void dstOverlapDoesNotResetDailySpendingAndRolloverDoesNotResetLogicalRun() {
        final var before = Instant.parse("2026-10-25T00:30:00Z");
        final var ledger = dailyLedger(before, "Europe/Paris", 1, 100, 50);
        ledger.open("open-a", "a", new RunBudgetLedger.Limits("2026-10-28T00:00:00Z", 2, 1, 100, 50, 0));
        ledger.beginInvocation("begin-a", "a");
        ledger.reserveRequest("reserve-a", "a", "op", 100, 50);
        ledger.settleRequest("settle-a", "a", "op", 100, 50);
        final var overlap = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")),
                Clock.fixed(before.plusSeconds(3600), ZoneId.of("America/New_York")));
        openDailyRun(overlap, "b");
        assertDailyDenied(overlap, "b", 0, 0);
        final var tomorrow = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")), Clock.fixed(before.plusSeconds(86400), ZoneOffset.UTC));
        tomorrow.beginInvocation("continue-a", "a");
        assertDailyDenied(tomorrow, "a", 0, 0); // Cumulative request ceiling still applies.
        tomorrow.reserveRequest("reserve-b", "b", "op", 100, 50);
    }

    @Test
    void concurrentRunsCannotOverspendDailyAllowance() throws Exception {
        final var journal = new BestieJournal(directory.resolve("state"));
        final var clock = Clock.fixed(now, ZoneOffset.UTC);
        final var ledger = new RunBudgetLedger(journal, clock);
        ledger.pinDailyLimits("daily-policy", new RunBudgetLedger.DailyLimits("UTC", 5, 50, 25));
        for (int i = 0; i < 12; i++) {
            openDailyRun(ledger, "r" + i);
        }
        try (final var executor = Executors.newFixedThreadPool(4)) {
            final var operations = new ArrayList<Callable<Boolean>>();
            for (int i = 0; i < 12; i++) {
                final var runId = "r" + i;
                operations.add(() -> {
                    final var concurrent = new RunBudgetLedger(journal.newView(), clock);
                    try {
                        concurrent.reserveRequest("reserve-" + runId, runId, "op", 10, 5);
                        return true;
                    } catch (final RunBudgetLedger.BudgetDenied denied) {
                        assertEquals("budget-exhausted", denied.code());
                        assertEquals("daily-request-limit", denied.limit());
                        assertEquals(5L, denied.used());
                        assertEquals(5L, denied.cap());
                        assertEquals(1L, denied.requested());
                        return false;
                    }
                });
            }
            int accepted = 0;
            for (final var result : executor.invokeAll(operations)) {
                if (result.get()) {
                    accepted++;
                }
            }
            assertEquals(5, accepted);
        }
        long reservations = 0;
        for (int i = 0; i < 12; i++) {
            reservations += ledger.state("r" + i).requests().size();
        }
        assertEquals(5, reservations);
    }

    @Test
    void dailyCeilingEditsChargeHistoricalRequestsAndTokens() {
        final var ledger = dailyLedger(now, "UTC", 3, 100, 50);
        openDailyRun(ledger, "a");
        openDailyRun(ledger, "b");
        ledger.reserveRequest("reserve-a", "a", "op", 80, 40);
        ledger.configureDailyLimits("lower", current -> new RunBudgetLedger.DailyLimits("UTC", 1, 50, 20), null);
        final var restarted =
                new RunBudgetLedger(new BestieJournal(directory.resolve("state")), Clock.fixed(now, ZoneOffset.UTC));
        assertDailyDenied(restarted, "b", 0, 0);
        restarted.settleRequest("settle-a", "a", "op", 20, 10);
        assertDailyDenied(restarted, "b", 0, 0); // Settlement does not refund the request.
        restarted.configureDailyLimits("raise", current -> new RunBudgetLedger.DailyLimits("UTC", 2, 50, 20), null);
        assertDailyDenied(restarted, "b", 31, 0);
        assertDailyDenied(restarted, "b", 0, 11);
        restarted.reserveRequest("reserve-b", "b", "op", 30, 10);
    }

    @Test
    void enablingDailyPolicyCannotForgetExistingUndatedUsage() {
        final var ledger =
                new RunBudgetLedger(new BestieJournal(directory.resolve("state")), Clock.fixed(now, ZoneOffset.UTC));
        openDailyRun(ledger, "a");
        ledger.reserveRequest("reserve-a", "a", "op", 80, 40);
        ledger.settleRequest("settle-a", "a", "op", 80, 40);
        final var policy = new RunBudgetLedger.DailyLimits("UTC", 2, 100, 50);
        ledger.pinDailyLimits("pin", policy);
        ledger.pinDailyLimits("pin", policy);
        openDailyRun(ledger, "b");
        assertDailyDenied(ledger, "b", 21, 0);
        final var tomorrow = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")), Clock.fixed(now.plusSeconds(86400), ZoneOffset.UTC));
        assertDailyDenied(tomorrow, "b", 21, 0);
        tomorrow.reserveRequest("reserve-b", "b", "op", 20, 10);
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.pinDailyLimits("pin", new RunBudgetLedger.DailyLimits("UTC", 3, 100, 50)))
                        .code());
    }

    private RunBudgetLedger dailyLedger(
            final Instant instant, final String timezone, final long requests, final long input, final long output) {
        final var ledger = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")), Clock.fixed(instant, ZoneOffset.UTC));
        ledger.pinDailyLimits("daily-policy", new RunBudgetLedger.DailyLimits(timezone, requests, input, output));
        return ledger;
    }

    private void openDailyRun(final RunBudgetLedger ledger, final String runId) {
        ledger.open("open-" + runId, runId, new RunBudgetLedger.Limits("2026-12-01T00:00:00Z", 2, 10, 1000, 500, 10));
        ledger.beginInvocation("begin-" + runId, runId);
    }

    private void assertDailyDenied(
            final RunBudgetLedger ledger, final String runId, final long input, final long output) {
        assertEquals(
                "budget-exhausted",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("denied-" + runId, runId, "denied-op", input, output))
                        .code());
    }

    @Test
    void reservationsSurviveRestartContinuationAndMidnightWithoutRefundingUnknownUsage() {
        final var journal = new BestieJournal(directory.resolve("state"));
        final var ledger = new RunBudgetLedger(journal, Clock.fixed(now, ZoneOffset.UTC));
        final var limits = new RunBudgetLedger.Limits(now.plusSeconds(3600).toString(), 2, 2, 100, 50, 2);
        ledger.open("admit", "run1", limits);
        ledger.beginInvocation("invoke1", "run1");
        final var reserved = ledger.reserveRequest("reserve1", "run1", "provider1", 80, 40);
        assertFalse(reserved.requests().get("provider1").settled());
        assertEquals(reserved, ledger.reserveRequest("reserve1", "run1", "provider1", 80, 40));
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("reserve1", "run1", "provider1", 79, 40))
                        .code());
        assertEquals(
                "invalid-definition",
                assertThrows(BestieJournal.JournalException.class, () -> ledger.reserveToolCall("reserve1", "run1"))
                        .code());
        final var resumed = new RunBudgetLedger(
                new BestieJournal(directory.resolve("state")), Clock.fixed(now.plusSeconds(60), ZoneOffset.UTC));
        resumed.beginInvocation("invoke2", "run1");
        assertDenial(
                "run-input-token-limit",
                80L,
                100L,
                30L,
                () -> resumed.reserveRequest("reserve2", "run1", "provider2", 30, 20));
        assertDenial(
                "run-output-token-limit",
                40L,
                50L,
                20L,
                () -> resumed.reserveRequest("reserve2", "run1", "provider2", 20, 20));
        assertEquals(1, resumed.state("run1").requests().size());
        resumed.settleRequest("usage1", "run1", "provider1", 50, 20);
        resumed.reserveRequest("reserve2", "run1", "provider2", 50, 30);
        assertEquals(2, resumed.state("run1").requests().size());
        assertDenial(
                "run-request-limit", 2L, 2L, 1L, () -> resumed.reserveRequest("reserve3", "run1", "provider3", 0, 0));
        assertDenial("run-invocation-limit", 2L, 2L, 1L, () -> resumed.beginInvocation("invoke3", "run1"));
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> resumed.open(
                                        "readmit",
                                        "run1",
                                        new RunBudgetLedger.Limits(
                                                now.plusSeconds(7200).toString(), 3, 10, 1000, 500, 10)))
                        .code());
    }

    @Test
    void expiryPreventsNewWorkButStillAcceptsLateTrustedUsage() {
        final var journal = new BestieJournal(directory.resolve("state"));
        final var ledger = new RunBudgetLedger(journal, Clock.fixed(now, ZoneOffset.UTC));
        ledger.open("admit", "r", new RunBudgetLedger.Limits(now.plusSeconds(10).toString(), 1, 1, 10, 10, 1));
        ledger.beginInvocation("invoke", "r");
        ledger.reserveRequest("request", "r", "op", 10, 10);
        final var expired = new RunBudgetLedger(journal, Clock.fixed(now.plusSeconds(10), ZoneOffset.UTC));
        assertEquals(
                "expired",
                assertThrowsExactly(BestieJournal.JournalException.class, () -> expired.reserveToolCall("tool", "r"))
                        .code());
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> expired.settleRequest("usage", "r", "op", 11, 10))
                        .code());
        assertEquals(
                true,
                expired.settleRequest("usage", "r", "op", 5, 5)
                        .requests()
                        .get("op")
                        .settled());
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> expired.settleRequest("change", "r", "op", 4, 4))
                        .code());
    }

    @Test
    void concurrentDuplicateDispatchReservesOnlyOneSlot() throws Exception {
        final var journal = new BestieJournal(directory.resolve("state"));
        final var clock = Clock.fixed(now, ZoneOffset.UTC);
        final var ledger = new RunBudgetLedger(journal, clock);
        ledger.open("admit", "r", new RunBudgetLedger.Limits(now.plusSeconds(60).toString(), 1, 1, 10, 10, 1));
        try (final var executor = Executors.newFixedThreadPool(4)) {
            final var operations = new ArrayList<Callable<RunBudgetLedger.State>>();
            for (int i = 0; i < 16; i++) {
                operations.add(() -> new RunBudgetLedger(journal.newView(), clock).beginInvocation("same", "r"));
            }
            for (final var receipt : executor.invokeAll(operations)) {
                assertEquals(1, receipt.get().invocations());
            }
        }
        assertEquals(1, ledger.state("r").invocations());
        assertThrows(
                UnsupportedOperationException.class,
                () -> ledger.state("r").requests().clear());
        ledger.reserveToolCall("tool", "r");
        assertDenial("run-tool-call-limit", 1L, 1L, 1L, () -> ledger.reserveToolCall("tool2", "r"));
    }

    @Test
    void invalidDefinitionsAndLongOverflowCannotCreateAuthority() {
        final var ledger =
                new RunBudgetLedger(new BestieJournal(directory.resolve("state")), Clock.fixed(now, ZoneOffset.UTC));
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.open(
                                        "admit", "r", new RunBudgetLedger.Limits(now.toString(), 1, 1, 1, 1, 1)))
                        .code());
        ledger.open(
                "admit",
                "r",
                new RunBudgetLedger.Limits(now.plusSeconds(60).toString(), 1, 2, Long.MAX_VALUE, Long.MAX_VALUE, 1));
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> ledger.reserveRequest("request", "r", "op", 1, 1))
                        .code());
        ledger.beginInvocation("invoke", "r");
        ledger.reserveRequest("request", "r", "op", Long.MAX_VALUE, Long.MAX_VALUE);
        assertDenial(
                "run-input-token-limit",
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                1L,
                () -> ledger.reserveRequest("request2", "r", "op2", 1, 1));
    }

    @Test
    void moneyDenialsReflectPinnedPricesAndDoNotCommitTheAttempt() {
        final var journal = new BestieJournal(directory.resolve("state"));
        final var ledger = dailyLedger(now, "UTC", 10, 1000, 500);
        openDailyRun(ledger, "a");
        openDailyRun(ledger, "b");
        pinPrice(ledger, "a", 60, 100, 2);
        pinPrice(ledger, "b", 100, 100, 3);
        final var receipt = ledger.reserveRequest("reserve-a", "a", "op", 20, 10);
        final var before = journal.snapshot();
        assertDenial("run-money-limit", 60L, 60L, 2L, () -> ledger.reserveRequest("reserve-a-next", "a", "next", 0, 1));
        assertDenial("daily-money-limit", 60L, 100L, 42L, () -> ledger.reserveRequest("reserve-b", "b", "op", 0, 14));
        assertEquals(receipt, ledger.reserveRequest("reserve-a", "a", "op", 20, 10));
        assertEquals(before, journal.snapshot());
        ledger.settleRequest("settle-a", "a", "op", 19, 10);
        ledger.reserveRequest("reserve-b", "b", "op", 0, 14);
        assertDenial(
                "daily-money-limit", 100L, 100L, 3L, () -> ledger.reserveRequest("reserve-b-next", "b", "next", 1, 0));
    }

    @Test
    void unrepresentableRequestedMoneyStillDeniesWithKnownUsageAndCap() {
        final var ledger = dailyLedger(now, "UTC", 10, 1000, 500);
        openDailyRun(ledger, "a");
        pinPrice(ledger, "a", Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
        assertDenial(
                "run-money-limit", 0L, Long.MAX_VALUE, null, () -> ledger.reserveRequest("reserve-a", "a", "op", 1, 1));
    }

    private void pinPrice(
            final RunBudgetLedger ledger, final String run, final long runCap, final long dailyCap, final long rate) {
        ledger.pinMonetaryLimits(
                "price-" + run,
                run,
                new RunBudgetLedger.MonetaryLimits("USD", runCap, dailyCap, rate, "2026-12-01T00:00:00Z", "qualified"));
    }

    private void assertDenial(
            final String limit, final Long used, final long cap, final Long requested, final Executable attempt) {
        final var denied = assertThrows(RunBudgetLedger.BudgetDenied.class, attempt);
        assertEquals("budget-exhausted", denied.code());
        assertEquals(limit, denied.limit());
        assertEquals(used, denied.used());
        assertEquals(cap, denied.cap());
        assertEquals(requested, denied.requested());
    }
}
