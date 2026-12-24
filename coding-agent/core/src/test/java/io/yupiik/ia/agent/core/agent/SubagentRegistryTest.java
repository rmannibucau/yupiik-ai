/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.cli.FormatDatePromptHelper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.shell.SpeakerLabels;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SubagentRegistryTest {
    @Test
    void partialResultsAreBoundedAndInvocationDecorationIsAnImmutableCopy() {
        final var artifacts = new ArrayList<String>();
        for (int i = 0; i < 140; i++) {
            artifacts.add("artifact".repeat(1_000));
        }
        final var partial = SubagentRegistry.SubagentResult.budgetExhausted(
                "s".repeat(20_000), "c".repeat(80_000), artifacts, "limit");
        artifacts.clear();
        assertEquals(16_384, partial.summary().length());
        assertEquals(65_536, partial.fullConversation().length());
        assertEquals(128, partial.artifacts().size());
        assertEquals(4_096, partial.artifacts().getFirst().length());
        assertThrows(
                UnsupportedOperationException.class, () -> partial.artifacts().add("extra"));
        final var decorated = partial.withInvocation(42, true);
        assertEquals(1, partial.invocation());
        assertFalse(partial.resumable());
        assertEquals(42, decorated.invocation());
        assertTrue(decorated.resumable());
        assertEquals(partial.summary(), decorated.summary());
        assertEquals(partial.fullConversation(), decorated.fullConversation());
        assertEquals(partial.artifacts(), decorated.artifacts());
        assertEquals(partial.status(), decorated.status());
        assertEquals("limit", decorated.error());
        final var legacy = SubagentRegistry.SubagentResult.budgetExhausted("conversation", "limit");
        assertNull(legacy.summary());
        assertEquals(List.of(), legacy.artifacts());
        assertEquals("conversation", legacy.fullConversation());
    }

    /** A fake provider package with the given maxConcurrent, resolvable by id ("default"). */
    private ProviderManager providerManager(final int maxConcurrent) {
        return providerManager("default", maxConcurrent);
    }

    private ProviderManager providerManager(final String id, final int maxConcurrent) {
        return new ProviderManager() {
            @Override
            public ProviderConfiguration current() {
                return provider("default");
            }

            @Override
            public List<ProviderConfiguration> providers() {
                return List.of(provider("default"));
            }

            @Override
            public ProviderConfiguration provider(final String id) {
                return new ProviderConfiguration(
                        id == null ? "default" : id,
                        "http://test",
                        "key",
                        "model",
                        ApiFlavor.AUTO,
                        -1,
                        -1,
                        "",
                        null,
                        List.of(),
                        maxConcurrent,
                        300,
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
        };
    }

    @Nested
    @FusionSupport(modules = DefaultsModule.class)
    class Defaults {
        @TempDir
        static Path storageHome;

        @ParameterizedTest
        @ValueSource(strings = {"complete", "cancel", "parent-cancel", "close"})
        void retainedCleanupCanEnterAnotherAdmissionWithoutLockInversion(
                final String action, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var registry = new SubagentRegistry(configuration, providerManager(3));
                try {
                    final var child = registry.start(
                                    new AgentRunSpec("parent", "task", "worker", null, null, null, null, null),
                                    "default",
                                    new SubagentBudget(1))
                            .state();
                    final var cleaned = new AtomicInteger();
                    registry.retain(child.id(), 1, () -> {}, () -> {
                        final var admission = executor.submit(() -> registry.start(
                                new AgentRunSpec("other", "task", "worker", null, null, null, null, null),
                                "default",
                                new SubagentBudget(1)));
                        try {
                            // Guard only: success never waits for a timer or sleeps. Old lock-held cleanup
                            // cannot let this independent admission finish until the callback returns.
                            admission.get(1, TimeUnit.SECONDS);
                            cleaned.incrementAndGet();
                        } catch (final Exception failure) {
                            throw new AssertionError("Retained cleanup held the registry admission lock", failure);
                        }
                    });
                    switch (action) {
                        case "complete" ->
                            registry.complete(
                                    child.id(), 1, SubagentRegistry.SubagentResult.success("done", "", List.of()));
                        case "cancel" -> registry.cancel("parent", child.id());
                        case "parent-cancel" -> registry.cancelByParentSession("parent");
                        case "close" -> registry.close();
                        default -> throw new IllegalArgumentException(action);
                    }
                    assertEquals(1, cleaned.get());
                } finally {
                    registry.close();
                }
            }
        }

        @Test
        void retainedInvocationSurvivesCollectionAndRejectsLateCompletion(
                @Fusion final CodingAgentConfiguration configuration) {
            try (final var registry = new SubagentRegistry(configuration, providerManager(3))) {
                final var budget = new SubagentBudget(1);
                final var child = registry.start(
                                new AgentRunSpec("parent", "task", "worker", null, null, null, null, null),
                                "default",
                                budget)
                        .state();
                final var resumed = new AtomicInteger();
                final var closed = new AtomicInteger();
                registry.retain(child.id(), 1, resumed::incrementAndGet, closed::incrementAndGet);
                assertEquals(1, child.invocation());
                assertEquals(0, child.continues());
                final var partial = SubagentRegistry.SubagentResult.budgetExhausted(
                        "partial", "conversation", List.of("report.txt"), "limit");
                assertTrue(registry.complete(child.id(), 1, partial));
                assertFalse(partial.resumable(), "acceptance must not mutate the supplied result");
                final var collected = registry.collect("parent", child.id()).orElseThrow();
                assertEquals(1, collected.invocation());
                assertTrue(collected.resumable());
                assertEquals("partial", collected.summary());
                assertEquals(List.of("report.txt"), collected.artifacts());
                assertTrue(registry.collect("parent", child.id()).isEmpty());
                assertSame(child, registry.get("parent", child.id()).orElseThrow());
                assertEquals(List.of(child), registry.listAll("parent"));
                assertEquals(1, budget.available());
                assertEquals(0, registry.providerActive("default"));
                assertSame(child, registry.resume("parent", child.id(), 1).state());
                assertEquals(2, child.invocation());
                assertEquals(1, child.continues());
                assertEquals(1, resumed.get());
                assertNull(child.result());
                assertFalse(child.isDone());
                assertTrue(registry.collect(child.id()).isEmpty());
                assertEquals(0, budget.available());
                assertEquals(1, registry.providerActive("default"));
                assertFalse(registry.complete(child.id(), 1, partial));
                assertTrue(registry.complete(
                        child.id(), 2, SubagentRegistry.SubagentResult.success("done", "full", List.of())));
                assertFalse(registry.complete(child.id(), 2, partial));
                assertEquals(1, closed.get());
                assertEquals(1, budget.available());
                assertEquals(0, registry.providerActive("default"));
                final var done = registry.collect(child.id()).orElseThrow();
                assertEquals(2, done.invocation());
                assertFalse(done.resumable());
                assertTrue(registry.collect(child.id()).isEmpty());
            }
        }

        @ParameterizedTest
        @ValueSource(
                strings = {"success", "error", "budget", "cancel", "parent-cancel", "close", "cancel-during-complete"})
        void terminalPublicationFollowsRetainedCleanup(
                final String action, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var registry = new SubagentRegistry(configuration, providerManager(3));
                final var allowCleanup = new CountDownLatch(1);
                try {
                    final var budget = new SubagentBudget(1);
                    final var child = registry.start(
                                    new AgentRunSpec("parent", "task", "worker", null, null, null, null, null),
                                    "default",
                                    budget)
                            .state();
                    final var cleanupEntered = new CountDownLatch(1);
                    final var cleaned = new AtomicInteger();
                    registry.retain(child.id(), 1, () -> {}, () -> {
                        cleanupEntered.countDown();
                        try {
                            assertTrue(allowCleanup.await(5, TimeUnit.SECONDS), "Cleanup was not released");
                            cleaned.incrementAndGet();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    });
                    final var partial = SubagentRegistry.SubagentResult.budgetExhausted("partial", "limit");
                    if ("budget".equals(action)) {
                        for (var i = 0; i < configuration.subagents().maxContinues(); i++) {
                            assertTrue(registry.complete(child.id(), child.invocation(), partial));
                            assertTrue(registry.collect("parent", child.id())
                                    .orElseThrow()
                                    .resumable());
                            assertEquals(0, cleaned.get(), "Partial publication must retain continuation resources");
                            assertTrue(registry.resume("parent", child.id(), child.invocation())
                                    .admitted());
                        }
                    }
                    final var invocation = child.invocation();
                    final var success = SubagentRegistry.SubagentResult.success("done", "", List.of());
                    final var terminal = executor.submit(() -> {
                        switch (action) {
                            case "success", "cancel-during-complete" ->
                                assertTrue(registry.complete(child.id(), invocation, success));
                            case "error" ->
                                assertTrue(registry.complete(
                                        child.id(), invocation, SubagentRegistry.SubagentResult.error("failed", "")));
                            case "budget" -> assertTrue(registry.complete(child.id(), invocation, partial));
                            case "cancel" -> registry.cancel("parent", child.id());
                            case "parent-cancel" -> registry.cancelByParentSession("parent");
                            case "close" -> registry.close();
                            default -> throw new IllegalArgumentException(action);
                        }
                    });
                    assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS));
                    assertFalse(child.isDone());
                    assertNull(child.result());
                    assertEquals(0, cleaned.get());
                    assertTrue(registry.collect("parent", child.id()).isEmpty());
                    assertFalse(
                            registry.complete(child.id(), invocation, success), "Pending completion must be fenced");
                    assertFalse(
                            registry.resume("parent", child.id(), invocation).admitted());
                    if ("cancel-during-complete".equals(action)) {
                        registry.cancel("parent", child.id());
                        assertTrue(child.isCancelled(), "Cancellation must latch while cleanup is pending");
                        assertFalse(child.isDone(), "Cancellation must not bypass pending cleanup");
                        assertNull(child.result());
                    }
                    final var waiterEntered = new CountDownLatch(1);
                    final var waiter = executor.submit(() -> {
                        waiterEntered.countDown();
                        final var result = child.awaitResult();
                        assertEquals(1, cleaned.get());
                        return result;
                    });
                    assertTrue(waiterEntered.await(5, TimeUnit.SECONDS));
                    assertFalse(waiter.isDone());
                    allowCleanup.countDown();
                    terminal.get(5, TimeUnit.SECONDS);
                    final var result = waiter.get(5, TimeUnit.SECONDS);
                    assertTrue(child.isDone());
                    assertEquals(1, cleaned.get());
                    assertEquals(1, budget.available());
                    assertEquals(0, registry.providerActive("default"));
                    if (child.isCancelled()) {
                        assertNull(result);
                        assertTrue(registry.collect("parent", child.id()).isEmpty());
                    } else {
                        assertFalse(result.resumable());
                        assertSame(
                                result, registry.collect("parent", child.id()).orElseThrow());
                    }
                } finally {
                    allowCleanup.countDown();
                    registry.close();
                }
            }
        }

        @Test
        void continuationAdmissionIsOwnedFencedAndReacquiresBothLimits(
                @Fusion final CodingAgentConfiguration configuration) {
            try (final var registry = new SubagentRegistry(configuration, providerManager(2))) {
                final var budget = new SubagentBudget(1);
                final var child = registry.start(
                                new AgentRunSpec("parent", "task", null, null, null, null, null, null),
                                "default",
                                budget)
                        .state();
                registry.retain(child.id(), 1, () -> {}, () -> {});
                registry.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("full", "limit"));
                for (final var owner : new String[] {null, "", " ", "other"}) {
                    assertEquals(
                            SubagentRegistry.RefusalReason.NOT_RESUMABLE,
                            registry.resume(owner, child.id(), 1).reason());
                }
                assertEquals(
                        SubagentRegistry.RefusalReason.STALE_INVOCATION,
                        registry.resume("parent", child.id(), 0).reason());
                final var blocker = registry.start("other", "blocker").orElseThrow();
                assertEquals(
                        SubagentRegistry.RefusalReason.PROVIDER_FULL,
                        registry.resume("parent", child.id(), 1).reason());
                assertEquals(1, budget.available(), "provider refusal must not acquire session budget");
                registry.cancel(blocker.id());
                assertTrue(budget.tryAcquire());
                assertEquals(
                        SubagentRegistry.RefusalReason.SESSION_FULL,
                        registry.resume("parent", child.id(), 1).reason());
                assertEquals(0, registry.providerActive("default"));
                assertEquals(1, child.invocation());
                assertTrue(child.isDone());
                budget.release();
                assertTrue(registry.resume("parent", child.id(), 1).admitted());
                assertEquals(0, budget.available());
                assertEquals(1, registry.providerActive("default"));
                child.cancel();
                child.cancel();
                assertEquals(1, budget.available());
                assertEquals(0, registry.providerActive("default"));
            }
        }

        @Test
        void continuationLimitClosesRetainedResources(@Fusion final CodingAgentConfiguration configuration) {
            try (final var registry = new SubagentRegistry(configuration, providerManager(10))) {
                final var child = registry.start("parent", "task").orElseThrow();
                final var resumed = new AtomicInteger();
                final var closed = new AtomicInteger();
                registry.retain(child.id(), 1, resumed::incrementAndGet, closed::incrementAndGet);
                final var exhausted = SubagentRegistry.SubagentResult.budgetExhausted("full", "limit");
                for (long invocation = 1; invocation <= 3; invocation++) {
                    assertTrue(registry.complete(child.id(), invocation, exhausted));
                    assertEquals(invocation < 3, child.result().resumable());
                    if (invocation < 3) {
                        assertTrue(registry.resume("parent", child.id(), invocation)
                                .admitted());
                    }
                }
                assertEquals(2, child.continues());
                assertEquals(2, resumed.get());
                assertEquals(1, closed.get());
                assertEquals(
                        SubagentRegistry.RefusalReason.CONTINUATION_LIMIT,
                        registry.resume("parent", child.id(), 3).reason());
                registry.cancel(child.id());
                assertEquals(1, closed.get());
            }
        }

        @Test
        void parentCancelProbeIsCheckedBeforeReset(@Fusion final CodingAgentConfiguration configuration) {
            try (final var registry = new SubagentRegistry(configuration, providerManager(10))) {
                final var cancelled = new AtomicBoolean();
                final var budget = new SubagentBudget(1);
                final var child = registry.start(
                                new AgentRunSpec(
                                        "parent",
                                        "task",
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        "default",
                                        budget,
                                        null,
                                        new SubagentScope(2, "default", model -> true, model -> true, cancelled::get)),
                                "default",
                                budget)
                        .state();
                final var closed = new AtomicInteger();
                registry.retain(
                        child.id(),
                        1,
                        () -> {
                            throw new AssertionError("must not resume");
                        },
                        closed::incrementAndGet);
                registry.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("full", "limit"));
                cancelled.set(true);
                assertEquals(
                        SubagentRegistry.RefusalReason.PARENT_CANCELLED,
                        registry.resume("parent", child.id(), 1).reason());
                assertTrue(child.isCancelled());
                assertEquals(1, child.invocation());
                assertEquals(0, child.continues());
                assertFalse(child.result().resumable());
                assertEquals(1, closed.get());
                assertEquals(1, budget.available());
                assertEquals(0, registry.providerActive("default"));
            }
        }

        @Test
        void concurrentResumeAdmitsExactlyOnceAndCallbackRunsOutsideAdmissionLock(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            try (final var registry = new SubagentRegistry(configuration, providerManager(10));
                    final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var child = registry.start("parent", "task").orElseThrow();
                final var resumed = new AtomicInteger();
                registry.retain(
                        child.id(),
                        1,
                        () -> {
                            resumed.incrementAndGet();
                            try {
                                executor.submit(() -> registry.start("other", "lock probe")
                                                .orElseThrow())
                                        .get(5, TimeUnit.SECONDS);
                            } catch (final Exception failure) {
                                throw new AssertionError("resume callback must not hold admission lock", failure);
                            }
                        },
                        () -> {});
                registry.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("full", "limit"));
                final var barrier = new CyclicBarrier(2);
                final var first = executor.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return registry.resume("parent", child.id(), 1);
                });
                final var second = executor.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return registry.resume("parent", child.id(), 1);
                });
                final var outcomes = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
                assertEquals(
                        1,
                        outcomes.stream()
                                .filter(SubagentRegistry.StartResult::admitted)
                                .count());
                assertEquals(
                        SubagentRegistry.RefusalReason.STALE_INVOCATION,
                        outcomes.stream()
                                .filter(result -> !result.admitted())
                                .findFirst()
                                .orElseThrow()
                                .reason());
                assertEquals(1, resumed.get());
                assertFalse(child.isDone(), "callback failure would have completed the invocation");
            }
        }

        @Test
        void directCancellationAndParentDisposalCloseDoneContinuationsExactlyOnce(
                @Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(10));
            final var budget = new SubagentBudget(2);
            final var closed = new AtomicInteger();
            final var first = registry.start(
                            new AgentRunSpec("parent", "one", null, null, null, null, null, null), "default", budget)
                    .state();
            final var second = registry.start(
                            new AgentRunSpec("parent", "two", null, null, null, null, null, null), "default", budget)
                    .state();
            for (final var child : List.of(first, second)) {
                registry.retain(child.id(), 1, () -> {}, closed::incrementAndGet);
                registry.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("full", "limit"));
            }
            assertTrue(first.cancel());
            assertFalse(first.cancel());
            assertTrue(first.isCancelled());
            assertEquals(1, closed.get());
            assertEquals(1, registry.cancelByParentSession("parent"));
            assertTrue(second.isCancelled());
            assertEquals(2, closed.get());
            registry.close();
            registry.close();
            assertEquals(2, closed.get());
            assertEquals(2, budget.available());
            assertEquals(0, registry.providerActive("default"));
            assertTrue(registry.start("parent", "after close").isEmpty());
        }

        @Test
        void staleRetentionFailureAndEvictionCleanUpCapabilities(@Fusion final CodingAgentConfiguration configuration) {
            try (final var registry = new SubagentRegistry(configuration, providerManager(10))) {
                final var closed = new AtomicInteger();
                final var child = registry.start("parent", "task").orElseThrow();
                registry.retain(child.id(), 0, () -> {}, closed::incrementAndGet);
                assertEquals(1, closed.get());
                registry.retain(
                        child.id(),
                        1,
                        () -> {
                            throw new IllegalStateException("broken");
                        },
                        closed::incrementAndGet);
                registry.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("full", "limit"));
                assertTrue(registry.resume("parent", child.id(), 1).admitted());
                assertTrue(child.isDone());
                assertEquals(
                        SubagentRegistry.SubagentResult.Status.FAILED,
                        child.result().status());
                assertEquals(2, closed.get());
                final var retained = registry.start("parent", "retained").orElseThrow();
                registry.retain(retained.id(), 1, () -> {}, closed::incrementAndGet);
                registry.complete(retained.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("full", "limit"));
                registry.collect(retained.id());
                for (int i = 0; i < registry.maxConcurrent() * 3 + 2; i++) {
                    final var extra = registry.start("parent", "extra").orElseThrow();
                    registry.complete(
                            extra.id(), 1, SubagentRegistry.SubagentResult.success("done", "full", List.of()));
                }
                assertTrue(registry.get(retained.id()).isEmpty());
                assertEquals(3, closed.get());
            }
        }

        @Test
        void exhaustedWithoutCapabilityIsNotResumableAndShutdownClosesRetainedChildren(
                @Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(10));
            final var child = registry.start("parent", "task").orElseThrow();
            registry.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("full", "limit"));
            assertEquals(
                    SubagentRegistry.RefusalReason.NOT_RESUMABLE,
                    registry.resume("parent", child.id(), 1).reason());
            final var closed = new AtomicInteger();
            registry.retain(child.id(), 1, () -> {}, closed::incrementAndGet);
            assertTrue(child.result().resumable());
            registry.close();
            assertEquals(1, closed.get());
            assertTrue(child.isCancelled());
            assertTrue(registry.listAll("parent").isEmpty());
        }

        @Test
        void cancellationReclaimsTheEntireTreeAndItsSharedBudgetOnce(
                @Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(10));
            final var budget = new SubagentBudget(3);
            final var child = registry.start(
                            new AgentRunSpec("root", "child", null, null, null, null, null, null), "default", budget)
                    .state();
            final var grandchild = registry.start(
                            new AgentRunSpec(child.childSessionId(), "grandchild", null, null, null, null, null, null),
                            "default",
                            budget)
                    .state();
            final var leaf = registry.start(
                            new AgentRunSpec(grandchild.childSessionId(), "leaf", null, null, null, null, null, null),
                            "default",
                            budget)
                    .state();
            assertEquals(0, budget.available());
            assertEquals(
                    SubagentRegistry.RefusalReason.SESSION_FULL,
                    registry.start(
                                    new AgentRunSpec("root", "sibling", null, null, null, null, null, null),
                                    "default",
                                    budget)
                            .reason());
            registry.cancel(child.id());
            assertTrue(child.isCancelled());
            assertTrue(grandchild.isCancelled());
            assertTrue(leaf.isCancelled());
            assertEquals(3, budget.available());
            registry.complete(leaf.id(), SubagentRegistry.SubagentResult.cancelled(""));
            registry.cancel(child.id());
            assertEquals(3, budget.available(), "late completion/cancellation must not double-release permits");
        }

        @Test
        void cancelledParentCannotAdmitADescendant(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(10));
            final var budget = new SubagentBudget(2);
            final var scope = new SubagentScope(2, "default", model -> true, model -> true, () -> true);
            final var spec = new AgentRunSpec(
                    "parent", "task", null, null, null, null, null, null, "default", budget, null, scope);
            assertEquals(
                    SubagentRegistry.RefusalReason.PARENT_CANCELLED,
                    registry.start(spec, "default", budget).reason());
            assertEquals(2, budget.available());
            assertTrue(registry.listAll("parent").isEmpty());
        }

        @Test
        void resolvesExactNamesWithinSessionIncludingCompletedChildren(
                @Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(10));
            final var mine = registry.start("parent", "task", "review code").orElseThrow();
            registry.start("other", "task", "review code").orElseThrow();
            registry.complete(mine.id(), SubagentRegistry.SubagentResult.success("done", "conversation", List.of()));

            assertEquals(List.of(mine), registry.resolve("parent", "review code"));
            assertTrue(registry.resolve("parent", "review").isEmpty());
            assertTrue(registry.resolve("parent", "Review code").isEmpty());
            assertTrue(registry.resolve("missing", "review code").isEmpty());
            assertTrue(registry.resolve("parent", null).isEmpty());
            assertTrue(registry.resolve("parent", "  ").isEmpty());
            assertTrue(registry.resolve("parent", "").isEmpty());
        }

        @Test
        void duplicateNamesAreAmbiguousButGlobalExactIdWinsOverLocalNames(
                @Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(10));
            final var first = registry.start("parent", "task", "review").orElseThrow();
            final var second = registry.start("parent", "task", "review").orElseThrow();
            final var elsewhere = registry.start("other", "task", "review").orElseThrow();
            registry.start("parent", "task", elsewhere.id()).orElseThrow();

            final var matches = registry.resolve("parent", "review");
            assertEquals(2, matches.size());
            assertTrue(matches.containsAll(List.of(first, second)));
            final var diagnostic = registry.selectionError("review", matches);
            assertTrue(diagnostic.contains("Ambiguous"));
            assertTrue(diagnostic.contains(first.id()));
            assertTrue(diagnostic.contains(second.id()));
            assertFalse(diagnostic.contains(elsewhere.id()));
            assertEquals(List.of(elsewhere), registry.resolve("parent", elsewhere.id()));
            assertEquals("Unknown subagent: missing", registry.selectionError("missing", List.of()));
        }

        @Test
        void completionCandidatesAreScopedSortedAndDeduplicated(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(10));
            final var first = registry.start("parent", "task", "review code").orElseThrow();
            final var second = registry.start("parent", "task", "review code").orElseThrow();
            final var blank = registry.start("parent", "task", "  ").orElseThrow();
            final var unnamed = registry.start("parent", "task").orElseThrow();
            final var idNamed = registry.start("parent", "task", first.id()).orElseThrow();
            registry.start("other", "task", "elsewhere").orElseThrow();
            registry.complete(first.id(), SubagentRegistry.SubagentResult.success("done", "conversation", List.of()));

            assertEquals(
                    List.of(first.id(), second.id(), blank.id(), unnamed.id(), idNamed.id(), "review code").stream()
                            .sorted()
                            .toList(),
                    registry.completionCandidates("parent"));
            assertTrue(registry.completionCandidates("missing").isEmpty());
        }

        @Test
        void startSucceedsWhenEnabledAndUnderLimit(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(4));
            final var state = registry.start("parent", "task");
            assertTrue(state.isPresent());
            assertEquals("task", state.get().task());
        }

        @Test
        void providerEntryWithMaxConcurrentOneForbidsSubagents(@Fusion final CodingAgentConfiguration configuration) {
            // N == 1: the main session reserves the only slot -> subagents are forbidden on that provider,
            // even with zero in flight and a full session budget.
            final var registry = new SubagentRegistry(configuration, providerManager(1));
            final var result = registry.start(
                    new AgentRunSpec("parent", "t1", null, null, null, null, null, null),
                    "default",
                    new SubagentBudget(4));
            assertFalse(result.admitted(), "N=1 must forbid subagents on that provider");
            assertEquals(SubagentRegistry.RefusalReason.PROVIDER_FORBIDDEN, result.reason());
        }

        @Test
        void crossProviderChildReleasesAndReacquiresBothSlots(@Fusion final CodingAgentConfiguration configuration) {
            try (final var registry = new SubagentRegistry(configuration, providerManager(1))) {
                final var spec = new AgentRunSpec("parent", "task", null, null, null, null, null, null);
                final var other = new AgentRunSpec("other", "blocker", null, null, null, null, null, null);
                final var resumed = new AtomicInteger();
                assertEquals(
                        SubagentRegistry.RefusalReason.PROVIDER_FORBIDDEN,
                        registry.start(spec, "destination", "destination", null, null)
                                .reason());
                final var start = registry.start(spec, "destination", "source", null, null);
                assertTrue(start.admitted());
                final var child = start.state();
                for (final var provider : List.of("source", "destination")) {
                    assertEquals(
                            SubagentRegistry.RefusalReason.PROVIDER_FULL,
                            registry.start(other, provider, "other-source", null, null)
                                    .reason());
                }

                registry.retain(child.id(), 1, resumed::incrementAndGet, () -> {});
                assertTrue(registry.complete(
                        child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("partial", "limit")));
                final var onSource = registry.start(other, "source", "other-source", null, null);
                assertTrue(onSource.admitted());
                assertEquals(
                        SubagentRegistry.RefusalReason.ROOT_PROVIDER_FULL,
                        registry.resume("parent", child.id(), 1).reason());
                registry.cancel(onSource.state().id());

                final var onDestination = registry.start(other, "destination", "other-source", null, null);
                assertTrue(onDestination.admitted());
                assertEquals(
                        SubagentRegistry.RefusalReason.PROVIDER_FULL,
                        registry.resume("parent", child.id(), 1).reason());
                registry.cancel(onDestination.state().id());

                assertTrue(registry.resume("parent", child.id(), 1).admitted());
                assertEquals(1, resumed.get());
                for (final var provider : List.of("source", "destination")) {
                    assertEquals(
                            SubagentRegistry.RefusalReason.PROVIDER_FULL,
                            registry.start(other, provider, "other-source", null, null)
                                    .reason());
                }
                registry.cancel(child.id());
                assertTrue(registry.start(other, "destination", "other-source", null, null)
                        .admitted());
            }
        }

        @Test
        void nestedChildDoesNotCountItsParentTwice(@Fusion final CodingAgentConfiguration configuration) {
            try (final var registry = new SubagentRegistry(configuration, providerManager(2))) {
                final var root = new AgentRunSpec("root", "task", null, null, null, null, null, null);
                final var parent = registry.start(root, "destination", "source", null, null);
                assertTrue(parent.admitted());
                final var nested =
                        new AgentRunSpec(parent.state().childSessionId(), "nested", null, null, null, null, null, null);
                assertTrue(registry.start(
                                nested,
                                "destination",
                                "destination",
                                parent.state().id(),
                                null)
                        .admitted());
                assertEquals(2, registry.providerActive("destination"));
            }
        }

        @Test
        void providerNAllowsUpToNMinusOneSubagentsThenRefuses(@Fusion final CodingAgentConfiguration configuration) {
            // N = 4 -> at most 3 concurrent subagents on that provider (the main session holds 1 slot).
            final var registry = new SubagentRegistry(configuration, providerManager(4));
            final var specs = new AgentRunSpec("parent", "t", null, null, null, null, null, null);
            assertTrue(registry.start(specs, "default", null).admitted());
            assertTrue(registry.start(specs, "default", null).admitted());
            assertTrue(registry.start(specs, "default", null).admitted());
            final var fourth = registry.start(specs, "default", null);
            assertFalse(fourth.admitted(), "N-1 = 3 in flight already: the 4th must be refused");
            assertEquals(SubagentRegistry.RefusalReason.PROVIDER_FULL, fourth.reason());
        }

        @Test
        void providerCapIsGlobalAcrossSessions(@Fusion final CodingAgentConfiguration configuration) {
            // N = 2 -> at most 1 subagent on that provider, regardless of which session spawns it.
            final var registry = new SubagentRegistry(configuration, providerManager(2));
            final var s1 = new AgentRunSpec("s1", "t1", null, null, null, null, null, null);
            final var s2 = new AgentRunSpec("s2", "t2", null, null, null, null, null, null);
            assertTrue(registry.start(s1, "default", null).admitted());
            final var fromOtherSession = registry.start(s2, "default", null);
            assertFalse(fromOtherSession.admitted(), "the provider cap is global per instance, not per session");
            assertEquals(SubagentRegistry.RefusalReason.PROVIDER_FULL, fromOtherSession.reason());
        }

        @Test
        void sessionCapIsEnforcedPerSessionNotGlobal(@Fusion final CodingAgentConfiguration configuration) {
            // the per-session cap (yca.subagents.maxConcurrent=2) is owned by each session's budget:
            // session s1 and s2 each get their own 2 in-flight children.
            final var registry = new SubagentRegistry(configuration, providerManager(8));
            final var s1 = new AgentRunSpec("s1", "t1", null, null, null, null, null, null);
            final var s2 = new AgentRunSpec("s2", "t2", null, null, null, null, null, null);
            final var budgetS1 = new SubagentBudget(2);
            final var budgetS2 = new SubagentBudget(2);
            assertTrue(registry.start(s1, "default", budgetS1).admitted());
            assertTrue(registry.start(s1, "default", budgetS1).admitted());
            assertTrue(registry.start(s2, "default", budgetS2).admitted());
            assertTrue(registry.start(s2, "default", budgetS2).admitted());
            // both sessions are now at their own cap; one more from s1 is refused
            final var extra = registry.start(s1, "default", budgetS1);
            assertFalse(extra.admitted());
            assertEquals(SubagentRegistry.RefusalReason.SESSION_FULL, extra.reason());
        }

        @Test
        void sessionCapRefusalDoesNotLeakProviderSlot(@Fusion final CodingAgentConfiguration configuration) {
            // the session cap refuses after the provider reserve: the provider counter must be rolled
            // back so a later spawn (when the session budget frees up) still has its N-1 slots.
            final var registry = new SubagentRegistry(configuration, providerManager(8)); // N-1 = 7, session 1
            final var budget = new SubagentBudget(1);
            assertTrue(
                    registry.start(new AgentRunSpec("s1", "t1", null, null, null, null, null, null), "default", budget)
                            .admitted());
            // provider still has plenty of slots, but the session budget is exhausted
            final var refused =
                    registry.start(new AgentRunSpec("s1", "t2", null, null, null, null, null, null), "default", budget);
            assertFalse(refused.admitted());
            assertEquals(SubagentRegistry.RefusalReason.SESSION_FULL, refused.reason());
            // release the first child: both the session permit and the provider slot free up
            registry.complete(
                    registry.listActive().get(0).id(),
                    SubagentRegistry.SubagentResult.success("done", "conv", List.of()));
            assertTrue(
                    registry.start(new AgentRunSpec("s1", "t3", null, null, null, null, null, null), "default", budget)
                            .admitted());
        }

        @Test
        void getReturnsStateWhenActive(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(4));
            final var state = registry.start("parent", "task").orElseThrow();
            final var got = registry.get(state.id());
            assertTrue(got.isPresent());
            assertEquals(state.id(), got.get().id());
        }

        @Test
        void identityOfReturnsTheRecordedEffectiveIdentity(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(4));
            final var state = registry.start("parent", "task").orElseThrow();
            // unknown before the runner resolved the routing
            assertTrue(registry.identityOf(state.id()).isEmpty());
            registry.setTranscriptIdentity(state.id(), "provider-x", "gpt-5.5");
            final var identity = registry.identityOf(state.id());
            assertTrue(identity.isPresent(), "the effective identity must be readable after recording");
            assertEquals("provider-x", identity.get().provider());
            assertEquals("gpt-5.5", identity.get().model());
            // null/blank ids are never a hit
            assertTrue(registry.identityOf(null).isEmpty());
            assertTrue(registry.identityOf("").isEmpty());
        }

        @Test
        void listActiveReturnsAllActive(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(4));
            registry.start("parent", "t1");
            registry.start("parent", "t2");
            final var active = registry.listActive();
            assertEquals(2, active.size());
        }

        @Test
        void captureResolvesLateChildIdentityAndFreezesEachFeedbackTime(
                @Fusion final CodingAgentConfiguration configuration) {
            final var labels =
                    new SpeakerLabels(List.of(new FormatDatePromptHelper(Clock.systemUTC())), configuration, null);
            final var registry = new SubagentRegistry(configuration, providerManager(4), labels);
            final var state = registry.start("parent", "task").orElseThrow();
            final var transcript = registry.transcriptOf(state.id());
            registry.setTranscriptIdentity(state.id(), "child-provider", "child-model");
            final var workdir = storageHome.toAbsolutePath().normalize();
            transcript.onEvent(new AgentEvent.FeedbackStarted("text", 1000, "parent", state.id(), "child", workdir));
            transcript.onEvent(new AgentEvent.TextDelta("first", "parent", state.id(), "child", workdir));
            transcript.onEvent(
                    new AgentEvent.FeedbackStarted("thinking", 2000, "parent", state.id(), "child", workdir));
            transcript.onEvent(new AgentEvent.ThinkingDelta("why", "parent", state.id(), "child", workdir));
            transcript.onEvent(new AgentEvent.FeedbackStarted("text", 3000, "parent", state.id(), "child", workdir));
            transcript.onEvent(new AgentEvent.TextDelta("last", "parent", state.id(), "child", workdir));
            transcript.onEvent(new AgentEvent.TurnDone("last", "parent", state.id(), "child", workdir));
            final var rendered = transcript.markdown("", "");
            for (final var at : List.of(1000L, 2000L, 3000L)) {
                final var expected = labels.assistantLabel(
                        new SpeakerLabels.Ctx("child-model", "child-provider", null, null, state.childSessionId(), null)
                                .at(at));
                assertTrue(rendered.contains(expected), rendered);
            }
            assertFalse(rendered.contains("default::model"), rendered);
            assertSame(rendered, transcript.markdown("", ""));
        }

        @Test
        void transcriptUsesStoredIdentityThenFallsBackToUnknown(@Fusion final CodingAgentConfiguration configuration) {
            // a $provider/model spawn runs on a provider other than the process-wide current one:
            // the runner stores the effective tuple, the lazily created transcript must use it
            final var labels = new SpeakerLabels(
                    List.of(new FormatDatePromptHelper(Clock.systemDefaultZone())), configuration, null);
            final var registry = new SubagentRegistry(configuration, providerManager(4), labels);
            final var state = registry.start("parent", "task").orElseThrow();
            registry.setTranscriptIdentity(state.id(), "child-provider", "child-model");
            final var transcript = registry.transcriptOf(state.id());
            assertTrue(
                    transcript.assistantLabel().endsWith("child-provider::child-model"), transcript.assistantLabel());
            // After dropping the captured identity, never attribute the child to the parent provider.
            registry.dropTranscript(state.id());
            final var fresh = registry.transcriptOf(state.id());
            assertEquals("Assistant", fresh.assistantLabel());
        }

        @Test
        void setTranscriptIdentityIgnoresBlankIds(@Fusion final CodingAgentConfiguration configuration) {
            final var labels = new SpeakerLabels(
                    List.of(new FormatDatePromptHelper(Clock.systemDefaultZone())), configuration, null);
            final var registry = new SubagentRegistry(configuration, providerManager(4), labels);
            registry.setTranscriptIdentity(null, "p", "m");
            registry.setTranscriptIdentity("", "p", "m");
            registry.setTranscriptIdentity("   ", "p", "m");
            // No entry stored: a real transcript has unknown identity, not the parent's current model.
            assertEquals("Assistant", registry.transcriptOf("any").assistantLabel());
        }
    }

    public static class DefaultsModule extends ConfigurationTestModule {
        public DefaultsModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", Defaults.storageHome.toString());
            entries.put("yca.subagents.enabled", "true");
            entries.put("yca.subagents.maxConcurrent", "2");
            entries.put("yca.llm.maxConcurrent", "4");
            entries.putAll(Map.of());
            return entries;
        }
    }

    @Nested
    @FusionSupport(modules = DisabledModule.class)
    class Disabled {
        @TempDir
        static Path storageHome;

        @Test
        void startFailsWhenDisabled(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(4));
            final var state = registry.start("parent", "task");
            assertFalse(state.isPresent());
        }
    }

    public static class DisabledModule extends ConfigurationTestModule {
        public DisabledModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", Disabled.storageHome.toString());
            entries.put("yca.subagents.enabled", "true");
            entries.put("yca.subagents.maxConcurrent", "2");
            entries.put("yca.llm.maxConcurrent", "4");
            entries.putAll(Map.of("yca.subagents.enabled", "false"));
            return entries;
        }
    }

    @Nested
    @FusionSupport(modules = SingleSlotModule.class)
    class SingleSlot {
        @TempDir
        static Path storageHome;

        @Test
        void completeReleasesBothLimitsAndKeepsStateForCollect(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(3));
            final var budget = new SubagentBudget(1);
            final var state = registry.start(
                            new AgentRunSpec("parent", "task", null, null, null, null, null, null), "default", budget)
                    .state();
            registry.complete(state.id(), SubagentRegistry.SubagentResult.success("done", "conv", List.of()));
            // state still available for collect
            assertTrue(registry.get(state.id()).isPresent());
            // both limits released: a new subagent can start
            assertTrue(registry.start(
                            new AgentRunSpec("parent", "t2", null, null, null, null, null, null), "default", budget)
                    .admitted());
        }

        @Test
        void cancelReleasesBothLimitsAndRemovesState(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(3));
            final var budget = new SubagentBudget(1);
            final var state = registry.start(
                            new AgentRunSpec("parent", "task", null, null, null, null, null, null), "default", budget)
                    .state();
            registry.cancel(state.id());
            // cancel removes state immediately
            assertTrue(registry.get(state.id()).isEmpty());
            // both limits released
            assertTrue(registry.start(
                            new AgentRunSpec("parent", "t2", null, null, null, null, null, null), "default", budget)
                    .admitted());
        }
    }

    public static class SingleSlotModule extends ConfigurationTestModule {
        public SingleSlotModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", SingleSlot.storageHome.toString());
            entries.put("yca.subagents.enabled", "true");
            entries.put("yca.subagents.maxConcurrent", "2");
            entries.put("yca.llm.maxConcurrent", "4");
            entries.putAll(Map.of("yca.subagents.maxConcurrent", "1"));
            return entries;
        }
    }

    @Nested
    @FusionSupport(modules = FourSlotsModule.class)
    class FourSlots {
        @TempDir
        static Path storageHome;

        @Test
        void cancelByParentSessionReleasesBothLimits(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(5));
            final var budget = new SubagentBudget(4);
            final var mine = registry.start(
                            new AgentRunSpec("s1", "t1", null, null, null, null, null, null), "default", budget)
                    .state();
            final var mineToo = registry.start(
                            new AgentRunSpec("s1", "t2", null, null, null, null, null, null), "default", budget)
                    .state();
            final var other = registry.start(
                            new AgentRunSpec("s2", "t3", null, null, null, null, null, null), "default", budget)
                    .state();

            assertEquals(2, registry.cancelByParentSession("s1"));
            assertTrue(registry.get(mine.id()).isEmpty(), "a cancelled child is removed");
            assertTrue(registry.get(mineToo.id()).isEmpty(), "a cancelled child is removed");
            assertTrue(registry.get(other.id()).isPresent(), "another session's child is untouched");
            assertEquals(1, registry.cancelByParentSession("s2"));
            assertEquals(0, registry.cancelByParentSession(null), "a blank session id cancels nothing");
            assertEquals(0, registry.cancelByParentSession(""), "a blank session id cancels nothing");
            // provider slots of the cancelled children are free again
            assertTrue(
                    registry.start(new AgentRunSpec("s3", "t4", null, null, null, null, null, null), "default", budget)
                            .admitted());
        }
    }

    public static class FourSlotsModule extends ConfigurationTestModule {
        public FourSlotsModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", FourSlots.storageHome.toString());
            entries.put("yca.subagents.enabled", "true");
            entries.put("yca.subagents.maxConcurrent", "2");
            entries.put("yca.llm.maxConcurrent", "4");
            entries.putAll(Map.of("yca.subagents.maxConcurrent", "4"));
            return entries;
        }
    }

    @Nested
    @FusionSupport(modules = ThreeSlotsModule.class)
    class ThreeSlots {
        @TempDir
        static Path storageHome;

        @Test
        void maxConcurrentIsThePerSessionCap(@Fusion final CodingAgentConfiguration configuration) {
            // the per-provider N-1 cap no longer shrinks the registry-wide "maxConcurrent": that one is
            // the per-session yca.subagents.maxConcurrent only.
            final var registry = new SubagentRegistry(configuration, providerManager(2));
            assertEquals(3, registry.maxConcurrent());
        }
    }

    public static class ThreeSlotsModule extends ConfigurationTestModule {
        public ThreeSlotsModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", ThreeSlots.storageHome.toString());
            entries.put("yca.subagents.enabled", "true");
            entries.put("yca.subagents.maxConcurrent", "2");
            entries.put("yca.llm.maxConcurrent", "4");
            entries.putAll(Map.of("yca.subagents.maxConcurrent", "3"));
            return entries;
        }
    }

    @Nested
    @FusionSupport(modules = UnlimitedModule.class)
    class Unlimited {
        @TempDir
        static Path storageHome;

        @Test
        void unlimitedProviderMeansNoProviderGate(@Fusion final CodingAgentConfiguration configuration) {
            // provider maxConcurrent <= 0 is unlimited; with the global llm cap also unlimited (-1),
            // only the per-session cap applies, even with many children on that provider.
            final var registry = new SubagentRegistry(configuration, providerManager(-1));
            for (int i = 0; i < 10; i++) {
                assertTrue(registry.start(
                                new AgentRunSpec("parent", "t" + i, null, null, null, null, null, null),
                                "default",
                                null)
                        .admitted());
            }
        }
    }

    public static class UnlimitedModule extends ConfigurationTestModule {
        public UnlimitedModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", Unlimited.storageHome.toString());
            entries.put("yca.subagents.enabled", "true");
            entries.put("yca.subagents.maxConcurrent", "2");
            entries.put("yca.llm.maxConcurrent", "4");
            entries.putAll(Map.of("yca.llm.maxConcurrent", "-1"));
            return entries;
        }
    }

    @Nested
    @FusionSupport(modules = TwoSlotsModule.class)
    class TwoSlots {
        @TempDir
        static Path storageHome;

        @Test
        void scopedOperationsFailClosedAndDoNotRemoveRunningChildren(
                @Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(5));
            final var child = registry.start("parent", "task").orElseThrow();
            final var foreign = registry.start("other", "task").orElseThrow();
            final var nested = registry.start(child.childSessionId(), "nested").orElseThrow();
            assertEquals(List.of(child), registry.listActive("parent"));
            assertEquals(List.of(nested), registry.listActive(child.childSessionId()));
            for (final var owner : new String[] {null, "", "  ", "other"}) {
                assertTrue(registry.get(owner, child.id()).isEmpty());
                assertTrue(registry.collect(owner, child.id()).isEmpty());
                registry.cancel(owner, child.id());
            }
            assertTrue(registry.listActive((String) null).isEmpty());
            assertTrue(registry.listActive(" ").isEmpty());
            assertTrue(registry.collect("parent", child.id()).isEmpty());
            assertTrue(registry.get("parent", child.id()).isPresent());
            assertFalse(child.isDone());
            registry.cancel("parent", nested.id());
            assertFalse(nested.isDone());
            registry.cancel(child.childSessionId(), nested.id());
            assertTrue(nested.isCancelled());
            assertFalse(foreign.isDone());
        }

        @Test
        void cachedResultsRetainOwnerAfterEviction(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(5));
            final var children = new ArrayList<SubagentRegistry.SubagentState>();
            for (int i = 0; i < 10; i++) {
                final var extra = registry.start("parent", "task").orElseThrow();
                children.add(extra);
                registry.complete(extra.id(), SubagentRegistry.SubagentResult.success("secret", "full", List.of()));
                assertTrue(registry.collect("other", extra.id()).isEmpty());
                registry.cancel("other", extra.id());
            }
            final var child = children.stream()
                    .filter(state -> registry.get(state.id()).isEmpty())
                    .findFirst()
                    .orElseThrow();
            assertTrue(registry.get(child.id()).isEmpty());
            for (final var owner : new String[] {null, "", "  ", "other"}) {
                assertTrue(registry.collect(owner, child.id()).isEmpty());
                registry.cancel(owner, child.id());
            }
            assertEquals(
                    "secret",
                    registry.collect("parent", child.id()).orElseThrow().summary());
            assertTrue(registry.collect("parent", child.id()).isEmpty());
        }

        @Test
        void collectReturnsResultEvenAfterStateEvictedByCleanup(@Fusion final CodingAgentConfiguration configuration) {
            // the get -> collect race: once done states exceed maxCompletedStates, cleanup() evicts them
            // from the subagents map, but collect must still return the finished result via the cache.
            // provider=2, subagents=2 -> maxConcurrent=session=2, maxCompletedStates=max(3,6)=6.
            final var registry = new SubagentRegistry(configuration, providerManager(2));
            // complete more subagents than maxCompletedStates (6) so cleanup() LRU-evicts the oldest done
            // state from the map. Each start+complete cycle acquires and releases the permits, so 10 cycles run.
            final var ids = new ArrayList<String>();
            for (int i = 0; i < 10; i++) {
                final var s = registry.start("parent", "task" + i).orElseThrow();
                ids.add(s.id());
                registry.complete(s.id(), SubagentRegistry.SubagentResult.success("done-" + s.id(), "conv", List.of()));
            }
            final var oldest = ids.get(0);
            // the result-cache (bound >= 64) keeps every completed result even after the matching state
            // was LRU-evicted from the bounded state map, so a delayed collect still resolves
            final var collected = registry.collect(oldest);
            assertTrue(collected.isPresent(), "collect must return an evicted-but-uncollected result: " + oldest);
            assertEquals("done-" + oldest, collected.get().summary());
        }

        @Test
        void collectIsOneShot(@Fusion final CodingAgentConfiguration configuration) {
            final var registry = new SubagentRegistry(configuration, providerManager(5));
            final var state = registry.start("parent", "task").orElseThrow();
            registry.complete(state.id(), SubagentRegistry.SubagentResult.success("done", "conv", List.of()));
            assertTrue(registry.collect(state.id()).isPresent(), "first collect returns the result");
            assertTrue(registry.collect(state.id()).isEmpty(), "second collect is empty (one-shot)");
        }
    }

    public static class TwoSlotsModule extends ConfigurationTestModule {
        public TwoSlotsModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", TwoSlots.storageHome.toString());
            entries.put("yca.subagents.enabled", "true");
            entries.put("yca.subagents.maxConcurrent", "2");
            entries.put("yca.llm.maxConcurrent", "4");
            entries.putAll(Map.of("yca.subagents.maxConcurrent", "2"));
            return entries;
        }
    }
}
