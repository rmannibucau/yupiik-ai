/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static io.yupiik.ia.agent.bestie.worker.WorkerClosureAssertions.assertDrainRefusedWithFence;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class WorkerClosureProtocolTest {
    private static final String SCOPE = "physical-scope";

    @TempDir
    private Path home;

    private enum Scenario {
        STATUS_ONLY,
        FORGED_CREDENTIAL,
        STALE_GENERATION,
        STALE_PROCESS,
        REPLAY,
        TRUNCATED
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void protocolWithoutValidScopeReceiptRetainsDebtAndRefusesDrain(final Scenario scenario) throws Exception {
        final var peer = new InProcessPeer();
        final var operations = new CopyOnWriteArrayList<WorkerProtocol.Operation>();
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> List.of("in-process-peer"),
                        ignored -> peer,
                        TestBestieEmitter.DISCARD);
                final AutoCloseable _ = () -> exitAndAwait(peer, workers)) {
            final var mapper = support.mapper();
            final var gate = new ServiceAdmissionGate(home, support.journal(), mapper);
            workers.start(request -> {
                operations.add(request.operation());
                return new WorkerProtocol.Reply(
                        1,
                        true,
                        "ok",
                        request.revision() + 1,
                        Instant.now().plusSeconds(30).toString(),
                        null,
                        Map.of(),
                        null,
                        null);
            });
            assertSame(peer, workers.launch("run", "attempt", 1, 0, gate));
            assertFalse(workers.onExit().isDone());

            final WorkerProtocol.Launch launch;
            try (final var input = new DataInputStream(new ByteArrayInputStream(peer.launchPacket.toByteArray()))) {
                launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
            }
            try (final var watchdog = new ScheduledThreadPoolExecutor(1);
                    final var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                    final var input = new DataInputStream(Channels.newInputStream(channel));
                    final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                // Unblock a missing reply or EOF without interrupting the test thread's teardown.
                guardSocketReads(watchdog, channel);
                channel.connect(UnixDomainSocketAddress.of(launch.socket()));
                final var credential = launch.credential();
                WorkerProtocol.write(
                        mapper,
                        new WorkerProtocol.Request(
                                1,
                                scenario == Scenario.FORGED_CREDENTIAL
                                        ? (credential.startsWith("0") ? "1" : "0") + credential.substring(1)
                                        : credential,
                                launch.boot(),
                                launch.runId(),
                                launch.attempt(),
                                launch.generation(),
                                launch.revision(),
                                1,
                                "register",
                                WorkerProtocol.Operation.REGISTER,
                                peer.pid(),
                                peer.processStart(),
                                null,
                                0,
                                0,
                                null,
                                null),
                        output);

                if (scenario != Scenario.FORGED_CREDENTIAL) {
                    final var admission = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                    assertTrue(admission.allowed(), "The valid registration must reach the production handler");
                    if (scenario == Scenario.TRUNCATED) {
                        output.writeInt(512);
                        output.writeByte('{');
                        output.flush();
                        channel.shutdownOutput();
                    } else {
                        final var statusOnly = scenario == Scenario.STATUS_ONLY;
                        WorkerProtocol.write(
                                mapper,
                                new WorkerProtocol.Request(
                                        1,
                                        credential,
                                        launch.boot(),
                                        launch.runId(),
                                        launch.attempt(),
                                        launch.generation() + (scenario == Scenario.STALE_GENERATION ? 1 : 0),
                                        admission.revision(),
                                        scenario == Scenario.REPLAY ? 1 : 2,
                                        "follow-up",
                                        statusOnly
                                                ? WorkerProtocol.Operation.COMPLETE
                                                : WorkerProtocol.Operation.RESOURCES_CLOSED,
                                        peer.pid() + (scenario == Scenario.STALE_PROCESS ? 1 : 0),
                                        peer.processStart(),
                                        statusOnly ? null : SCOPE,
                                        0,
                                        0,
                                        statusOnly
                                                ? new WorkerProtocol.Completion(
                                                        new TaskOutcome(
                                                                TaskOutcome.Status.COMPLETED,
                                                                "fixture",
                                                                List.of(),
                                                                List.of(),
                                                                null,
                                                                null,
                                                                null),
                                                        Map.of(),
                                                        true,
                                                        true)
                                                : null,
                                        null),
                                output);
                        if (statusOnly) {
                            assertTrue(WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input)
                                    .allowed());
                        }
                    }
                }
                assertEquals(-1, input.read(), "No reply beyond the expected acknowledgments");
            }
            assertEquals(
                    switch (scenario) {
                        case FORGED_CREDENTIAL -> List.of();
                        case STATUS_ONLY ->
                            List.of(WorkerProtocol.Operation.REGISTER, WorkerProtocol.Operation.COMPLETE);
                        default -> List.of(WorkerProtocol.Operation.REGISTER);
                    },
                    operations);

            exitAndAwait(peer, workers);
            workers.reconcileClosures();
            assertThrows(RuntimeException.class, () -> gate.workerHandoff("attempt", 2));
            try (final var service = new ServiceControlServer(gate, () -> {}, () -> true, workers::verifyOwnership)) {
                service.start(workers.boot());
                assertDrainRefusedWithFence(home, gate);
                assertFalse(gate.workersKnownEmpty());
                assertFalse(gate.workerEffectsResolved("attempt", 1));
                assertTrue(support.journal().snapshot().entries().stream()
                        .noneMatch(entry -> "service-worker-closure".equals(entry.kind())));
            }
        }
    }

    private static void exitAndAwait(final InProcessPeer peer, final WorkerLauncher workers) throws Exception {
        // Snapshot the callback before signaling exit; the launcher removes settled children.
        final var joined = workers.onExit();
        peer.destroy(); // The fake uses our PID, so launcher.close() must never see it alive.
        joined.get(10, TimeUnit.SECONDS);
    }

    private static void guardSocketReads(final ScheduledThreadPoolExecutor watchdog, final SocketChannel channel) {
        watchdog.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        watchdog.schedule(
                () -> {
                    channel.close();
                    return null;
                },
                10,
                TimeUnit.SECONDS);
    }

    // Only process creation/exit is simulated. The launcher binds the real current PID/start time and
    // handles the real socket, frame decoding, ticket validation and durable handoff.
    private static final class InProcessPeer extends Process implements WorkerLauncher.Prelaunch {
        private final ByteArrayOutputStream launchPacket = new ByteArrayOutputStream();
        private final CompletableFuture<Process> exit = new CompletableFuture<>();
        private final ProcessHandle self = ProcessHandle.current();

        @Override
        public Process start(final List<String> command) {
            return this;
        }

        @Override
        public long pid() {
            return self.pid();
        }

        @Override
        public long hostPid() {
            return pid();
        }

        @Override
        public long localPid() {
            return pid();
        }

        @Override
        public String processStart() {
            return self.info().startInstant().orElseThrow().toString();
        }

        @Override
        public String verifyClosed(final WorkerLauncher.WorkerIdentity identity) {
            // Like the physical backend, this would close a qualified scope, but not an unregistered ticket.
            return SCOPE.equals(identity.scope()) ? "fixture-scope-released" : null;
        }

        @Override
        public ByteArrayOutputStream getOutputStream() {
            return launchPacket;
        }

        @Override
        public InputStream getInputStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public CompletableFuture<Process> onExit() {
            return exit;
        }

        @Override
        public int waitFor() throws InterruptedException {
            try {
                exit.get();
                return exitValue();
            } catch (final java.util.concurrent.ExecutionException unexpected) {
                throw new AssertionError(unexpected);
            }
        }

        @Override
        public int exitValue() {
            if (!exit.isDone()) {
                throw new IllegalThreadStateException("No explicit exit supplied");
            }
            return 0;
        }

        @Override
        public void destroy() {
            exit.complete(this);
        }

        @Override
        public void cancel() {
            destroy();
        }

        @Override
        public void close() {
            // No OS process or descriptors to release.
        }
    }
}
