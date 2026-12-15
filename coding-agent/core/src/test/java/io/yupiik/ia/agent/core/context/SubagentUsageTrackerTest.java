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
package io.yupiik.ia.agent.core.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.llm.Usage;
import java.time.Clock;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SubagentUsageTrackerTest {
    @Test
    void mergePreservesEveryRequestAndTokenOnce() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var child = new SubagentUsageTracker(parent, "child");
        final var usage = new Usage(10, 5, 15, 60, 30, 2, 0, 100);
        parent.record(usage);
        parent.recordAuxiliary(usage);
        for (int i = 0; i < 3; i++) {
            child.record(usage);
        }
        child.recordAuxiliary(usage);
        child.recordAuxiliary(usage);
        child.recordOptimization(100, 10, -5);
        parent.recordOptimization(100, 10, 10);

        child.mergeToParent();
        child.mergeToParent();

        assertEquals(7, parent.requests(), "two parent calls plus five child calls");
        assertEquals(6, parent.auxiliaryRequests());
        assertEquals(70, parent.promptTokens());
        assertEquals(700, parent.contextInputTokens());
        assertEquals(35, parent.completionTokens());
        assertEquals(14, parent.reasoningTokens());
        assertEquals(420, parent.cacheReadTokens());
        assertEquals(60, parent.auxiliaryPromptTokens());
        assertEquals(600, parent.auxiliaryContextInputTokens());
        assertEquals(30, parent.auxiliaryCompletionTokens());
        assertEquals(360, parent.auxiliaryCacheReadTokens());
        assertEquals(2, parent.optimizedOutputs());
        assertEquals(200, parent.optimizedCharsBefore());
        assertEquals(20, parent.optimizedCharsAfter());
        assertEquals(5, parent.optimizedTokensSaved());
        assertEquals(5, child.requests(), "merge retains the child's local usage");
    }

    @Test
    void emptyMergeDoesNotInventARequestAndResetStartsANewMerge() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var child = new SubagentUsageTracker(parent, "child");
        child.mergeToParent();
        child.mergeToParent();
        assertEquals(0, parent.requests());
        assertEquals(0, parent.auxiliaryRequests());

        child.reset();
        child.record(new Usage(0, 0, 0, 0, 0));
        child.mergeToParent();
        child.mergeToParent();
        assertEquals(1, parent.requests(), "a real zero-token response still counts");
        assertEquals(1, parent.auxiliaryRequests());
    }

    @Test
    void nestedMergePreservesLongTokenTotalsAndRequestCounts() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var child = new SubagentUsageTracker(parent, "child");
        final var grandchild = new SubagentUsageTracker(child, "grandchild");
        final var usage = new Usage(
                Integer.MAX_VALUE, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 0, Integer.MAX_VALUE);
        child.record(usage);
        grandchild.record(usage);
        grandchild.recordAuxiliary(usage);
        grandchild.mergeToParent();
        grandchild.mergeToParent();
        assertEquals(3, child.requests());
        assertEquals(0, parent.requests());
        child.mergeToParent();
        child.mergeToParent();

        final var expected = 3L * Integer.MAX_VALUE;
        assertEquals(3, parent.requests());
        assertEquals(3, parent.auxiliaryRequests());
        assertEquals(expected, parent.promptTokens());
        assertEquals(expected, parent.contextInputTokens());
        assertEquals(expected, parent.completionTokens());
        assertEquals(expected, parent.reasoningTokens());
        assertEquals(expected, parent.cacheReadTokens());
        assertEquals(expected, parent.auxiliaryPromptTokens());
        assertEquals(expected, parent.auxiliaryContextInputTokens());
        assertEquals(expected, parent.auxiliaryCompletionTokens());
        assertEquals(expected, parent.auxiliaryCacheReadTokens());
    }

    @Test
    void concurrentDuplicateMergesCountUsageAndOptimizationsOnce() throws Exception {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var child = new SubagentUsageTracker(parent, "child");
        child.record(new Usage(10, 5, 15, 0, 0));
        child.recordOptimization(100, 10, 20);
        try (final var executor = Executors.newFixedThreadPool(8)) {
            final var start = new CountDownLatch(1);
            final var tasks = new ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) {
                tasks.add(executor.submit(() -> {
                    start.await();
                    child.mergeToParent();
                    return null;
                }));
            }
            start.countDown();
            for (final var task : tasks) {
                task.get(10, TimeUnit.SECONDS);
            }
        }
        assertEquals(1, parent.requests());
        assertEquals(1, parent.auxiliaryRequests());
        assertEquals(10, parent.promptTokens());
        assertEquals(5, parent.completionTokens());
        assertEquals(1, parent.optimizedOutputs());
        assertEquals(20, parent.optimizedTokensSaved());
    }

    @Test
    void fullInputFromNormalAndAuxiliaryCallsSurvivesMergeAndReset() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var subagent = new SubagentUsageTracker(parent, "sub-input");
        subagent.record(new Usage(10, 5, 15, 60, 30, 2, 0, 100));
        subagent.recordAuxiliary(new Usage(100, 8, 108, 60, 0, 3, 0, 100));
        subagent.record(null);
        subagent.recordAuxiliary(null);
        assertEquals(200, subagent.contextInputTokens());
        assertEquals(110, subagent.promptTokens());
        assertEquals(2, subagent.requests());
        assertEquals(0, subagent.auxiliaryContextInputTokens());
        assertEquals(0, subagent.auxiliaryFreshTokens());
        assertEquals(0, parent.contextInputTokens());

        subagent.mergeToParent();
        assertEquals(200, parent.contextInputTokens());
        assertEquals(200, parent.auxiliaryContextInputTokens());
        assertEquals(110, parent.promptTokens());
        assertEquals(110, parent.auxiliaryPromptTokens());
        assertEquals(120, parent.auxiliaryCacheReadTokens());
        assertEquals(80, parent.auxiliaryFreshTokens());
        assertEquals(13, parent.completionTokens());
        assertEquals(5, parent.reasoningTokens());

        subagent.reset();
        assertEquals(0, subagent.contextInputTokens());
        assertEquals(0, subagent.promptTokens());
        assertEquals(0, subagent.requests());
        assertEquals(0, subagent.auxiliaryContextInputTokens());
        subagent.record(new Usage(0, 0, 0, 50, 0, 0, 0, 50));
        subagent.mergeToParent();
        assertEquals(50, subagent.contextInputTokens());
        assertEquals(250, parent.contextInputTokens());
        assertEquals(250, parent.auxiliaryContextInputTokens());
        assertEquals(110, parent.promptTokens());
        assertEquals(80, parent.auxiliaryFreshTokens());
    }

    @Test
    void toksAreKeptOffTheParentUntilMerged() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var subagent = new SubagentUsageTracker(parent, "sub-1");

        assertEquals("sub-1", subagent.subagentId());
        subagent.record(new Usage(50, 30, 80, 10, 0, 12, 0));
        subagent.record(new Usage(20, 20, 40, 5, 0, 3, 0));

        assertEquals(70, subagent.promptTokens());
        assertEquals(50, subagent.completionTokens());
        assertEquals(15, subagent.reasoningTokens());
        // before merge nothing reaches the parent
        assertEquals(0, parent.promptTokens());
        assertEquals(0, parent.auxiliaryPromptTokens());
        assertEquals(0, parent.reasoningTokens());
    }

    @Test
    void mergeRollsSubagentUsageIntoParentAuxiliary() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var subagent = new SubagentUsageTracker(parent, "sub-1");
        subagent.record(new Usage(50, 30, 80, 10, 0, 12, 0));

        subagent.mergeToParent();

        assertEquals(50, parent.auxiliaryPromptTokens());
        assertEquals(30, parent.auxiliaryCompletionTokens());
        assertEquals(10, parent.cacheReadTokens());
        assertEquals(1, parent.auxiliaryRequests());
        assertEquals(1, parent.requests());
        assertEquals(50, parent.promptTokens());
        assertEquals(12, parent.reasoningTokens(), "the merged usage must carry the reasoning tokens");
    }

    @Test
    void mergeIsCumulativeAcrossSubagents() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var a = new SubagentUsageTracker(parent, "a");
        final var b = new SubagentUsageTracker(parent, "b");
        a.record(new Usage(10, 10, 20, 0, 0));
        b.record(new Usage(20, 20, 40, 0, 0));
        a.mergeToParent();
        b.mergeToParent();
        assertEquals(30, parent.auxiliaryPromptTokens());
        assertEquals(30, parent.auxiliaryCompletionTokens());
    }

    @Test
    void concurrentMergesAreSafeAndComplete() throws Exception {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var tracker = new SubagentUsageTracker(parent, "sub-concurrent");
        final var threads = 8;
        final var executor = Executors.newFixedThreadPool(threads);
        final var done = new CountDownLatch(threads);
        try {
            for (int i = 0; i < threads; i++) {
                executor.submit(() -> {
                    try {
                        tracker.record(new Usage(5, 5, 10, 0, 0));
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(threads * 5L, tracker.promptTokens());
            assertEquals(threads * 5L, tracker.completionTokens());
            tracker.mergeToParent();
            assertEquals(threads * 5L, parent.auxiliaryPromptTokens());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void optimizationCountersAccumulateOnTheSubagentAndMergeIntoTheParent() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var subagent = new SubagentUsageTracker(parent, "sub-opt");

        // records land on the subagent, not the parent, before the merge
        subagent.recordOptimization(10_000, 1_000, 3_000);
        subagent.recordOptimization(20_000, 2_000, -200);
        assertEquals(2, subagent.optimizedOutputs());
        assertEquals(30_000, subagent.optimizedCharsBefore());
        assertEquals(3_000, subagent.optimizedCharsAfter());
        assertEquals(27_000, subagent.optimizedCharsSaved());
        assertEquals(2_800, subagent.optimizedTokensSaved());
        assertEquals(0, parent.optimizedOutputs(), "before the merge the parent must not be touched");

        subagent.mergeToParent();

        assertEquals(2, parent.optimizedOutputs());
        assertEquals(30_000, parent.optimizedCharsBefore());
        assertEquals(3_000, parent.optimizedCharsAfter());
        assertEquals(27_000, parent.optimizedCharsSaved());
        assertEquals(2_800, parent.optimizedTokensSaved());

        subagent.reset();
        assertEquals(0, subagent.optimizedOutputs());
        assertEquals(0, subagent.optimizedCharsSaved());
        assertEquals(0, subagent.optimizedTokensSaved());
        assertEquals(2_800, parent.optimizedTokensSaved());
    }

    @Test
    void nestedMergePreservesNegativeSavingsUntilDisplay() {
        final var parent = new UsageTracker(null, null, null, Clock.systemUTC());
        final var child = new SubagentUsageTracker(parent, "child");
        final var grandchild = new SubagentUsageTracker(child, "grandchild");
        parent.recordOptimization(100, 10, 20);
        grandchild.recordOptimization(100, 90, -30);
        assertEquals(0, grandchild.optimizedTokensSaved());
        grandchild.mergeToParent();
        assertEquals(1, child.optimizedOutputs());
        assertEquals(0, child.optimizedTokensSaved());
        child.mergeToParent();
        assertEquals(0, parent.optimizedTokensSaved());
        parent.recordOptimization(100, 10, 15);
        assertEquals(5, parent.optimizedTokensSaved());
    }
}
