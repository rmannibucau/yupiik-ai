/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.SeparatedCommit;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.Approval;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.HostBoot;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.Selection;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LegacyOrphanAbandonmentTest {
    private static final String RUN = "a".repeat(64);
    private static final String ATTEMPT = "attempt";
    private static final String ACCEPT = LegacyOrphanAbandonment.ACCEPTANCE;
    private static final String HOST = LegacyOrphanAbandonment.HOST_ATTESTATION;
    private static final String CLEANUP = "linux-owned-unit/" + "b".repeat(32) + "/" + "a".repeat(32) + "/1/2/3/4/"
            + "c".repeat(32) + "/" + "d".repeat(64) + "/no-spawn-record";

    @Test
    void operatorCleanupRequiresFreshCorroborationAndCommitsOnlyOnce(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var fence = fixture.gate.state();
            final var operation = fixture.operation;
            final LegacyOrphanAbandonment.CleanupVerifier corroborated = (target, spawn) -> CLEANUP;
            assertThrows(IOException.class, () -> operation.operatorCleanup(fence, RUN, 1, null, corroborated));
            fixture.support.clock().set(fixture.support.clock().millis() + 61_000);
            operation.witness(fixture.selection);
            final var before = fixture.journal.snapshot();
            final var check = operation.operatorCleanup(fence, RUN, 1, null, corroborated);
            assertEquals("eligible", check.get("status"));
            assertTrue(check.get("reason").toString().contains("earlier host/boot witness matches"));
            assertEquals(before, fixture.journal.snapshot());
            final var token = check.get("token").toString();
            assertThrows(IOException.class, () -> operation.operatorCleanup(fence, RUN, 2, token, corroborated));
            assertThrows(
                    IOException.class,
                    () -> operation.operatorCleanup(fence, RUN, 1, token, (target, spawn) -> {
                        throw new IOException("unit still populated");
                    }));
            assertThrows(
                    IOException.class,
                    () -> operation.operatorCleanup(
                            fence, RUN, 1, token, (target, spawn) -> CLEANUP.replace("/1/2/3/4/", "/1/2/3/5/")));
            assertThrows(
                    IOException.class,
                    () -> operation.operatorCleanup(
                            fence,
                            RUN,
                            1,
                            token,
                            (target, spawn) ->
                                    CLEANUP.replace("/" + "a".repeat(32) + "/", "/" + "e".repeat(32) + "/")));
            assertEquals(before, fixture.journal.snapshot());
            fixture.journal.commit("unrelated", before.revision(), "other", "other", new byte[] {1});
            assertThrows(IOException.class, () -> operation.operatorCleanup(fence, RUN, 1, token, corroborated));
            final var fresh = operation
                    .operatorCleanup(fence, RUN, 1, null, corroborated)
                    .get("token")
                    .toString();
            assertEquals(
                    "abandoned",
                    operation
                            .operatorCleanup(fence, RUN, 1, fresh, corroborated)
                            .get("status"));
            final var after = fixture.journal.snapshot();
            assertEquals(before.revision() + 2, after.revision());
            assertThrows(IOException.class, () -> operation.operatorCleanup(fence, RUN, 1, token, corroborated));
            assertEquals(
                    "abandoned",
                    operation
                            .operatorCleanup(fence, RUN, 1, fresh, corroborated)
                            .get("status"));
            assertEquals(after, fixture.journal.snapshot());
            assertEquals(fence, fixture.gate.state());
            assertTrue(fixture.gate.workersKnownEmpty());
            assertFalse(fixture.gate.workerKnownClosed(ATTEMPT, 1));
            assertNull(fixture.gate.workerExitCode(ATTEMPT, 1));
            assertFalse(fixture.gate.workerEffectsResolved(ATTEMPT, 1));
            fixture.journal.inspect(inspection -> {
                final var frame = inspection.snapshot().entries().getLast();
                final var commit = fixture.support
                        .mapper()
                        .fromBytes(
                                SeparatedCommit.class,
                                inspection.readBlob(frame.digests().getFirst()));
                assertEquals(
                        OwnerOrphanRecovery.ACCEPTANCE,
                        commit.legacyOrphanDisposition().acceptance());
                assertEquals(CLEANUP, commit.legacyOrphanDisposition().evidence());
                assertEquals(
                        LegacyOrphanAbandonment.ExternalEffects.UNKNOWN,
                        commit.legacyOrphanDisposition().externalEffects());
                assertEquals(RunStatus.FAILED, commit.runs().get(RUN).status());
                assertFalse(commit.runs().get(RUN).claimsHeld());
                assertNull(commit.runs().get(RUN).outcome());
                return null;
            });
        }
    }

    @Test
    void priorValidatedDispositionDoesNotBlockNextOrphan(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var operation = fixture.operation;
            final var gate = fixture.gate;
            final LegacyOrphanAbandonment.CleanupVerifier corroborated = (target, spawn) -> CLEANUP;
            fixture.support.clock().set(fixture.support.clock().millis() + 61_000);
            final var firstFence = gate.state();
            final var firstToken = operation
                    .operatorCleanup(firstFence, RUN, 1, null, corroborated)
                    .get("token")
                    .toString();
            assertEquals(
                    "abandoned",
                    operation
                            .operatorCleanup(firstFence, RUN, 1, firstToken, corroborated)
                            .get("status"));
            assertTrue(gate.workersKnownEmpty());

            final ServiceAdmissionGate.State closed;
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                closed = gate.publish(firstFence.generation(), true, firstFence.request(), true);
            }
            gate.resume(closed.revision(), closed.generation());
            final var nextRun = "b".repeat(64);
            final var nextAttempt = "next-attempt";
            final var handoff = fixture.addOrphan(nextRun, nextAttempt);
            final var nextGeneration = gate.state().generation();
            final ServiceAdmissionGate.State nextFence;
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                nextFence = gate.publish(nextGeneration, true, "next-request", false);
            }
            fixture.support.clock().set(fixture.support.clock().millis() + 61_000);
            final var next = new Selection(nextGeneration, nextRun, 1, nextAttempt, handoff.sequence());
            final var before = fixture.journal.snapshot();
            assertFalse(gate.workersKnownEmpty());
            assertEquals(List.of(next), operation.discover().candidates());
            assertEquals(
                    "eligible",
                    operation
                            .operatorCleanup(nextFence, nextRun, 1, null, corroborated)
                            .get("status"));
            assertEquals(before, fixture.journal.snapshot());
        }
    }

    @Test
    void operatorCleanupDoesNotBypassAccountingOrContradictorySpawn(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            fixture.support.clock().set(fixture.support.clock().millis() + 61_000);
            final var fence = fixture.gate.state();
            final var check = fixture.operation.operatorCleanup(fence, RUN, 1, null, (target, spawn) -> CLEANUP);
            assertEquals("eligible", check.get("status"));
            assertTrue(check.get("reason").toString().contains("no historical boot witness"));
            fixture.journal.commit(
                    "malformed-spawn",
                    fixture.journal.snapshot().revision(),
                    "service-worker-process",
                    ATTEMPT,
                    new byte[] {1});
            assertThrows(
                    IOException.class,
                    () -> fixture.operation.operatorCleanup(fence, RUN, 1, null, (target, spawn) -> CLEANUP));
            final var ledger = new RunBudgetLedger(fixture.journal, fixture.support.clock());
            // Reservation predates the deadline in durable accounting; the recovery clock stays past the lease.
            fixture.support.clock().set(fixture.support.clock().millis() - 61_000);
            ledger.reserveRequest("request", RUN, "request", 1, 1);
            fixture.support.clock().set(fixture.support.clock().millis() + 61_000);
            assertEquals(
                    "request-accounting-unsettled",
                    assertThrows(
                                    IOException.class,
                                    () -> fixture.operation.operatorCleanup(
                                            fence, RUN, 1, null, (target, spawn) -> CLEANUP))
                            .getMessage());
        }
    }

    @Test
    void publicApiNeverFallsBackToWritingWithoutTheAuthenticatedController(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var before = fixture.journal.snapshot();
            assertEquals("blocked", OwnerOrphanRecovery.check(home, RUN, 1).get("status"));
            assertEquals(
                    "blocked",
                    OwnerOrphanRecovery.apply(home, RUN, 1, RUN, "yes").get("status"));
            assertEquals(
                    "blocked",
                    OwnerOrphanRecovery.apply(home, RUN, 1, RUN, OwnerOrphanRecovery.ACCEPTANCE)
                            .get("status"));
            assertEquals(before, fixture.journal.snapshot());
        }
    }

    @Test
    void exactBootWitnessAndReleaseDoNotForgeWorkerEvidence(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var operation = fixture.operation;
            final var selection = fixture.selection;
            final var journal = fixture.journal;
            final var original = journal.snapshot();
            assertEquals(List.of(selection), operation.discover().candidates());
            assertEquals(
                    "boot-witness-required", operation.execute(selection, null).status());
            assertEquals(original, journal.snapshot());
            assertEquals("boot-witnessed", operation.witness(selection).status());
            final var witnessed = operation.execute(selection, null);
            assertEquals("host-reboot-required", witnessed.status());
            assertThrows(IOException.class, () -> operation.execute(selection, fixture.approval(ACCEPT)));
            fixture.boot.set(new HostBoot("d".repeat(32), "c".repeat(32)));
            assertThrows(IOException.class, () -> operation.execute(selection, null));
            fixture.boot.set(new HostBoot("b".repeat(32), "c".repeat(32)));
            assertThrows(IOException.class, () -> operation.execute(selection, fixture.approval("yes")));
            final var stale = fixture.approval(ACCEPT);
            assertThrows(
                    IOException.class,
                    () -> operation.execute(
                            selection,
                            new Approval(
                                    stale.fenceRevision(),
                                    stale.journalRevision(),
                                    stale.handoffDigest(),
                                    ACCEPT,
                                    null)));
            journal.commit("unrelated", stale.journalRevision(), "other", "other", new byte[] {1});
            assertThrows(IOException.class, () -> operation.execute(selection, stale));
            final var approval = fixture.approval(ACCEPT);
            final var applied = operation.execute(selection, approval);
            assertEquals("abandoned", applied.status());
            assertEquals(LegacyOrphanAbandonment.ExternalEffects.UNKNOWN, applied.externalEffects());
            assertEquals(approval.journalRevision() + 1, applied.dispositionSequence());
            assertEquals(witnessed.fence(), fixture.gate.state());
            assertFalse(fixture.gate.workerKnownClosed(ATTEMPT, 1));
            assertNull(fixture.gate.workerExitCode(ATTEMPT, 1));
            assertFalse(fixture.gate.workerEffectsResolved(ATTEMPT, 1));
            assertEquals(
                    ServiceAdmissionGate.WorkerEvidenceStatus.TERMINATION_UNVERIFIED,
                    fixture.gate.workerEvidence(RUN, "boot", ATTEMPT, 1).status());
            assertTrue(fixture.gate.workersKnownEmpty());
            assertThrows(BestieJournal.JournalException.class, () -> fixture.gate.admitted(() -> "not admitted"));
            final var run = new CoordinatorRecords(journal, fixture.support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get(RUN);
            assertEquals(RunStatus.FAILED, run.status());
            assertFalse(run.claimsHeld());
            assertNull(run.outcome());
            assertEquals("legacy-orphan-administratively-abandoned", run.reason());
            journal.inspect(inspection -> {
                final var frame = inspection.snapshot().entries().getLast();
                final var audit = fixture.support
                        .mapper()
                        .fromBytes(
                                SeparatedCommit.class,
                                inspection.readBlob(frame.digests().getFirst()))
                        .legacyOrphanDisposition();
                assertEquals(HOST, audit.hostAttestation());
                assertEquals(LegacyOrphanAbandonment.ExternalEffects.UNKNOWN, audit.externalEffects());
                assertEquals(selection, audit.selection());
                return null;
            });
            assertEquals(
                    original.entries(),
                    journal.snapshot().entries().subList(0, original.entries().size()));
            fixture.boot.set(null);
            assertEquals(
                    "already-abandoned", operation.execute(selection, approval).status());
            assertEquals(applied.journalRevision(), journal.snapshot().revision());
        }
    }

    @Test
    void witnessCannotPrecedeLocalObligationsOrLinuxProof(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var before = fixture.journal.snapshot();
            final var operation = new LegacyOrphanAbandonment(
                    fixture.journal, fixture.gate, fixture.support.mapper(), fixture.support.clock(), target -> {
                        throw new IOException("Linux proof unavailable");
                    });
            assertEquals(
                    "Linux proof unavailable",
                    assertThrows(IOException.class, () -> operation.witness(fixture.selection))
                            .getMessage());
            assertEquals(before, fixture.journal.snapshot());

            final var ledger = new RunBudgetLedger(fixture.journal, fixture.support.clock());
            ledger.reserveRequest("request", RUN, "request", 1, 1);
            final var unsettled = fixture.journal.snapshot();
            assertEquals(
                    "request-accounting-unsettled",
                    assertThrows(IOException.class, () -> operation.witness(fixture.selection))
                            .getMessage());
            assertEquals(unsettled, fixture.journal.snapshot());
        }
    }

    @Test
    void refusesWrongIdentityAndDetectsReplacedFence(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            assertThrows(
                    IOException.class,
                    () -> fixture.operation.witness(
                            new Selection("service", RUN, 2, ATTEMPT, fixture.selection.handoffSequence())));
            fixture.operation.witness(fixture.selection);
            try (final var lease = fixture.gate.exclusive()) {
                lease.verify();
                fixture.gate.publish("service", true, "different-request", false);
            }
            fixture.boot.set(new HostBoot("b".repeat(32), "c".repeat(32)));
            assertThrows(
                    IOException.class, () -> fixture.operation.execute(fixture.selection, fixture.approval(ACCEPT)));
            assertFalse(fixture.gate.workersKnownEmpty());
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ArtifactTestSupport support;
        private final BestieJournal journal;
        private final ServiceAdmissionGate gate;
        private final AtomicReference<HostBoot> boot =
                new AtomicReference<>(new HostBoot("b".repeat(32), "a".repeat(32)));
        private final LegacyOrphanAbandonment operation;
        private final Selection selection;
        private final String handoffDigest;

        private Fixture(final Path home) throws Exception {
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
            support = new ArtifactTestSupport(home);
            journal = new BestieJournal(home.resolve("state/journal"));
            gate = new ServiceAdmissionGate(home, journal, support.mapper());
            final var handoff = addOrphan(RUN, ATTEMPT);
            handoffDigest = handoff.digests().getFirst();
            selection = new Selection("service", RUN, 1, ATTEMPT, handoff.sequence());
            try (final var lease = gate.exclusive()) {
                lease.verify();
                gate.publish("service", true, "request", false);
            }
            operation =
                    new LegacyOrphanAbandonment(journal, gate, support.mapper(), support.clock(), target -> boot.get());
        }

        private BestieJournal.Entry addOrphan(final String runId, final String attempt) {
            final var now = support.clock().instant();
            final var expires = now.plusSeconds(60).toString();
            final var budget = new RunBudgetLedger.Limits(expires, 2, 2, 10, 10, 2);
            final var task = support.mapper().fromString(TaskDefinition.class, "{\"name\":\"Task\"}");
            final var spec = new RunSpec(
                    "task",
                    "task-v1",
                    "cfg-v1",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of("claim"),
                    now.toString(),
                    budget,
                    "run",
                    "prompt");
            final var run = new Run(
                    runId,
                    spec,
                    "manual",
                    "intent",
                    RunStatus.RECONCILIATION_REQUIRED,
                    1,
                    1,
                    true,
                    true,
                    attempt,
                    "boot",
                    123,
                    now.toString(),
                    expires,
                    expires,
                    null,
                    null,
                    Map.of(),
                    "service-drain-termination-unconfirmed");
            final var ledger = new RunBudgetLedger(journal, support.clock());
            ledger.open("budget-" + attempt, runId, budget);
            ledger.beginInvocation("invocation-" + attempt, runId);
            gate.workerHandoff(attempt, 1);
            final var handoff = journal.snapshot().entries().getLast();
            final var prior = new CoordinatorRecords(journal, support.mapper()).read();
            final var runs = new HashMap<>(prior.state().runs());
            runs.put(runId, run);
            journal.commit(
                    "run-state-" + attempt,
                    journal.snapshot().revision(),
                    "coordinator",
                    "runtime",
                    support.mapper()
                            .toBytes(new SeparatedCommit(
                                    runs, Map.of(), Map.of(), prior.terminals(), Map.of(), Set.of(), 2)));
            return handoff;
        }

        private Approval approval(final String acceptance) {
            return new Approval(
                    gate.state().revision(), journal.snapshot().revision(), handoffDigest, acceptance, HOST);
        }

        @Override
        public void close() {
            support.close();
        }
    }
}
