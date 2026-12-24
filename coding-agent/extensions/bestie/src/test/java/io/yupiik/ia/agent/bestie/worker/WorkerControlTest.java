/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.git.BestieGitService;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget.ReservationDenied;
import io.yupiik.ia.agent.core.sandbox.TaskGitCapability;
import io.yupiik.ia.agent.core.session.SessionCreated;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerControlTest {
    @TempDir
    Path directory;

    @Test
    void pendingInvocationPollsWithoutResubmissionOrAdditionalChargeAndAllowsHeartbeats() throws Exception {
        final var tools = new AtomicInteger();
        final var invokes = new AtomicInteger();
        final var polls = new AtomicInteger();
        final var reservation = new AtomicReference<String>();
        final var polling = new CountDownLatch(1);
        final var heartbeatBetweenPolls = new CountDownLatch(1);
        final var finish = new AtomicBoolean();
        final var sequence = new AtomicInteger();
        withControl(
                request -> {
                    assertEquals(sequence.incrementAndGet(), request.sequence());
                    switch (request.operation()) {
                        case TOOL -> {
                            tools.incrementAndGet();
                            reservation.set(request.operationId());
                        }
                        case CUSTOM_INVOKE -> {
                            invokes.incrementAndGet();
                            assertEquals(reservation.get(), request.operationId());
                            assertEquals(Map.of("id", "42"), request.custom().arguments());
                            return customReply(new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, "id"));
                        }
                        case CUSTOM_POLL -> {
                            polls.incrementAndGet();
                            assertNull(request.operationId());
                            assertEquals(0, request.inputTokens());
                            assertEquals(0, request.outputTokens());
                            assertEquals(
                                    new WorkerCustomToolProtocol.Invocation("id", "mail", "rev", null),
                                    request.custom());
                            polling.countDown();
                            return customReply(
                                    finish.get()
                                            ? new WorkerCustomToolProtocol.Result("done", null, 0, true, "id")
                                            : new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, "id"));
                        }
                        case HEARTBEAT -> {
                            if (polls.get() > 0) {
                                heartbeatBetweenPolls.countDown();
                            }
                        }
                        default -> {
                            // Ordinary authenticated control acknowledgments.
                        }
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    control.register();
                    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                        final var result = executor.submit(() -> {
                            control.reserveTool();
                            return control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("id", "mail", "rev", Map.of("id", "42")));
                        });
                        assertTrue(polling.await(5, TimeUnit.SECONDS));
                        assertTrue(heartbeatBetweenPolls.await(5, TimeUnit.SECONDS));
                        finish.set(true);
                        assertEquals("done", result.get(5, TimeUnit.SECONDS).output());
                    }
                    assertEquals(1, tools.get());
                    assertEquals(1, invokes.get());
                    assertTrue(polls.get() >= 2);
                    assertFalse(control.cancelled());
                    // Acknowledge completion before close can interrupt an in-flight heartbeat reply.
                    control.complete(new WorkerProtocol.Completion(null, Map.of(), true, true));
                }),
                new AtomicReference<>(Instant.parse("2026-11-27T00:00:00Z")),
                request -> null,
                new WorkerControlConfiguration(10, 10000, 10000, 5, 100, 10000));
    }

    @Test
    void completionDrainsAnInFlightHeartbeatBeforeFixtureClose() throws Exception {
        final var heartbeatReceived = new CountDownLatch(1);
        final var releaseHeartbeat = new CountDownLatch(1);
        final var lastOperation = new AtomicReference<WorkerProtocol.Operation>();
        withControl(
                request -> {
                    lastOperation.set(request.operation());
                    if (request.operation() == WorkerProtocol.Operation.HEARTBEAT) {
                        heartbeatReceived.countDown();
                        assertTrue(assertDoesNotThrow(() -> releaseHeartbeat.await(5, TimeUnit.SECONDS)));
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    control.register();
                    assertTrue(heartbeatReceived.await(5, TimeUnit.SECONDS));
                    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                        final var completing = new CountDownLatch(1);
                        final var completion = executor.submit(() -> {
                            completing.countDown();
                            control.complete(new WorkerProtocol.Completion(null, Map.of(), true, true));
                        });
                        try {
                            assertTrue(completing.await(5, TimeUnit.SECONDS));
                            assertFalse(completion.isDone(), "Completion must await the heartbeat reply");
                        } finally {
                            releaseHeartbeat.countDown();
                        }
                        completion.get(5, TimeUnit.SECONDS);
                    }
                    assertEquals(WorkerProtocol.Operation.COMPLETE, lastOperation.get());
                }),
                new AtomicReference<>(Instant.parse("2026-11-27T00:00:00Z")),
                request -> null,
                new WorkerControlConfiguration(10, 10000, 10000, 5, 100, 10000));
    }

    @Test
    void acknowledgedScopeClosureDoesNotSendHeartbeatBeforeCompletion() throws Exception {
        final var heartbeatBeforeClosure = new CountDownLatch(1);
        final var heartbeatAfterClosure = new CountDownLatch(1);
        final var scopeClosed = new AtomicBoolean();
        final var completed = new AtomicBoolean();
        withControl(
                request -> {
                    switch (request.operation()) {
                        case HEARTBEAT ->
                            (scopeClosed.get() ? heartbeatAfterClosure : heartbeatBeforeClosure).countDown();
                        case RESOURCES_CLOSED -> {
                            scopeClosed.set(true);
                            return new WorkerProtocol.Reply(
                                    1, true, "resources-closed", 1, null, null, Map.of(), null, null);
                        }
                        case COMPLETE -> completed.set(true);
                        default -> {
                            // Registration.
                        }
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    control.register();
                    assertTrue(assertDoesNotThrow(() -> heartbeatBeforeClosure.await(5, TimeUnit.SECONDS)));
                    control.resourcesClosed(new AgentWorkerRuntime.Scope() {
                        @Override
                        public SessionRuntime runtime() {
                            throw new UnsupportedOperationException();
                        }

                        @Override
                        public String sessionId() {
                            return "session";
                        }

                        @Override
                        public String prompt(final Map<String, String> previousCheckpoints) {
                            throw new UnsupportedOperationException();
                        }

                        @Override
                        public Map<String, String> checkpoints() {
                            return Map.of();
                        }

                        @Override
                        public void cancel() {}

                        @Override
                        public boolean terminationQualified() {
                            return true;
                        }

                        @Override
                        public boolean effectsResolved() {
                            return true;
                        }

                        @Override
                        public void close() {}
                    });
                    assertFalse(assertDoesNotThrow(() -> heartbeatAfterClosure.await(250, TimeUnit.MILLISECONDS)));
                    control.complete(new WorkerProtocol.Completion(null, Map.of(), true, true));
                    assertTrue(completed.get());
                },
                new AtomicReference<>(Instant.parse("2026-11-27T00:00:00Z")),
                request -> null,
                new WorkerControlConfiguration(10, 10000, 10000, 5, 100, 10000));
    }

    @Test
    void cancellationDuringPollingNeverResubmitsOrChargesAgain() throws Exception {
        final var tools = new AtomicInteger();
        final var invokes = new AtomicInteger();
        final var polls = new AtomicInteger();
        withControl(
                request -> {
                    switch (request.operation()) {
                        case TOOL -> tools.incrementAndGet();
                        case CUSTOM_INVOKE -> {
                            invokes.incrementAndGet();
                            return customReply(new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, "id"));
                        }
                        case CUSTOM_POLL -> {
                            polls.incrementAndGet();
                            return new WorkerProtocol.Reply(1, false, "revoked", 1, null, null, Map.of(), null, null);
                        }
                        default -> {
                            // Registration and heartbeats.
                        }
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    control.register();
                    control.reserveTool();
                    assertThrows(
                            IllegalStateException.class,
                            () -> control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("id", "mail", "rev", Map.of())));
                    assertTrue(control.cancelled());
                    assertThrows(
                            IllegalStateException.class,
                            () -> control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("id", "mail", "rev", Map.of())));
                    assertEquals(1, tools.get());
                    assertEquals(1, invokes.get());
                    assertEquals(1, polls.get());
                });
    }

    @Test
    void interruptedInvocationDoesNotDispatchOrPoll() throws Exception {
        final var invokes = new AtomicInteger();
        final var polls = new AtomicInteger();
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE) {
                        invokes.incrementAndGet();
                        return customReply(new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, "id"));
                    }
                    if (request.operation() == WorkerProtocol.Operation.CUSTOM_POLL) {
                        polls.incrementAndGet();
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> assertDoesNotThrow(() -> {
                    control.register();
                    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                        final var stopped = executor.submit(() -> {
                            control.reserveTool();
                            Thread.currentThread().interrupt();
                            assertThrows(
                                    RuntimeException.class,
                                    () -> control.invokeCustom(
                                            new WorkerCustomToolProtocol.Invocation("id", "mail", "rev", Map.of())));
                            assertTrue(Thread.currentThread().isInterrupted());
                            return null;
                        });
                        stopped.get(5, TimeUnit.SECONDS);
                    }
                    assertTrue(control.cancelled());
                    assertEquals(0, invokes.get());
                    assertEquals(0, polls.get());
                }));
    }

    @Test
    void leaseCancellationStopsPendingWorkEvenWithLongPollInterval() throws Exception {
        final var invokes = new AtomicInteger();
        final var pending = new CountDownLatch(1);
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE
                            || request.operation() == WorkerProtocol.Operation.CUSTOM_POLL) {
                        if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE) {
                            invokes.incrementAndGet();
                        }
                        pending.countDown();
                        return customReply(new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, "id"));
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> assertDoesNotThrow(() -> {
                    control.register();
                    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                        final var stopped = executor.submit(() -> {
                            control.reserveTool();
                            assertThrows(
                                    IllegalStateException.class,
                                    () -> control.invokeCustom(
                                            new WorkerCustomToolProtocol.Invocation("id", "mail", "rev", Map.of())));
                            return null;
                        });
                        assertTrue(pending.await(5, TimeUnit.SECONDS));
                        clock.set(Instant.parse("2026-11-27T00:00:10Z"));
                        assertTrue(control.cancelled());
                        stopped.get(1, TimeUnit.SECONDS);
                    }
                    assertEquals(1, invokes.get());
                }),
                new AtomicReference<>(Instant.parse("2026-11-27T00:00:00Z")),
                request -> null,
                new WorkerControlConfiguration(2000, 10000, 10000, 10000, 100, 10000));
    }

    @Test
    void malformedPendingAcknowledgmentsRevokeOnInvokeAndPoll() throws Exception {
        final var invalid = List.of(
                new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, null),
                new WorkerCustomToolProtocol.Result(null, "RUNNING", null, false, "other"),
                new WorkerCustomToolProtocol.Result("output", "RUNNING", null, false, "id"),
                new WorkerCustomToolProtocol.Result(null, "RUNNING", 0, false, "id"),
                new WorkerCustomToolProtocol.Result(null, "RUNNING", null, true, "id"));
        for (final var onPoll : List.of(false, true)) {
            for (final var result : invalid) {
                final var invokes = new AtomicInteger();
                final var polls = new AtomicInteger();
                withControl(
                        request -> {
                            if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE) {
                                invokes.incrementAndGet();
                                return customReply(
                                        onPoll
                                                ? new WorkerCustomToolProtocol.Result(
                                                        null, "RUNNING", null, false, "id")
                                                : result);
                            }
                            if (request.operation() == WorkerProtocol.Operation.CUSTOM_POLL) {
                                polls.incrementAndGet();
                                return customReply(result);
                            }
                            return reply("2026-11-27T00:00:10Z");
                        },
                        (control, clock) -> {
                            control.register();
                            control.reserveTool();
                            assertThrows(
                                    SecurityException.class,
                                    () -> control.invokeCustom(
                                            new WorkerCustomToolProtocol.Invocation("id", "mail", "rev", Map.of())));
                            assertTrue(control.cancelled());
                            assertEquals(1, invokes.get());
                            assertEquals(onPoll ? 1 : 0, polls.get());
                        });
            }
        }
    }

    private WorkerProtocol.Reply customReply(final WorkerCustomToolProtocol.Result result) {
        return new WorkerProtocol.Reply(
                1, true, "custom-result", 1, "2026-11-27T00:00:10Z", null, Map.of(), null, null, result);
    }

    @Test
    void parallelInvocationsCannotBorrowOrReuseAnotherThreadsReservation() throws Exception {
        final var reservations = new ArrayList<String>();
        final var invocations = new AtomicInteger();
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.TOOL) {
                        reservations.add(request.operationId());
                    }
                    if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE) {
                        final var index = invocations.getAndIncrement();
                        assertEquals(index < 2 ? reservations.get(index) : null, request.operationId());
                        return new WorkerProtocol.Reply(
                                1,
                                true,
                                "custom-result",
                                1,
                                "2026-11-27T00:00:10Z",
                                null,
                                Map.of(),
                                null,
                                null,
                                new WorkerCustomToolProtocol.Result("ok", null, null));
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> assertDoesNotThrow(() -> {
                    control.register();
                    final var firstReserved = new CountDownLatch(1);
                    final var secondReserved = new CountDownLatch(1);
                    final var firstInvoked = new CountDownLatch(1);
                    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                        final var first = executor.submit(() -> {
                            control.reserveTool();
                            firstReserved.countDown();
                            assertTrue(secondReserved.await(5, TimeUnit.SECONDS));
                            control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("first", "mail", "revision", Map.of()));
                            firstInvoked.countDown();
                            return null;
                        });
                        final var second = executor.submit(() -> {
                            assertTrue(firstReserved.await(5, TimeUnit.SECONDS));
                            control.reserveTool();
                            secondReserved.countDown();
                            assertTrue(firstInvoked.await(5, TimeUnit.SECONDS));
                            control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("second", "mail", "revision", Map.of()));
                            control.invokeCustom(new WorkerCustomToolProtocol.Invocation(
                                    "unreserved", "mail", "revision", Map.of()));
                            return null;
                        });
                        first.get(5, TimeUnit.SECONDS);
                        second.get(5, TimeUnit.SECONDS);
                    }
                    assertEquals(3, invocations.get());
                }));
    }

    @Test
    void customInvocationUsesAuthenticatedChargedReservationAndReturnsOrdinaryDiagnostic() throws Exception {
        final var reservations = new AtomicReference<String>();
        final var invocations = new AtomicInteger();
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.TOOL) {
                        reservations.set(request.operationId());
                    }
                    if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE) {
                        invocations.incrementAndGet();
                        assertEquals(reservations.get(), request.operationId());
                        assertEquals("mail", request.custom().name());
                        assertEquals("revision", request.custom().revision());
                        assertEquals(Map.of("id", "42"), request.custom().arguments());
                        return new WorkerProtocol.Reply(
                                1,
                                true,
                                "custom-result",
                                1,
                                "2026-11-27T00:00:10Z",
                                null,
                                Map.of(),
                                null,
                                null,
                                new WorkerCustomToolProtocol.Result(null, "EXIT_NONZERO", 19));
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    control.register();
                    control.reserveTool();
                    final var result = control.invokeCustom(new WorkerCustomToolProtocol.Invocation(
                            "unique-invocation", "mail", "revision", Map.of("id", "42")));
                    assertEquals("EXIT_NONZERO", result.code());
                    assertEquals(19, result.exitCode());
                    assertFalse(control.cancelled(), "An executable failure is not transport authority revocation");
                    assertEquals(1, invocations.get());
                });
    }

    @Test
    void missingCustomAcknowledgmentRevokesWithoutRetry() throws Exception {
        final var calls = new AtomicInteger();
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.CUSTOM_INVOKE) {
                        calls.incrementAndGet();
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    control.register();
                    control.reserveTool();
                    assertThrows(
                            IllegalStateException.class,
                            () -> control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("one", "mail", "revision", Map.of())));
                    assertTrue(control.cancelled());
                    assertEquals(1, calls.get());
                });
    }

    @Test
    void observationFloodAndBlockedOwnerObserverDoNotStarveControlReservationsOrSettlement() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var blocked = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                entered.countDown();
                try {
                    release.await();
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try (final var observations = new WorkerObservationServer(
                directory.resolve("obs.sock"),
                blocked,
                auth -> new WorkerObservations.Correlation("a".repeat(64), "b".repeat(64), 1))) {
            assertEquals(0, observations.dropped());
            withControl(
                    request -> request.operation() == WorkerProtocol.Operation.SETTLE
                            ? new WorkerProtocol.Reply(1, true, "settled", 1, null, null, Map.of(), null, null)
                            : reply("2026-11-27T00:00:10Z"),
                    (control, clock) -> assertDoesNotThrow(() -> {
                        control.register();
                        final var bridge = new WorkerObservationBridge();
                        try (final var scope = bridge.attach(new WorkerProtocol.Launch(
                                1,
                                directory.resolve("c.sock").toString(),
                                "c".repeat(64),
                                "boot",
                                "run",
                                "attempt",
                                1,
                                0))) {
                            assertNotNull(scope);
                            bridge.opened(new SessionStartedEvent(null, "sabcdef", null));
                            assertTrue(entered.await(2, TimeUnit.SECONDS));
                            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                                for (int i = 0; i < 10_000; i++) {
                                    bridge.created(new SessionCreated("sabcdef"));
                                }
                                final var reservation = control.reserveRequest(10, 5);
                                control.settleRequest(reservation, 4, 2);
                                control.reserveTool();
                                assertFalse(control.cancelled());
                            });
                        }
                    }));
        } finally {
            release.countDown();
        }
    }

    @Test
    void receiptAcknowledgmentAfterExpiryCannotRenewExecutionAuthority() throws Exception {
        final var now = new AtomicReference<>(Instant.parse("2026-11-27T00:00:00Z"));
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.SETTLE) {
                        now.set(Instant.parse("2026-11-27T00:00:11Z"));
                        return new WorkerProtocol.Reply(1, true, "settled", 2, null, null, Map.of(), null, null);
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    control.register();
                    control.settleRequest("existing-operation", 10, 5);
                    assertTrue(control.cancelled());
                    assertThrows(IllegalStateException.class, control::reserveTool);
                },
                now,
                request -> null);
    }

    @Test
    void receiptOnlyAcknowledgmentCannotAuthorizeAnotherOperation() throws Exception {
        withControl(
                request -> request.operation() == WorkerProtocol.Operation.REGISTER
                        ? reply("2026-11-27T00:00:10Z")
                        : new WorkerProtocol.Reply(1, true, "settled", 2, null, null, Map.of(), null, null),
                (control, clock) -> {
                    control.register();
                    assertThrows(IllegalStateException.class, control::reserveTool);
                    assertTrue(control.cancelled());
                });
    }

    @Test
    void truncatedRegistrationReplyIsBoundedWithoutALeaseOrAdvancingClock() throws Exception {
        final var socket = directory.resolve("stalled.sock");
        try (final var support = new ArtifactTestSupport(directory);
                final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.bind(UnixDomainSocketAddress.of(socket));
            final var serving = executor.submit(() -> {
                try (final var channel = server.accept();
                        final var input = new DataInputStream(Channels.newInputStream(channel));
                        final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                    assertEquals(
                            WorkerProtocol.Operation.REGISTER,
                            WorkerProtocol.read(support.mapper(), WorkerProtocol.Request.class, input)
                                    .operation());
                    output.writeInt(128);
                    output.writeByte('{');
                    output.flush(); // A valid length with a partial body, not immediate EOF.
                    assertEquals(-1, input.read(), "The worker closes the blocked exchange on timeout");
                }
                return null;
            });
            try (final var control = new WorkerControl(
                    support.mapper(),
                    new WorkerProtocol.Launch(
                            1,
                            socket.toString(),
                            "credential",
                            "boot",
                            "run",
                            "attempt",
                            1,
                            0,
                            new WorkerControlConfiguration(null, null, 500L, null, null, null, null)),
                    Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC))) {
                final var register = executor.submit(control::register);
                final var failure = assertThrows(ExecutionException.class, () -> register.get(15, TimeUnit.SECONDS));
                assertTrue(failure.getCause() instanceof UncheckedIOException);
                assertTrue(control.cancelled());
                assertThrows(IllegalStateException.class, () -> control.reserveRequest(1, 1));
            }
            serving.get(5, TimeUnit.SECONDS);
        } finally {
            Files.deleteIfExists(socket);
        }
    }

    @Test
    void typedReportUsesRegisteredPeerAndNextSequenceAndRejectionDoesNotRevokeExecution() throws Exception {
        final var registration = new AtomicReference<WorkerProtocol.Request>();
        final var reports = new AtomicInteger();
        final var submission = new WorkerReportProtocol.Submission("report", "<p>Result</p>", "Title", "Summary", 100L);
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.REGISTER) {
                        registration.set(request);
                    } else if (WorkerReportProtocol.OPERATION.equals(request.operation())) {
                        final var peer = registration.get();
                        assertEquals(peer.sequence() + 1, request.sequence());
                        assertEquals(peer.credential(), request.credential());
                        assertEquals(peer.attempt(), request.attempt());
                        assertEquals(peer.generation(), request.generation());
                        assertEquals(peer.pid(), request.pid());
                        assertEquals(peer.processStart(), request.processStart());
                        assertEquals(submission, request.report());
                        reports.incrementAndGet();
                        return new WorkerProtocol.Reply(
                                1,
                                true,
                                "report-result",
                                1,
                                "2026-11-27T00:00:10Z",
                                null,
                                Map.of(),
                                new WorkerProtocol.ReportResult(
                                        WorkerReportProtocol.Status.REJECTED, "budget-exhausted", null, false),
                                null);
                    }
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    control.register();
                    final var result = control.submitReport(submission);
                    assertEquals(WorkerReportProtocol.Status.REJECTED, result.status());
                    assertEquals("budget-exhausted", result.failureCode());
                    assertFalse(control.cancelled());
                    control.reserveTool();
                });
        assertEquals(1, reports.get());
    }

    @Test
    void onlyValidatedControllerGitModeCreatesMediationAuthority() throws Exception {
        for (final var mode : new String[] {
            "READ_ONLY_GIT_MEDIATION", "MEDIATED_GIT_PUBLICATION", null, "", "UNQUALIFIED", "unknown", "wrong-session"
        }) {
            final var valid = "READ_ONLY_GIT_MEDIATION".equals(mode) || "MEDIATED_GIT_PUBLICATION".equals(mode);
            final var password = "a".repeat(43);
            final var registered = new ArrayList<String>();
            withControl(
                    request -> {
                        if (request.operation() == WorkerProtocol.Operation.GIT_OPEN) {
                            assertEquals("session", request.operationId());
                            return new WorkerProtocol.Reply(
                                    1,
                                    true,
                                    "git-opened",
                                    1,
                                    "2026-11-27T00:00:10Z",
                                    null,
                                    Map.of(),
                                    null,
                                    new BestieGitService.Handoff(
                                            "wrong-session".equals(mode) ? "other-session" : "session",
                                            Map.of("origin", "http://127.0.0.1:12345/git/invocation/origin.git"),
                                            "invocation",
                                            password,
                                            directory
                                                    .resolve("git-control/bridge")
                                                    .toString(),
                                            12345,
                                            "wrong-session".equals(mode) ? "READ_ONLY_GIT_MEDIATION" : mode));
                        }
                        return reply("2026-11-27T00:00:10Z");
                    },
                    (control, clock) -> {
                        control.register();
                        if (valid) {
                            final var capability = control.openGit("session", registered::add);
                            assertEquals(TaskGitCapability.Authority.valueOf(mode), capability.authority());
                            assertEquals("session", capability.session());
                            assertTrue(registered.contains(password));
                        } else {
                            assertThrows(SecurityException.class, () -> control.openGit("session", registered::add));
                            assertTrue(control.cancelled());
                            assertTrue(registered.isEmpty());
                        }
                    });
        }
    }

    @Test
    void denialDiagnosticsExposeOnlyFiniteProtocolReasons() throws Exception {
        for (final var code :
                new String[] {"expired", "reconciliation-required", "private-controller-diagnostic\nsecret", null}) {
            withControl(
                    request -> {
                        assertEquals("credential", request.credential());
                        assertEquals("boot", request.boot());
                        assertEquals("run", request.runId());
                        assertEquals("attempt", request.attempt());
                        if (request.operation() == WorkerProtocol.Operation.REGISTER) {
                            return reply("2026-11-27T00:00:10Z");
                        }
                        assertEquals(WorkerProtocol.Operation.COMPLETE, request.operation());
                        return new WorkerProtocol.Reply(1, false, code, 1, null, null, Map.of(), null, null);
                    },
                    (control, clock) -> {
                        control.register();
                        final var denied = assertThrows(
                                IllegalStateException.class,
                                () -> control.complete(new WorkerProtocol.Completion(null, Map.of(), true, false)));
                        assertEquals(
                                "Worker permission denied: "
                                        + ("expired".equals(code) || "reconciliation-required".equals(code)
                                                ? code
                                                : "unavailable"),
                                denied.getMessage());
                        assertTrue(control.cancelled());
                    });
        }
    }

    @Test
    void requestDenialRevokesExecutionAndOnlyExposesAllowlistedDiagnostics() throws Exception {
        for (final var code : List.of("budget-exhausted", "not-ready", "private-controller-diagnostic\nsecret")) {
            withControl(
                    request -> {
                        if (request.operation() == WorkerProtocol.Operation.REGISTER) {
                            return reply("2026-11-27T00:00:10Z");
                        }
                        assertEquals(WorkerProtocol.Operation.REQUEST, request.operation());
                        return new WorkerProtocol.Reply(1, false, code, 1, null, null, Map.of(), null, null);
                    },
                    (control, clock) -> {
                        control.register();
                        final var denied = assertThrows(ReservationDenied.class, () -> control.reserveRequest(1, 1));
                        assertEquals(
                                "Worker permission denied: " + (code.startsWith("private") ? "unavailable" : code),
                                denied.getMessage());
                        assertTrue(control.cancelled());
                        assertThrows(IllegalStateException.class, () -> control.reserveRequest(1, 1));
                    });
        }
    }

    @Test
    void malformedAndExpiredLeasesRevokeAuthorityAndInvokeLateCancellationOnce() throws Exception {
        for (final var lease : new String[] {"invalid", "2026-11-27T00:00:00Z"}) {
            withControl(request -> reply(lease), (control, clock) -> {
                assertThrows(RuntimeException.class, control::register);
                assertTrue(control.cancelled());
                final var cancellations = new AtomicInteger();
                control.onCancellation(cancellations::incrementAndGet);
                control.close();
                assertEquals(1, cancellations.get());
                assertThrows(IllegalStateException.class, control::reserveTool);
            });
        }
    }

    @Test
    void dispatchRequiresRegistrationAndDoesNotWriteAnUnauthorizedFrame() throws Exception {
        final var frames = new AtomicInteger();
        withControl(
                request -> {
                    frames.incrementAndGet();
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    assertThrows(IllegalStateException.class, control::reserveTool);
                    assertTrue(control.cancelled());
                });
        assertEquals(0, frames.get());
    }

    @Test
    void expiredCurrentLeaseCannotBeRevivedByALateReply() throws Exception {
        final var now = new AtomicReference<>(Instant.parse("2026-11-27T00:00:00Z"));
        withControl(
                request -> {
                    if (request.operation() == WorkerProtocol.Operation.TOOL) {
                        now.set(Instant.parse("2026-11-27T00:00:11Z"));
                    }
                    return reply("2026-11-27T00:00:20Z");
                },
                (control, clock) -> {
                    control.register();
                    // Registration grants only ten seconds; a response arriving after that cannot renew it.
                    now.set(Instant.parse("2026-11-27T00:00:09Z"));
                    assertThrows(IllegalStateException.class, control::reserveTool);
                    assertTrue(control.cancelled());
                },
                now,
                request -> request.operation() == WorkerProtocol.Operation.REGISTER
                        ? reply("2026-11-27T00:00:10Z")
                        : null);
    }

    @Test
    void leaseLossCancelsBeforeNewDispatchWithoutClaimingTermination() throws Exception {
        final var frames = new AtomicInteger();
        withControl(
                request -> {
                    frames.incrementAndGet();
                    return reply("2026-11-27T00:00:10Z");
                },
                (control, clock) -> {
                    control.register();
                    assertFalse(control.cancelled());
                    final var cancellations = new AtomicInteger();
                    control.onCancellation(cancellations::incrementAndGet);
                    clock.set(Instant.parse("2026-11-27T00:00:10Z"));
                    assertTrue(control.cancelled());
                    assertThrows(IllegalStateException.class, () -> control.reserveRequest(1, 1));
                    control.close();
                    assertEquals(1, cancellations.get());
                });
        assertEquals(1, frames.get());
    }

    @Test
    void malformedFrameAfterRegistrationRevokesImmediately() throws Exception {
        withControl(
                request ->
                        request.operation() == WorkerProtocol.Operation.REGISTER ? reply("2026-11-27T00:00:10Z") : null,
                (control, clock) -> {
                    control.register();
                    final var cancellations = new AtomicInteger();
                    control.onCancellation(cancellations::incrementAndGet);
                    assertThrows(RuntimeException.class, control::reserveTool);
                    assertTrue(control.cancelled());
                    assertEquals(1, cancellations.get());
                });
    }

    @Test
    void concurrentCancellationRegistrationRunsEachCallbackAtMostOnce() throws Exception {
        withControl(request -> reply("2026-11-27T00:00:10Z"), (control, clock) -> {
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var cancellations = new AtomicInteger();
                final var install = executor.submit(() -> control.onCancellation(cancellations::incrementAndGet));
                final var revoke = executor.submit(control::close);
                try {
                    install.get(5, TimeUnit.SECONDS);
                    revoke.get(5, TimeUnit.SECONDS);
                } catch (final Exception failure) {
                    throw new IllegalStateException(failure);
                }
                assertEquals(1, cancellations.get());
            }
        });
    }

    private WorkerProtocol.Reply reply(final String lease) {
        return new WorkerProtocol.Reply(1, true, "ok", 1, lease, null, Map.of(), null, null);
    }

    private void withControl(
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> replies, final ControlTest test)
            throws Exception {
        withControl(replies, test, new AtomicReference<>(Instant.parse("2026-11-27T00:00:00Z")), request -> null);
    }

    private void withControl(
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> replies,
            final ControlTest test,
            final AtomicReference<Instant> now,
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> initial)
            throws Exception {
        withControl(replies, test, now, initial, null);
    }

    private void withControl(
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> replies,
            final ControlTest test,
            final AtomicReference<Instant> now,
            final Function<WorkerProtocol.Request, WorkerProtocol.Reply> initial,
            final WorkerControlConfiguration settings)
            throws Exception {
        final var codecs = new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (runtime, bean) ->
                        bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                || bean.type() == JsonMapper.class
                                || bean.type() == Configuration.class
                                || bean.type() == RuntimeContainer.class
                                || bean.type() == EventSender.class
                                || bean instanceof ProvidedInstanceBean<?>;
            }

            @Override
            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                return (runtime, listener) -> false;
            }
        };
        final var socket = directory.resolve("c.sock");
        try (final var container = ConfiguringContainer.of().register(codecs).start();
                final var mapper = container.lookup(JsonMapper.class);
                final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.bind(UnixDomainSocketAddress.of(socket));
            final var serving = executor.submit(() -> {
                try (final var channel = server.accept();
                        final var input = new DataInputStream(Channels.newInputStream(channel));
                        final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                    while (true) {
                        final WorkerProtocol.Request request;
                        try {
                            request = WorkerProtocol.read(mapper.instance(), WorkerProtocol.Request.class, input);
                        } catch (final EOFException end) {
                            break;
                        }
                        final var first = initial.apply(request);
                        final var response = first == null ? replies.apply(request) : first;
                        if (response == null) {
                            output.writeInt(4);
                            output.writeBytes("null");
                            output.flush();
                        } else {
                            WorkerProtocol.write(mapper.instance(), response, output);
                        }
                    }
                }
                return null;
            });
            final var clock = new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now.get();
                }
            };
            try (final var control = new WorkerControl(
                    mapper.instance(),
                    new WorkerProtocol.Launch(
                            1, socket.toString(), "credential", "boot", "run", "attempt", 1, 0, settings),
                    clock)) {
                test.accept(control, now);
            }
            serving.get(5, TimeUnit.SECONDS);
        } finally {
            Files.deleteIfExists(socket);
        }
    }

    @FunctionalInterface
    private interface ControlTest {
        void accept(WorkerControl control, AtomicReference<Instant> now);
    }
}
