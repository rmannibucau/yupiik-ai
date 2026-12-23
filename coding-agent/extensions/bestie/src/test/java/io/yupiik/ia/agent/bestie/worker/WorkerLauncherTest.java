/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerLauncherTest {
    @TempDir
    private Path directory;

    @Test
    void inspectionDoesNotResolveExecutionPrerequisitesAndExplicitLaunchFailsClosed() {
        final var control = directory.resolve("control");
        final var resolutions = new AtomicInteger();
        try (final var support = new ArtifactTestSupport(directory);
                final var workers = WorkerLauncher.create(
                        control,
                        support.mapper(),
                        () -> {
                            resolutions.incrementAndGet();
                            throw new IllegalStateException("Qualified worker unavailable");
                        },
                        TestBestieEmitter.DISCARD)) {
            assertNotNull(workers.boot());
            assertEquals(0, resolutions.get());
            assertFalse(Files.exists(control));
            workers.start(request -> {
                throw new AssertionError("An unavailable executable cannot connect");
            });
            assertEquals(0, resolutions.get(), "Control ownership is not permission to launch");
            assertThrows(
                    IllegalStateException.class,
                    () -> workers.launch(
                            "run",
                            "attempt",
                            1,
                            1,
                            new ServiceAdmissionGate(directory, support.journal(), support.mapper())));
            final var gate = new ServiceAdmissionGate(directory, support.journal(), support.mapper());
            assertTrue(gate.workerNeverStarted("run", workers.boot(), "attempt", 1));
            assertFalse(gate.workerNeverStarted("another-run", workers.boot(), "attempt", 1));
            assertFalse(gate.workerNeverStarted("run", "another-boot", "attempt", 1));
            assertFalse(gate.workerNeverStarted("run", workers.boot(), "attempt", 2));
            assertFalse(gate.workerEffectsResolved("attempt", 1), "Non-start is not a task effect receipt");
            assertEquals(1, resolutions.get());
        }
        // A stale socket name is not ownership. Only the next lifetime-lock owner may replace it.
        try (final var support = new ArtifactTestSupport(directory);
                final var successor = WorkerLauncher.create(
                        control,
                        support.mapper(),
                        () -> {
                            throw new AssertionError("Reacquiring ownership must not launch a process");
                        },
                        TestBestieEmitter.DISCARD)) {
            successor.start(request -> {
                throw new AssertionError("No child was launched");
            });
            assertEquals(1, resolutions.get());
        }
    }

    @Test
    void repeatedDirectStartFailuresReleaseCapacityAndHandoffsBeforeRecovery() throws Exception {
        final var recover = new AtomicBoolean();
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);
                final var workers = WorkerLauncher.create(
                        directory.resolve("control"),
                        mapper,
                        () -> recover.get()
                                ? List.of(
                                        Path.of(System.getProperty("java.home"), "bin", "java")
                                                .toString(),
                                        "-XX:TieredStopAtLevel=1",
                                        "-XX:ActiveProcessorCount=2",
                                        "-XX:+UseSerialGC",
                                        "-cp",
                                        System.getProperty(
                                                "surefire.test.class.path", System.getProperty("java.class.path")),
                                        WorkerObservationProcess.class.getName(),
                                        directory.toString())
                                : List.of(directory.resolve("missing-worker").toString()),
                        TestBestieEmitter.DISCARD)) {
            final var journal = new BestieJournal(directory.resolve("journal"));
            final var gate = new ServiceAdmissionGate(directory, journal, mapper);
            workers.start(request -> new WorkerProtocol.Reply(
                    1,
                    true,
                    "ok",
                    request.revision(),
                    Instant.now().plusSeconds(60).toString(),
                    null,
                    Map.of(),
                    null,
                    null));
            for (var index = 0; index < 129; index++) {
                final var attempt = "failed-" + index;
                assertThrows(UncheckedIOException.class, () -> workers.launch("run", attempt, 1, 1, gate));
                assertTrue(gate.workerKnownClosed(attempt, 1), "A missing executable cannot own a workload");
            }
            assertTrue(gate.workersKnownEmpty());
            recover.set(true);
            final var process = workers.launch("run", "recovered", 1, 1, gate);
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            assertEquals(
                    0, process.exitValue(), "The same launcher recovers after more than its ticket capacity failures");
        }
    }

    @Test
    void escalatesATermResistantOwnedChild() throws Exception {
        final var ready = directory.resolve("ready");
        try (final var support = new ArtifactTestSupport(directory);
                final var workers = WorkerLauncher.create(
                        directory.resolve("control"),
                        support.mapper(),
                        List.of(
                                "/bin/sh",
                                "-c",
                                "trap '' TERM; : > \"$1\"; exec /bin/sleep 60",
                                "worker",
                                ready.toString()),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(directory, support.journal(), support.mapper());
            workers.start(request -> {
                throw new AssertionError("This fixture never registers");
            });
            final var control = new WorkerControlConfiguration(100L, 5000L, 5000L, 100L, 100L, 5000L, 10L);
            final var process = workers.launch("run", "attempt", 1, 0, gate, control);
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(ready) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(Files.exists(ready));
            assertTrue(process.isAlive());
            assertFalse(gate.workerKnownClosed("attempt", 1));
            workers.cancel("attempt");
            workers.onExit().get(5, TimeUnit.SECONDS);
            assertEquals(137, process.exitValue(), "TERM was ignored; the exact child required escalation");
            assertTrue(gate.workerEffectsResolved("attempt", 1), "An unregistered process never opened a task");
        }
    }

    @Test
    void deniedRegistrationAndMissingSpecCloseWithoutConstructingATask() throws Exception {
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);
                final var workers = WorkerLauncher.create(
                        directory.resolve("control"),
                        mapper,
                        List.of(
                                Path.of(System.getProperty("java.home"), "bin", "java")
                                        .toString(),
                                "-XX:TieredStopAtLevel=1",
                                "-XX:ActiveProcessorCount=2",
                                "-cp",
                                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                                StartupWorker.class.getName()),
                        TestBestieEmitter.DISCARD)) {
            final var gate =
                    new ServiceAdmissionGate(directory, new BestieJournal(directory.resolve("journal")), mapper);
            workers.start(request -> {
                assertEquals(WorkerProtocol.Operation.REGISTER, request.operation());
                final var allowed = request.attempt().equals("missing-spec");
                return new WorkerProtocol.Reply(
                        1,
                        allowed,
                        allowed ? "ok" : "revoked",
                        request.revision(),
                        allowed ? Instant.now().plusSeconds(60).toString() : null,
                        null,
                        Map.of(),
                        null,
                        null);
            });
            for (final var attempt : List.of("registration-denied", "missing-spec")) {
                final var process = workers.launch("run", attempt, 1, 1, gate);
                workers.onExit().get(15, TimeUnit.SECONDS);
                assertEquals(23, process.exitValue());
                final var evidence = gate.workerEvidence("run", workers.boot(), attempt, 1);
                assertEquals(ServiceAdmissionGate.WorkerEvidenceStatus.VERIFIED, evidence.status());
                assertTrue(evidence.effectsResolved());
            }
        }
    }

    public static final class StartupWorker {
        public static void main(final String[] args) throws Exception {
            try (final var mapper = FixtureJsonMappers.forRecords(
                    WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class)) {
                try {
                    new WorkerCommand(new WorkerCommand.Conf(), mapper, null).run();
                } catch (final IllegalStateException failure) {
                    if ("worker-execution-failed".equals(failure.getMessage()) && failure.getCause() == null) {
                        System.exit(23);
                    }
                    throw failure;
                }
            }
        }
    }

    @Test
    void backendBindFailureReleasesUnstartedHandoffAndAllowsNextAttempt() {
        final var binds = new AtomicInteger();
        try (final var support = new ArtifactTestSupport(directory);
                final var workers = WorkerLauncher.create(
                        directory.resolve("control"),
                        support.mapper(),
                        () -> List.of("unused"),
                        identity -> {
                            binds.incrementAndGet();
                            throw new IllegalStateException("Bind failed before start");
                        },
                        TestBestieEmitter.DISCARD)) {
            workers.start(request -> {
                throw new AssertionError("No process");
            });
            final var gate = new ServiceAdmissionGate(directory, support.journal(), support.mapper());
            for (var index = 0; index < 2; index++) {
                final var attempt = "bind-" + index;
                assertThrows(IllegalStateException.class, () -> workers.launch("run", attempt, 1, 1, gate));
                assertTrue(gate.workerKnownClosed(attempt, 1));
            }
            assertEquals(2, binds.get());
        }
    }

    @Test
    void prelaunchNeedsPositiveNonStartProofAndPipeFailureAlwaysRetainsDebt() {
        for (final var mode : List.of("never-started", "unknown-start", "pipe")) {
            final var home = directory.resolve(mode);
            final var closes = new AtomicInteger();
            try (final var support = new ArtifactTestSupport(home);
                    final var workers = WorkerLauncher.create(
                            home.resolve("control"),
                            support.mapper(),
                            () -> List.of("unused"),
                            identity -> new FailedPrelaunch(mode, closes),
                            TestBestieEmitter.DISCARD)) {
                workers.start(request -> {
                    throw new AssertionError("No authenticated process");
                });
                final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
                assertThrows(UncheckedIOException.class, () -> workers.launch("run", "attempt", 1, 1, gate));
                assertEquals(mode.equals("pipe") ? 0 : 1, closes.get());
                assertEquals(mode.equals("never-started"), gate.workerKnownClosed("attempt", 1), mode);
                if (mode.equals("never-started")) {
                    assertThrows(UncheckedIOException.class, () -> workers.launch("run", "retry", 1, 1, gate));
                    assertEquals(2, closes.get(), "Proven non-start removes the ticket and releases the backend");
                } else {
                    assertThrows(IllegalStateException.class, () -> workers.launch("run", "attempt", 1, 1, gate));
                    assertFalse(gate.workersKnownEmpty(), "Unknown start or failed pipe cannot imply non-launch");
                }
            }
        }
    }

    private static final class FailedPrelaunch implements WorkerLauncher.Prelaunch {
        private final String mode;
        private final AtomicInteger closes;

        private FailedPrelaunch(final String mode, final AtomicInteger closes) {
            this.mode = mode;
            this.closes = closes;
        }

        @Override
        public Process start(final List<String> command) throws IOException {
            if (!mode.equals("pipe")) {
                throw new IOException("Start failed");
            }
            return new Process() {
                @Override
                public OutputStream getOutputStream() {
                    return new OutputStream() {
                        @Override
                        public void write(final int value) throws IOException {
                            throw new IOException("Pipe failed after spawn");
                        }
                    };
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
                public int waitFor() {
                    throw new IllegalStateException("No exit proof");
                }

                @Override
                public int exitValue() {
                    throw new IllegalThreadStateException("No exit proof");
                }

                @Override
                public void destroy() {}

                @Override
                public long pid() {
                    return Long.MAX_VALUE;
                }

                @Override
                public CompletableFuture<Process> onExit() {
                    return new CompletableFuture<>();
                }
            };
        }

        @Override
        public boolean neverStarted() {
            return mode.equals("never-started");
        }

        @Override
        public long hostPid() {
            return Long.MAX_VALUE;
        }

        @Override
        public long localPid() {
            return Long.MAX_VALUE;
        }

        @Override
        public String processStart() {
            return "unknown";
        }

        @Override
        public String verifyClosed(final WorkerLauncher.WorkerIdentity identity) {
            return null;
        }

        @Override
        public void cancel() {}

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    @Test
    void observationAuthenticationIsRegisteredProcessBoundOneShotAndIndependentOfControl() throws Exception {
        final var emitter = new TestBestieEmitter();
        final var requests = new AtomicInteger();
        try (final var support = new ArtifactTestSupport(directory);
                final var workers = WorkerLauncher.create(
                        directory.resolve("control"),
                        support.mapper(),
                        List.of(
                                Path.of(System.getProperty("java.home"), "bin", "java")
                                        .toString(),
                                "-XX:TieredStopAtLevel=1",
                                "-XX:ActiveProcessorCount=2",
                                "-XX:+UseSerialGC",
                                "-cp",
                                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                                WorkerObservationProcess.class.getName(),
                                directory.toString(),
                                directory.resolve("observations.received").toString()),
                        emitter)) {
            workers.start(request -> {
                requests.incrementAndGet();
                if (request.operation() == WorkerProtocol.Operation.SETTLE) {
                    return new WorkerProtocol.Reply(
                            1, true, "settled", request.revision(), null, null, Map.of(), null, null);
                }
                return new WorkerProtocol.Reply(
                        1,
                        true,
                        "ok",
                        request.revision(),
                        Instant.now().plusSeconds(60).toString(),
                        null,
                        Map.of(),
                        null,
                        null);
            });
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            final var process = workers.launch(
                    "run-secret",
                    "attempt-secret",
                    3,
                    1,
                    new ServiceAdmissionGate(directory, support.journal(), support.mapper()));
            try {
                // Hold the fixture scope until the parent emitter has actually received both facts.
                while (emitter.events().stream()
                                        .filter(WorkerObservations.Received.class::isInstance)
                                        .count()
                                < 2
                        && process.isAlive()
                        && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                final var facts = emitter.events().stream()
                        .filter(WorkerObservations.Received.class::isInstance)
                        .map(WorkerObservations.Received.class::cast)
                        .toList();
                assertEquals(
                        2, facts.size(), "Only the one authenticated bridge can publish early session correlation");
                Files.createFile(directory.resolve("observations.received"));
                assertTrue(process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                assertEquals(0, process.exitValue(), "Fixture authentication/control checks failed");
                assertTrue(facts.stream()
                        .allMatch(event -> event.correlation()
                                .equals(new WorkerObservations.Correlation(
                                        BestieEvents.id("run-secret"), BestieEvents.id("attempt-secret"), 3))));
                assertFalse(facts.toString().contains("secret"));
                assertFalse(
                        facts.toString().contains("sabcdef"), "Worker-controlled lineage is never exported verbatim");
                assertTrue(requests.get() >= 4, "Registration/request/settlement/tool still work");
            } finally {
                if (process.isAlive()) {
                    workers.cancel("attempt-secret");
                }
            }
        }
    }

    @Test
    void emptyFixedAndDeferredCommandsNeverBecomeHostFallbacks() {
        try (final var support = new ArtifactTestSupport(directory)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> WorkerLauncher.create(
                            directory.resolve("fixed"), support.mapper(), List.of(), TestBestieEmitter.DISCARD));
            try (final var workers = WorkerLauncher.create(
                    directory.resolve("deferred"), support.mapper(), List::of, TestBestieEmitter.DISCARD)) {
                workers.start(request -> {
                    throw new AssertionError("No command can connect");
                });
                assertThrows(
                        IllegalStateException.class,
                        () -> workers.launch(
                                "run",
                                "attempt",
                                1,
                                1,
                                new ServiceAdmissionGate(directory, support.journal(), support.mapper())));
            }
        }
    }
}
