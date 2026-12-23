/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static io.yupiik.ia.agent.bestie.worker.WorkerClosureAssertions.assertDrainRefusedWithFence;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate.WorkerEvidenceStatus;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate.WorkerLiveness;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkerClosureJoinTest {
    @TempDir
    private Path home;

    @Test
    @EnabledOnOs(OS.LINUX)
    void nativeContainmentDrainsDescendantsAfterTheStarterHasExited() throws Exception {
        Files.createDirectories(home.resolve("state/journal"));
        final var domain = LocalWorkerContainment.create(home);
        assumeTrue(domain != null, "Requires a writable delegated cgroup v2 with cgroup.kill");
        try {
            final var child =
                    WorkerProcessSupervisor.start(domain.command(List.of("/bin/sh", "-c", "/bin/sleep 60 &")));
            try {
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!domain.drain() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(LocalWorkerContainment.recover(home, domain.binding(), true));
                domain.removeEmpty();
                assertFalse(
                        LocalWorkerContainment.recover(home, domain.binding(), true),
                        "Disappearance of the bound inode is not a same-boot drain receipt");
            } finally {
                child.destroyForcibly();
                domain.drain();
            }
        } finally {
            domain.removeEmpty();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void restartJoinsPersistedScopeButDoesNotInventExitOrEffectEvidence() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var prior = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var child = new ProcessBuilder("/bin/sleep", "60").start();
            try {
                final var handoff = prior.admitted(() -> {
                    final var exact = prior.workerHandoff("attempt", 1);
                    exact.observeSpawn("run", "prior-boot", child);
                    return exact;
                });
                handoff.recordScope("run", "prior-boot", false, () -> {});
                prior.workerHandoff("unqualified", 1);
                final var current = new ServiceAdmissionGate(home, support.journal(), support.mapper());
                try (final var launcher = WorkerLauncher.create(
                        home.resolve("control"), support.mapper(), List.of("/bin/false"), TestBestieEmitter.DISCARD)) {
                    launcher.start(this::allowed, ignored -> {}, current);
                    assertFalse(current.workerKnownClosed("attempt", 1));
                    child.destroyForcibly();
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                    launcher.reconcileClosures();
                    final var drain = current.workerLocalDrain("run", "prior-boot", "attempt", 1);
                    assertTrue(drain.processesDrained());
                    assertTrue(drain.resourcesDrained());
                    assertFalse(drain.effectsResolved());
                    assertTrue(current.workerKnownClosed("attempt", 1));
                    assertNull(current.workerExitCode("attempt", 1));
                    assertFalse(current.workerLocalDrain("other", "prior-boot", "attempt", 1)
                            .resourcesDrained());
                    assertFalse(current.workersKnownEmpty(), "An unrelated handoff still owns its own debt");
                    final var revision = support.journal().snapshot().revision();
                    launcher.reconcileClosures();
                    assertEquals(revision, support.journal().snapshot().revision());
                }
            } finally {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void processOnlyReceiptCannotClearWorkerOrEffectDebt() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            gate.workerHandoff("attempt", 1).recordProcessDrain("run", "boot", () -> {});
            final var proof = gate.workerLocalDrain("run", "boot", "attempt", 1);
            assertTrue(proof.processesDrained());
            assertFalse(proof.resourcesDrained());
            assertFalse(proof.effectsResolved());
            assertFalse(gate.workerKnownClosed("attempt", 1));
            assertFalse(gate.workersKnownEmpty());
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void persistedProcessObservationDoesNotSettleAWorkerHandoff() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var child = new ProcessBuilder("/bin/sleep", "60").start();
            try {
                gate.admitted(() -> {
                    gate.workerHandoff("attempt", 1).observeSpawn("run", "boot", child);
                    return null;
                });
                final var reader = new ServiceAdmissionGate(home, support.journal(), support.mapper());
                final var snapshot = support.journal().snapshot();
                assertEquals(WorkerLiveness.LIVE, reader.workerLiveness("run", "boot", "attempt", 1));
                assertEquals(WorkerLiveness.UNVERIFIED, reader.workerLiveness("run", "different", "attempt", 1));
                assertEquals(WorkerLiveness.UNVERIFIED, reader.workerLiveness("run", "boot", "attempt", 2));
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                assertEquals(WorkerLiveness.NOT_OBSERVED, reader.workerLiveness("run", "boot", "attempt", 1));
                assertEquals(
                        WorkerEvidenceStatus.TERMINATION_UNVERIFIED,
                        reader.workerEvidence("run", "boot", "attempt", 1).status());
                assertFalse(reader.workersKnownEmpty());
                assertEquals(snapshot, support.journal().snapshot());
            } finally {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void physicalScopeAndBackendJoinSurvivesReloadAndDoesNotResolveEffectDebt() throws Exception {
        Files.createFile(home.resolve("resource"));
        final var effectsUnknown = new AtomicBoolean();
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> WorkerClosureProcess.command(home, "effects-unknown"),
                        physicalBackend(new AtomicBoolean(true)),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(request -> {
                if (request.operation() == WorkerProtocol.Operation.COMPLETE) {
                    effectsUnknown.set(!request.completion().effectsResolved());
                    return new WorkerProtocol.Reply(
                            1, false, "reconciliation-required", request.revision(), null, null, Map.of(), null, null);
                }
                return allowed(request);
            });
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Worker fixture did not exit after completion");
            workers.onExit().get(10, TimeUnit.SECONDS);
            awaitClosed(workers, gate);
            assertTrue(effectsUnknown.get(), "Backend receipt must not erase uncertain writes");
            assertTrue(gate.workerKnownClosed("attempt", 1));
            assertFalse(gate.workerKnownClosed("attempt", 2));
            final var reloaded =
                    new ServiceAdmissionGate(home, new BestieJournal(home.resolve("journal")), support.mapper());
            assertTrue(reloaded.workersKnownEmpty());
            assertEquals(1, closureCount(support));
            workers.reconcileClosures();
            assertEquals(1, closureCount(support), "Replaying the join cannot mint another receipt");
            try (final var service = new ServiceControlServer(gate, () -> {}, () -> true, workers::verifyOwnership)) {
                service.start(workers.boot());
                try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
                    assertTrue(lease.currentEvidence().ownershipResolved());
                }
            }
            assertTrue(gate.state().closed());
            assertThrows(RuntimeException.class, () -> workers.launch("run", "late", 2, 0, gate));
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"orphan", "crash"})
    void exitWithLiveDescendantCannotSubstituteForEitherWitness(final String mode) throws Exception {
        Files.createFile(home.resolve("resource"));
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> WorkerClosureProcess.command(home, mode),
                        physicalBackend(new AtomicBoolean(true)),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(this::allowed);
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            try {
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                workers.onExit().get(10, TimeUnit.SECONDS);
                assertEquals(
                        mode.equals("crash") ? 7 : 0,
                        process.exitValue(),
                        "The negative scenario must execute, not pass on an unrelated fixture failure");
                workers.reconcileClosures();
                assertFalse(gate.workersKnownEmpty());
                assertEquals(0, closureCount(support));
                assertThrows(RuntimeException.class, () -> gate.workerHandoff("attempt", 2));
                assertTrue(resourceLocked());
                assertTrue(descendant().isAlive());
                try (final var service =
                        new ServiceControlServer(gate, () -> {}, () -> true, workers::verifyOwnership)) {
                    service.start(workers.boot());
                    assertDrainRefusedWithFence(home, gate);
                    assertFalse(gate.workersKnownEmpty());
                    assertEquals(0, closureCount(support));
                }
            } finally {
                stopDescendant();
            }
        }
    }

    @Test
    void unknownBackendRetainsDebtUntilItsOwnPhysicalReceiptAndNoOtherAttemptIsReleased() throws Exception {
        Files.createFile(home.resolve("resource"));
        final var known = new AtomicBoolean();
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> WorkerClosureProcess.command(home, "closed"),
                        physicalBackend(known),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(this::allowed);
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            workers.onExit().get(10, TimeUnit.SECONDS);
            workers.reconcileClosures();
            assertFalse(gate.workersKnownEmpty());
            gate.workerHandoff("other-attempt", 2);
            known.set(true);
            workers.reconcileClosures();
            assertTrue(gate.workerKnownClosed("attempt", 1));
            assertFalse(gate.workerKnownClosed("other-attempt", 2));
            assertFalse(gate.workersKnownEmpty());
        }
    }

    @Test
    void productionJoinsYcaScopeClosureAndSpawnedWorkerExitWithoutOuterSandbox() throws Exception {
        Files.createFile(home.resolve("resource"));
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        WorkerClosureProcess.command(home, "closed"),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(this::allowed);
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            workers.onExit().get(10, TimeUnit.SECONDS);
            workers.reconcileClosures();
            assertTrue(gate.workersKnownEmpty());
            assertTrue(gate.workerEffectsResolved("attempt", 1));
            assertEquals(1, closureCount(support));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel-clean", "failed-clean"})
    void productionCleanupSurvivesRevocationAndExecutionFailure(final String mode) throws Exception {
        Files.createFile(home.resolve("resource"));
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        WorkerClosureProcess.command(home, mode),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(request -> request.operation() == WorkerProtocol.Operation.TOOL
                    ? new WorkerProtocol.Reply(
                            1, false, "revoked", request.revision(), null, null, Map.of(), null, null)
                    : allowed(request));
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(mode.equals("failed-clean") ? 1 : 0, process.exitValue());
            // The process has exited but its launcher can still be writing to the test journal.
            workers.onExit().get(10, TimeUnit.SECONDS);
            workers.reconcileClosures();
            assertTrue(gate.workersKnownEmpty());
            assertTrue(gate.workerEffectsResolved("attempt", 1));
            assertFalse(resourceLocked());
        }
    }

    @Test
    void productionExitWithoutScopeCleanupRetainsDebt() throws Exception {
        Files.createFile(home.resolve("resource"));
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        WorkerClosureProcess.command(home, "status-only"),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(this::allowed);
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            workers.onExit().get(10, TimeUnit.SECONDS);
            workers.reconcileClosures();
            assertFalse(gate.workersKnownEmpty());
            assertFalse(gate.workerEffectsResolved("attempt", 1));
            assertEquals(0, closureCount(support));
        }
    }

    @Test
    void independentBackendCanCloseAnAbruptExitWithoutResolvingEffects() throws Exception {
        Files.createFile(home.resolve("resource"));
        final var cleanup = new AtomicBoolean();
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> WorkerClosureProcess.command(home, "status-only"),
                        launch -> new WorkerLauncher.BackendClosure() {
                            @Override
                            public String verifyClosed(final WorkerLauncher.WorkerIdentity identity) {
                                throw new AssertionError("No authenticated runtime cleanup was sent");
                            }

                            @Override
                            public String verifyAbruptlyClosed(final WorkerLauncher.WorkerIdentity identity) {
                                assertEquals(launch, identity.launch());
                                assertEquals("abrupt-exit", identity.scope());
                                return cleanup.get() ? "fixture-cleanup" : null;
                            }
                        },
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(this::allowed);
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            workers.onExit().get(10, TimeUnit.SECONDS);
            assertFalse(gate.workersKnownEmpty());
            cleanup.set(true);
            awaitClosed(workers, gate);
            assertEquals(process.exitValue(), gate.workerExitCode("attempt", 1));
            assertFalse(gate.workerEffectsResolved("attempt", 1));
            assertEquals(1, closureCount(support));
        }
    }

    @Test
    void controllerCrashAfterScopeBeforeBackendReceiptCannotBeReconstructedFromExit() throws Exception {
        Files.createFile(home.resolve("resource"));
        try (final var support = new ArtifactTestSupport(home)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var workers = WorkerLauncher.create(
                    home.resolve("control"),
                    support.mapper(),
                    () -> WorkerClosureProcess.command(home, "closed"),
                    physicalBackend(new AtomicBoolean(false)),
                    TestBestieEmitter.DISCARD);
            // Close the old controller first. Its exit callback can still access the journal,
            // so drain it before starting the successor or letting @TempDir clean up.
            try (final AutoCloseable _ = () -> workers.onExit().get(10, TimeUnit.SECONDS);
                    workers) {
                workers.start(this::allowed);
                final var process = workers.launch("run", "attempt", 1, 0, gate);
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
            try (final var successor = WorkerLauncher.create(
                    home.resolve("control"),
                    support.mapper(),
                    () -> WorkerClosureProcess.command(home, "closed"),
                    physicalBackend(new AtomicBoolean(true)),
                    TestBestieEmitter.DISCARD)) {
                successor.start(this::allowed);
                successor.reconcileClosures();
                assertFalse(gate.workersKnownEmpty(), "Restart must not reconstruct a missing trusted receipt");
                assertEquals(0, closureCount(support));
            }
        }
    }

    @Test
    void receiptPublicationUsesSameGateAndVerifierFailureLeavesDurableDebt() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var handoff = gate.workerHandoff("attempt", 1);
            assertThrows(
                    IllegalStateException.class,
                    () -> handoff.closeVerified(() -> {
                        throw new IllegalStateException("Backend unknown");
                    }));
            assertFalse(gate.workersKnownEmpty());
            final var entered = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var join = CompletableFuture.runAsync(() -> handoff.closeVerified(() -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return "backend-receipt";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertThrows(RuntimeException.class, gate::tryExclusive);
            release.countDown();
            join.get(5, TimeUnit.SECONDS);
            assertTrue(gate.workersKnownEmpty());
            assertThrows(RuntimeException.class, () -> gate.workerHandoff("attempt", 2));
        }
    }

    @Test
    void replacingHomeGateDuringBackendObservationFencesReceiptCommit() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var handoff = gate.workerHandoff("attempt", 1);
            assertThrows(
                    RuntimeException.class,
                    () -> handoff.closeVerified(() -> {
                        try {
                            final var path = home.resolve("state/service/gate.lock");
                            Files.move(path, path.resolveSibling("old.lock"));
                            Files.createFile(
                                    path,
                                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                            return "backend-receipt";
                        } catch (final IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    }));
            assertFalse(gate.workersKnownEmpty());
            assertEquals(0, closureCount(support));
        }
    }

    @Test
    void replacingControllerLifetimeInodeCannotPublishLateReceipt() throws Exception {
        Files.createFile(home.resolve("resource"));
        final var known = new AtomicBoolean();
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> WorkerClosureProcess.command(home, "closed"),
                        physicalBackend(known),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(this::allowed);
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            final var path = home.resolve("control/owner.lock");
            Files.move(path, path.resolveSibling("old.lock"));
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            known.set(true);
            workers.onExit().get(10, TimeUnit.SECONDS);
            workers.reconcileClosures();
            assertFalse(gate.workersKnownEmpty());
            assertEquals(0, closureCount(support));
        }
    }

    @Test
    void failedDurableNamespaceWriteDoesNotPublishClosure() throws Exception {
        final var fail = new AtomicBoolean();
        final var journal = new BestieJournal(home.resolve("journal"), path -> {
            if (fail.get()) {
                throw new IOException("simulated namespace failure");
            }
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        try (final var support = new ArtifactTestSupport(home.resolve("json"))) {
            final var gate = new ServiceAdmissionGate(home, journal, support.mapper());
            final var handoff = gate.workerHandoff("attempt", 1);
            fail.set(true);
            assertThrows(RuntimeException.class, () -> handoff.closeVerified(() -> "backend-receipt"));
            fail.set(false);
            assertFalse(new ServiceAdmissionGate(home, new BestieJournal(home.resolve("journal")), support.mapper())
                    .workersKnownEmpty());
            handoff.closeVerified(() -> "backend-receipt");
            assertTrue(gate.workersKnownEmpty());
        }
    }

    @Test
    void drainCancellationDoesNotBecomeScopeOrBackendClosureProof() throws Exception {
        Files.createFile(home.resolve("resource"));
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> WorkerClosureProcess.command(home, "wait"),
                        physicalBackend(new AtomicBoolean(true)),
                        TestBestieEmitter.DISCARD)) {
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            workers.start(this::allowed);
            final var process = workers.launch("run", "attempt", 1, 0, gate);
            try {
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.exists(home.resolve("descendant")) && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(process.isAlive());
                assertTrue(descendant().isAlive());
                assertTrue(resourceLocked());
                try (final var service = new ServiceControlServer(
                        gate, () -> workers.cancel("attempt"), () -> true, workers::verifyOwnership)) {
                    service.start(workers.boot());
                    assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                    workers.onExit().get(10, TimeUnit.SECONDS);
                    workers.reconcileClosures();
                    assertFalse(gate.workersKnownEmpty());
                    assertEquals(0, closureCount(support));
                    assertTrue(gate.state().fenced());
                    assertFalse(gate.state().closed());
                }
            } finally {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                stopDescendant();
            }
        }
    }

    private WorkerLauncher.BackendWitness physicalBackend(final AtomicBoolean known) throws IOException {
        final var inode = Files.readAttributes(home.resolve("resource"), BasicFileAttributes.class)
                .fileKey();
        return launch -> {
            assertEquals(home, launch.home());
            assertEquals("run", launch.run());
            assertEquals("attempt", launch.attempt());
            return identity -> {
                assertEquals(launch, identity.launch());
                assertTrue(identity.pid() > 0);
                assertFalse(identity.processStart().isBlank());
                if (!"physical-scope".equals(identity.scope())) {
                    return null;
                }
                try {
                    if (!known.get()
                            || resourceLocked()
                            || !inode.equals(Files.readAttributes(home.resolve("resource"), BasicFileAttributes.class)
                                    .fileKey())) {
                        return null;
                    }
                    // This fixed backend owns precisely this fixture resource; no generic host
                    // process-tree/production sandbox qualification is being claimed.
                    return "kernel-resource-inode-released";
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            };
        };
    }

    private boolean resourceLocked() throws IOException {
        try (final var channel = FileChannel.open(home.resolve("resource"), StandardOpenOption.WRITE);
                final var lock = channel.tryLock()) {
            return lock == null;
        }
    }

    private ProcessHandle descendant() throws IOException {
        return ProcessHandle.of(Long.parseLong(Files.readString(home.resolve("descendant"))))
                .orElseThrow();
    }

    private void stopDescendant() throws Exception {
        if (Files.exists(home.resolve("descendant"))) {
            final var process = ProcessHandle.of(Long.parseLong(Files.readString(home.resolve("descendant"))));
            if (process.isPresent() && process.get().isAlive()) {
                process.get().destroyForcibly(); // cleanup only; not submitted as a production witness
                process.get().onExit().get(5, TimeUnit.SECONDS);
            }
        }
    }

    private WorkerProtocol.Reply allowed(final WorkerProtocol.Request request) {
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
    }

    private long closureCount(final ArtifactTestSupport support) {
        return support.journal().snapshot().entries().stream()
                .filter(entry -> entry.kind().equals("service-worker-closure"))
                .count();
    }

    private void awaitClosed(final WorkerLauncher workers, final ServiceAdmissionGate gate) throws Exception {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!gate.workersKnownEmpty() && System.nanoTime() < deadline) {
            workers.reconcileClosures();
            Thread.sleep(10);
        }
        assertTrue(
                gate.workersKnownEmpty(),
                Files.exists(home.resolve("fixture-error"))
                        ? Files.readString(home.resolve("fixture-error"))
                        : "No child exception");
    }
}
