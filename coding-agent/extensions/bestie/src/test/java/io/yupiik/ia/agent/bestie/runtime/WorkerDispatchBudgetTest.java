/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.llm.client.model.Usage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WorkerDispatchBudgetTest {
    private final ProviderConfiguration provider = new ProviderConfiguration(
            "p",
            "https://example.invalid/v1/chat/completions",
            "secret",
            "m",
            ApiFlavor.COMPLETIONS,
            32000,
            1024,
            "",
            null,
            List.of(),
            1,
            1,
            "",
            Map.of(),
            Map.of(),
            "",
            null,
            null,
            null,
            null,
            null);
    private final WorkerSessionPin pin = new WorkerSessionPin(
            "p",
            "m",
            provider.baseUrl(),
            "digest",
            "digest",
            "pinned system",
            "pinned profile",
            "/task",
            "/workspace",
            null,
            List.of(),
            List.of(),
            List.of(),
            32000,
            1024,
            false);

    @Test
    void explicitCompactionAndPrimaryHaveSeparateExactRoutesButShareAccounting() {
        final var multi = new WorkerSessionPin(
                "p",
                "m",
                provider.baseUrl(),
                "digest",
                "digest",
                "system",
                "profile",
                "/task",
                "/workspace",
                null,
                List.of(),
                List.of(),
                List.of(),
                32000,
                1024,
                false,
                List.of(),
                null,
                true,
                null,
                "small");
        final var accounting = new Receipts();
        final var primary = new WorkerDispatchBudget(provider, multi, accounting);
        final var authorized = new AtomicBoolean(true);
        final var compact = new WorkerDispatchBudget(
                provider,
                multi,
                accounting,
                () -> {
                    if (!authorized.get()) {
                        throw new IllegalStateException("Disclosure revoked");
                    }
                },
                null,
                true);
        final var flavor = ApiFlavor.COMPLETIONS;
        assertThrows(IllegalStateException.class, () -> reserve(primary, request("small", 128), provider, flavor));
        assertThrows(IllegalStateException.class, () -> reserve(compact, request("m", 128), provider, flavor));
        assertTrue(accounting.events.isEmpty());
        reserve(primary, request("m", 128), provider, flavor);
        reserve(compact, request("small", 128), provider, flavor);
        authorized.set(false);
        assertThrows(IllegalStateException.class, () -> reserve(compact, request("small", 128), provider, flavor));
        assertEquals(List.of("reserve:0:0", "reserve:0:0"), accounting.events);
    }

    @Test
    void estimatedModeUsesRequestSlotsAndObservationsWithoutAQualification() {
        final var accounting = new Receipts();
        final var budget = new WorkerDispatchBudget(provider, pin, accounting, () -> {}, null, false, true);
        final var flavor = ApiFlavor.COMPLETIONS;
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("other", 8), provider, flavor));
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("m", 1025), provider, flavor));
        assertTrue(accounting.events.isEmpty());
        final var id = reserve(budget, request("m", 8), provider, flavor);
        budget.settle(id, new Usage(1L, 1L, 2L));
        assertEquals(List.of("reserve:0:0"), accounting.events);
        budget.observeUsage(id, new Usage(42L, 20L, 62L));
        assertEquals(List.of("reserve:0:0", "observe:r1:42:20"), accounting.events);
    }

    @Test
    void hardAccountingUsesSharedDialectAndIgnoresSoftObservations() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        assertFalse(pin.costBudgetDisabled());
        assertTrue(budget.sharedDialect());
        budget.observeUsage("unreserved", new Usage(1L, 1L, 2L));
        assertTrue(accounting.events.isEmpty());
    }

    @Test
    void softCodexUsesConfiguredDialectAndRecordsUsageWithoutQualification() {
        final var codex = new ProviderConfiguration(
                "p",
                "https://chatgpt.com/backend-api/codex",
                "secret",
                "m",
                ApiFlavor.CODEX,
                32000,
                1024,
                "",
                null,
                List.of(),
                1,
                1,
                "",
                Map.of(),
                Map.of(),
                "",
                null,
                null,
                null,
                null,
                null);
        final var softPin = new WorkerSessionPin(
                "p",
                "m",
                codex.baseUrl(),
                "digest",
                "digest",
                "system",
                "profile",
                "/task",
                "/workspace",
                null,
                List.of(),
                List.of(),
                List.of(),
                32000,
                1024,
                false,
                List.of(),
                null,
                true);
        final var accounting = new Receipts();
        final var budget = new WorkerDispatchBudget(codex, softPin, accounting);
        assertTrue(budget.sharedDialect());
        assertEquals(16L * 1024 * 1024, budget.inputLimit());
        assertThrows(
                IllegalStateException.class, () -> reserve(budget, request("m", 128), codex, ApiFlavor.COMPLETIONS));
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("other", 128), codex, ApiFlavor.CODEX));
        assertTrue(accounting.events.isEmpty());
        final var first = reserve(budget, request("m", 128), codex, ApiFlavor.CODEX);
        final var second = reserve(budget, request("m", 128), codex, ApiFlavor.CODEX);
        assertEquals(List.of("reserve:0:0", "reserve:0:0"), accounting.events);
        // Missing usage never becomes a zero-token monetary receipt or blocks later request slots.
        assertTrue(budget.resolved());
        budget.revoke();
        budget.observeUsage(second, new Usage(40000L, 2000L, 42000L));
        assertEquals("observe:r2:40000:2000", accounting.events.getLast());
        assertThrows(IllegalStateException.class, () -> budget.observeUsage(second, new Usage(1L, 1L, 2L)));
        assertThrows(IllegalStateException.class, () -> budget.observeUsage(first, new Usage(-1L, 1L, 0L)));
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("m", 128), codex, ApiFlavor.CODEX));
    }

    @Test
    void revokedKnowledgePreventsDispatchWithoutPreventingSettlementOfExistingDebt() {
        final var accounting = new Receipts();
        final var permitted = new AtomicBoolean(true);
        final var budget = new WorkerDispatchBudget(
                provider,
                pin,
                accounting,
                () -> {
                    if (!permitted.get()) {
                        throw new SecurityException("Knowledge revoked");
                    }
                },
                syntheticQualification());
        final var operation = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        permitted.set(false);
        assertThrows(
                SecurityException.class, () -> reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS));
        assertThrows(SecurityException.class, budget::tool);
        assertEquals(List.of("reserve:32000:128"), accounting.events);
        assertFalse(budget.resolved());
        budget.settle(operation, new Usage(1L, 1L, 2L));
        assertTrue(budget.resolved());
        assertEquals(List.of("reserve:32000:128", "settle:r1:1:1"), accounting.events);
    }

    @Test
    void everyRetryHasItsOwnReservationAndOnlyCompleteUsageSettlesIt() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        final var first = reserve(budget, request("m", 1024), provider, ApiFlavor.COMPLETIONS);
        final var second = reserve(budget, request("m", 1024), provider, ApiFlavor.COMPLETIONS);
        assertEquals(List.of("reserve:32000:1024", "reserve:32000:1024"), accounting.events);
        assertFalse(budget.resolved());
        budget.settle(second, new Usage(100L, 50L, 150L));
        assertEquals("settle:r2:100:50", accounting.events.getLast());
        assertFalse(budget.resolved(), "failed first transmission must retain its full reservation");
        budget.settle(first, new Usage(80L, 40L, 120L));
        assertTrue(budget.resolved());
        assertThrows(IllegalStateException.class, () -> budget.settle(first, new Usage(80L, 40L, 120L)));
    }

    @Test
    void missingNegativeInconsistentAndOverBoundReceiptsRetainReservation() {
        for (final var usage : List.of(
                new Usage(null, 0L, 0L),
                new Usage(0L, null, 0L),
                new Usage(0L, 0L, null),
                new Usage(-1L, 1L, 0L),
                new Usage(1L, 1L, 1L),
                new Usage(32001L, 1L, 32002L),
                new Usage(1L, 1025L, 1026L),
                new Usage(1L, 1L, Long.MIN_VALUE),
                new Usage(1L, 1L, 2L, 1L, null, null, null),
                new Usage(1L, 1L, 2L, null, 1L, null, null),
                new Usage(1L, 1L, 2L, null, null, 1L, null),
                new Usage(1L, 1L, 2L, -1L, null, null, null),
                new Usage(1L, 1L, 2L, null, -1L, null, null),
                new Usage(1L, 1L, 2L, null, null, -1L, null),
                new Usage(1L, 1L, 2L, null, null, null, null, -1L),
                new Usage(1L, 1L, 2L, null, null, null, null, 32001L))) {
            final var accounting = new Receipts();
            final var budget = qualifiedBudget(accounting);
            final var operation = reserve(budget, request("m", 1024), provider, ApiFlavor.COMPLETIONS);
            assertThrows(IllegalStateException.class, () -> budget.settle(operation, usage));
            assertFalse(budget.resolved());
            assertEquals(1, accounting.events.size());
        }
    }

    @Test
    void aggregateQualificationChargesAllInputAndInclusiveOutputWithoutDoubleCounting() {
        final var accounting = new Receipts();
        final var budget = new WorkerDispatchBudget(
                provider,
                pin,
                accounting,
                () -> {},
                (p, r, a, body) -> bounds(100, 128, WorkerRouteQualification.Settlement.COMPLETE_AGGREGATE_TOTAL));
        final var included = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        final var additive = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        final var invalid = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        budget.settleDetailedUsage(included, new Usage(20L, 10L, 30L, 5L, 3L, 4L, null));
        budget.settleDetailedUsage(additive, new Usage(20L, 10L, 30L, 5L, 3L, 4L, null, 28L));
        assertThrows(
                IllegalStateException.class,
                () -> budget.settleDetailedUsage(invalid, new Usage(20L, 10L, 30L, 5L, 3L, 4L, null, 27L)));
        assertThrows(
                IllegalStateException.class,
                () -> budget.settleDetailedUsage(invalid, new Usage(20L, 10L, 30L, 5L, 3L, 11L, null, 28L)));
        assertEquals(
                List.of("reserve:100:128", "reserve:100:128", "reserve:100:128", "settle:r1:20:10", "settle:r2:28:10"),
                accounting.events);
        assertFalse(budget.resolved());
    }

    @Test
    void plainQualificationDoesNotRefundDetailedUsage() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        final var operation = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        budget.settleDetailedUsage(operation, new Usage(20L, 10L, 30L, 5L, 3L, 4L, null));
        assertEquals(List.of("reserve:32000:128"), accounting.events);
        assertFalse(budget.resolved());
    }

    @Test
    void smallerOutputCapIsReservedAndEnforcedPerAttempt() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        final var smaller = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        final var larger = reserve(budget, request("m", 512), provider, ApiFlavor.COMPLETIONS);
        assertEquals(List.of("reserve:32000:128", "reserve:32000:512"), accounting.events);
        assertThrows(IllegalStateException.class, () -> budget.settle(smaller, new Usage(1L, 129L, 130L)));
        assertFalse(budget.resolved());
        assertEquals(2, accounting.events.size());
        budget.settle(larger, new Usage(1L, 512L, 513L));
        assertFalse(budget.resolved());
        budget.settle(smaller, new Usage(1L, 128L, 129L, 0L, 0L, 0L, null));
        assertEquals("settle:r1:1:128", accounting.events.getLast());
        assertTrue(budget.resolved());
    }

    @Test
    void nullStreamIsNonStreamingAndTrueIsRejected() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        assertThrows(
                IllegalStateException.class,
                () -> reserve(budget, request("m", 128, true), provider, ApiFlavor.COMPLETIONS));
        assertTrue(accounting.events.isEmpty());
        reserve(budget, request("m", 128, null), provider, ApiFlavor.COMPLETIONS);
        assertEquals(List.of("reserve:32000:128"), accounting.events);
    }

    @Test
    void accountingFailureAndMissingUsageKeepReceiptPending() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        final var operation = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        assertThrows(IllegalStateException.class, () -> budget.settle(operation, null));
        assertFalse(budget.resolved());
        assertEquals(0, accounting.settlementCalls.get());
        accounting.beforeSettlement = () -> {
            throw new IllegalStateException("accounting unavailable");
        };
        assertThrows(IllegalStateException.class, () -> budget.settle(operation, new Usage(1L, 1L, 2L)));
        assertFalse(budget.resolved());
        assertEquals(List.of("reserve:32000:128"), accounting.events);
        accounting.beforeSettlement = () -> {};
        budget.settle(operation, new Usage(1L, 1L, 2L));
        assertTrue(budget.resolved());
        assertEquals("settle:r1:1:1", accounting.events.getLast());
    }

    @Test
    void concurrentDuplicateSettlementCallsAccountingOnlyOnce() throws Exception {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        final var operation = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var duplicateStarted = new CountDownLatch(1);
        accounting.beforeSettlement = () -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out awaiting settlement release");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        };
        try (final var executor = Executors.newFixedThreadPool(2)) {
            try {
                final var first = executor.submit(() -> budget.settle(operation, new Usage(1L, 1L, 2L)));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                final var duplicate = executor.submit(() -> {
                    duplicateStarted.countDown();
                    assertThrows(IllegalStateException.class, () -> budget.settle(operation, new Usage(1L, 1L, 2L)));
                });
                assertTrue(duplicateStarted.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> duplicate.get(200, TimeUnit.MILLISECONDS));
                assertFalse(budget.resolved());
                release.countDown();
                first.get(5, TimeUnit.SECONDS);
                duplicate.get(5, TimeUnit.SECONDS);
                assertEquals(1, accounting.settlementCalls.get());
                assertEquals(List.of("reserve:32000:128", "settle:r1:1:1"), accounting.events);
                assertTrue(budget.resolved());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void unpinnedRoutesAndUnenforcedOutputBoundsAreRefusedBeforeReservation() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        assertThrows(
                IllegalStateException.class,
                () -> reserve(budget, request("other", 1024), provider, ApiFlavor.COMPLETIONS));
        assertThrows(
                IllegalStateException.class,
                () -> reserve(budget, request("m", 2048), provider, ApiFlavor.COMPLETIONS));
        for (final Integer output : new Integer[] {null, 0, -1}) {
            assertThrows(
                    IllegalStateException.class,
                    () -> reserve(budget, request("m", output), provider, ApiFlavor.COMPLETIONS));
        }
        assertThrows(
                IllegalStateException.class, () -> reserve(budget, request("m", 1024), provider, ApiFlavor.RESPONSES));
        assertTrue(accounting.events.isEmpty());
    }

    @Test
    void toolsAreChargedBeforePolicyAndNoNewGrantSurvivesRevocation() {
        final var accounting = new Receipts();
        final var budget = qualifiedBudget(accounting);
        budget.tool();
        assertEquals(List.of("tool"), accounting.events);
        budget.revoke();
        assertThrows(IllegalStateException.class, budget::tool);
        assertThrows(
                IllegalStateException.class,
                () -> reserve(budget, request("m", 1024), provider, ApiFlavor.COMPLETIONS));
        assertEquals(List.of("tool"), accounting.events);
    }

    @Test
    void leaseLossAfterReservationCannotTransmitOrReleaseTheReservation() {
        final var accounting = new Receipts();
        accounting.cancelOnReserve = true;
        final var budget = qualifiedBudget(accounting);
        assertThrows(
                IllegalStateException.class,
                () -> reserve(budget, request("m", 1024), provider, ApiFlavor.COMPLETIONS));
        assertFalse(budget.resolved());
    }

    @Test
    void invalidQualificationBoundsAreNotEvidence() {
        for (final var evidence : new String[] {null, "", " "}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new WorkerRouteQualification.Bounds(
                            evidence, 10, 128, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> bounds(-1, 128, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL));
        assertThrows(
                IllegalArgumentException.class,
                () -> bounds(10, -1, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL));
        assertThrows(IllegalArgumentException.class, () -> bounds(10, 128, null));
    }

    @Test
    void legacyConstructorsAndMissingWireCannotAuthorizeDispatch() {
        final var accounting = new Receipts();
        final var unqualified = new WorkerDispatchBudget(provider, pin, accounting);
        assertThrows(
                IllegalStateException.class,
                () -> reserve(unqualified, request("m", 128), provider, ApiFlavor.COMPLETIONS));
        final var authorized = new WorkerDispatchBudget(provider, pin, accounting, () -> {});
        assertThrows(
                IllegalStateException.class,
                () -> reserve(authorized, request("m", 128), provider, ApiFlavor.COMPLETIONS));
        final var qualified = qualifiedBudget(accounting);
        assertThrows(
                IllegalStateException.class,
                () -> qualified.reserve(request("m", 128), provider, ApiFlavor.COMPLETIONS));
        assertThrows(
                IllegalStateException.class,
                () -> qualified.reserveWire(request("m", 128), provider, ApiFlavor.COMPLETIONS, null));
        assertThrows(
                IllegalStateException.class,
                () -> qualified.reserveWire(request("m", 128), provider, ApiFlavor.COMPLETIONS, new byte[0]));
        assertThrows(
                IllegalStateException.class,
                () -> qualified.reserveWire(request("m", 128), provider, ApiFlavor.COMPLETIONS, new byte[32001]));
        assertTrue(accounting.events.isEmpty());
    }

    @Test
    void exactBodyAndPinnedRouteReachQualifierBeforeAccountingAndMutationIsDetached() {
        final var accounting = new Receipts();
        final byte[] body = {1, 0, -1, 10};
        final var attempt = request("m", 128);
        final var budget = new WorkerDispatchBudget(provider, pin, accounting, () -> {}, (actual, req, api, wire) -> {
            assertEquals(provider, actual);
            assertEquals(attempt, req);
            assertEquals(ApiFlavor.COMPLETIONS, api);
            assertArrayEquals(body, wire);
            assertTrue(accounting.events.isEmpty());
            wire[0] = 42;
            return bounds(37, 80, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
        });
        final var operation = budget.reserveWire(attempt, provider, ApiFlavor.COMPLETIONS, body);
        assertArrayEquals(new byte[] {1, 0, -1, 10}, body);
        assertEquals(List.of("reserve:37:80"), accounting.events);
        assertThrows(IllegalStateException.class, () -> budget.settle(operation, new Usage(38L, 1L, 39L)));
        assertThrows(IllegalStateException.class, () -> budget.settle(operation, new Usage(1L, 81L, 82L)));
        assertThrows(
                IllegalStateException.class,
                () -> budget.settle(operation, new Usage(10L, 20L, 30L, 0L, 0L, 0L, null, 11L)));
        assertEquals(List.of("reserve:37:80"), accounting.events);
        budget.revoke();
        budget.settle(operation, new Usage(10L, 20L, 30L));
        assertEquals("settle:r1:10:20", accounting.events.getLast());
        assertTrue(budget.resolved(), "late qualified settlement survives revocation");
    }

    @Test
    void unqualifiedOrOverBudgetWireIsDeniedWithoutReservation() {
        for (final var result : List.of(
                bounds(32001, 128, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL),
                bounds(10, 129, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL),
                bounds(10, 1025, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL))) {
            final var accounting = new Receipts();
            final var budget = new WorkerDispatchBudget(provider, pin, accounting, () -> {}, (p, r, a, b) -> result);
            assertThrows(
                    IllegalStateException.class,
                    () -> reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS));
            assertTrue(accounting.events.isEmpty());
            assertTrue(budget.resolved());
        }
        for (final WorkerRouteQualification qualifier :
                List.<WorkerRouteQualification>of((p, r, a, b) -> null, (p, r, a, b) -> {
                    throw new IllegalStateException("No independent evidence for these bytes");
                })) {
            final var accounting = new Receipts();
            final var budget = new WorkerDispatchBudget(provider, pin, accounting, () -> {}, qualifier);
            assertThrows(
                    IllegalStateException.class,
                    () -> reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS));
            assertTrue(accounting.events.isEmpty());
        }
    }

    @Test
    void qualifierMayDenyChangedBodyAndCannotBypassRevocationBeforeAccounting() {
        final var accounting = new Receipts();
        final var budget = new WorkerDispatchBudget(provider, pin, accounting, () -> {}, (p, r, a, body) -> {
            if (!Arrays.equals(new byte[] {1}, body)) {
                throw new IllegalStateException("Unqualified bytes");
            }
            accounting.cancelled = true;
            return bounds(10, 128, WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
        });
        assertThrows(
                IllegalStateException.class,
                () -> budget.reserveWire(request("m", 128), provider, ApiFlavor.COMPLETIONS, new byte[] {2}));
        assertThrows(
                IllegalStateException.class,
                () -> budget.reserveWire(request("m", 128), provider, ApiFlavor.COMPLETIONS, new byte[] {1}));
        assertTrue(accounting.events.isEmpty());
    }

    @Test
    void settlementQualificationBelongsToEachAttemptNotLatestRouteResult() {
        final var accounting = new Receipts();
        final var calls = new AtomicInteger();
        final var budget = new WorkerDispatchBudget(
                provider,
                pin,
                accounting,
                () -> {},
                (p, r, a, body) -> bounds(
                        100,
                        128,
                        calls.incrementAndGet() == 1
                                ? WorkerRouteQualification.Settlement.RETAIN_MAXIMUM_DEBT
                                : WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL));
        final var retained = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        final var refundable = reserve(budget, request("m", 128), provider, ApiFlavor.COMPLETIONS);
        budget.revoke();
        budget.settle(refundable, new Usage(1L, 1L, 2L));
        assertThrows(IllegalStateException.class, () -> budget.settle(retained, new Usage(1L, 1L, 2L)));
        assertFalse(budget.resolved());
        assertEquals(List.of("reserve:100:128", "reserve:100:128", "settle:r2:1:1"), accounting.events);
    }

    @Test
    void changedEndpointOrBillingHeadersAreRejectedBeforeQualificationOrAccounting() {
        final var accounting = new Receipts();
        final var budget = new WorkerDispatchBudget(provider, pin, accounting, () -> {}, (p, r, a, b) -> {
            fail("An unpinned route must not reach qualification");
            return null;
        });
        for (int variant = 0; variant < 2; variant++) {
            final var changed = new ProviderConfiguration(
                    "p",
                    variant == 0 ? "https://other.invalid/v1/chat/completions" : provider.baseUrl(),
                    "secret",
                    "m",
                    ApiFlavor.COMPLETIONS,
                    32000,
                    1024,
                    "",
                    null,
                    List.of(),
                    1,
                    1,
                    "",
                    variant == 1 ? Map.of("billing-route", "other") : Map.of(),
                    Map.of(),
                    "",
                    null,
                    null,
                    null,
                    null,
                    null);
            assertThrows(
                    IllegalStateException.class,
                    () -> reserve(budget, request("m", 128), changed, ApiFlavor.COMPLETIONS));
        }
        assertTrue(accounting.events.isEmpty());
    }

    private WorkerDispatchBudget qualifiedBudget(final Receipts accounting) {
        return new WorkerDispatchBudget(provider, pin, accounting, () -> {}, syntheticQualification());
    }

    // Explicit synthetic qualification for receipt tests only; no production route is claimed qualified.
    private WorkerRouteQualification syntheticQualification() {
        return (p, r, a, body) ->
                bounds(32000, r.maxTokens(), WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
    }

    private WorkerRouteQualification.Bounds bounds(
            final long input, final long output, final WorkerRouteQualification.Settlement settlement) {
        return new WorkerRouteQualification.Bounds("synthetic-test-contract", input, output, settlement);
    }

    private String reserve(
            final WorkerDispatchBudget budget,
            final ChatCompletionRequest request,
            final ProviderConfiguration actual,
            final ApiFlavor flavor) {
        return budget.reserveWire(request, actual, flavor, new byte[] {1});
    }

    private ChatCompletionRequest request(final String model, final Integer output) {
        return request(model, output, false);
    }

    private ChatCompletionRequest request(final String model, final Integer output, final Boolean stream) {
        return new ChatCompletionRequest(
                model,
                List.of(Message.user("task")),
                null,
                null,
                stream,
                null,
                null,
                output,
                null,
                Map.of(),
                "session",
                new ChatSettings("p", model, null, null));
    }

    private static final class Receipts implements WorkerDispatchBudget.Accounting {
        private final List<String> events = new ArrayList<>();
        private boolean cancelled;
        private boolean cancelOnReserve;
        private int requests;
        private final AtomicInteger settlementCalls = new AtomicInteger();
        private Runnable beforeSettlement = () -> {};

        @Override
        public boolean cancelled() {
            return cancelled;
        }

        @Override
        public String reserve(final long input, final long output) {
            events.add("reserve:" + input + ":" + output);
            cancelled = cancelOnReserve;
            return "r" + ++requests;
        }

        @Override
        public void settle(final String operation, final long input, final long output) {
            settlementCalls.incrementAndGet();
            beforeSettlement.run();
            events.add("settle:" + operation + ":" + input + ":" + output);
        }

        @Override
        public void observe(final String operation, final long input, final long output) {
            events.add("observe:" + operation + ":" + input + ":" + output);
        }

        @Override
        public void tool() {
            events.add("tool");
        }
    }
}
