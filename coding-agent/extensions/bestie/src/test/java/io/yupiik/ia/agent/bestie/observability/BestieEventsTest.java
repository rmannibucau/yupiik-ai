/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.observability;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.worker.WorkerObservations;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.events.SessionEndedEvent;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.opentelemetry.OpenTelemetryObservers;
import io.yupiik.ia.agent.core.session.SessionCreated;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BestieEventsTest {
    @Test
    void projectsOnlyDomainChangesAndDoesNotExportTaskContentNamesOrErrors() {
        final var emitter = new TestBestieEmitter();
        final var run = run(RunStatus.RUNNING);
        final var state = new State(Map.of(run.id(), run), Map.of(), Map.of());
        BestieEvents.committed(emitter, new State(Map.of(), Map.of(), Map.of()), state);
        BestieEvents.committed(emitter, state, state);
        assertEquals(1, emitter.events().size(), "Inspection/lease-only commits are not run transitions");
        final var event = assertInstanceOf(
                BestieObservation.RunChanged.class, emitter.events().getFirst());
        assertEquals(BestieEvents.id("run-secret"), event.runId());
        assertEquals(BestieEvents.id("task-secret"), event.taskId());
        assertEquals(BestieEvents.id("worker-secret"), event.workerId());
        assertNull(event.previous());
        assertEquals(RunStatus.RUNNING, event.status());
        assertFalse(event.toString().contains("secret"));
    }

    @Test
    void reservationsSettlementAndUncertaintyAreDistinctAndIdempotentReadsHaveNoUsageDelta() {
        final var emitter = new TestBestieEmitter();
        final var limits = new RunBudgetLedger.Limits("2030-01-01T00:00:00Z", 2, 5, 1000, 1000, 10);
        final var initial = new RunBudgetLedger.State("run-secret", limits, 1, 0, Map.of());
        final var reserved = new RunBudgetLedger.State(
                "run-secret",
                limits,
                1,
                0,
                Map.of("operation-secret", new RunBudgetLedger.Reservation(100, 20, false)));
        final var settled = new RunBudgetLedger.State(
                "run-secret", limits, 1, 0, Map.of("operation-secret", new RunBudgetLedger.Reservation(10, 5, true)));
        BestieEvents.budget(emitter, initial, reserved, 2);
        BestieEvents.budget(emitter, reserved, reserved, 2);
        BestieEvents.uncertain(emitter, run(RunStatus.RUNNING), reserved, 3);
        BestieEvents.uncertain(emitter, run(RunStatus.RECONCILIATION_REQUIRED), reserved, 3);
        BestieEvents.budget(emitter, reserved, settled, 4);
        BestieEvents.budget(emitter, settled, settled, 4);
        BestieEvents.uncertain(emitter, run(RunStatus.RECONCILIATION_REQUIRED), settled, 5);
        final var facts = emitter.events().stream()
                .map(BestieObservation.BudgetChanged.class::cast)
                .toList();
        assertEquals(
                List.of(
                        BestieObservation.BudgetStage.RESERVED,
                        BestieObservation.BudgetStage.UNCERTAIN,
                        BestieObservation.BudgetStage.SETTLED),
                facts.stream().map(BestieObservation.BudgetChanged::stage).toList());
        assertEquals(100, facts.getFirst().inputTokens());
        assertEquals(10, facts.getLast().inputTokens());
        assertEquals(5, facts.getLast().outputTokens());
        assertTrue(facts.stream().allMatch(fact -> fact.operationId().equals(BestieEvents.id("operation-secret"))));
        assertTrue(facts.stream().noneMatch(fact -> fact.toString().contains("secret")));
    }

    @Test
    void workerLifecycleProjectsTrustedRunLineageBeforeCoreFacts() {
        final var observed = new ArrayList<Map<String, Object>>();
        final var lifecycle = new ArrayList<String>();
        final var telemetry = new OpenTelemetryObservers(null, null, null, null, null, null) {
            @Override
            public void observe(final String name, final Map<String, Object> attributes) {
                assertEquals("bestie.worker.session", name);
                observed.add(attributes);
                lifecycle.add((String) attributes.get("bestie.worker.state"));
            }

            @Override
            public void onSessionStarted(final SessionStartedEvent event) {
                lifecycle.add("start");
            }

            @Override
            public void onSessionEnded(final SessionEndedEvent event) {
                lifecycle.add("end");
            }
        };
        final var adapter = new BestieOpenTelemetryObservers(telemetry);
        final var correlation = new WorkerObservations.Correlation("a".repeat(64), "b".repeat(64), 2);
        adapter.worker(new WorkerObservations.Received(correlation, "s0123", new SessionCreated("s0123")));
        adapter.worker(new WorkerObservations.Received(
                correlation, "s0123", new WorkerObservations.Session("s0123", WorkerObservations.Kind.OPENED)));
        adapter.worker(new WorkerObservations.Received(
                correlation, "s0123", new WorkerObservations.Session("s0123", WorkerObservations.Kind.CLOSED)));
        assertEquals(List.of("CREATED", "OPENED", "start", "CLOSED", "end"), lifecycle);
        assertTrue(observed.stream()
                .allMatch(value -> value.size() == 5
                        && value.get("bestie.run.id").equals(correlation.runId())
                        && value.get("bestie.worker.id").equals(correlation.workerId())
                        && value.get("bestie.worker.generation").equals(correlation.generation())
                        && value.get("session.id").equals("s0123")));
    }

    @Test
    void observerFailureCannotTurnACommittedFactIntoAnAccountingRetry() {
        final var failing = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                throw new IllegalStateException("raw-secret-error");
            }
        });
        assertDoesNotThrow(() -> BestieEvents.emit(
                failing,
                new BestieObservation.DeliveryObserved(BestieEvents.id("run"), BestieRunDelivery.Status.DELIVERED)));
    }

    private Run run(final RunStatus status) {
        final var spec = new RunSpec(
                "task-secret",
                "revision-secret",
                "config-secret",
                null,
                Map.of(),
                Map.of("prompt", "prompt-secret"),
                List.of("path-secret"),
                "2026-11-28T00:00:00Z",
                null,
                "task",
                "prompt-secret");
        return new Run(
                "run-secret",
                spec,
                "source-secret",
                "intent-secret",
                status,
                1,
                1,
                true,
                false,
                "worker-secret",
                "boot-secret",
                123,
                "process-secret",
                null,
                null,
                null,
                null,
                Map.of("checkpoint", "checkpoint-secret"),
                "raw-error-secret");
    }
}
