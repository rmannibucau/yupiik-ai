/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(8)
class ServiceControlClosedFenceTest {
    @TempDir
    Path root;

    private ArtifactTestSupport json;
    private Path home;
    private BestieJournal journal;
    private ServiceAdmissionGate gate;

    @BeforeEach
    void open() {
        json = new ArtifactTestSupport(root.resolve("mapper"));
        home = root.resolve("home");
        journal = new BestieJournal(home.resolve("state/journal"));
        gate = new ServiceAdmissionGate(home, journal, json.mapper());
    }

    @AfterEach
    void close() {
        json.close();
    }

    @Test
    void postStopClosedReceiptWorksWithoutLiveControllerAndDoesNotPublishAuthority() throws Exception {
        final ServiceAdmissionGate.State receipt;
        try (final var controller = new ServiceControlServer(gate, () -> {}, () -> true)) {
            controller.start("controller");
            final var client = new ServiceControlClient(gate);
            assertTrue(client.observe().ready());
            try (final var lease = client.stopAdmissionsAndDrain(home)) {
                assertTrue(lease.currentEvidence().ownershipResolved());
                receipt = gate.state();
                assertTrue(receipt.closed());
                assertFalse(receipt.request().isEmpty());
            }
        }
        // Independent reader after the actual listener has closed, not a cached live receipt.
        final var reader =
                new ServiceAdmissionGate(home, new BestieJournal(home.resolve("state/journal")), json.mapper());
        final var client = new ServiceControlClient(reader);
        assertFalse(client.observe().ready());
        final var snapshot = journal.snapshot();
        final var lease = client.stopAdmissionsAndDrain(home);
        try (lease) {
            assertEquals(
                    new ServiceLifecycle.DrainEvidence(true, true, true, true, true, true), lease.currentEvidence());
            assertEquals(lease.currentEvidence(), lease.currentEvidence());
            assertEquals(receipt, reader.state());
            assertThrows(RuntimeException.class, () -> reader.workerHandoff("late", 1));
            assertThrows(RuntimeException.class, () -> reader.admitted(() -> "new execution"));
        }
        assertThrows(IOException.class, lease::currentEvidence);
        assertEquals(snapshot, journal.snapshot(), "Reuse and close cannot resume or rewrite authority");
        assertEquals(receipt, reader.state());
    }

    @Test
    void absentEndpointIsNotProofForAnUnstartedHome() {
        assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
        assertFalse(Files.exists(home), "Refusal must not provision an unstarted home");
    }

    @ParameterizedTest
    @ValueSource(strings = {"blank", "open", "fenced-open", "empty-request"})
    void incompleteAuthorityStillRequiresLiveProof(final String state) throws Exception {
        try (final var exclusion = gate.exclusive()) {
            exclusion.verify();
            switch (state) {
                case "blank" -> assertTrue(gate.state().generation().isEmpty());
                case "open" -> gate.publish("controller", false, "", false);
                case "fenced-open" -> gate.publish("controller", true, "request", false);
                case "empty-request" -> gate.publish("controller", true, "", true);
                default -> fail(state);
            }
        }
        final var snapshot = journal.snapshot();
        assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
        assertEquals(snapshot, journal.snapshot());
    }

    @Test
    void openStateStillUsesAuthenticatedDrain() throws Exception {
        final var drained = new AtomicBoolean();
        try (final var controller = new ServiceControlServer(gate, () -> drained.set(true), () -> true)) {
            controller.start("live");
            assertFalse(gate.state().fenced());
            try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
                assertTrue(drained.get());
                assertTrue(lease.currentEvidence().ownershipResolved());
                assertTrue(gate.state().closed());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"worker", "foreground", "foreground-missing-proof", "foreground-stale-proof"})
    void closedFlagCannotClearUnresolvedDebt(final String debt) throws Exception {
        addDebt(debt);
        publishClosed();
        final var snapshot = journal.snapshot();
        assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
        assertEquals(snapshot, journal.snapshot());
    }

