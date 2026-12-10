/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.llm.client.model.Usage;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Count/deadline policy tests, not independent token/server qualification. Never opens a socket. */
class FreeWorkerRequestPolicyTest {
    @TempDir
    Path root;

    @Test
    void exactHttpRequiresExplicitConsentAndFreeDeclaration() {
        assertThrows(IllegalArgumentException.class, () -> policy("http://example.invalid/v1/chat/completions", false));
        assertDoesNotThrow(() -> policy("https://example.invalid/v1/chat/completions", false));
        final var policy = policy("http://example.invalid/v1/chat/completions", true);
        final var provider = provider(policy.endpoint(), 1, 5);
        assertDoesNotThrow(() -> policy.checkRoute(provider, "m"));
        assertThrows(IllegalArgumentException.class, () -> policy.checkRoute(provider, "alias"));
        assertThrows(
                IllegalArgumentException.class,
                () -> policy.checkRoute(provider("http://other.invalid/v1/chat/completions", 1, 5), "m"));
        assertThrows(IllegalArgumentException.class, () -> policy.checkRoute(provider(policy.endpoint(), 2, 5), "m"));
        assertThrows(IllegalArgumentException.class, () -> policy.checkRoute(provider(policy.endpoint(), 1, 0), "m"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerRequestPolicy(
                        WorkerRequestPolicy.Mode.FREE_REQUEST_COUNT, "p", "m", policy.endpoint(), null, true, 4096));
        for (final var endpoint : List.of(
                "http://user@example.invalid/v1/chat/completions", "http://example.invalid/v1/chat/completions?q=1",
                "http://example.invalid/v1/chat/completions#f", "ftp://example.invalid/v1/chat/completions",
                "http://example.invalid:0/v1/chat/completions", "http://example.invalid/v1/responses")) {
            assertThrows(IllegalArgumentException.class, () -> policy(endpoint, true));
        }
    }

    @Test
    void hardTokenPolicyIsNeverSilentlyWeakened() {
        final var policy = policy("http://example.invalid/v1/chat/completions", true);
        assertDoesNotThrow(() -> policy.checkTokenPolicy(Long.MAX_VALUE, Long.MAX_VALUE));
        for (final Long value : new Long[] {null, 0L, 32000L, Long.MAX_VALUE - 1}) {
            assertThrows(IllegalArgumentException.class, () -> policy.checkTokenPolicy(value, Long.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> policy.checkTokenPolicy(Long.MAX_VALUE, value));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerRequestPolicy(
                        WorkerRequestPolicy.Mode.HARD_QUALIFIED, "p", "m", policy.endpoint(), null, true, 0));
    }

    @Test
    void countPathNeverCallsQualifierOrTokenAccountingAndDoesNotRequireUsage() {
        final var accounting = new Counts();
        final var budget = budget(accounting, () -> {});
        final var first = reserve(budget, request("m", 128, false), new byte[100]);
        assertEquals(1, accounting.count.get());
        assertEquals(4096, budget.inputLimit(), "bytes, not context tokens");
        assertEquals(1024, budget.outputLimit(), "requested cap, not a claimed hard bound");
        assertTrue(budget.resolved(), "unknown usage is not token debt in explicit count mode");
        budget.settle(first, new Usage(900000L, 900000L, 1800000L));
        assertThrows(IllegalStateException.class, () -> budget.settle(first, null));
        reserve(budget, request("m", 128, false), new byte[100]);
        assertEquals(2, accounting.count.get());
        assertTrue(budget.resolved(), "missing usage must not invent zero usage or block free accounting");
        budget.tool();
        assertEquals(1, accounting.tools.get());
        assertThrows(IllegalStateException.class, () -> budget.settle("unknown", null));
    }

    @Test
    void changedRouteStreamOutputAndByteOverrunsFailBeforeCounting() {
        final var accounting = new Counts();
        final var budget = budget(accounting, () -> {});
        for (final var request : List.of(
                request("other", 128, false),
                request("m", 1025, false),
                request("m", 0, false),
                request("m", 128, true))) {
            assertThrows(IllegalStateException.class, () -> reserve(budget, request, new byte[100]));
        }
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("m", 128, false), new byte[4097]));
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("m", 128, false), new byte[0]));
        assertThrows(
                IllegalStateException.class,
                () -> budget.reserveWire(
                        request("m", 128, false),
                        provider("http://other.invalid/v1/chat/completions", 1, 5),
                        ApiFlavor.COMPLETIONS,
                        new byte[100]));
        assertEquals(0, accounting.count.get());
    }

    @Test
    void cancellationAndDisclosureRevocationRemainMandatory() {
        final var accounting = new Counts();
        final var disclosed = new AtomicBoolean(true);
        final var budget = budget(accounting, () -> {
            if (!disclosed.get()) {
                throw new SecurityException("disclosure revoked");
            }
        });
        reserve(budget, request("m", 128, false), new byte[100]);
        disclosed.set(false);
        assertThrows(SecurityException.class, () -> reserve(budget, request("m", 128, false), new byte[100]));
        assertThrows(SecurityException.class, budget::tool);
        assertEquals(1, accounting.count.get());
        disclosed.set(true);
        accounting.cancelled.set(true);
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("m", 128, false), new byte[100]));
    }

    @Test
    void ambiguousCountAccountingRetainsDebtAndCannotDispatchAgain() {
        final Counts accounting = new Counts() {
            @Override
            public String reserveCountOnly() {
                super.reserveCountOnly();
                throw new IllegalStateException("ambiguous accounting acknowledgment");
            }
        };
        final var budget = budget(accounting, () -> {});
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("m", 128, false), new byte[100]));
        assertFalse(budget.resolved());
        assertThrows(IllegalStateException.class, () -> reserve(budget, request("m", 128, false), new byte[100]));
        assertEquals(1, accounting.count.get());
    }

    @Test
    void legacyPinsRemainHardQualifiedAndDoNotUseCountBranch() {
        final var provider = provider("https://example.invalid/v1/chat/completions", 1, 5);
        final var pin = new WorkerSessionPin(
                "p",
                "m",
                provider.baseUrl(),
                "digest",
                "digest",
                "system",
                "agent",
                "/task",
                "/workspace",
                null,
                List.of(),
                List.of(),
                List.of(),
                32000,
                1024,
                false);
        assertFalse(pin.countOnly());
        final var accounting = new Counts();
        final var budget = new WorkerDispatchBudget(provider, pin, accounting);
        assertThrows(
                IllegalStateException.class,
                () -> budget.reserveWire(request("m", 128, false), provider, ApiFlavor.COMPLETIONS, new byte[100]));
        assertEquals(0, accounting.count.get());
    }

    @Test
    void durableCountConsumesRunAndDailyRequestSlotsWithoutClaimingTokenUsage() {
        final var clock = Clock.fixed(Instant.parse("2026-11-29T00:00:00Z"), ZoneOffset.UTC);
        final var ledger = new RunBudgetLedger(new BestieJournal(root), clock);
        ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 2, Long.MAX_VALUE, Long.MAX_VALUE));
        ledger.open(
                "open",
                "run",
                new RunBudgetLedger.Limits("2026-11-30T00:00:00Z", 1, 2, Long.MAX_VALUE, Long.MAX_VALUE, 1));
        ledger.beginInvocation("invoke", "run");
        final var sequence = new AtomicInteger();
        final Counts accounting = new Counts() {
            @Override
            public String reserveCountOnly() {
                final var id = "request-" + sequence.incrementAndGet();
                ledger.reserveRequest("reserve-" + id, "run", id, 0, 0);
                ledger.settleRequest("close-count-" + id, "run", id, 0, 0);
                return id;
            }
        };
        final var budget = budget(accounting, () -> {});
        reserve(budget, request("m", 128, false), new byte[100]);
        reserve(budget, request("m", 128, false), new byte[100]);
        assertThrows(RuntimeException.class, () -> reserve(budget, request("m", 128, false), new byte[100]));
        final var state = new RunBudgetLedger(new BestieJournal(root), clock).state("run");
        assertEquals(2, state.requests().size());
        assertTrue(state.requests().values().stream().allMatch(RunBudgetLedger.Reservation::settled));
        assertFalse(budget.resolved(), "denied/ambiguous control conservatively retains local accounting uncertainty");
    }

    private WorkerRequestPolicy policy(final String endpoint, final boolean http) {
        return new WorkerRequestPolicy(
                WorkerRequestPolicy.Mode.FREE_REQUEST_COUNT,
                "p",
                "m",
                endpoint,
                WorkerRequestPolicy.Billing.FREE,
                http,
                4096);
    }

    private ProviderConfiguration provider(final String endpoint, final int concurrent, final int timeout) {
        return new ProviderConfiguration(
                "p",
                endpoint,
                "",
                "m",
                ApiFlavor.COMPLETIONS,
                32000,
                1024,
                "",
                null,
                List.of(),
                concurrent,
                timeout,
                "",
                Map.of(),
                Map.of(),
                "",
                null,
                null,
                null,
                null,
                null);
    }

    private WorkerDispatchBudget budget(final WorkerDispatchBudget.Accounting accounting, final Runnable disclosure) {
        final var provider = provider("http://example.invalid/v1/chat/completions", 1, 5);
        final var pin = new WorkerSessionPin(
                "p",
                "m",
                provider.baseUrl(),
                "digest",
                "digest",
                "system",
                "agent",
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
                policy(provider.baseUrl(), true));
        return new WorkerDispatchBudget(provider, pin, accounting, disclosure, (actual, request, flavor, body) -> {
            throw new AssertionError("Count mode must not fabricate independent token qualification");
        });
    }

    private String reserve(final WorkerDispatchBudget budget, final ChatCompletionRequest request, final byte[] body) {
        return budget.reserveWire(
                request, provider("http://example.invalid/v1/chat/completions", 1, 5), ApiFlavor.COMPLETIONS, body);
    }

    private ChatCompletionRequest request(final String model, final Integer output, final boolean stream) {
        return new ChatCompletionRequest(
                model, List.of(), null, null, stream, null, null, output, null, Map.of(), null, null);
    }

    private static class Counts implements WorkerDispatchBudget.Accounting {
        private final AtomicInteger count = new AtomicInteger();
        private final AtomicInteger tools = new AtomicInteger();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        @Override
        public boolean cancelled() {
            return cancelled.get();
        }

        @Override
        public String reserve(final long input, final long output) {
            throw new AssertionError("Count mode must not reserve token bounds");
        }

        @Override
        public String reserveCountOnly() {
            return "request-" + count.incrementAndGet();
        }

        @Override
        public void settle(final String operation, final long input, final long output) {
            throw new AssertionError("Unqualified usage must not settle/refund tokens");
        }

        @Override
        public void tool() {
            tools.incrementAndGet();
        }
    }
}
