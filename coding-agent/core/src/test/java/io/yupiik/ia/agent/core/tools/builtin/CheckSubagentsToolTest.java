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
package io.yupiik.ia.agent.core.tools.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.AgentRunSpec;
import io.yupiik.ia.agent.core.agent.SubagentBudget;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class CheckSubagentsToolTest {
    private CodingAgentConfiguration configuration;
    private ProviderManager providerManager;

    @BeforeEach
    void configuration(
            @Fusion final CodingAgentConfiguration configuration, @Fusion final ProviderManager providerManager) {
        this.configuration = configuration;
        this.providerManager = providerManager;
        storageHome = Path.of(configuration.storageHome());
    }

    private Path storageHome;

    private static Map<String, String> configurationValues(
            final Path storageHome, final Map<String, String> overrides) {
        final var entries = new HashMap<String, String>();
        entries.put("yca.storageHome", storageHome.toString());
        entries.put("yca.subagents.enabled", "true");
        entries.put("yca.subagents.maxConcurrent", "2");
        entries.put("yca.llm.maxConcurrent", "4");
        entries.putAll(overrides);
        return entries;
    }

    private SubagentRegistry registry(final CodingAgentConfiguration config) {
        return new SubagentRegistry(config, providerManager);
    }

    private ToolContext context(final String sessionId) {
        return context(sessionId, () -> false);
    }

    private ToolContext context(final String sessionId, final BooleanSupplier cancelled) {
        return new ToolContext(
                sessionId,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                cancelled,
                null,
                null,
                storageHome,
                new DisabledSandbox(storageHome),
                null);
    }

    @Nested
    @FusionSupport(modules = PollReturnsEmptyListWhenNoSubagentsScenarioModule.class)
    class PollReturnsEmptyListWhenNoSubagentsScenario {
        @TempDir
        static Path directory;

        @Test
        void pollReturnsEmptyListWhenNoSubagents(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "poll"), context("parent"));
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("\"subagents\":[]"));
        }
    }

    @Nested
    @FusionSupport(modules = PollReturnsActiveSubagentsWithStatusScenarioModule.class)
    class PollReturnsActiveSubagentsWithStatusScenario {
        @TempDir
        static Path directory;

        @Test
        void automaticAndExplicitCollectionDeliverEachSummaryOnce(final JsonMapper mapper) {
            for (final var automaticFirst : List.of(true, false)) {
                try (final var reg = registry(configuration);
                        final var bus = new SubagentDeliveryBus(reg)) {
                    final var child = reg.start("parent", "task").orElseThrow();
                    reg.complete(
                            child.id(),
                            SubagentRegistry.SubagentResult.success("unique outcome", null, List.of("a.patch")));
                    final var delivery =
                            new SubagentDeliveryBus.Delivery(child.id(), "worker", child.result(), null, null);
                    bus.deliver("parent", delivery);
                    final var tool = new CheckSubagentsTool(reg, mapper);
                    if (automaticFirst) {
                        assertEquals(
                                "unique outcome", bus.drain("parent").getFirst().summary());
                    }
                    final var collected =
                            tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"));
                    assertTrue(collected.success(), collected.output());
                    assertEquals(!automaticFirst, collected.output().contains("unique outcome"), collected.output());
                    assertEquals(!automaticFirst, collected.output().contains("a.patch"), collected.output());
                    if (automaticFirst) {
                        assertTrue(collected.output().contains("\"summary_delivered\":false"), collected.output());
                        assertTrue(collected.output().contains("\"invocation\":1"), collected.output());
                    }
                    bus.deliver("parent", delivery); // delayed runner push after destructive collection
                    assertTrue(bus.drain("parent").isEmpty());
                    assertTrue(bus.drain("parent").isEmpty());
                }
            }
        }

        @Test
        void collectAndAutomaticDeliveryRaceHasOneSummaryWinner(final JsonMapper mapper) throws Exception {
            try (final var reg = registry(configuration);
                    final var bus = new SubagentDeliveryBus(reg);
                    final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var tool = new CheckSubagentsTool(reg, mapper);
                for (int i = 0; i < 30; i++) {
                    final var child = reg.start("parent", "task").orElseThrow();
                    reg.complete(child.id(), SubagentRegistry.SubagentResult.success("race outcome", null, List.of()));
                    bus.deliver(
                            "parent",
                            new SubagentDeliveryBus.Delivery(child.id(), "worker", child.result(), null, null));
                    final var ready = new CountDownLatch(2);
                    final var start = new CountDownLatch(1);
                    final var automatic = executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return bus.drain("parent");
                    });
                    final var explicit = executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"));
                    });
                    assertTrue(ready.await(5, TimeUnit.SECONDS));
                    start.countDown();
                    final var collected = explicit.get(5, TimeUnit.SECONDS);
                    assertTrue(collected.success(), collected.output());
                    assertEquals(
                            1,
                            automatic.get(5, TimeUnit.SECONDS).size()
                                    + (collected.output().contains("race outcome") ? 1 : 0));
                    assertTrue(bus.drain("parent").isEmpty());
                }
            }
        }

        @Test
        void exhaustedAutomaticDeliveryDoesNotSuppressResumedInvocation(final JsonMapper mapper) {
            try (final var reg = registry(configuration);
                    final var bus = new SubagentDeliveryBus(reg)) {
                final var child = reg.start("parent", "task").orElseThrow();
                reg.retain(child.id(), 1, () -> {}, () -> {});
                reg.complete(
                        child.id(),
                        1,
                        SubagentRegistry.SubagentResult.budgetExhausted("first outcome", null, List.of(), "cap"));
                assertFalse(reg.claimResultDelivery("foreign", child.id(), 1));
                assertFalse(reg.claimResultDelivery("parent", child.id(), 2));
                assertEquals("first outcome", bus.drain("parent").getFirst().summary());
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var partial =
                        tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"));
                assertTrue(partial.success(), partial.output());
                assertFalse(partial.output().contains("first outcome"));
                assertTrue(partial.output().contains("\"resumable\":true"), partial.output());
                assertTrue(tool.execute(
                                Map.of("action", "resume", "subagent_id", child.id(), "expected_invocation", 1),
                                context("parent"))
                        .success());
                reg.complete(child.id(), 2, SubagentRegistry.SubagentResult.success("second outcome", null, List.of()));
                final var done =
                        tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"));
                assertTrue(done.output().contains("second outcome"), done.output());
                assertTrue(bus.drain("parent").isEmpty());
            }
        }

        @Test
        void cancellationDoesNotReopenAnAlreadyDeliveredInvocation(final JsonMapper mapper) {
            try (final var reg = registry(configuration);
                    final var bus = new SubagentDeliveryBus(reg)) {
                final var child = reg.start("parent", "task").orElseThrow();
                reg.retain(child.id(), 1, () -> {}, () -> {});
                reg.complete(
                        child.id(),
                        1,
                        SubagentRegistry.SubagentResult.budgetExhausted("partial", null, List.of(), "cap"));
                assertEquals(1, bus.drain("parent").size());
                reg.cancel("parent", child.id());
                assertFalse(reg.claimResultDelivery("parent", child.id(), 1));
                bus.deliver(
                        "parent", new SubagentDeliveryBus.Delivery(child.id(), "worker", child.result(), null, null));
                assertTrue(bus.drain("parent").isEmpty());
            }
        }

        @Test
        void selectsExactNamesForCollectCancelAndResume(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "unfinished", "reviewer").orElseThrow();
                final var resumes = new AtomicInteger();
                reg.retain(child.id(), 1, resumes::incrementAndGet, () -> {});
                reg.complete(
                        child.id(),
                        1,
                        SubagentRegistry.SubagentResult.budgetExhausted("partial", null, List.of(), "cap"));
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var poll = tool.execute(Map.of("action", "poll"), context("parent"));
                assertTrue(poll.success(), poll.output());
                assertTrue(poll.output().contains("\"name\":\"reviewer\""), poll.output());
                final var partial =
                        tool.execute(Map.of("action", "collect", "subagent_id", "reviewer"), context("parent"));
                assertTrue(partial.success(), partial.output());
                assertTrue(partial.output().contains("\"subagent_id\":\"" + child.id() + "\""), partial.output());
                assertTrue(partial.output().contains("partial"), partial.output());
                final var resumed = tool.execute(
                        Map.of("action", "resume", "subagent_id", "reviewer", "expected_invocation", 1),
                        context("parent"));
                assertTrue(resumed.success(), resumed.output());
                assertEquals(1, resumes.get());
                final var cancelled =
                        tool.execute(Map.of("action", "cancel", "subagent_id", "reviewer"), context("parent"));
                assertTrue(cancelled.success(), cancelled.output());
                assertTrue(child.isCancelled());
            }
        }

        @Test
        void rejectsAmbiguousNamesAndPrefersExactIds(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var first = reg.start("parent", "first", "reviewer").orElseThrow();
                final var second = reg.start("parent", "second", "reviewer").orElseThrow();
                final var foreign = reg.start("other", "foreign", "reviewer").orElseThrow();
                final var tool = new CheckSubagentsTool(reg, mapper);
                for (final var action : List.of("collect", "cancel", "resume")) {
                    final var ambiguous = tool.execute(
                            Map.of("action", action, "subagent_id", "reviewer", "max_wait_ms", "0"), context("parent"));
                    assertFalse(ambiguous.success());
                    assertEquals(reg.selectionError("reviewer", List.of(first, second)), ambiguous.output());
                    assertFalse(ambiguous.output().contains(foreign.id()), ambiguous.output());
                }
                assertFalse(first.isDone());
                assertFalse(second.isDone());
                reg.complete(second.id(), SubagentRegistry.SubagentResult.success("done", null, List.of()));
                final var namedLikeId =
                        reg.start("parent", "id collision", first.id()).orElseThrow();
                final var cancelled =
                        tool.execute(Map.of("action", "cancel", "subagent_id", first.id()), context("parent"));
                assertTrue(cancelled.success(), cancelled.output());
                assertTrue(first.isCancelled());
                assertFalse(namedLikeId.isDone());
                assertFalse(foreign.isDone());
            }
        }

        @Test
        void nameSelectionIsExactAndLimitedToDirectChildren(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var mine = reg.start("parent", "mine", "reviewer").orElseThrow();
                final var foreign = reg.start("other", "foreign", "reviewer").orElseThrow();
                final var nested = reg.start(mine.childSessionId(), "nested", "nested-reviewer")
                        .orElseThrow();
                final var tool = new CheckSubagentsTool(reg, mapper);
                for (final var reference : List.of("review", "Reviewer", "nested-reviewer", "unknown")) {
                    for (final var action : List.of("collect", "cancel", "resume")) {
                        final var missing = tool.execute(
                                Map.of("action", action, "subagent_id", reference, "max_wait_ms", "0"),
                                context("parent"));
                        assertFalse(missing.success());
                        assertEquals("Sub-agent not found: " + reference, missing.output());
                    }
                }
                assertFalse(nested.isDone());
                final var cancelled =
                        tool.execute(Map.of("action", "cancel", "subagent_id", "reviewer"), context("parent"));
                assertTrue(cancelled.success(), cancelled.output());
                assertTrue(mine.isCancelled());
                assertFalse(foreign.isDone());
                assertTrue(nested.isCancelled());
                for (final var action : List.of("collect", "cancel", "resume")) {
                    final var missing = tool.execute(
                            Map.of("action", action, "subagent_id", "reviewer", "max_wait_ms", "0"),
                            context("unrelated"));
                    assertFalse(missing.success());
                    assertEquals("Sub-agent not found: reviewer", missing.output());
                }
            }
        }

        @Test
        void zeroLiveCapStillAllowsPollCollectAndCancel(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var cap = new AtomicInteger(2);
                final var budget = new SubagentBudget(cap::get);
                final var completed = reg.start(
                                new AgentRunSpec("parent", "done", null, null, null, null, null, null),
                                "default",
                                budget)
                        .state();
                final var running = reg.start(
                                new AgentRunSpec("parent", "running", null, null, null, null, null, null),
                                "default",
                                budget)
                        .state();
                reg.complete(
                        completed.id(), SubagentRegistry.SubagentResult.success("done", "conversation", List.of()));
                cap.set(0);
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var poll = tool.execute(Map.of("action", "poll"), context("parent"));
                assertTrue(poll.success(), poll.output());
                assertTrue(poll.output().contains(running.id()));
                final var collect =
                        tool.execute(Map.of("action", "collect", "subagent_id", completed.id()), context("parent"));
                assertTrue(collect.success(), collect.output());
                assertTrue(collect.output().contains("done"));
                final var cancel =
                        tool.execute(Map.of("action", "cancel", "subagent_id", running.id()), context("parent"));
                assertTrue(cancel.success(), cancel.output());
                assertTrue(running.isCancelled());
                cap.set(2);
                assertEquals(2, budget.available());
            }
        }

        @Test
        void isolatesSessionsAndDirectChildren(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var mine = reg.start("parent", "mine").orElseThrow();
            final var foreign = reg.start("other", "foreign").orElseThrow();
            final var nested = reg.start(mine.childSessionId(), "nested").orElseThrow();
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var poll = tool.execute(Map.of("action", "poll"), context("parent"));
            assertTrue(poll.output().contains(mine.id()));
            assertFalse(poll.output().contains(foreign.id()));
            assertFalse(poll.output().contains(nested.id()));
            final var childPoll = tool.execute(Map.of("action", "poll"), context(mine.childSessionId()));
            assertTrue(childPoll.output().contains(nested.id()));
            assertFalse(childPoll.output().contains(mine.id() + "\""));
            for (final var action : List.of("collect", "cancel", "resume")) {
                final var denied = tool.execute(
                        Map.of("action", action, "subagent_id", foreign.id(), "max_wait_ms", "0"), context("parent"));
                assertFalse(denied.success());
                assertEquals("Sub-agent not found: " + foreign.id(), denied.output());
                final var missing = tool.execute(
                        Map.of("action", action, "subagent_id", "unknown", "max_wait_ms", "0"), context("parent"));
                assertEquals(denied.output().replace(foreign.id(), "unknown"), missing.output());
            }
            assertFalse(foreign.isDone());
            reg.complete(foreign.id(), SubagentRegistry.SubagentResult.success("secret", "full", List.of()));
            assertFalse(tool.execute(Map.of("action", "collect", "subagent_id", foreign.id()), context("parent"))
                    .success());
            assertFalse(tool.execute(Map.of("action", "cancel", "subagent_id", foreign.id()), context("parent"))
                    .success());
            final var collected =
                    tool.execute(Map.of("action", "collect", "subagent_id", foreign.id()), context("other"));
            assertTrue(collected.success(), collected.output());
            assertTrue(collected.output().contains("secret"));
            assertTrue(
                    tool.execute(Map.of("action", "cancel", "subagent_id", nested.id()), context(mine.childSessionId()))
                            .success());
            assertTrue(nested.isCancelled());
        }

        @Test
        void missingOwnerFailsClosed(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var child = reg.start("parent", "task").orElseThrow();
            final var tool = new CheckSubagentsTool(reg, mapper);
            for (final var action : List.of("poll", "collect", "cancel", "resume")) {
                for (final var ctx : List.of(context(null), context(""), context("  "))) {
                    final var result = tool.execute(Map.of("action", action, "subagent_id", child.id()), ctx);
                    assertFalse(result.success());
                    assertTrue(result.output().contains("parent session"));
                }
            }
            assertFalse(child.isDone());
            assertTrue(reg.get(child.id()).isPresent());
        }

        @Test
        void evictedResultsRemainOwnedAndCollectibleOnce(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var children = new ArrayList<SubagentRegistry.SubagentState>();
            for (int i = 0; i < 10; i++) {
                final var extra = reg.start("other", "secret").orElseThrow();
                children.add(extra);
                reg.complete(extra.id(), SubagentRegistry.SubagentResult.success("cached secret", "full", List.of()));
            }
            // Millisecond completion timestamps can tie; select an actually evicted result.
            final var child = children.stream()
                    .filter(state -> reg.get(state.id()).isEmpty())
                    .findFirst()
                    .orElseThrow();
            assertTrue(reg.get(child.id()).isEmpty());
            final var tool = new CheckSubagentsTool(reg, mapper);
            for (final var action : List.of("collect", "cancel")) {
                final var denied = tool.execute(Map.of("action", action, "subagent_id", child.id()), context("parent"));
                assertEquals("Sub-agent not found: " + child.id(), denied.output());
                assertFalse(denied.success());
            }
            final var collected =
                    tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("other"));
            assertTrue(collected.success(), collected.output());
            assertTrue(collected.output().contains("cached secret"));
            assertFalse(tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("other"))
                    .success());
        }

        @Test
        void pollReturnsActiveSubagentsWithStatus(final JsonMapper mapper) {
            final var reg = registry(configuration);
            reg.start("parent", "task1");
            reg.start("parent", "task2");
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "poll"), context("parent"));
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("running"));
            assertTrue(result.output().contains("task1"));
            assertTrue(result.output().contains("task2"));
        }

        @Test
        void exhaustedPartialResultsStayCollectibleUntilExplicitOwnedResume(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "unfinished").orElseThrow();
                final var resumes = new AtomicInteger();
                final var closes = new AtomicInteger();
                reg.retain(child.id(), 1, resumes::incrementAndGet, closes::incrementAndGet);
                assertTrue(reg.complete(
                        child.id(),
                        1,
                        SubagentRegistry.SubagentResult.budgetExhausted(
                                "partial summary", "private transcript", List.of("partial.patch"), "turn cap")));
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var poll = tool.execute(Map.of("action", "poll"), context("parent"));
                assertTrue(poll.output().contains("\"status\":\"budget_exhausted\""), poll.output());
                assertTrue(poll.output().contains("\"invocation\":1"), poll.output());
                assertTrue(poll.output().contains("\"resumable\":true"), poll.output());
                for (int i = 0; i < 2; i++) {
                    final var partial =
                            tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"));
                    assertTrue(partial.success(), partial.output());
                    assertFalse(partial.pending());
                    assertTrue(partial.output().contains("\"completed\":false"), partial.output());
                    assertEquals(i == 0, partial.output().contains("partial summary"), partial.output());
                    assertEquals(i == 0, partial.output().contains("partial.patch"), partial.output());
                    assertFalse(partial.output().contains("private transcript"), partial.output());
                }
                assertEquals(0, resumes.get());
                assertEquals(0, closes.get());
                assertTrue(reg.get("parent", child.id()).isPresent());
                final var foreign =
                        tool.execute(Map.of("action", "resume", "subagent_id", child.id()), context("other"));
                assertFalse(foreign.success());
                assertEquals("Sub-agent not found: " + child.id(), foreign.output());
                final var stale = tool.execute(
                        Map.of("action", "resume", "subagent_id", child.id(), "expected_invocation", "2"),
                        context("parent"));
                assertFalse(stale.success());
                assertTrue(stale.output().contains("stale_invocation"), stale.output());
                for (final var invalid : List.of("oops", "1.5", "0", "-1")) {
                    assertFalse(tool.execute(
                                    Map.of(
                                            "action",
                                            "resume",
                                            "subagent_id",
                                            child.id(),
                                            "expected_invocation",
                                            invalid),
                                    context("parent"))
                            .success());
                }
                final var resumed = tool.execute(
                        Map.of("action", "resume", "subagent_id", child.id(), "expected_invocation", "1"),
                        context("parent"));
                assertTrue(resumed.success(), resumed.output());
                assertTrue(resumed.output().contains("\"invocation\":2"), resumed.output());
                assertTrue(resumed.output().contains("\"status\":\"running\""), resumed.output());
                assertEquals(1, resumes.get());
                assertFalse(tool.execute(
                                Map.of("action", "resume", "subagent_id", child.id(), "expected_invocation", 1),
                                context("parent"))
                        .success());
                assertFalse(
                        reg.complete(child.id(), 1, SubagentRegistry.SubagentResult.success("late", null, List.of())));
                assertFalse(child.isDone());
                reg.complete(child.id(), 2, SubagentRegistry.SubagentResult.success("finished", null, List.of()));
                final var done =
                        tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"));
                assertTrue(done.success(), done.output());
                assertTrue(done.output().contains("\"invocation\":2"), done.output());
                assertTrue(done.output().contains("\"resumable\":false"), done.output());
                assertTrue(done.output().contains("\"completed\":true"), done.output());
                assertEquals(1, closes.get());
                assertFalse(tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"))
                        .success());
            }
        }

        @Test
        void resumeAcceptsNumericOrOmittedInvocationAndRefusesRunningChildren(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "unfinished").orElseThrow();
                final var resumes = new AtomicInteger();
                reg.retain(child.id(), 1, resumes::incrementAndGet, () -> {});
                final var tool = new CheckSubagentsTool(reg, mapper);
                assertFalse(tool.execute(Map.of("action", "resume", "subagent_id", child.id()), context("parent"))
                        .success());
                reg.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted(null, "cap"));
                final var numeric = tool.execute(
                        Map.of("action", "resume", "subagent_id", child.id(), "expected_invocation", 1),
                        context("parent"));
                assertTrue(numeric.success(), numeric.output());
                reg.complete(child.id(), 2, SubagentRegistry.SubagentResult.budgetExhausted(null, "cap"));
                final var omitted =
                        tool.execute(Map.of("action", "resume", "subagent_id", child.id()), context("parent"));
                assertTrue(omitted.success(), omitted.output());
                assertEquals(3, child.invocation());
                assertEquals(2, resumes.get());
                reg.complete(child.id(), 3, SubagentRegistry.SubagentResult.budgetExhausted(null, "cap"));
                final var refused =
                        tool.execute(Map.of("action", "resume", "subagent_id", child.id()), context("parent"));
                assertFalse(refused.success());
                assertTrue(refused.output().contains("continuation_limit"), refused.output());
            }
        }

        @Test
        void cancelExhaustedChildClosesContinuationAndPreventsResume(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "unfinished").orElseThrow();
                final var closes = new AtomicInteger();
                final var resumes = new AtomicInteger();
                reg.retain(child.id(), 1, resumes::incrementAndGet, closes::incrementAndGet);
                reg.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted(null, "cap"));
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var cancelled =
                        tool.execute(Map.of("action", "cancel", "subagent_id", child.id()), context("parent"));
                assertTrue(cancelled.success(), cancelled.output());
                assertTrue(cancelled.output().contains("\"cancelled\":true"), cancelled.output());
                assertTrue(cancelled.output().contains("\"invocation\":1"), cancelled.output());
                assertTrue(cancelled.output().contains("\"resumable\":false"), cancelled.output());
                assertEquals(1, closes.get());
                assertEquals(0, resumes.get());
                assertFalse(tool.execute(Map.of("action", "resume", "subagent_id", child.id()), context("parent"))
                        .success());
            }
        }

        @Test
        void failedAndCancelledCollectionsIncludeInvocationAndResumability(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var tool = new CheckSubagentsTool(reg, mapper);
                for (final var completion : List.of(
                        SubagentRegistry.SubagentResult.error("failed", null),
                        SubagentRegistry.SubagentResult.cancelled(null))) {
                    final var child = reg.start("parent", "task").orElseThrow();
                    reg.complete(child.id(), 1, completion);
                    final var result =
                            tool.execute(Map.of("action", "collect", "subagent_id", child.id()), context("parent"));
                    assertFalse(result.success());
                    assertTrue(result.output().contains("\"invocation\":1"), result.output());
                    assertTrue(result.output().contains("\"resumable\":false"), result.output());
                    assertTrue(result.output().contains("\"completed\":true"), result.output());
                }
            }
        }
    }

    @Nested
    @FusionSupport(modules = CollectReturnsSummaryWhenCompletedScenarioModule.class)
    class CollectReturnsSummaryWhenCompletedScenario {
        @TempDir
        static Path directory;

        @Test
        void collectReturnsSummaryWhenCompleted(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var state = reg.start("parent", "task").orElseThrow();
            reg.complete(state.id(), SubagentRegistry.SubagentResult.success("done", "full", List.of("artifact")));
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "collect", "subagent_id", state.id()), context("parent"));
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("\"completed\":true"));
            assertTrue(result.output().contains("done"));
        }
    }

    @Nested
    @FusionSupport(modules = CollectReturnsPendingWhenStillRunningScenarioModule.class)
    class CollectReturnsPendingWhenStillRunningScenario {
        @TempDir
        static Path directory;

        @Test
        void repeatedShortWaitCoalescesUntilCompletion(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "task").orElseThrow();
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var args =
                        Map.<String, Object>of("action", "collect", "subagent_id", child.id(), "max_wait_ms", "0");
                assertTrue(tool.execute(args, context("parent")).pending());
                final var probes = new AtomicInteger();
                final var collected = tool.execute(args, context("parent", () -> {
                    if (probes.incrementAndGet() == 2) {
                        reg.complete(
                                child.id(),
                                SubagentRegistry.SubagentResult.success("coalesced outcome", null, List.of()));
                    }
                    return false;
                }));
                assertTrue(collected.success(), collected.output());
                assertFalse(collected.pending());
                assertTrue(collected.output().contains("coalesced outcome"), collected.output());
                assertEquals(
                        2,
                        probes.get(),
                        "the repeated zero-ms request must wait internally, without another model round");
            }
        }

        @Test
        void coalescedWaitRemainsCancellableAndOtherChildrenStayIndependent(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "task").orElseThrow();
                final var other = reg.start("parent", "other task").orElseThrow();
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var args =
                        Map.<String, Object>of("action", "collect", "subagent_id", child.id(), "max_wait_ms", "0");
                final var first = tool.execute(args, context("parent"));
                assertTrue(first.pending());
                assertFalse(first.output().contains("call collect again"));
                assertTrue(tool.execute(
                                Map.of("action", "collect", "subagent_id", other.id(), "max_wait_ms", "0"),
                                context("parent"))
                        .pending());
                final var cancelled = tool.execute(args, context("parent", () -> true));
                assertTrue(cancelled.success(), cancelled.output());
                assertTrue(cancelled.output().contains("\"status\":\"cancelled\""), cancelled.output());
                assertFalse(child.isCancelled(), "cancelling the wait must not cancel the child");
            }
        }

        @Test
        void pendingWaitCoalescingIsFencedByInvocation(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "task").orElseThrow();
                reg.retain(child.id(), 1, () -> {}, () -> {});
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var args =
                        Map.<String, Object>of("action", "collect", "subagent_id", child.id(), "max_wait_ms", "0");
                assertTrue(tool.execute(args, context("parent")).pending());
                reg.complete(
                        child.id(),
                        1,
                        SubagentRegistry.SubagentResult.budgetExhausted("partial", null, List.of(), "cap"));
                assertTrue(tool.execute(
                                Map.of("action", "resume", "subagent_id", child.id(), "expected_invocation", 1),
                                context("parent"))
                        .success());
                final var next = tool.execute(args, context("parent", () -> true));
                assertTrue(next.pending(), next.output());
                assertTrue(next.output().contains("\"invocation\":2"), next.output());
            }
        }

        @Test
        void coalescedWaitHonoursThreadInterruption(final JsonMapper mapper) {
            try (final var reg = registry(configuration)) {
                final var child = reg.start("parent", "task").orElseThrow();
                final var tool = new CheckSubagentsTool(reg, mapper);
                final var args =
                        Map.<String, Object>of("action", "collect", "subagent_id", child.id(), "max_wait_ms", "0");
                assertTrue(tool.execute(args, context("parent")).pending());
                Thread.currentThread().interrupt();
                try {
                    final var interrupted = tool.execute(args, context("parent"));
                    assertTrue(interrupted.output().contains("\"status\":\"cancelled\""), interrupted.output());
                    assertTrue(Thread.currentThread().isInterrupted());
                    assertFalse(child.isCancelled());
                } finally {
                    Thread.interrupted();
                }
            }
        }

        @Test
        void collectReturnsPendingWhenStillRunning(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var state = reg.start("parent", "task").orElseThrow();
            final var tool = new CheckSubagentsTool(reg, mapper);
            // a still-running sub-agent must NOT surface as a hard error: with a short max_wait_ms the
            // collect returns a neutral "pending" result the model can act on (proceed or retry later).
            final var result = tool.execute(
                    Map.of("action", "collect", "subagent_id", state.id(), "max_wait_ms", "100"), context("parent"));
            assertFalse(result.success(), result.output());
            assertTrue(result.pending(), "a still-running collect must be pending, not an error: " + result.output());
            assertTrue(result.output().contains("\"status\":\"pending\""));
        }
    }

    @Nested
    @FusionSupport(modules = CollectInterruptsOnCancelledProbeScenarioModule.class)
    class CollectInterruptsOnCancelledProbeScenario {
        @TempDir
        static Path directory;

        @Test
        void collectInterruptsOnCancelledProbe(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var state = reg.start("parent", "task").orElseThrow();
            final var tool = new CheckSubagentsTool(reg, mapper);
            // the turn's cancellation probe (not per-call) aborts the blocking collect early and returns
            // a clean "cancelled" result rather than failing or waiting the whole max_wait_ms
            final var cancelled = new AtomicBoolean(false);
            final var context = context("parent");
            final var ctx = new ToolContext(
                    context.sessionId(),
                    context.subagentId(),
                    context.subagentName(),
                    context.permissions(),
                    context.feedback(),
                    context.todos(),
                    context.statusReporter(),
                    context.usage(),
                    context.contextView(),
                    cancelled::get,
                    context.settings(),
                    context.callCancelled(),
                    context.projectDir(),
                    new DisabledSandbox(context.projectDir()),
                    context.ordinal(),
                    context.allowedTools(),
                    null,
                    context.toolRegistry());
            cancelled.set(true);
            final var result =
                    tool.execute(Map.of("action", "collect", "subagent_id", state.id(), "max_wait_ms", "5000"), ctx);
            // the turn cancelled: the collect reports it cleanly (ok, status=cancelled), not as a failure
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("\"status\":\"cancelled\""));
        }
    }

    @Nested
    @FusionSupport(modules = CollectFailsWhenNotFoundScenarioModule.class)
    class CollectFailsWhenNotFoundScenario {
        @TempDir
        static Path directory;

        @Test
        void collectFailsWhenNotFound(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "collect", "subagent_id", "unknown"), context("parent"));
            assertFalse(result.success(), result.output());
            assertTrue(result.output().contains("not found"));
        }
    }

    @Nested
    @FusionSupport(modules = CancelTerminatesRunningSubagentScenarioModule.class)
    class CancelTerminatesRunningSubagentScenario {
        @TempDir
        static Path directory;

        @Test
        void cancelTerminatesRunningSubagent(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var state = reg.start("parent", "task").orElseThrow();
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "cancel", "subagent_id", state.id()), context("parent"));
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("\"cancelled\":true"));
            assertTrue(reg.get(state.id()).isEmpty());
        }
    }

    @Nested
    @FusionSupport(modules = CancelNoopWhenAlreadyCompletedScenarioModule.class)
    class CancelNoopWhenAlreadyCompletedScenario {
        @TempDir
        static Path directory;

        @Test
        void cancelNoopWhenAlreadyCompleted(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var state = reg.start("parent", "task").orElseThrow();
            reg.complete(state.id(), SubagentRegistry.SubagentResult.success("done", "full", List.of()));
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "cancel", "subagent_id", state.id()), context("parent"));
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("\"cancelled\":false"));
            assertTrue(result.output().contains("already completed"));
        }
    }

    @Nested
    @FusionSupport(modules = ExecuteFailsWhenDisabledScenarioModule.class)
    class ExecuteFailsWhenDisabledScenario {
        @TempDir
        static Path directory;

        @Test
        void executeFailsWhenDisabled(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "poll"), context("parent"));
            assertFalse(result.success(), result.output());
            assertTrue(result.output().contains("disabled"));
        }
    }

    @Nested
    @FusionSupport(modules = ExecuteFailsWhenActionMissingScenarioModule.class)
    class ExecuteFailsWhenActionMissingScenario {
        @TempDir
        static Path directory;

        @Test
        void executeFailsWhenActionMissing(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of(), context("parent"));
            assertFalse(result.success(), result.output());
            assertTrue(result.output().contains("action is required"));
        }
    }

    @Nested
    @FusionSupport(modules = ExecuteFailsWhenInvalidActionScenarioModule.class)
    class ExecuteFailsWhenInvalidActionScenario {
        @TempDir
        static Path directory;

        @Test
        void executeFailsWhenInvalidAction(final JsonMapper mapper) {
            final var reg = registry(configuration);
            final var tool = new CheckSubagentsTool(reg, mapper);
            final var result = tool.execute(Map.of("action", "invalid"), context("parent"));
            assertFalse(result.success(), result.output());
            assertTrue(result.output().contains("Invalid action"));
        }
    }

    public static class PollReturnsEmptyListWhenNoSubagentsScenarioModule extends ConfigurationTestModule {
        public PollReturnsEmptyListWhenNoSubagentsScenarioModule() {
            super(configurationValues(PollReturnsEmptyListWhenNoSubagentsScenario.directory, Map.of()));
        }
    }

    public static class PollReturnsActiveSubagentsWithStatusScenarioModule extends ConfigurationTestModule {
        public PollReturnsActiveSubagentsWithStatusScenarioModule() {
            super(configurationValues(PollReturnsActiveSubagentsWithStatusScenario.directory, Map.of()));
        }
    }

    public static class CollectReturnsSummaryWhenCompletedScenarioModule extends ConfigurationTestModule {
        public CollectReturnsSummaryWhenCompletedScenarioModule() {
            super(configurationValues(CollectReturnsSummaryWhenCompletedScenario.directory, Map.of()));
        }
    }

    public static class CollectReturnsPendingWhenStillRunningScenarioModule extends ConfigurationTestModule {
        public CollectReturnsPendingWhenStillRunningScenarioModule() {
            super(configurationValues(CollectReturnsPendingWhenStillRunningScenario.directory, Map.of()));
        }
    }

    public static class CollectInterruptsOnCancelledProbeScenarioModule extends ConfigurationTestModule {
        public CollectInterruptsOnCancelledProbeScenarioModule() {
            super(configurationValues(CollectInterruptsOnCancelledProbeScenario.directory, Map.of()));
        }
    }

    public static class CollectFailsWhenNotFoundScenarioModule extends ConfigurationTestModule {
        public CollectFailsWhenNotFoundScenarioModule() {
            super(configurationValues(CollectFailsWhenNotFoundScenario.directory, Map.of()));
        }
    }

    public static class CancelTerminatesRunningSubagentScenarioModule extends ConfigurationTestModule {
        public CancelTerminatesRunningSubagentScenarioModule() {
            super(configurationValues(CancelTerminatesRunningSubagentScenario.directory, Map.of()));
        }
    }

    public static class CancelNoopWhenAlreadyCompletedScenarioModule extends ConfigurationTestModule {
        public CancelNoopWhenAlreadyCompletedScenarioModule() {
            super(configurationValues(CancelNoopWhenAlreadyCompletedScenario.directory, Map.of()));
        }
    }

    public static class ExecuteFailsWhenDisabledScenarioModule extends ConfigurationTestModule {
        public ExecuteFailsWhenDisabledScenarioModule() {
            super(configurationValues(
                    ExecuteFailsWhenDisabledScenario.directory, Map.of("yca.subagents.enabled", "false")));
        }
    }

    public static class ExecuteFailsWhenActionMissingScenarioModule extends ConfigurationTestModule {
        public ExecuteFailsWhenActionMissingScenarioModule() {
            super(configurationValues(ExecuteFailsWhenActionMissingScenario.directory, Map.of()));
        }
    }

    public static class ExecuteFailsWhenInvalidActionScenarioModule extends ConfigurationTestModule {
        public ExecuteFailsWhenInvalidActionScenarioModule() {
            super(configurationValues(ExecuteFailsWhenInvalidActionScenario.directory, Map.of()));
        }
    }
}
