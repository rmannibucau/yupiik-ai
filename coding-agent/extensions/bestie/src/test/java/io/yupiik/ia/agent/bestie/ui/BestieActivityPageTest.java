/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BestieActivityPageTest {
    @Test
    void joinsSafeRunRecordsWithIndependentRevisionsAndNoControlAuthority() {
        final var owner = new BestieManagement.Owner("owner");
        final var reads = new AtomicInteger();
        final var observations = port(
                new BestieManagement.View(
                        "activity",
                        "7",
                        "partial",
                        "Not atomic",
                        List.of(new BestieManagement.Row(
                                "activity", "7", "Activity", Map.of("committedRevision", 7), List.of())),
                        List.of()),
                reads,
                owner);
        final var runs = port(
                new BestieManagement.View(
                        "runs",
                        "8",
                        "observed",
                        "Committed only",
                        List.of(new BestieManagement.Row(
                                "run1",
                                "3",
                                "Task",
                                Map.of(
                                        "taskId",
                                        "task1",
                                        "status",
                                        "WAITING",
                                        "claimsHeld",
                                        true,
                                        "nextEligible",
                                        "2026-11-29T12:00:00Z",
                                        "prompt",
                                        "must-not-be-disclosed"),
                                List.of(BestieManagement.Action.CANCEL))),
                        List.of()),
                reads,
                owner);
        final var view = new BestieActivityPage(observations, runs)
                .read(owner, "")
                .toCompletableFuture()
                .join();
        final var fields = view.rows().getFirst().fields();
        assertEquals(7, fields.get("committedRevision"));
        assertEquals("8", fields.get("runRecordsRevision"));
        assertEquals("observed", fields.get("runRecordsStatus"));
        final var record = (Map<?, ?>) ((List<?>) fields.get("runRecords")).getFirst();
        assertEquals("run1", record.get("runId"));
        assertEquals("3", record.get("targetRevision"));
        assertEquals("WAITING", record.get("status"));
        assertEquals("last-recorded", record.get("quality"));
        assertNull(record.get("heartbeatAt"));
        assertNull(record.get("route"));
        assertNull(record.get("limits"));
        assertEquals(true, record.get("claimsHeld"));
        assertNull(record.get("expiresAt"));
        assertFalse(record.containsKey("prompt"));
        assertFalse(view.json().toString().contains("must-not-be-disclosed"));
        assertTrue(view.actions().isEmpty());
        assertTrue(view.rows().getFirst().actions().isEmpty());
        assertEquals(2, reads.get());
    }

    @Test
    void unavailableRunObservationIsNotAnIdleSuccess() {
        final var owner = new BestieManagement.Owner("owner");
        final var observations = port(
                new BestieManagement.View(
                        "activity",
                        "7",
                        "partial",
                        "Not atomic",
                        List.of(new BestieManagement.Row("activity", "7", "Activity", Map.of(), List.of())),
                        List.of()),
                new AtomicInteger(),
                owner);
        final var unavailable = new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner caller, final String target) {
                return CompletableFuture.failedFuture(new IllegalStateException("offline"));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner caller, final BestieManagement.Command command) {
                throw new AssertionError("No mutation");
            }
        };
        final var fields = new BestieActivityPage(observations, unavailable)
                .read(owner, "")
                .toCompletableFuture()
                .join()
                .rows()
                .getFirst()
                .fields();
        assertEquals("unavailable", fields.get("runRecordsStatus"));
        assertNull(fields.get("runRecordsRevision"));
        assertEquals(List.of(), fields.get("runRecords"));
    }

    private BestieManagement.Port port(
            final BestieManagement.View view, final AtomicInteger reads, final BestieManagement.Owner owner) {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner caller, final String target) {
                assertEquals(owner, caller);
                assertEquals("", target);
                reads.incrementAndGet();
                return completedFuture(view);
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner caller, final BestieManagement.Command command) {
                throw new AssertionError("No implicit mutation");
            }
        };
    }
}
