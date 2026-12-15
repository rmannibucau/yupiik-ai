/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ia.agent.bestie.runtime.WorkerRequestPolicy;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class BestieBudgetDefaultsTest {
    @Test
    void taskDefaultsApplyToTheWholeRun() {
        final var limits = new TaskDefinition.Limits(null, "PT10M", 5L, null, null, null, 2L, 512L, 1024L);
        new TaskValidationService().validateLimits(limits);
        assertEquals(Duration.ofHours(1), Duration.parse(limits.maxDuration()));
        assertEquals(48L, limits.maxRequests().longValue());
        assertEquals(50_000_000L, limits.maxInputTokens().longValue());
        assertEquals(1_000_000L, limits.maxOutputTokens().longValue());
        assertEquals("PT10M", limits.maxInvocationDuration());
        assertEquals(5L, limits.maxModelRoundsPerInvocation().longValue());
    }

    @Test
    void explicitFreeWorkerPolicyStillRequiresUnqualifiedTokenSentinels() {
        final var free = new WorkerRequestPolicy(
                WorkerRequestPolicy.Mode.FREE_REQUEST_COUNT,
                "free",
                "model",
                "https://example.test/chat/completions",
                WorkerRequestPolicy.Billing.FREE,
                false,
                4096);
        final var limits =
                new TaskDefinition.Limits("PT30M", null, null, 6L, Long.MAX_VALUE, Long.MAX_VALUE, 2L, 512L, 1024L);
        assertEquals("PT30M", limits.maxDuration());
        assertEquals(6L, limits.maxRequests().longValue());
        free.checkTokenPolicy(limits.maxInputTokens(), limits.maxOutputTokens());

        final var defaultTokens = new TaskDefinition.Limits(null, null, null, null, null, null, 2L, 512L, 1024L);
        assertThrows(
                IllegalArgumentException.class,
                () -> free.checkTokenPolicy(defaultTokens.maxInputTokens(), defaultTokens.maxOutputTokens()));
    }

    @Test
    void learningDefaultsOnlyBatchAttemptsAndCountPolicyDeadline() {
        final var limits = new BestieLearningLimitsConfiguration(
                null, Long.MAX_VALUE, 512L, 32L, Long.MAX_VALUE, Long.MAX_VALUE, null, null, null, 0L, null);
        assertEquals(16L, limits.maxAttempts().longValue());
        assertEquals(512L, limits.maxOutputTokens().longValue());
        assertEquals(32L, limits.maxDailyAttempts().longValue());
        assertNull(limits.maxDuration());
        assertEquals(1200L, freeLearning(null).maxBatchSeconds().longValue());
        assertEquals(300L, freeLearning(300L).maxBatchSeconds().longValue());
        assertThrows(IllegalArgumentException.class, () -> freeLearning(0L));
    }

    private BestieLearningRequestPolicy freeLearning(final Long seconds) {
        return new BestieLearningRequestPolicy(
                BestieLearningRequestPolicy.Mode.FREE_REQUEST_COUNT,
                "free",
                "model",
                "https://example.test/chat/completions",
                BestieLearningRequestPolicy.Billing.FREE,
                false,
                4096,
                seconds,
                0,
                0L,
                null,
                null,
                null);
    }
}
