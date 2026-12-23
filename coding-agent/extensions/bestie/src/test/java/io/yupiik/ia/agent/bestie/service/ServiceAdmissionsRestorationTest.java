/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static io.yupiik.ia.agent.bestie.service.ServiceControlClient.RESTORE_ACCEPTANCE;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
@SuppressWarnings("try") // The listener's scope, not its object, is used by the socket client.
class ServiceAdmissionsRestorationTest {
    @TempDir
    Path root;

    private ArtifactTestSupport json;
    private Path home;
    private BestieJournal journal;
    private ServiceAdmissionGate gate;
    private ServiceControlClient client;

    @BeforeEach
    void initialize() throws IOException {
        json = new ArtifactTestSupport(root.resolve("mapper"));
        home = root.resolve("home");
        journal = new BestieJournal(home.resolve("state/journal"));
        gate = new ServiceAdmissionGate(home, journal, json.mapper());
        client = new ServiceControlClient(gate);
        fence("prior-controller", false);
    }

    @AfterEach
    void close() {
        json.close();
    }

    @Test
    void restoresSameOwnerOnceWithoutReplayOrRuntimeTeardown() throws IOException {
        gate.resume(fence("prior-controller", true).revision(), "prior-controller");
        final var handoff = gate.workerHandoff("attempt", 1);
        handoff.closeVerified(() -> "v2/" + "a".repeat(64) + "/0/resources-closed/effects-unknown");
        fence("prior-controller", false);
        try (final var server = start(() -> fail("restoration must not drain"), () -> true)) {
            final var before = journal.snapshot();
            final var fence = gate.state();
            assertThrows(ServiceAdmissionGate.AdmissionsFenced.class, () -> gate.admitted(() -> "work"));
            final var candidate = client.checkRestoration();
            assertEquals("eligible", candidate.status());
            assertEquals(before, journal.snapshot(), "check must not change authority or history");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> client.restoreAdmissions(candidate.generation(), candidate.revision(), "yes"));
            assertEquals("restored", apply(candidate).status());
            final var after = gate.state();
            assertEquals(fence.generation(), after.generation());
            assertFalse(after.fenced());
            assertFalse(after.closed());
            assertEquals("", after.request());
            assertTrue(client.observe().ready(), "the same authenticated listener is still serving");
            assertEquals("work", gate.admitted(() -> "work"));
            assertFalse(gate.workerEffectsResolved("attempt", 1));
            assertTrue(BestieJournal.onlyAppendedKinds(before, journal.snapshot(), Set.of("service-control")));
            assertEquals("blocked", apply(candidate).status());
            assertEquals(after, gate.state());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"worker", "foreground", "runtime", "revision", "generation"})
    void rechecksDebtAndExactFenceAtApply(final String change) throws IOException {
        final var ready = new AtomicBoolean(true);
        try (final var server = start(() -> fail("must not drain"), ready::get)) {
            final var candidate = client.checkRestoration();
            assertEquals("eligible", candidate.status());
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                switch (change) {
                    case "worker" -> commit("service-worker", "attempt", "attempt\n1");
                    case "foreground" -> commit("foreground", "session", "{\"generation\":1,\"state\":\"idle\"}");
                    case "runtime" -> ready.set(false);
                    case "revision" -> fence("live", false);
                    case "generation" -> fence("another-owner", false);
                    default -> fail(change);
                }
            }
            final var before = journal.snapshot();
            if ("generation".equals(change)) {
                assertThrows(IOException.class, () -> apply(candidate));
            } else {
                assertEquals("blocked", apply(candidate).status());
            }
            assertEquals(before, journal.snapshot());
            assertTrue(gate.state().fenced());
        }
    }

    @Test
    void actualDrainPermanentlyDisablesRestorationEvenIfDrainFailed() throws Exception {
        final var inDrain = new CountDownLatch(1);
        final var finishDrain = new CountDownLatch(1);
        try (final var server = start(
                        () -> {
                            inDrain.countDown();
                            await(finishDrain);
                            throw new IllegalStateException("test drain failure");
                        },
                        () -> true);
                final var executor = Executors.newSingleThreadExecutor()) {
            final var pending =
                    executor.submit(() -> assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(home)));
            try {
                await(inDrain);
                final var during = client.checkRestoration();
                assertEquals("drain-started", during.reason());
                assertEquals("drain-started", apply(during).reason());
            } finally {
                finishDrain.countDown();
            }
            pending.get(5, TimeUnit.SECONDS);
            assertEquals("drain-started", client.checkRestoration().reason());
            assertTrue(gate.state().fenced());
            assertFalse(gate.state().closed());
        }
    }

    @Test
    void closingOwnerAndReplacedExclusionCannotRestore() throws IOException {
        try (final var server = start(() -> fail("must not drain"), () -> true)) {
            final var candidate = client.checkRestoration();
            final var lock = home.resolve("state/service/gate.lock");
            Files.move(lock, lock.resolveSibling("old.lock"));
            Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            assertThrows(IOException.class, () -> apply(candidate));
            server.beginClose();
            assertThrows(IOException.class, client::checkRestoration);
            assertTrue(gate.state().fenced());
        }
    }

    @Test
    void doesNotRepurposeAnInheritedClosedStopReceipt() throws IOException {
        fence("prior-controller", true);
        try (final var server = start(() -> fail("must not drain"), () -> true)) {
            assertEquals("drain-started", client.checkRestoration().reason());
            assertTrue(gate.state().fenced());
        }
    }

    private ServiceControlServer start(final Runnable drain, final BooleanSupplier ready) {
        final var server = new ServiceControlServer(gate, drain, () -> true);
        server.start("live", () -> {}, current -> new BestieLearningService.Tick(0, 0, List.of()), null, ready);
        return server;
    }

    private ServiceControlClient.Restoration apply(final ServiceControlClient.Restoration candidate)
            throws IOException {
        return client.restoreAdmissions(candidate.generation(), candidate.revision(), RESTORE_ACCEPTANCE);
    }

    private ServiceAdmissionGate.State fence(final String generation, final boolean closed) throws IOException {
        try (final var lease = gate.exclusive()) {
            lease.verify();
            return gate.publish(generation, true, "request", closed);
        }
    }

    private void commit(final String kind, final String id, final String content) {
        journal.commit(
                UUID.randomUUID().toString(),
                journal.snapshot().revision(),
                kind,
                id,
                content.getBytes(StandardCharsets.US_ASCII));
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
