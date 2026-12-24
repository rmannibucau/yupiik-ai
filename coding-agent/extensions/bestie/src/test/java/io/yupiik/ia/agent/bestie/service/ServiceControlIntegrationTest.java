/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.OwnerOrphanRecovery;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceControlIntegrationTest {
    private static JsonMapper mapper;

    @BeforeAll
    static void openMapper() {
        // Control and foreground records here use built-in scalar/map codecs only.
        mapper = TestJsonMappers.forModels(key -> Optional.empty(), Object.class);
    }

    @AfterAll
    static void closeMapper() {
        if (mapper != null) {
            mapper.close();
        }
    }

    @TempDir
    Path root;

    @Test
    void ownerCheckDoesNotRepairAnInterruptedJournalAtChallengeOrReply() throws Exception {
        final var home = root.resolve("owner-check");
        final var gate = gate(home);
        final var active = home.resolve("state/journal/journal.bin");
        final var run = "a".repeat(64);
        final var dispatched = new AtomicInteger();
        final byte[] partial = {0x42, 0x53};
        try (final var controller = emptyController(gate)) {
            controller.start(
                    "fixture-controller",
                    () -> {},
                    current -> {
                        throw new AssertionError("Unexpected learning request");
                    },
                    (expected, payload) -> {
                        dispatched.incrementAndGet();
                        Files.write(active, partial, StandardOpenOption.APPEND);
                        return "unused";
                    });
            final var complete = Files.readAllBytes(active);
            final var incomplete = Arrays.copyOf(complete, complete.length + partial.length);
            System.arraycopy(partial, 0, incomplete, complete.length, partial.length);
            Files.write(active, partial, StandardOpenOption.APPEND);
            assertEquals("blocked", OwnerOrphanRecovery.check(home, run, 1).get("status"));
            assertArrayEquals(incomplete, Files.readAllBytes(active));
            assertEquals(0, dispatched.get());

            gate.state(); // Simulate ordinary writer recovery in the fixture, not in the check.
            assertArrayEquals(complete, Files.readAllBytes(active));
            assertEquals("blocked", OwnerOrphanRecovery.check(home, run, 1).get("status"));
            assertArrayEquals(incomplete, Files.readAllBytes(active));
            assertEquals(1, dispatched.get());
        }
    }

    @Test
    void authenticatedDrainLogsInitialGateContentionWithoutFencing() throws Exception {
        final var gate = gate(root.resolve("busy-drain"));
        final var logged = new CompletableFuture<String>();
        final var logger = Logger.getLogger(ServiceControlServer.class.getName());
        final var capture = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                logged.complete(record.getMessage());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(capture);
        try (final var controller = new ServiceControlServer(gate, () -> {}, () -> true)) {
            controller.start("busy-controller");
            final var before = gate.state();
            try (final var lease = gate.exclusive()) {
                lease.verify();
                assertThrows(
                        IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(gate.home()));
                assertEquals(
                        "Bestie authenticated service drain did not complete: acquire-initial-admission-gate",
                        logged.get(5, TimeUnit.SECONDS));
                assertEquals(before, gate.state());
            }
        } finally {
            logger.removeHandler(capture);
        }
    }

    @Test
    void separateJvmOwnerDrainsActualDescendantResourceWithoutWaitingForOwnerExit() throws Exception {
        final var home = root.resolve("remote-resource");
        try (final var foreground = new Child(home, "resource:verified");
                final var controller = new Child(home, "empty")) {
            assertTrue(resourceLocked(home));
            final var gate = gate(home);
            try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().foregroundResourcesDrained());
                assertTrue(lease.currentEvidence().ownershipResolved());
                assertFalse(resourceLocked(home), "Actual resource release accompanies the generation receipt");
                assertTrue(foreground.process.isAlive(), "Closure is not inferred from frontend JVM exit");
                assertTrue(controller.process.isAlive());
            }
            assertTrue(gate.foregroundClosed());
            assertThrows(RuntimeException.class, () -> gate.admitted(() -> "late dispatch"));
        }
    }

    @Test
    void remoteCallbackReturnDoesNotClearLivingResourceAndReconciliationNeedsPositiveEvidence() throws Exception {
        final var home = root.resolve("remote-pending");
        final var gate = gate(home);
        try (final var foreground = new Child(home, "resource:pending");
                final var controller = emptyController(gate)) {
            controller.start("controller");
            final var client = new ServiceControlClient(gate);
            assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertTrue(resourceLocked(home));
            assertTrue(gate.state().fenced());
            assertFalse(gate.state().closed());
            assertFalse(gate.foregroundClosed());
            foreground.stop(); // explicit pipe barrier releases resource and reconciles this generation only
            assertFalse(resourceLocked(home));
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().ownershipResolved());
            }
        }
    }

    @Test
    void remoteOwnerDeathWithLivingDescendantCannotEstablishServiceClosure() throws Exception {
        final var home = root.resolve("remote-crash");
        try (final var foreground = new Child(home, "resource:verified");
                final var controller = new Child(home, "empty")) {
            final var descendant = ProcessHandle.of(Long.parseLong(Files.readString(home.resolve("resource.pid"))))
                    .orElseThrow();
            try {
                foreground.process.destroyForcibly();
                assertTrue(foreground.process.waitFor(5, TimeUnit.SECONDS));
                assertTrue(descendant.isAlive());
                assertTrue(resourceLocked(home));
                assertTrue(controller.process.isAlive());
                final var gate = gate(home);
                assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
                assertFalse(gate.foregroundClosed());
                assertFalse(gate.state().closed());
                assertTrue(gate.state().fenced());
            } finally {
                descendant.destroyForcibly(); // test cleanup, never a production reconciliation witness
                descendant.onExit().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void forgedRemoteOwnerKeyCannotCancelActualResource() throws Exception {
        final var home = root.resolve("remote-forged");
        final var gate = gate(home);
        try (final var foreground = new Child(home, "resource:verified");
                final var controller = emptyController(gate)) {
            controller.start("controller");
            final Path credential;
            try (final var names = Files.list(home.resolve("state/service"))) {
                credential = names.filter(path -> path.getFileName().toString().endsWith(".k"))
                        .findFirst()
                        .orElseThrow();
            }
            final var original = Files.readAllBytes(credential);
            Files.write(credential, new byte[32]);
            final var client = new ServiceControlClient(gate);
            assertTrue(foreground.process.isAlive());
            assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertTrue(resourceLocked(home));
            assertFalse(gate.foregroundClosed());
            Files.write(credential, original);
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().ownershipResolved());
                assertFalse(resourceLocked(home));
            }
        }
    }

    private boolean resourceLocked(final Path home) throws IOException {
        try (final var channel = FileChannel.open(home.resolve("resource.lock"), StandardOpenOption.WRITE);
                final var lock = channel.tryLock()) {
            return lock == null;
        }
    }

    @Test
    void staleGenerationRevisionAndReplayCannotRetireRemoteOwner() throws Exception {
        final var home = root.resolve("remote-stale");
        final var gate = gate(home);
        try (final var foreground = new Child(home, "resource:verified");
                final var controller = emptyController(gate)) {
            controller.start("controller");
            final ServiceAdmissionGate.State fence;
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                fence = gate.publish(gate.state().generation(), true, ServiceControlChannel.nonce(), false);
            }
            final Path credential;
            try (final var names = Files.list(home.resolve("state/service"))) {
                credential = names.filter(path -> path.getFileName().toString().endsWith(".k"))
                        .findFirst()
                        .orElseThrow();
            }
            final var name = credential.getFileName().toString();
            final var socket = credential.resolveSibling(name.substring(0, name.length() - 2));
            final var key = ServiceControlChannel.key(credential);
            String replay = null;
            for (final var invalid : List.of("generation", "revision", "replay")) {
                try (final var channel = ServiceControlChannel.connect(socket)) {
                    final var wire = new ServiceControlChannel(channel);
                    final var hello = wire.read(key);
                    final var request = hello + ":" + ("generation".equals(invalid) ? "stale" : fence.generation())
                            + ":" + ("revision".equals(invalid) ? "0" : fence.revision())
                            + ":" + fence.request() + ":drain";
                    wire.write(key, "replay".equals(invalid) ? replay : request);
                    assertThrows(IOException.class, () -> wire.read(key));
                    replay = request;
                }
                assertTrue(resourceLocked(home));
                assertFalse(gate.foregroundClosed());
            }
            assertTrue(foreground.process.isAlive());
            try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().ownershipResolved());
            }
        }
    }

    @Test
    void callbackRegistrationAfterFenceRetiresRatherThanPublishingALateEndpoint() throws Exception {
        final var home = root.resolve("late-registration");
        final var gate = gate(home);
        try (final var owner = new BestieForegroundOwnership(
                        home, new BestieJournal(home.resolve("state/journal")), mapper)
                .attach("late")) {
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                gate.publish("controller", true, ServiceControlChannel.nonce(), false);
            }
            assertFalse(gate.foregroundClosed());
            owner.onDrain(() -> owner.closeVerified((id, generation) -> true));
            assertTrue(gate.foregroundClosed());
            assertThrows(RuntimeException.class, owner::beginTurn);
            try (final var names = Files.list(home.resolve("state/service"))) {
                assertFalse(names.anyMatch(path -> path.getFileName().toString().endsWith(".k")));
            }
            assertTrue(gate.state().fenced());
        }
    }

    @Test
    void controllerCloseIsBoundedAndRetainsOwnershipUntilIterationReturns() throws Exception {
        final var home = root.resolve("close-iteration");
        try (final var controller = new Child(home, "close-pending")) {
            final var gate = gate(home);
            controller.closePendingIteration();
            assertFalse(gate.state().closed(), "An active iteration cannot be reported as resource closure");
            assertFalse(new ServiceControlClient(gate).observe().ready(), "Close revokes the private listener");
            controller.releaseIteration();
            assertFalse(gate.state().closed(), "Listener shutdown is not a successful authenticated drain");
        }
    }

    @Test
    void controlCallbackCannotJoinItsOwnHandlerOrPublishClosure() throws Exception {
        final var gate = gate(root.resolve("self-close"));
        final var server = new AtomicReference<ServiceControlServer>();
        final var failure = new CompletableFuture<IllegalStateException>();
        try (final var controller = new ServiceControlServer(
                gate,
                () -> {
                    try {
                        server.get().close();
                        failure.completeExceptionally(new AssertionError("Handler cannot join itself"));
                    } catch (final IllegalStateException pending) {
                        failure.complete(pending);
                        throw pending;
                    }
                },
                () -> true)) {
            server.set(controller);
            controller.start("self-close-controller");
            final var key = ServiceControlChannel.key(gate.home().resolve("state/service/key"));
            try (final var socket = ServiceControlChannel.connect(gate.home().resolve("state/service/s"))) {
                final var wire = new ServiceControlChannel(socket);
                wire.write(
                        key,
                        wire.read(key) + ":" + ServiceControlChannel.nonce() + ":" + ServiceControlChannel.nonce()
                                + ":drain");
                assertTrue(failure.get(5, TimeUnit.SECONDS).getMessage().contains("cannot join itself"));
            }
        }
        assertTrue(gate.state().fenced());
        assertFalse(gate.state().closed());
        assertFalse(new ServiceControlClient(gate).observe().ready());
    }

    @Test
    void controllerIterationMustReturnBeforeClosureAndOperationLeaseExcludesAnotherProcess() throws Exception {
        final var home = root.resolve("iteration");
        try (final var controller = new Child(home, "learning-pending");
                final var contender = new Child(home, "try-gate")) {
            final var gate = gate(home);
            final var client = new ServiceControlClient(gate);
            assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertTrue(gate.state().fenced());
            assertFalse(gate.state().closed(), "Learning still owns the iteration despite empty worker history");
            assertFalse(client.observe().ready());
            controller.releaseIteration();
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().ownershipResolved());
                assertEquals("busy", contender.releaseAdmission(), "OS exclusion spans the destructive operation");
            }
            assertTrue(gate.state().fenced(), "Operation lease release is not resume");
        }
    }

    @Test
    void controlCloseJoinsHandlersAndUnresponsiveDrainRemainsPending() throws Exception {
        final var gate = gate(root.resolve("join"));
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var returned = new CountDownLatch(1);
        final var controller = new ServiceControlServer(
                gate,
                () -> {
                    entered.countDown();
                    boolean interrupted = false;
                    try {
                        while (release.getCount() != 0) {
                            try {
                                release.await();
                            } catch (final InterruptedException pending) {
                                interrupted = true; // synthetic supervisor deliberately has not completed cleanup
                            }
                        }
                    } finally {
                        returned.countDown();
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                },
                () -> true);
        try {
            controller.start("join-controller");
            final var key = ServiceControlChannel.key(gate.home().resolve("state/service/key"));
            try (final var socket = ServiceControlChannel.connect(gate.home().resolve("state/service/s"))) {
                final var wire = new ServiceControlChannel(socket);
                final var hello = wire.read(key);
                wire.write(
                        key,
                        hello + ":" + ServiceControlChannel.nonce() + ":" + ServiceControlChannel.nonce() + ":drain");
                assertTrue(entered.await(15, TimeUnit.SECONDS));
                final var failure = assertThrows(IllegalStateException.class, controller::close);
                assertTrue(failure.getMessage().contains("pending"));
                assertTrue(gate.state().fenced());
                assertFalse(gate.state().closed(), "Interrupt is not resource termination");
                release.countDown();
                assertTrue(returned.await(15, TimeUnit.SECONDS));
                controller.close(); // retry joins the actual handler, not just its Future cancellation
                assertFalse(gate.state().closed(), "A closed listener cannot publish late closure");
                assertFalse(new ServiceControlClient(gate).observe().ready());
            }
        } finally {
            release.countDown();
            controller.close();
        }
    }

    @Test
    void actualControllerKnownEmptyDrainSurvivesDirectExitAndRemovalPreservesData() throws Exception {
        final var home = root.resolve("home");
        try (final var process = new Child(home, "empty-tick")) {
            final var gate = gate(home);
            final var client = new ServiceControlClient(gate);
            assertTrue(client.observe().ready());
            final var data = Files.writeString(home.resolve("configuration.json"), "private-config");
            final var workspace = Files.createDirectory(home.resolve("workspace"));
            Files.writeString(workspace.resolve("keep"), "user-data");
            final var executable = Files.writeString(root.resolve("executable"), "never executed");
            assertTrue(executable.toFile().setExecutable(true, true));
            final var base = Files.writeString(root.resolve("base.json"), "{}");
            final var commands = new ArrayList<List<String>>();
            final var lifecycle = new ServiceLifecycle(
                    root.resolve("units"),
                    home,
                    new ServiceInstaller(),
                    argv -> {
                        commands.add(argv);
                        if (argv.contains("stop")) {
                            process.stop();
                        }
                        return new ServiceLifecycle.CommandResult(0, "");
                    },
                    client,
                    client);
            lifecycle.install(new ServiceInstaller.Request(home, base, executable, null, null, null, null), false);
            lifecycle.remove();
            assertFalse(lifecycle.inspect().installed());
            assertTrue(commands.stream().anyMatch(argv -> argv.contains("stop")));
            assertFalse(commands.stream().anyMatch(argv -> argv.contains("start") || argv.contains("enable")));
            assertEquals("private-config", Files.readString(data));
            assertEquals("user-data", Files.readString(workspace.resolve("keep")));
            assertTrue(gate.state().fenced());
            assertTrue(gate.state().closed());
            assertFalse(client.observe().ready());
            assertThrows(RuntimeException.class, () -> gate.admitted(() -> "forbidden"));
        }
    }

    @Test
    void realControllerRestartDoesNotClearUnconfirmedForegroundClosure() throws Exception {
        // ServiceControlClosedFenceTest covers the persisted state/debt matrix directly.
        final var home = root.resolve("unconfirmed");
        final var gate = gate(home);
        final var client = new ServiceControlClient(gate);
        try (final var controller = new Child(home, "unconfirmed")) {
            assertTrue(controller.process.isAlive());
            final var failure = assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertTrue(failure.getMessage().contains("Unconfirmed"));
            assertTrue(gate.state().fenced());
            assertFalse(gate.state().closed());
        }
        final var reader = gate(home);
        final var before = reader.state();
        assertTrue(before.fenced(), "An independent reader still sees the fence after process exit");
        try (final var restarted = new Child(home, "empty-tick")) {
            assertTrue(restarted.process.isAlive());
            assertNotEquals(before.generation(), reader.state().generation());
            final var restartedClient = new ServiceControlClient(reader);
            assertFalse(restartedClient.observe().ready(), "Serving restart never resumes admission");
            final var failure = assertThrows(IOException.class, () -> restartedClient.stopAdmissionsAndDrain(home));
            assertTrue(failure.getMessage().contains("Unconfirmed"));
            assertTrue(reader.state().fenced());
            assertFalse(reader.state().closed());
            assertThrows(RuntimeException.class, () -> reader.admitted(() -> null));
        }
    }

    @Test
    void separateIdleForegroundOwnerIsNotDrainedAndNewTurnsAttachmentsAndHandoffsAreFenced() throws Exception {
        final var home = root.resolve("idle");
        final var gate = gate(home);
        try (final var foreground = new Child(home, "foreground");
                final var controller = emptyController(gate)) {
            controller.start("controller");
            final var client = new ServiceControlClient(gate);
            assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertFalse(gate.foregroundClosed());
            assertThrows(
                    RuntimeException.class,
                    () -> new BestieForegroundOwnership(home, new BestieJournal(home.resolve("state/journal")), mapper)
                            .attach("new-session"));
            assertThrows(RuntimeException.class, () -> gate.workerHandoff("forbidden", 2));
            foreground.stop(); // existing owner verifies and releases, not inferred from its direct exit
            assertTrue(gate.foregroundClosed());
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().ownershipResolved());
            }
            assertTrue(gate.state().fenced(), "Closing lease never resumes");
        }
    }

    @Test
    void currentLeaseRejectsRevisionRevocationAndGateInodeReplacement() throws Exception {
        final var home = root.resolve("revoked");
        final var gate = gate(home);
        try (final var controller = emptyController(gate)) {
            controller.start("controller");
            final var client = new ServiceControlClient(gate);
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                final var state = gate.state();
                gate.publish(state.generation(), true, "replacement", false);
                assertThrows(IOException.class, lease::currentEvidence);
            }
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                final var lock = home.resolve("state/service/gate.lock");
                Files.move(lock, lock.resolveSibling("previous.lock"));
                Files.createFile(
                        lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                assertThrows(IOException.class, lease::currentEvidence);
                assertThrows(RuntimeException.class, () -> gate.admitted(() -> "revoked handoff"));
                final var state = gate.state();
                assertThrows(RuntimeException.class, () -> gate.publish(state.generation(), false, "", false));
            }
        }
    }

    @Test
    void forgedKeyStaleGenerationSymlinkAndUnreachablePeersRemainUnknown() throws Exception {
        final var home = root.resolve("proof");
        try (final var controller = new Child(home, "empty")) {
            assertTrue(controller.process.isAlive());
            final var gate = gate(home);
            final var client = new ServiceControlClient(gate);
            final var key = home.resolve("state/service/key");
            final var original = Files.readAllBytes(key);
            Files.write(key, new byte[32]);
            assertFalse(client.observe().ready());
            assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertFalse(gate.state().fenced());
            Files.write(key, original);
            assertTrue(client.observe().ready());
            Files.move(key, key.resolveSibling("previous-key"));
            Files.createFile(key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(key, original);
            assertFalse(client.observe().ready(), "A copied key does not transfer source inode ownership");
            assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertFalse(gate.state().fenced());
            Files.delete(key);
            Files.move(key.resolveSibling("previous-key"), key);
            assertTrue(client.observe().ready());
            Files.move(key, key.resolveSibling("real-key"));
            Files.createSymbolicLink(key, key.resolveSibling("real-key"));
            assertFalse(client.observe().ready());
            Files.delete(key);
            Files.move(key.resolveSibling("real-key"), key);
            try (final var ignored = gate.exclusive()) {
                ignored.verify();
                gate.publish("stale-generation", false, "", false);
            }
            assertFalse(client.observe().ready());
            controller.stop();
            assertFalse(client.observe().ready());
        }
    }

    @Test
    void replayAndWrongRevisionCannotFenceController() throws Exception {
        final var home = root.resolve("replay");
        try (final var controller = new Child(home, "empty")) {
            assertTrue(controller.process.isAlive());
            final var gate = gate(home);
            final var key = ServiceControlChannel.key(home.resolve("state/service/key"));
            String replay;
            try (final var socket = ServiceControlChannel.connect(home.resolve("state/service/s"))) {
                final var wire = new ServiceControlChannel(socket);
                final var hello = wire.read(key);
                replay = hello + ":" + ServiceControlChannel.nonce() + ":" + ServiceControlChannel.nonce() + ":status";
                wire.write(key, replay);
                assertTrue(wire.read(key).endsWith(":false:false"));
            }
            try (final var socket = ServiceControlChannel.connect(home.resolve("state/service/s"))) {
                final var wire = new ServiceControlChannel(socket);
                wire.read(key);
                wire.write(key, replay);
                assertThrows(IOException.class, () -> wire.read(key));
            }
            try (final var socket = ServiceControlChannel.connect(home.resolve("state/service/s"))) {
                final var wire = new ServiceControlChannel(socket);
                final var hello = wire.read(key).split(":");
                wire.write(
                        key,
                        hello[0] + ":" + hello[1] + ":0:" + ServiceControlChannel.nonce() + ":"
                                + ServiceControlChannel.nonce() + ":drain");
                assertThrows(IOException.class, () -> wire.read(key));
            }
            assertFalse(gate.state().fenced());
        }
    }

    @Test
    void busyCrossProcessGateRefusesDrainWithoutWaitingForOwnerExit() throws Exception {
        final var home = root.resolve("busy");
        try (final var controller = new Child(home, "empty");
                final var busy = new Child(home, "busy")) {
            assertTrue(controller.process.isAlive());
            final var gate = gate(home);
            assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
            assertFalse(gate.state().fenced());
            busy.stop();
            try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().admissionsFenced());
            }
        }
    }

    @Test
    void independentAdmissionHandoffCannotCrossCommittedDrainFence() throws Exception {
        final var home = root.resolve("ordered-admission");
        try (final var controller = new Child(home, "empty");
                final var before = new Child(home, "admission");
                final var after = new Child(home, "admission")) {
            assertTrue(controller.process.isAlive());
            assertEquals("admitted", before.releaseAdmission());
            final var client = new ServiceControlClient(gate(home));
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().admissionsFenced());
            }
            assertEquals("refused", after.releaseAdmission());
        }
    }

    @Test
    void replacedOpenGateCannotAdmitOrPublishThroughRetainedOrNestedLease() throws Exception {
        final var gate = gate(root.resolve("open-inode"));
        try (final var lease = gate.exclusive()) {
            lease.verify();
            final var lock = gate.home().resolve("state/service/gate.lock");
            Files.move(lock, lock.resolveSibling("old.lock"));
            Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            assertThrows(RuntimeException.class, gate::exclusive);
            assertThrows(RuntimeException.class, () -> gate.admitted(() -> "not allowed"));
            assertThrows(RuntimeException.class, () -> gate.publish("forged", false, "", false));
            assertEquals(0, gate.state().revision());
        }
    }

    @Test
    void replacedControllerLifetimeInodeCannotAuthorizeStatusOrDrain() throws Exception {
        final var home = root.resolve("owner-inode");
        try (final var controller = new Child(home, "empty")) {
            assertTrue(controller.process.isAlive());
            assertTrue(controller.process.isAlive());
            final var gate = gate(home);
            final var client = new ServiceControlClient(gate);
            assertTrue(client.observe().ready());
            final var lock = home.resolve("control/owner.lock");
            Files.move(lock, lock.resolveSibling("old-owner.lock"));
            Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            assertFalse(client.observe().ready());
            assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home));
            assertFalse(gate.state().fenced());
        }
    }

    @Test
    void unrelatedHomeWithIdenticalHashCannotBlockReceiptHandoff() throws Exception {
        final var home = root.resolve("Aa");
        final var unrelated = gate(root.resolve("BB"));
        assertNotEquals(home, unrelated.home());
        assertEquals(home.hashCode(), unrelated.home().hashCode(), "Exercise the former stripe collision");
        final var held = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var controller = new Child(home, "empty");
                final var executor = Executors.newSingleThreadExecutor()) {
            assertTrue(controller.process.isAlive());
            final var owner = executor.submit(() -> {
                try (final var lease = unrelated.exclusive()) {
                    lease.verify();
                    held.countDown();
                    assertTrue(release.await(15, TimeUnit.SECONDS));
                }
                return null;
            });
            try {
                assertTrue(held.await(15, TimeUnit.SECONDS));
                final var client = new ServiceControlClient(gate(home));
                try (final var lease = client.stopAdmissionsAndDrain(home)) {
                    assertTrue(lease.currentEvidence().ownershipResolved());
                }
            } finally {
                release.countDown();
            }
            owner.get(15, TimeUnit.SECONDS);
        }
    }

    @Test
    void sameHomeInstancesRetainExclusionAcrossNestedLeasesAndFailedTries() throws Exception {
        final var home = root.resolve("same-home");
        final var journal = new BestieJournal(home.resolve("state/journal"));
        final var first = new ServiceAdmissionGate(home, journal, mapper);
        final var second = new ServiceAdmissionGate(home, journal.newView(), mapper);
        try (final var executor = Executors.newSingleThreadExecutor()) {
            for (var attempt = 0; attempt < 3; attempt++) {
                try (final var outer = first.exclusive()) {
                    try (final var nested = second.tryExclusive()) {
                        nested.verify();
                        executor.submit(() -> assertThrows(RuntimeException.class, second::tryExclusive))
                                .get(15, TimeUnit.SECONDS);
                    }
                    outer.verify();
                    executor.submit(() -> assertThrows(RuntimeException.class, first::tryExclusive))
                            .get(15, TimeUnit.SECONDS);
                }
                executor.submit(() -> {
                            try (final var lease = second.tryExclusive()) {
                                lease.verify();
                            }
                            return null;
                        })
                        .get(15, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void drainReceiptIsDeliveredOnlyAfterClosureAndExclusionRelease() throws Exception {
        final var gate = gate(root.resolve("receipt"));
        final var closing = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var controller = new ServiceControlServer(gate, () -> {}, () -> {
            closing.countDown();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Closure test was not released");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return true;
        })) {
            controller.start("receipt-controller");
            final var key = ServiceControlChannel.key(gate.home().resolve("state/service/key"));
            try (final var socket = ServiceControlChannel.connect(gate.home().resolve("state/service/s"))) {
                final var wire = new ServiceControlChannel(socket);
                final var hello = wire.read(key);
                final var request = ServiceControlChannel.nonce();
                final var challenge = ServiceControlChannel.nonce();
                wire.write(key, hello + ":" + request + ":" + challenge + ":drain");
                try {
                    assertTrue(closing.await(15, TimeUnit.SECONDS));
                    assertTrue(gate.state().fenced());
                    assertFalse(gate.state().closed());
                    assertThrows(RuntimeException.class, gate::tryExclusive);
                    assertEquals(0, socket.read(ByteBuffer.allocate(1)), "No receipt while closure is unresolved");
                } finally {
                    release.countDown();
                }
                final var receipt = wire.read(key).split(":", -1);
                // No sleep/retry: receiving the receipt must permit immediate exclusive handoff.
                try (final var exclusion = gate.tryExclusive()) {
                    exclusion.verify();
                    final var state = gate.state();
                    assertEquals(Long.toString(state.revision()), receipt[2]);
                    assertEquals(request, receipt[3]);
                    assertEquals(challenge, receipt[4]);
                    assertTrue(state.closed());
                    assertEquals("true", receipt[5]);
                    assertEquals("true", receipt[6]);
                }
            }
        } finally {
            release.countDown();
        }
    }

    private ServiceAdmissionGate gate(final Path home) {
        return new ServiceAdmissionGate(home, new BestieJournal(home.resolve("state/journal")), mapper);
    }

    private ServiceControlServer emptyController(final ServiceAdmissionGate gate) {
        return new ServiceControlServer(gate, () -> {}, () -> true);
    }

    private static final class Child implements AutoCloseable {
        private final Process process;
        private final BufferedReader output;

        private Child(final Path home, final String mode) throws Exception {
            process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin/java").toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-XX:ActiveProcessorCount=2",
                            "-XX:+UseSerialGC",
                            "-cp",
                            System.getProperty("java.class.path"),
                            mode.startsWith("resource:")
                                    ? ServiceResourceProcess.class.getName()
                                    : ServiceControllerProcess.class.getName(),
                            home.toString(),
                            mode.startsWith("resource:") ? mode.substring("resource:".length()) : mode)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            output = new BufferedReader(new InputStreamReader(process.getInputStream()));
            assertEquals(
                    "ready",
                    CompletableFuture.supplyAsync(() -> {
                                try {
                                    return output.readLine();
                                } catch (final IOException failure) {
                                    throw new java.io.UncheckedIOException(failure);
                                }
                            })
                            .get(15, TimeUnit.SECONDS));
        }

        private String releaseAdmission() throws Exception {
            process.getOutputStream().write('\n');
            process.getOutputStream().flush();
            final var result = CompletableFuture.supplyAsync(() -> {
                        try {
                            return output.readLine();
                        } catch (final IOException failure) {
                            throw new java.io.UncheckedIOException(failure);
                        }
                    })
                    .get(15, TimeUnit.SECONDS);
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            return result;
        }

        private void releaseIteration() throws Exception {
            process.getOutputStream().write('\n');
            process.getOutputStream().flush();
            assertEquals(
                    "iteration-returned",
                    CompletableFuture.supplyAsync(() -> {
                                try {
                                    return output.readLine();
                                } catch (final IOException failure) {
                                    throw new java.io.UncheckedIOException(failure);
                                }
                            })
                            .get(15, TimeUnit.SECONDS));
        }

        private void closePendingIteration() throws Exception {
            process.getOutputStream().write('\n');
            process.getOutputStream().flush();
            assertEquals(
                    "close-pending",
                    CompletableFuture.supplyAsync(() -> {
                                try {
                                    return output.readLine();
                                } catch (final IOException failure) {
                                    throw new java.io.UncheckedIOException(failure);
                                }
                            })
                            .get(5, TimeUnit.SECONDS));
        }

        private void stop() throws IOException {
            if (!process.isAlive()) {
                return;
            }
            process.getOutputStream().write('\n');
            process.getOutputStream().flush();
            try {
                assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            assertEquals(0, process.exitValue());
        }

        @Override
        public void close() throws IOException {
            try {
                stop();
            } finally {
                process.destroyForcibly();
                output.close();
            }
        }
    }
}
