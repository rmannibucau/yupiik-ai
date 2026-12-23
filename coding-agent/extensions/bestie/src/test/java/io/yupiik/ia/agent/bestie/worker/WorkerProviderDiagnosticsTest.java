/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieServicePages;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Failure;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Kind;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Outcome;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation.Phase;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Timeout(15)
@Isolated("WorkerObservationBridge attaches a process-wide JUL handler")
class WorkerProviderDiagnosticsTest {
    private static final String RUN = "canonical-run";
    private static final String SESSION = "s0123456789abcdef";
    private static final String CREDENTIAL = "c".repeat(64);

    @Test
    void authenticatedFailuresAreProjectedForTheCanonicalRun(@TempDir final Path directory) throws Exception {
        final var correlation = new WorkerObservations.Correlation(BestieEvents.id(RUN), BestieEvents.id("attempt"), 2);
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(1),
                    8192,
                    16384);
            final var emitter = new TestBestieEmitter();
            try (final var server = new WorkerObservationServer(
                    directory.resolve("obs.sock"),
                    emitter,
                    auth -> CREDENTIAL.equals(auth.credential())
                            ? new WorkerObservationServer.Authorized(
                                    correlation, RUN, correlation.workerId(), "pinned-task-revision")
                            : null,
                    diagnostics)) {
                final var bridge = new WorkerObservationBridge();
                assertEquals(0, server.dropped());
                try (final var scope = bridge.attach(launch(directory, "d".repeat(64)))) {
                    assertNotNull(scope);
                    bridge.opened(new SessionStartedEvent(null, SESSION, null));
                    request(bridge, Kind.MAIN, Outcome.FAILED, Failure.BUDGET_DENIED);
                }
                final var root = Logger.getLogger("");
                final var originalHandlers = List.of(root.getHandlers());
                try (final var scope = bridge.attach(launch(directory, CREDENTIAL))) {
                    assertNotNull(scope);
                    bridge.opened(new SessionStartedEvent(null, SESSION, null));
                    request(bridge, Kind.MAIN, Outcome.SUCCESS, null);
                    request(bridge, Kind.MAIN, Outcome.CANCELLED, null);
                    request(bridge, Kind.MAIN, Outcome.FAILED, null);
                    request(bridge, Kind.MAIN, Outcome.FAILED, Failure.AUTH_REQUIRED);
                    request(bridge, Kind.MAIN, Outcome.FAILED, Failure.AUTH_REQUIRED);
                    request(bridge, Kind.AUXILIARY, Outcome.FAILED, Failure.AUTH_REQUIRED);
                    request(bridge, Kind.AUXILIARY, Outcome.FAILED, Failure.HTTP_THROTTLED);
                    // Send the synthetic exception only to the bridge, not other JVM log handlers.
                    final var capture = Arrays.stream(root.getHandlers())
                            .filter(handler -> !originalHandlers.contains(handler))
                            .findFirst()
                            .orElseThrow();
                    final var error = new LogRecord(Level.SEVERE, "private-worker-message");
                    error.setThrown(new IllegalStateException("private-worker-cause"));
                    capture.publish(error);
                    capture.publish(error);
                    awaitDiagnostics(diagnostics, 4);
                }
                try (final var scope = bridge.attach(launch(directory, CREDENTIAL))) {
                    assertNotNull(scope);
                }
                awaitDiagnostics(diagnostics, 5);
            }
            final var page = new BestieServicePages(support.mapper(), support.journal()).diagnostics(diagnostics);
            final var owner = new BestieManagement.Owner("owner");
            final var rows = page.read(owner, RUN).toCompletableFuture().join().rows();
            assertEquals(5, rows.size());
            assertEquals(
                    1,
                    rows.stream()
                            .filter(row ->
                                    "worker".equals(row.fields().get("phase")) && "WORKER_ERROR".equals(row.title()))
                            .count());
            assertTrue(rows.stream().anyMatch(row -> "SESSION_NOT_OBSERVED".equals(row.title())));
            assertEquals(
                    2,
                    rows.stream()
                            .filter(row -> "AUTH_REQUIRED".equals(row.fields().get("reasonCode")))
                            .count());
            assertTrue(rows.stream()
                    .anyMatch(row -> "provider-auxiliary".equals(row.fields().get("phase"))
                            && row.fields().get("detail").toString().contains("quota")));
            assertTrue(rows.stream()
                    .allMatch(row -> "pinned-task-revision".equals(row.fields().get("definitionRevision"))));
            assertTrue(page.read(owner, correlation.runId())
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .isEmpty());
            final var persisted = diagnostics.list(RUN, 10).toString();
            for (final var sentinel : new String[] {
                SESSION,
                CREDENTIAL,
                "private-provider",
                "private-model",
                "BUDGET_DENIED",
                "private-worker-message",
                "private-worker-cause"
            }) {
                assertFalse(persisted.contains(sentinel));
            }
        }
    }

    @Test
    void missingCompletionRetainsTurnAndWorkerFailureWithoutMessages(@TempDir final Path directory) throws Exception {
        final var correlation = new WorkerObservations.Correlation(BestieEvents.id(RUN), BestieEvents.id("attempt"), 2);
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(1),
                    8192,
                    16384);
            final var bridge = new WorkerObservationBridge();
            try (final var server = new WorkerObservationServer(
                    directory.resolve("obs.sock"),
                    new TestBestieEmitter(),
                    auth -> new WorkerObservationServer.Authorized(correlation, RUN, correlation.workerId(), "rev"),
                    diagnostics)) {
                assertEquals(0, server.dropped());
                try (final var scope = bridge.attach(launch(directory, CREDENTIAL))) {
                    assertNotNull(scope);
                    bridge.opened(new SessionStartedEvent(null, SESSION, null));
                    bridge.failedTurn(new TurnObservation.Result(
                            "private-answer",
                            TurnObservation.Outcome.FAILED,
                            TurnObservation.Failure.INTERNAL,
                            List.of(
                                    "java.lang.IllegalStateException",
                                    "Lock acquisition: OS_DEADLOCK",
                                    "    at io.yupiik.ia.Example.run:42")));
                    bridge.executionFailed(
                            new IllegalStateException("private-message", new IOException("/tmp/private")));
                }
                awaitDiagnostics(diagnostics, 2);
            }
            diagnostics.controlDenied(
                    RUN, correlation.workerId(), "rev", WorkerProtocol.Operation.REQUEST, "budget-exhausted");
            diagnostics.workerExited(RUN, correlation.workerId(), "rev", 1);
            final var page = new BestieServicePages(support.mapper(), support.journal()).diagnostics(diagnostics);
            final var rows = page.read(new BestieManagement.Owner("owner"), RUN)
                    .toCompletableFuture()
                    .join()
                    .rows();
            assertEquals(4, rows.size(), rows::toString);
            final var text = rows.toString();
            for (final var expected : List.of(
                    "TURN_INTERNAL",
                    "OS_DEADLOCK",
                    "Example.run:42",
                    "EXECUTION_FAILED",
                    "Caused by: java.io.IOException",
                    "REQUEST_DENIED",
                    "budget-exhausted",
                    "exited with code 1")) {
                assertTrue(text.contains(expected), text);
            }
            assertFalse(text.contains("private"));
            assertFalse(text.contains(CREDENTIAL));
        }
    }

    private static void awaitDiagnostics(final DiagnosticService diagnostics, final int count)
            throws InterruptedException {
        final var until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (diagnostics.list(RUN, 10).size() < count && System.nanoTime() < until) {
            Thread.sleep(10);
        }
    }

    private static WorkerProtocol.Launch launch(final Path directory, final String credential) {
        return new WorkerProtocol.Launch(
                1,
                directory.resolve("worker.sock").toString(),
                credential,
                "boot",
                "not-the-canonical-run",
                "attempt",
                2,
                1);
    }

    private static void request(
            final WorkerObservationBridge bridge, final Kind kind, final Outcome outcome, final Failure failure) {
        final var id = UUID.randomUUID().toString();
        bridge.provider(new ProviderRequestObservation(
                id,
                null,
                SESSION,
                null,
                "private-provider",
                "private-model",
                kind,
                Phase.STARTED,
                null,
                0,
                0,
                0,
                0,
                null,
                Instant.now(),
                0,
                -1));
        bridge.provider(new ProviderRequestObservation(
                id,
                null,
                SESSION,
                null,
                "private-provider",
                "private-model",
                kind,
                Phase.COMPLETED,
                outcome,
                0,
                1,
                0,
                0,
                null,
                Instant.now(),
                0,
                -1,
                failure));
    }
}