    @ParameterizedTest
    @ValueSource(strings = {"worker", "foreground", "foreground-missing-proof", "foreground-stale-proof"})
    void eachEvidenceBoundaryRechecksDebt(final String debt) throws Exception {
        publishClosed();
        try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
            assertTrue(lease.currentEvidence().ownershipResolved());
            // Simulate independently persisted debt without changing the service-control receipt.
            addDebt(debt);
            final var snapshot = journal.snapshot();
            assertThrows(IOException.class, lease::currentEvidence);
            assertEquals(snapshot, journal.snapshot());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"revision", "generation", "request", "fenced-open", "resume"})
    void eachEvidenceBoundaryRejectsChangedReceipt(final String replacement) throws Exception {
        publishClosed();
        try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
            assertTrue(lease.currentEvidence().ownershipResolved());
            final var receipt = gate.state();
            switch (replacement) {
                case "revision" -> gate.publish(receipt.generation(), true, receipt.request(), true);
                case "generation" -> gate.publish("replacement", true, receipt.request(), true);
                case "request" -> gate.publish(receipt.generation(), true, "replacement", true);
                case "fenced-open" -> gate.publish(receipt.generation(), true, receipt.request(), false);
                case "resume" -> gate.resume(receipt.revision(), receipt.generation());
                default -> fail(replacement);
            }
            final var snapshot = journal.snapshot();
            assertThrows(IOException.class, lease::currentEvidence);
            assertEquals(snapshot, journal.snapshot(), "Stale lease cannot clear replacement authority");
        }
    }

    @Test
    void retainedLeaseExcludesRacingResumeAndBusyAcquisitionRefuses() throws Exception {
        publishClosed();
        try (final var executor = Executors.newSingleThreadExecutor();
                final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
            final var receipt = gate.state();
            executor.submit(() -> {
                        assertThrows(RuntimeException.class, gate::tryExclusive);
                        assertThrows(
                                IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
                        return null;
                    })
                    .get(8, TimeUnit.SECONDS);
            assertEquals(receipt, gate.state());
            assertTrue(lease.currentEvidence().ownershipResolved());
        }
        final var receipt = gate.state();
        gate.resume(receipt.revision(), receipt.generation());
        final var resumed = gate.state();
        assertNotEquals(receipt.generation(), resumed.generation());
        assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
        assertEquals(resumed, gate.state());
    }

    @Test
    void replacedGateRevokesDurableLease() throws Exception {
        publishClosed();
        try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
            assertTrue(lease.currentEvidence().ownershipResolved());
            final var lock = home.resolve("state/service/gate.lock");
            Files.move(lock, lock.resolveSibling("previous.lock"));
            Files.createFile(lock, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            assertThrows(IOException.class, lease::currentEvidence);
            assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
        }
        assertTrue(gate.state().fenced());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-lock", "public-lock", "symlink-lock", "public-directory"})
    void durableReceiptRequiresExistingPrivateGate(final String damage) throws Exception {
        publishClosed();
        final var directory = home.resolve("state/service");
        final var lock = directory.resolve("gate.lock");
        switch (damage) {
            case "missing-lock" -> Files.delete(lock);
            case "public-lock" -> Files.setPosixFilePermissions(lock, PosixFilePermissions.fromString("rw-r--r--"));
            case "symlink-lock" -> {
                final var previous = lock.resolveSibling("previous.lock");
                Files.move(lock, previous);
                Files.createSymbolicLink(lock, previous);
            }
            case "public-directory" ->
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
            default -> fail(damage);
        }
        final var snapshot = journal.snapshot();
        assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(home));
        if ("missing-lock".equals(damage)) {
            assertFalse(Files.exists(lock), "Closed-fence reuse must not provision replacement exclusion");
        }
        assertEquals(snapshot, journal.snapshot());
    }

    @Test
    void reusePreservesUnresolvedWorkerEffectsAfterVerifiedResourceClosure() throws Exception {
        final var handoff = gate.workerHandoff("attempt", 1);
        handoff.closeVerified(() -> "v2/" + "a".repeat(64) + "/0/resources-closed/effects-unknown");
        assertTrue(gate.workersKnownEmpty());
        assertFalse(gate.workerEffectsResolved("attempt", 1));
        publishClosed();
        final var snapshot = journal.snapshot();
        try (final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(home)) {
            assertTrue(lease.currentEvidence().ownershipResolved());
            assertFalse(gate.workerEffectsResolved("attempt", 1));
        }
        assertEquals(snapshot, journal.snapshot());
        assertFalse(gate.workerEffectsResolved("attempt", 1));
    }

    @Test
    void wrongHomeCannotReuseClosedReceipt() throws Exception {
        publishClosed();
        assertThrows(IOException.class, () -> new ServiceControlClient(gate).stopAdmissionsAndDrain(root));
    }

    private void publishClosed() throws IOException {
        try (final var exclusion = gate.exclusive()) {
            exclusion.verify();
            gate.publish("controller", true, "request", true);
        }
    }

    private void addDebt(final String debt) {
        if ("worker".equals(debt)) {
            commit("service-worker", "attempt", "attempt\n1");
        } else {
            commit(
                    "foreground",
                    "session",
                    "{\"generation\":1,\"state\":\"" + ("foreground".equals(debt) ? "idle" : "closed") + "\"}");
            if ("foreground-stale-proof".equals(debt)) {
                commit("foreground-closure", "session", "2");
            }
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
}
