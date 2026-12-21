/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.core.question.Question;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class BestieForegroundFeedbackTest {
    @Test
    void saveAndRunRequireSeparateSingleUseChallengesAndExactAnswers() throws Exception {
        final var shell = new BestieForegroundShell(() -> true);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                final var save = executor.submit(() -> shell.feedbackGate().ask(List.of(question("save", "SAVE"))));
                final var first = pending(shell);
                assertEquals("SAVE exact immutable command", first.get("prompt"));
                assertEquals(List.of("Confirm", "Cancel"), first.get("options"));
                assertTrue((long) first.get("expiresInMillis") > 0);
                assertTrue((long) first.get("expiresInMillis") <= 120000);
                assertEquals(first.get("challengeId"), shell.feedback().get("challengeId"), "Polling is read-only");
                final var saveId = (String) first.get("challengeId");
                assertFalse(shell.answer("wrong", "Confirm"));
                assertFalse(shell.answer(saveId, "yes"));
                assertEquals(Map.of(), shell.feedbackGate().ask(List.of(question("parallel", "RUN"))));
                assertTrue(shell.answer(saveId, "Confirm"));
                assertFalse(shell.answer(saveId, "Confirm"));
                assertEquals(Map.of("bestie-task-save", "Confirm"), save.get(2, TimeUnit.SECONDS));

                final var run = executor.submit(() -> shell.feedbackGate().ask(List.of(question("run", "RUN"))));
                final var second = pending(shell);
                final var runId = (String) second.get("challengeId");
                assertNotEquals(saveId, runId);
                assertEquals("RUN exact immutable command", second.get("prompt"));
                assertFalse(shell.answer(saveId, "Confirm"), "SAVE consent must not authorize RUN");
                assertTrue(shell.answer(runId, "Cancel"));
                assertEquals(Map.of(), run.get(2, TimeUnit.SECONDS));
                assertFalse(shell.answer(runId, "Confirm"));
                assertEquals(Map.of("status", "idle"), shell.feedback());
            } finally {
                shell.closeFeedback();
            }
        }
    }

    @Test
    void revocationDeniesAndReleasesWaiterWithoutBrowserPolling() throws Exception {
        try (final var credentials = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"), statefulJwt());
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var token = "Bearer " + credentials.pair(credentials.createPairing());
            final var shell = new BestieForegroundShell(() -> credentials.permits(token, "manage"));
            try {
                final var result = executor.submit(() -> shell.feedbackGate().ask(List.of(question("save", "SAVE"))));
                final var id = (String) pending(shell).get("challengeId");
                credentials.revoke(token);
                assertEquals(Map.of(), result.get(2, TimeUnit.SECONDS));
                assertFalse(shell.answer(id, "Confirm"));
                assertEquals(Map.of(), shell.feedbackGate().ask(List.of(question("run", "RUN"))));
            } finally {
                shell.closeFeedback();
            }
        }
    }

    @Test
    void turnClosureAndInterruptionDenyPendingFeedback() throws Exception {
        for (final var interrupt : List.of(false, true)) {
            final var shell = new BestieForegroundShell(() -> true);
            final var result = new CompletableFuture<Map<String, Object>>();
            final var thread = Thread.ofVirtual().start(() -> {
                result.complete(shell.feedbackGate().ask(List.of(question("save", "SAVE"))));
            });
            try {
                final var id = (String) pending(shell).get("challengeId");
                if (interrupt) {
                    thread.interrupt();
                } else {
                    shell.closeFeedback();
                }
                assertEquals(Map.of(), result.get(2, TimeUnit.SECONDS));
                assertFalse(shell.answer(id, "Confirm"));
            } finally {
                shell.closeFeedback();
                thread.join(2000);
            }
        }
    }

    @Test
    void unsupportedFeedbackAndOversizedQuestionsAreDeniedAndTurnHasFiniteBudget() throws Exception {
        final var shell = new BestieForegroundShell(() -> true);
        assertEquals(Map.of(), shell.feedbackGate().ask(List.of()));
        assertEquals(
                Map.of(),
                shell.feedbackGate()
                        .ask(List.of(new Question("generic", "approve", List.of("Confirm", "Cancel"), false))));
        assertEquals(
                Map.of(),
                shell.feedbackGate()
                        .ask(List.of(new Question(
                                "bestie-task-large", "x".repeat(65537), List.of("Confirm", "Cancel"), false))));
        assertEquals(
                Map.of(),
                shell.feedbackGate()
                        .ask(List.of(
                                new Question("bestie-task-multiple", "approve", List.of("Confirm", "Cancel"), true))));
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (var i = 0; i < 16; i++) {
                    final var question = question("save-" + i, "SAVE");
                    final var result =
                            executor.submit(() -> shell.feedbackGate().ask(List.of(question)));
                    assertTrue(shell.answer((String) pending(shell).get("challengeId"), "Cancel"));
                    assertEquals(Map.of(), result.get(2, TimeUnit.SECONDS));
                }
                assertEquals(Map.of(), shell.feedbackGate().ask(List.of(question("exhausted", "RUN"))));
            } finally {
                shell.closeFeedback();
            }
        }
    }

    private Question question(final String id, final String action) {
        return new Question(
                "bestie-task-" + id, action + " exact immutable command", List.of("Confirm", "Cancel"), false);
    }

    private Map<String, Object> pending(final BestieForegroundShell shell) throws InterruptedException {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() - deadline < 0) {
            final var value = shell.feedback();
            if ("pending".equals(value.get("status"))) {
                return value;
            }
            Thread.sleep(5);
        }
        return fail("No feedback challenge published");
    }
}
