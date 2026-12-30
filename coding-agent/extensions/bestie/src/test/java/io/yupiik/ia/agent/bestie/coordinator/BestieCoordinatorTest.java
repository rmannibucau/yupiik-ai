/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieControllerProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.bootstrap.BestieWorkerReportProducer;
import io.yupiik.ia.agent.bestie.cli.BestieControllerCommand;
import io.yupiik.ia.agent.bestie.cli.BestieServeCommand;
import io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitService;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.location.BestieViewerLifecycle;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.BestieObservation;
import io.yupiik.ia.agent.bestie.observability.BestieObservation.DeliveryObserved;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.service.BestieForegroundSessionRetention;
import io.yupiik.ia.agent.bestie.service.BestieRoutineMaintenance;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.service.BestieRunRetention;
import io.yupiik.ia.agent.bestie.service.BestieTaskSessionRetention;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskProjectMembership;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.ui.BestieCoordinatorPages;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class BestieCoordinatorTest {
    @TempDir
    Path root;

    private final TestStandardStreams streams = new TestStandardStreams();

    @Test
    void authenticatedStopAcceptsOnlyAnExactAdministrativeDisposition() throws Exception {
        try (final var h = new Harness(root, "orphan-drain", 1, true)) {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
            final var admitted = h.coordinator.runNow("owner", "orphan", "audit", "task-v1", Map.of());
            final var original = new CoordinatorRecords(h.journal, h.mapper)
                    .read()
                    .state()
                    .runs()
                    .get(admitted.id());
            final var attempt = "legacy-attempt";
            final var gate = h.coordinator.serviceGate();
            final var orphan = new CoordinatorModels.Run(
                    original.id(),
                    original.spec(),
                    original.source(),
                    original.intent(),
                    RunStatus.RECONCILIATION_REQUIRED,
                    1,
                    1,
                    true,
                    true,
                    attempt,
                    "old-boot",
                    123,
                    h.clock.instant().toString(),
                    null,
                    null,
                    null,
                    null,
                    Map.of(),
                    "owner-restarted");
            h.ledger.open("legacy-budget", orphan.id(), original.spec().budget());
            h.ledger.beginInvocation("legacy-invocation", orphan.id());
            gate.workerHandoff(attempt, 1);
            final var handoff = h.journal.snapshot().entries().getLast();
            h.journal.commit(
                    "legacy-run",
                    handoff.sequence(),
                    "coordinator",
                    "runtime",
                    h.mapper.toBytes(new CoordinatorRecords.SeparatedCommit(
                            Map.of(orphan.id(), orphan), Map.of(), Map.of(), Map.of(), Map.of(), Set.of(), 2)));
            final ServiceAdmissionGate.State fence;
            try (final var lease = gate.exclusive()) {
                lease.verify();
                fence = gate.publish("old-service", true, "request", false);
            }
            final var boot =
                    new AtomicReference<>(new LegacyOrphanAbandonment.HostBoot("b".repeat(32), "a".repeat(32)));
            final var admin = new LegacyOrphanAbandonment(h.journal, gate, h.mapper, h.clock, target -> boot.get());
            final var selection = new LegacyOrphanAbandonment.Selection(
                    fence.generation(), orphan.id(), 1, attempt, handoff.sequence());
            admin.witness(selection);
            boot.set(new LegacyOrphanAbandonment.HostBoot("b".repeat(32), "c".repeat(32)));
            admin.execute(
                    selection,
                    new LegacyOrphanAbandonment.Approval(
                            fence.revision(),
                            h.journal.snapshot().revision(),
                            handoff.digests().getFirst(),
                            LegacyOrphanAbandonment.ACCEPTANCE,
                            LegacyOrphanAbandonment.HOST_ATTESTATION));

            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            try (final var controller = new BestieController(
                    h.coordinator, delivery, 1, () -> new BestieController.LearningObservation("disabled", 0, 0))) {
                controller.startServing();
                assertFalse(h.coordinator.serviceWorkersKnownEmpty(), "Ordinary worker evidence remains unavailable");
                final var client = new ServiceControlClient(gate);
                assertEquals(Instant.MAX, controller.daemonTick(h.clock.instant(), true, false));
                final var candidate = client.checkRestoration();
                assertEquals("eligible", candidate.status(), candidate.reason());
                final var before = h.journal.snapshot();
                assertEquals(
                        "restored",
                        client.restoreAdmissions(
                                        candidate.generation(),
                                        candidate.revision(),
                                        ServiceControlClient.RESTORE_ACCEPTANCE)
                                .status());
                assertEquals(candidate.generation(), gate.state().generation());
                assertFalse(gate.state().fenced());
                assertTrue(BestieJournal.onlyAppendedKinds(before, h.journal.snapshot(), Set.of("service-control")));
                controller.daemonTick(h.clock.instant(), true, false);
                assertEquals(RunStatus.FAILED, h.coordinator.task(orphan.id()).status());
                assertFalse(gate.workerEffectsResolved(attempt, 1));
                try (final var executor = Executors.newSingleThreadExecutor();
                        final var lease = client.stopAdmissionsAndDrain(root.toRealPath())) {
                    assertTrue(lease.currentEvidence().workersDrained());
                    executor.submit(controller::close).get(5, TimeUnit.SECONDS);
                    assertTrue(gate.state().closed());
                    assertFalse(gate.workerKnownClosed(attempt, 1));
                    assertFalse(gate.workerEffectsResolved(attempt, 1));
                    assertEquals(
                            RunStatus.FAILED, h.coordinator.task(orphan.id()).status());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void authenticatedDrainLetsControllerCloseBeforeStopClientReleasesGate(final boolean effectsResolved)
            throws Exception {
        try (final var h = new Harness(root, effectsResolved ? "drain-exit-resolved" : "drain-exit-unknown", 1, true)) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            try (final var controller = new BestieController(
                    h.coordinator, delivery, 1, () -> new BestieController.LearningObservation("disabled", 0, 0))) {
                controller.startServing();
                final var active = h.coordinator.runNow("owner", "active", "audit", "task-v1", Map.of());
                controller.tick();
                final var pending = h.coordinator.runNow("owner", "pending", "audit", "task-v1", Map.of());
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                assertTrue(
                        h.coordinator.serviceWorkersKnownEmpty(),
                        "Join worker closure before requesting the stop lease");
                final var gate = h.coordinator.serviceGate();
                final var observed = new CoordinatorRecords(h.journal, h.mapper)
                        .read()
                        .state()
                        .runs()
                        .get(active.id());
                assertEquals(RunStatus.RUNNING, observed.status());
                try (final var executor = Executors.newSingleThreadExecutor();
                        final var lease = new ServiceControlClient(gate).stopAdmissionsAndDrain(root.toRealPath())) {
                    final var expected = effectsResolved ? RunStatus.CANCELLED : RunStatus.FAILED;
                    assertEquals(expected, h.coordinator.task(active.id()).status(), "Settled before controller close");
                    final var close = executor.submit(controller::close);
                    // This thread retains the exact lease a manager client holds across systemctl stop.
                    close.get(5, TimeUnit.SECONDS);
                    assertTrue(lease.currentEvidence().workersDrained());
                    final var run = h.coordinator.task(active.id());
                    assertTrue(gate.workerKnownClosed(observed.attempt(), observed.generation()));
                    assertEquals(
                            effectsResolved, gate.workerEffectsResolved(observed.attempt(), observed.generation()));
                    assertEquals(expected, run.status());
                    assertFalse(run.claimsHeld());
                    assertEquals(1, run.invocation());
                    if (!effectsResolved) {
                        assertEquals("effects-unconfirmed", run.reason());
                    }
                    final var waiting = h.coordinator.task(pending.id());
                    assertEquals(RunStatus.CANCELLED, waiting.status());
                    assertFalse(waiting.claimsHeld());
                    assertEquals(0, waiting.invocation());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"drain-exit-unknown", "drain-exit-report"})
    void qualifiedFailurePermitsManualAndScheduledSuccessorsWithoutRetryingTheOriginal(final String fixture)
            throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, fixture, 2, false, 3, workers)) {
            h.clock.freeze();
            final var original = h.coordinator.runNow("owner", "original", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            qualifyFailedExit(h, workers.attempts().getFirst());
            h.coordinator.tick();
            final var failure = h.coordinator.task(original.id());
            assertEquals(RunStatus.FAILED, failure.status());
            assertEquals("effects-unconfirmed", failure.reason());
            assertFalse(failure.claimsHeld());

            final var manual = h.coordinator.runNow("owner", "manual", "audit", "task-v1", Map.of());
            assertEquals(RunStatus.QUEUED, manual.status());
            h.coordinator.tick();
            qualifyFailedExit(h, workers.attempts().getLast());
            h.coordinator.tick();
            assertEquals(RunStatus.FAILED, h.coordinator.task(manual.id()).status());

            final var activation = h.clock.instant();
            final var automation =
                    h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                     "action":{"type":"agent-task","task":"audit"}}
                    """.formatted(activation.plusSeconds(30)));
            final var current = h.definitions.get();
            h.definitions.set(new CoordinatorModels.Catalog(
                    current.revision(),
                    current.tasks(),
                    Map.of(
                            "audit-schedule",
                            new CoordinatorModels.Automation("schedule-v1", activation.toString(), automation))));
            h.clock.advance(30);
            h.coordinator.tick();
            assertEquals(3, h.coordinator.list().size());
            final var scheduled = h.coordinator.list().stream()
                    .filter(run -> run.source().equals("scheduled"))
                    .findFirst()
                    .orElseThrow();
            assertEquals("audit", scheduled.taskId());
            assertEquals("task-v1", scheduled.taskRevision());
            final var scheduledRun = new CoordinatorRecords(h.journal, h.mapper)
                    .read()
                    .state()
                    .runs()
                    .get(scheduled.id());
            assertEquals("audit-schedule", scheduledRun.spec().pins().get("bestie.automation.id"));
            assertEquals(workers.attempts().getLast().runId(), scheduled.id());
            assertEquals(
                    List.of(original.id(), manual.id(), scheduled.id()),
                    workers.attempts().stream()
                            .map(CoordinatorReceiptWorker.Attempt::runId)
                            .toList());
            assertEquals(failure, h.coordinator.task(original.id()));
            assertEquals(1, h.ledger.state(original.id()).invocations());
        }
    }

    @Test
    void repeatedInterruptedWorkerFailuresReleaseScheduledSuccessorsOnlyWithCleanupProof() throws Exception {
        try (final var h = new Harness(root, "interrupted-cleanup")) {
            h.clock.freeze();
            final var activation = h.clock.instant();
            final var schedule =
                    h.mapper.fromString(AutomationDefinition.class, """
                {"enabled":true,"trigger":{"type":"interval","anchor":"%s","interval":"PT5M"},
                 "action":{"type":"agent-task","task":"audit"}}
                """.formatted(activation.plusSeconds(60)));
            final var current = h.definitions.get();
            h.definitions.set(new CoordinatorModels.Catalog(
                    current.revision(),
                    current.tasks(),
                    Map.of(
                            "audit-schedule",
                            new CoordinatorModels.Automation("schedule-v1", activation.toString(), schedule))));
            h.coordinator.tick();
            h.clock.advance(60);
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var observed = new HashSet<String>();
            String held = null;
            for (var occurrence = 1; occurrence <= 3; occurrence++) {
                h.coordinator.tick();
                final var latest = records.read().state().runs();
                assertEquals(occurrence, latest.size());
                final var run = latest.values().stream()
                        .filter(it -> !observed.contains(it.id()))
                        .findFirst()
                        .orElseThrow();
                assertTrue(observed.add(run.id()));
                assertEquals("scheduled", run.source());
                assertEquals(1, run.generation());
                final var resource = root.resolve(run.id() + ".open");
                final var exit = h.workers.onExit();
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.exists(resource)) {
                    assertFalse(exit.isDone(), "Worker exited before its cleanup barrier");
                    assertTrue(System.nanoTime() < deadline, "Worker did not reach its cleanup barrier");
                    Thread.sleep(10);
                }
                h.coordinator.tick(); // Recovery checks while the actual scope is still open.
                final var gate = h.coordinator.serviceGate();
                assertFalse(gate.workerKnownClosed(run.attempt(), run.generation()));
                assertTrue(h.coordinator.task(run.id()).claimsHeld());

                final var qualified = occurrence < 3;
                // Publish the signal atomically so the worker never reads an empty file.
                Files.move(
                        Files.writeString(root.resolve("release-next"), qualified ? "closed" : "unresolved"),
                        root.resolve(run.id() + ".release"),
                        StandardCopyOption.ATOMIC_MOVE);
                exit.get(10, TimeUnit.SECONDS);
                h.coordinator.tick();
                h.coordinator.tick();
                assertEquals(!qualified, Files.exists(resource));
                assertEquals(qualified, gate.workerKnownClosed(run.attempt(), run.generation()));
                assertEquals(qualified, Files.exists(root.resolve(run.id() + ".interrupt-restored")));
                final var settled = h.coordinator.task(run.id());
                assertEquals(qualified ? RunStatus.FAILED : RunStatus.RECONCILIATION_REQUIRED, settled.status());
                assertEquals(!qualified, settled.claimsHeld());
                assertNull(h.coordinator.outcome(run.id()));
                if (!qualified) {
                    held = run.id();
                }
                h.clock.advance(300);
            }
            h.coordinator.tick();
            h.coordinator.tick();
            final var finalRuns = h.coordinator.list();
            assertEquals(4, finalRuns.size());
            final var successor = finalRuns.stream()
                    .filter(run -> !observed.contains(run.id()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(RunStatus.QUEUED, successor.status());
            assertEquals(0, successor.generation());
            assertNull(h.ledger.state(successor.id()));
            assertTrue(h.coordinator.task(held).claimsHeld());
            for (final var previous : observed) {
                assertEquals(1, h.coordinator.task(previous).generation());
                assertEquals(1, h.ledger.state(previous).invocations(), "No replay of a failed occurrence");
            }
        }
    }

    private static void qualifyFailedExit(final Harness harness, final CoordinatorReceiptWorker.Attempt attempt) {
        assertTrue(attempt.send(
                        WorkerProtocol.Operation.REGISTER,
                        harness.journal.snapshot().revision(),
                        null,
                        null)
                .allowed());
        attempt.qualifiedExit(1, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void scheduledCapacityBackoffPreservesDurableProgress(final boolean pendingWriteFull) throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, workers)) {
            h.clock.freeze();
            final var activation = h.clock.instant();
            final var due = activation.plusSeconds(30);
            final var automation = h.mapper.fromString(AutomationDefinition.class, """
                {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                 "action":{"type":"agent-task","task":"audit"}}
                """.formatted(due));
            final var current = h.definitions.get();
            h.definitions.set(new CoordinatorModels.Catalog(
                    current.revision(),
                    current.tasks(),
                    Map.of(
                            "audit-schedule",
                            new CoordinatorModels.Automation("v1", activation.toString(), automation))));
            final var wakes = new ArrayList<Instant>();
            h.coordinator.tick(wakes::add);
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var before = records.read();
            final var usage = h.journal.storageUsage();
            final var padding = Files.createFile(
                    h.root.resolve("state/blobs/pending-123.blob"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (final var file = FileChannel.open(padding, StandardOpenOption.WRITE)) {
                // Force the hard write ceiling or only the admission reserve without allocating the bytes.
                file.position(usage.limitBytes() - (pendingWriteFull ? 0 : usage.reservedBytes()) - 1);
                file.write(ByteBuffer.wrap(new byte[] {1}));
            }
            h.clock.advance(30);
            wakes.clear();
            h.coordinator.tick(wakes::add);

            assertEquals(List.of(due.plusSeconds(60)), wakes);
            final var blocked = records.read();
            final var schedule = blocked.state().schedules().get("audit-schedule");
            assertTrue(blocked.state().runs().isEmpty());
            assertTrue(blocked.state().receipts().isEmpty());
            if (pendingWriteFull) {
                assertEquals(before.revision(), blocked.revision());
                assertEquals(before.state().schedules().get("audit-schedule"), schedule);
            } else {
                assertEquals(due.toString(), schedule.pendingInstant());
            }

            Files.delete(padding);
            h.clock.advance(60);
            h.coordinator.tick(wakes::add);
            final var retried = records.read();
            assertEquals(1, retried.state().runs().size());
            assertEquals(1, retried.state().receipts().size());
            assertNull(retried.state().schedules().get("audit-schedule").pendingOccurrence());
            assertEquals(1, workers.attempts().size());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "tick",
                "restart",
                "stop-and-restart",
                "disabled-at-admission",
                "missing-closure",
                "reusable-becomes-shared"
            })
    void scheduledSuccessorWaitsForPinnedSettlement(final String mode) throws Exception {
        final var firstWorkers = new CoordinatorReceiptWorker(root);
        final var optedIn = !mode.equals("disabled-at-admission");
        final var mayRelease = !mode.equals("missing-closure");
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, firstWorkers)) {
            h.clock.freeze();
            final var activation = h.clock.instant();
            final var schedule =
                    h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"interval","anchor":"%s","interval":"PT5M"},
                     "action":{"type":"agent-task","task":"audit"}}
                    """.formatted(activation.plusSeconds(60)));
            final var initial = h.definitions.get();
            final var reusable = mode.equals("reusable-becomes-shared");
            final var original = initial.tasks().get("audit").definition();
            final var taskJson = reusable
                    ? h.mapper.toString(original).replaceFirst("^\\{", "{\"workspace\":{\"path\":\"/reused\"},")
                    : h.mapper.toString(original);
            final var on = h.mapper.fromString(TaskDefinition.class, taskJson);
            final var off = h.mapper.fromString(
                    TaskDefinition.class, taskJson.replace("\"independentRuns\":true", "\"independentRuns\":false"));
            assertFalse(off.permitsIndependentRuns());
            final var automations = Map.of(
                    "audit-schedule", new CoordinatorModels.Automation("schedule-v1", activation.toString(), schedule));
            final var membership = new TaskProjectMembership(
                    Map.of(original.project(), () -> root), Map.of("audit", original.project()));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of("audit", new CoordinatorModels.Task("task-v1", optedIn ? on : off)),
                    automations,
                    membership));
            h.coordinator.tick();
            h.clock.advance(60);
            h.coordinator.tick();
            final var occurrence = h.coordinator.list().getFirst();
            assertEquals("scheduled", occurrence.source());
            assertEquals(optedIn, occurrence.independentRuns());
            final var attempt = firstWorkers.attempts().getFirst();
            assertTrue(attempt.send(
                            WorkerProtocol.Operation.REGISTER,
                            h.journal.snapshot().revision(),
                            null,
                            null)
                    .allowed());
            final var outcome = new TaskOutcome(
                    TaskOutcome.Status.COMPLETED, "Scheduled result", List.of(), List.of(), null, null, null);
            assertTrue(attempt.send(
                            WorkerProtocol.Operation.COMPLETE,
                            h.journal.snapshot().revision(),
                            new WorkerProtocol.Completion(outcome, Map.of(), true, !optedIn),
                            null)
                    .allowed());
            final var charged = h.ledger.state(occurrence.id());
            assertEquals(1, charged.invocations());
            // Reverse the setting in the catalog before the second occurrence is admitted.
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v2",
                    Map.of("audit", new CoordinatorModels.Task("task-v2", optedIn ? off : on)),
                    automations,
                    reusable
                            ? new TaskProjectMembership(
                                    Map.of(original.project(), () -> root),
                                    Map.of("audit", original.project(), "another-task", original.project()))
                            : membership));
            h.clock.advance(300);
            h.coordinator.tick();
            assertEquals(1, firstWorkers.attempts().size(), "An accepted result alone cannot release claims");
            final var successor = h.coordinator.list().stream()
                    .filter(run -> !occurrence.id().equals(run.id()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("scheduled", successor.source());
            assertEquals("task-v2", successor.taskRevision());
            assertEquals(!optedIn, successor.independentRuns());
            assertEquals(RunStatus.QUEUED, successor.status());
            assertEquals(
                    occurrence.id(),
                    h.coordinator
                            .recoverFailedRun(successor.id(), 0, false)
                            .blockedBy()
                            .getFirst()
                            .runId());
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var recorded = records.inspect();
            assertNull(
                    recorded.state().schedules().get("audit-schedule").pendingOccurrence(),
                    "An admitted queued successor is not a pending occurrence");
            final var blocking = records.scheduledBlockers(recorded).get("audit-schedule");
            assertEquals(1, blocking.size());
            assertEquals(occurrence.id(), blocking.getFirst().runId());
            assertEquals(1, blocking.getFirst().generation());
            assertNull(h.ledger.state(successor.id()));
            if (mode.equals("stop-and-restart")) {
                h.coordinator.close();
                assertEquals(
                        RunStatus.FINISHING, h.coordinator.task(occurrence.id()).status());
            }
            if (!mode.equals("missing-closure")) {
                attempt.qualifiedExit(0, false);
            }
            if (mode.equals("tick")) {
                assertScheduledSettlement(h.coordinator, occurrence.id(), successor.id(), true);
                assertEquals(
                        List.of(occurrence.id(), successor.id()),
                        firstWorkers.attempts().stream()
                                .map(CoordinatorReceiptWorker.Attempt::runId)
                                .toList());
            } else {
                final var nextWorkers = new CoordinatorReceiptWorker(root);
                try (final var restarted = h.service(nextWorkers)) {
                    assertScheduledSettlement(restarted, occurrence.id(), successor.id(), mayRelease);
                    assertEquals(
                            mayRelease ? List.of(successor.id()) : List.of(),
                            nextWorkers.attempts().stream()
                                    .map(CoordinatorReceiptWorker.Attempt::runId)
                                    .toList());
                }
                assertEquals(1, firstWorkers.attempts().size());
            }
            assertEquals(charged, h.ledger.state(occurrence.id()));
            assertEquals(outcome, h.coordinator.outcome(occurrence.id()));
        }
    }

    private static void assertScheduledSettlement(
            final BestieCoordinator coordinator,
            final String original,
            final String successor,
            final boolean released) {
        coordinator.tick();
        coordinator.tick();
        assertEquals(2, coordinator.list().size(), "No duplicate occurrence admission");
        final var previous = coordinator.task(original);
        assertEquals(released ? RunStatus.SUCCEEDED : RunStatus.FINISHING, previous.status());
        assertEquals(released ? "released-effects-unconfirmed" : "checking-closure", previous.settlement());
        assertEquals(!released, previous.claimsHeld());
        assertEquals(1, previous.generation());
        assertEquals(
                released ? RunStatus.PREPARING : RunStatus.QUEUED,
                coordinator.task(successor).status());
    }

    @Test
    void genericUnknownEffectsAndAccountingDoNotTriggerStrictMutationHold() throws Exception {
        try (final var h = new Harness(root, "drain-exit-unsettled")) {
            final var definition =
                    h.mapper.toString(h.definitions.get().tasks().get("audit").definition());
            final var strict = h.mapper.fromString(
                    TaskDefinition.class,
                    "{\"recovery\":{\"onUnconfirmedEffects\":\"require-reconciliation\"}," + definition.substring(1));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1", Map.of("audit", new CoordinatorModels.Task("task-v1", strict)), Map.of()));
            final var admitted = h.coordinator.runNow("owner", "effects", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(10, TimeUnit.SECONDS);
            h.coordinator.tick();
            final var run = h.coordinator.task(admitted.id());
            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("effects-unconfirmed", run.reason());
            assertFalse(run.claimsHeld());
            assertTrue(h.coordinator.serviceWorkersKnownEmpty(), "Resource drainage is independent of effects");
            assertTrue(
                    h.ledger.state(admitted.id()).requests().values().stream().anyMatch(r -> !r.settled()));
            final var charged = h.ledger.state(run.id());
            assertEquals(
                    "released",
                    h.coordinator
                            .recoverFailedRun(run.id(), run.generation(), false)
                            .status());
            assertEquals(charged, h.ledger.state(run.id()), "Recovery cannot invent a provider receipt");
        }
    }

    @Test
    void finishingDoesNotContinueAnUncertainOutcomeEvenWithValidCheckpoint() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "waiting", 1, false, 3, workers)) {
            h.clock.freeze();
            final var run = h.coordinator.runNow("owner", "finishing", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            final var worker = workers.attempts().getFirst();
            reserveLostRequest(h, worker);
            final var completion = new WorkerProtocol.Completion(
                    new TaskOutcome(
                            TaskOutcome.Status.WAITING,
                            "Waiting",
                            List.of(),
                            List.of(),
                            "checkpoint",
                            "not-yet",
                            h.clock.instant().plusSeconds(120).toString()),
                    Map.of("checkpoint", "state"),
                    true,
                    true);
            assertTrue(worker.send(
                            WorkerProtocol.Operation.COMPLETE,
                            h.journal.snapshot().revision(),
                            completion,
                            null)
                    .allowed());
            final var accepted = h.coordinator.outcome(run.id());
            final var charged = h.ledger.state(run.id());
            assertEquals(
                    "held",
                    h.coordinator
                            .acknowledgeUnknownEffects("owner", "ack", run.id(), 1)
                            .status());
            worker.qualifiedExit(0, false);
            h.coordinator.tick();
            assertEquals(
                    "released",
                    h.coordinator.recoverFailedRun(run.id(), 1, true).status());
            assertEquals(RunStatus.FAILED, h.coordinator.task(run.id()).status());
            assertFalse(h.coordinator.task(run.id()).claimsHeld());
            assertEquals(accepted, h.coordinator.outcome(run.id()));
            assertEquals(charged, h.ledger.state(run.id()));
            assertEquals(1, workers.attempts().size());
        }
    }

    @Test
    void independentCompletionKeepsDebtFromAnEarlierLostResponse() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "complete", 2, false, 1, workers)) {
            final var run = h.coordinator.runNow("owner", "run", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            final var worker = workers.attempts().getFirst();
            reserveLostRequest(h, worker);
            final var received = "observed-response";
            final var observed = worker.account(
                    WorkerProtocol.Operation.REQUEST, h.journal.snapshot().revision(), false, received, 100, 20);
            assertTrue(observed.allowed());
            assertTrue(worker.account(
                            WorkerProtocol.Operation.SETTLE,
                            h.journal.snapshot().revision(),
                            false,
                            received,
                            10,
                            5)
                    .allowed());
            final var completion = new WorkerProtocol.Completion(
                    new TaskOutcome(TaskOutcome.Status.COMPLETED, "Completed", List.of(), List.of(), null, null, null),
                    Map.of(),
                    true,
                    true);
            assertTrue(worker.send(
                            WorkerProtocol.Operation.COMPLETE,
                            h.journal.snapshot().revision(),
                            completion,
                            null)
                    .allowed());
            assertEquals(RunStatus.FINISHING, h.coordinator.task(run.id()).status());
            final var charged = h.ledger.state(run.id());
            worker.qualifiedExit(0, true);
            h.coordinator.tick();
            assertEquals(RunStatus.SUCCEEDED, h.coordinator.task(run.id()).status());
            assertFalse(h.coordinator.task(run.id()).claimsHeld());
            assertEquals(charged, h.ledger.state(run.id()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void manualCancellationOrContinuationTimeoutRechecksLateClosure(final boolean continuation) throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "waiting", 2, false, 3, workers)) {
            h.clock.freeze();
            final var run = h.coordinator.runNow("owner", "run", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            if (continuation) {
                final var first = workers.attempts().getFirst();
                reserveLostRequest(h, first);
                final var waiting = new WorkerProtocol.Completion(
                        new TaskOutcome(
                                TaskOutcome.Status.WAITING,
                                "Waiting",
                                List.of(),
                                List.of(),
                                "checkpoint",
                                "not-yet",
                                h.clock.instant().plusSeconds(120).toString()),
                        Map.of("checkpoint", "state"),
                        true,
                        true);
                assertTrue(first.send(
                                WorkerProtocol.Operation.COMPLETE,
                                h.journal.snapshot().revision(),
                                waiting,
                                null)
                        .allowed());
                first.qualifiedExit(0, true);
                h.coordinator.tick();
                assertEquals(RunStatus.WAITING, h.coordinator.task(run.id()).status());
                h.clock.advance(120);
                h.coordinator.resume("owner", "resume", run.id(), 1);
                h.coordinator.tick();
            }
            final var active = workers.attempts().getLast();
            reserveLostRequest(h, active);
            final var generation = continuation ? 2 : 1;
            if (continuation) {
                h.clock.advance(301);
            } else {
                h.coordinator.cancel("owner", "cancel", run.id(), generation);
            }
            h.coordinator.tick();
            assertEquals(
                    RunStatus.RECONCILIATION_REQUIRED,
                    h.coordinator.task(run.id()).status());
            assertTrue(h.coordinator.task(run.id()).claimsHeld());
            final var charged = h.ledger.state(run.id());
            active.qualifiedExit(7, true);
            h.coordinator.tick();
            assertEquals(RunStatus.CANCELLED, h.coordinator.task(run.id()).status());
            assertFalse(h.coordinator.task(run.id()).claimsHeld());
            assertEquals(generation, h.coordinator.task(run.id()).generation());
            assertEquals(charged, h.ledger.state(run.id()));
        }
    }

    private static void reserveLostRequest(final Harness h, final CoordinatorReceiptWorker.Attempt worker) {
        assertTrue(worker.send(
                        WorkerProtocol.Operation.REGISTER, h.journal.snapshot().revision(), null, null)
                .allowed());
        assertTrue(worker.account(
                        WorkerProtocol.Operation.REQUEST,
                        h.journal.snapshot().revision(),
                        false,
                        "lost-response",
                        100,
                        20)
                .allowed());
    }

    @Test
    void startupRecoveryIsBoundedAndKeepsOriginalBudgetAndInvocationDeadline() throws Exception {
        try (final var h = new Harness(root, "startup-crash")) {
            final var admitted = h.coordinator.runNow("owner", "bounded-startup", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var first = records.read().state().runs().get(admitted.id());
            for (int attempt = 1; attempt <= 3; attempt++) {
                h.workers.onExit().get(10, TimeUnit.SECONDS);
                h.coordinator.tick();
                final var observed = records.read().state().runs().get(admitted.id());
                assertEquals(first.spec(), observed.spec());
                assertEquals(first.invocationDeadline(), observed.invocationDeadline());
                assertEquals(Math.min(attempt + 1, 3), observed.generation());
            }
            final var finished = h.coordinator.task(admitted.id());
            assertEquals(RunStatus.FAILED, finished.status());
            assertFalse(finished.claimsHeld());
            assertEquals(3, h.ledger.state(admitted.id()).invocations());
            assertTrue(h.coordinator.serviceWorkersKnownEmpty());
            h.coordinator.tick();
            assertEquals(finished, h.coordinator.task(admitted.id()));
        }
    }

    @Test
    @SuppressWarnings("try")
    void lateAuthenticatedUsageSettlesWithoutReopeningFencedDispatchOrRenewingLease() throws Exception {
        for (final var fixture : List.of("late-settlement", "late-settlement-generation")) {
            try (final var h = new Harness(Files.createTempDirectory(root, "receipt-"), fixture);
                    final var signal = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                signal.setSoTimeout(10000);
                Files.createDirectories(
                        h.root.resolve("control"),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                Files.writeString(h.root.resolve("control/receipt-port"), Integer.toString(signal.getLocalPort()));
                final var run = h.coordinator.runNow("owner", "receipt", "audit", "task-v1", Map.of());
                h.coordinator.tick();
                final CoordinatorModels.RunView before;
                try (final var handshake = signal.accept()) {
                    handshake.setSoTimeout(10000);
                    assertEquals(1, handshake.getInputStream().read(), "Worker must reserve usage before readiness");
                    before = h.coordinator.task(run.id());
                    h.clock.advance(3600);
                    h.denied.set(true);
                    try (final var exclusion = h.coordinator.serviceGate().exclusive()) {
                        exclusion.verify();
                        h.coordinator.serviceGate().publish("receipt-drain", true, "receipt-drain", false);
                    }
                    handshake.getOutputStream().write(1);
                }
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                assertEquals(
                        fixture.equals("late-settlement") ? "settled-without-authority" : "denied",
                        Files.readString(h.root.resolve("control/receipt-result")));
                final var usage = h.ledger.state(run.id());
                assertEquals(1, usage.requests().size());
                final var receipt = usage.requests().values().iterator().next();
                assertEquals(fixture.equals("late-settlement"), receipt.settled());
                assertEquals(fixture.equals("late-settlement") ? 10 : 100, receipt.inputTokens());
                assertEquals(fixture.equals("late-settlement") ? 5 : 20, receipt.outputTokens());
                final var after = h.coordinator.task(run.id());
                assertEquals(before, after, "Settlement must not mutate run state or lease");
                assertTrue(after.claimsHeld(), "Accounting is not termination evidence");
                final var budgetEvents = h.events.events().stream()
                        .filter(BestieObservation.BudgetChanged.class::isInstance)
                        .map(BestieObservation.BudgetChanged.class::cast)
                        .toList();
                assertEquals(fixture.equals("late-settlement") ? 2 : 1, budgetEvents.size());
                assertEquals(
                        BestieObservation.BudgetStage.RESERVED,
                        budgetEvents.getFirst().stage());
                if (fixture.equals("late-settlement")) {
                    assertEquals(
                            BestieObservation.BudgetStage.SETTLED,
                            budgetEvents.getLast().stage());
                    assertEquals(10, budgetEvents.getLast().inputTokens());
                    assertEquals(5, budgetEvents.getLast().outputTokens());
                }
            }
        }
    }

    @Test
    void lateReceiptForAnUnknownReservationDoesNotChangeAccountingOrLease() throws Exception {
        final var home = Files.createTempDirectory(root, "receipt-");
        final var workers = new CoordinatorReceiptWorker(home);
        try (final var h = new Harness(home, "late-settlement-unknown", 2, false, 3, workers)) {
            h.clock.freeze();
            final var run = h.coordinator.runNow("owner", "receipt", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            final var attempt = workers.attempts().getFirst();
            assertTrue(attempt.send(
                            WorkerProtocol.Operation.REGISTER,
                            h.journal.snapshot().revision(),
                            null,
                            null)
                    .allowed());
            assertTrue(attempt.account(
                            WorkerProtocol.Operation.REQUEST,
                            h.journal.snapshot().revision(),
                            false,
                            "reserved",
                            100,
                            20)
                    .allowed());
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var before = records.read().state().runs().get(run.id());
            h.clock.advance(3600);
            h.denied.set(true);
            try (final var exclusion = h.coordinator.serviceGate().exclusive()) {
                exclusion.verify();
                h.coordinator.serviceGate().publish("receipt-drain", true, "receipt-drain", false);
            }
            for (final var wrongGeneration : List.of(false, true)) {
                final var denied = attempt.account(
                        WorkerProtocol.Operation.SETTLE,
                        h.journal.snapshot().revision(),
                        wrongGeneration,
                        wrongGeneration ? "reserved" : "unreserved",
                        10,
                        5);
                assertFalse(denied.allowed());
                assertNull(denied.leaseUntil());
                assertEquals(before, records.read().state().runs().get(run.id()));
                assertTrue(h.coordinator.task(run.id()).claimsHeld());
                assertEquals(
                        List.of(new RunBudgetLedger.Reservation(100, 20, false)),
                        List.copyOf(h.ledger.state(run.id()).requests().values()));
                assertEquals(
                        List.of(BestieObservation.BudgetStage.RESERVED),
                        h.events.events().stream()
                                .filter(BestieObservation.BudgetChanged.class::isInstance)
                                .map(BestieObservation.BudgetChanged.class::cast)
                                .map(BestieObservation.BudgetChanged::stage)
                                .toList());
            }
        }
    }

    @Test
    @SuppressWarnings("try") // The fence is published while its cross-process exclusion is held.
    void homeFenceWinsPausedRootAdmissionAndIndependentForegroundAndWorkerHandoffs() throws Exception {
        try (final var h = new Harness(root, "complete")) {
            final var queued = h.coordinator.runNow("owner", "queued-before-fence", "audit", "task-v1", Map.of());
            final var entered = new CompletableFuture<Void>();
            final var release = new CompletableFuture<Void>();
            final var paused = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String taskId,
                        final TaskDefinition task,
                        final Map<String, TaskDefinition.Value> inputs) {
                    entered.complete(null);
                    release.join();
                    return h.authority.authorize(catalog, taskId, task, inputs);
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    h.authority.revalidate(spec);
                }
            };
            try (final var independent = new BestieCoordinator(
                            h.journal,
                            h.mapper,
                            h.clock,
                            h.definitions::get,
                            paused,
                            WorkerLauncher.create(
                                    root.resolve("control"), h.mapper, h.command, TestBestieEmitter.DISCARD),
                            new ResultSanitizer(
                                    new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                            2,
                            64,
                            null,
                            TestBestieEmitter.DISCARD);
                    final var foreground =
                            new BestieForegroundOwnership(root, h.journal, h.mapper).attach("independent-frontend");
                    final var executor = Executors.newSingleThreadExecutor()) {
                final var admission = executor.submit(
                        () -> independent.runNow("owner", "paused-admission", "audit", "task-v1", Map.of()));
                try {
                    entered.get(5, TimeUnit.SECONDS);
                    try (final var exclusion = h.coordinator.serviceGate().exclusive()) {
                        h.coordinator.serviceGate().publish("drain-generation", true, "drain-request", false);
                    }
                } finally {
                    release.complete(null);
                }
                assertThrows(ExecutionException.class, () -> admission.get(5, TimeUnit.SECONDS));
                assertEquals(1, independent.list().size());
                assertThrows(RuntimeException.class, foreground::beginTurn);
                assertThrows(
                        RuntimeException.class,
                        () -> h.workers.launch("run", "attempt", 1, 1, independent.serviceGate()));
                assertThrows(
                        RuntimeException.class, () -> independent.runAutomationNow("owner", "automation", "x", "v1"));
                assertThrows(RuntimeException.class, () -> independent.resume("owner", "resume", queued.id(), 0));
                h.coordinator.tick();
                assertEquals(RunStatus.QUEUED, h.coordinator.task(queued.id()).status());
                assertFalse(Files.exists(root.resolve("control/worker.sock")), "Fenced tick must not dispatch/start");
                foreground.closeVerified((id, generation) -> true);
            }
        }
    }

    @Test
    void controllerMaintenanceJoinsCommittedReminderTimeDeliveryAndRestartWithoutReclaimingMixedBlobs()
            throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "retention-"), "reports")) {
            h.clock.freeze();
            final var admittedAt = h.clock.instant();
            final var automation = h.mapper.fromString(AutomationDefinition.class, """
                {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                 "action":{"type":"reminder","text":"Retained reminder"}}
                """.formatted(admittedAt));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of(),
                    Map.of(
                            "reminder",
                            new CoordinatorModels.Automation("schedule-v1", admittedAt.toString(), automation))));
            final var run = h.coordinator.runAutomationNow("owner", "reminder", "reminder", "schedule-v1");
            h.clock.advance(30);
            h.coordinator.tick();
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var terminal = records.read().terminals().get(run.id());
            assertEquals(admittedAt.plusSeconds(30).toString(), terminal.terminalAt());
            final var commit = h.journal.snapshot().entries().reversed().stream()
                    .filter(entry -> entry.kind().equals("coordinator"))
                    .findFirst()
                    .orElseThrow();
            final var committedBytes = h.journal.readBlob(commit.digests().getFirst());
            final var authoritative = h.mapper.fromBytes(CoordinatorModels.Commit.class, committedBytes);
            assertEquals(RunStatus.SUCCEEDED, authoritative.runs().get(run.id()).status());
            assertEquals(terminal, authoritative.terminals().get(run.id()));
            final var contentPaths = h.journal.snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("run-content")
                            && entry.entityId().equals(run.id()))
                    .map(entry -> h.root.resolve("state/blobs")
                            .resolve(entry.digests().getFirst()))
                    .toList();
            assertFalse(contentPaths.isEmpty());
            contentPaths.forEach(path -> assertTrue(Files.exists(path)));
            h.definitions.set(new CoordinatorModels.Catalog("config-v2", Map.of(), Map.of()));
            final var owner = new BestieControllerProducer().runRetention(h.journal, h.mapper, h.clock);
            h.clock.advance(Duration.ofDays(7).toSeconds());
            assertEquals(0, owner.maintain(RetentionRules.defaults(), 128).fencedRuns(), "Delivery debt is a hold");
            assertEquals("Retained reminder", h.coordinator.outcome(run.id()).summary());
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED,
                    delivery.deliver(run.id()).status());
            h.coordinator.close();
            h.journal.checkpoint();
            final var knowledgeRecords = new KnowledgeRecords(h.journal, h.mapper);
            final var sessionConfiguration = h.mapper.fromString(
                    CodingAgentConfiguration.class,
                    h.mapper.toString(Map.of("storageHome", h.root.toString(), "workingDir", h.root.toString())));
            final var sessionRetention = new BestieTaskSessionRetention(
                    knowledgeRecords,
                    new LearningSources(knowledgeRecords, h.mapper),
                    new FileSessionStore(sessionConfiguration, h.mapper, h.clock),
                    new ServiceAdmissionGate(h.root, h.journal, h.mapper),
                    h.mapper,
                    h.clock,
                    () -> new BestieTaskSessionRetention.Holds(knowledgeRecords.revision(), Set.of()));
            try (final var restarted = h.service();
                    final var controller = new BestieController(
                            restarted,
                            delivery,
                            128,
                            () -> new BestieController.LearningObservation("disabled", 0, 0),
                            new BestieRoutineMaintenance(
                                    h.journal,
                                    h.reports,
                                    owner,
                                    sessionRetention,
                                    new BestieForegroundSessionRetention(
                                            knowledgeRecords,
                                            new LearningSources(knowledgeRecords, h.mapper),
                                            new FileSessionStore(sessionConfiguration, h.mapper, h.clock),
                                            new ServiceAdmissionGate(h.root, h.journal, h.mapper),
                                            h.mapper,
                                            h.clock),
                                    h.clock,
                                    RetentionRules::defaults))) {
                controller.tick();
                contentPaths.forEach(path -> assertTrue(Files.exists(path), "Restart alone is not a task admission"));
                owner.maintain(RetentionRules.defaults(), 128);
                contentPaths.forEach(path -> assertFalse(Files.exists(path)));
                assertNull(restarted.outcome(run.id()).summary());
                assertEquals(terminal, records.read().terminals().get(run.id()));
                h.clock.advance(-Duration.ofDays(7).toSeconds());
                restarted.cancel("owner", "retry-terminal-cancel", run.id(), run.generation());
                assertEquals(terminal, records.read().terminals().get(run.id()));
                assertNull(restarted.outcome(run.id()).summary());
                assertArrayEquals(
                        committedBytes, h.journal.readBlob(commit.digests().getFirst()));
                assertFalse(h.journal
                        .snapshot()
                        .exclusions()
                        .contains(commit.digests().getFirst()));
            }
        }
    }

    @Test
    void terminalIdentityRequiresRealWorkerExitAndUncertainCrashNeverAcquiresOne() throws Exception {
        for (final var fixture : List.of("complete", "crash-after-reservation")) {
            // This fixture binds a real Unix socket under the harness root.
            final var workerRoot = Files.createDirectory(root.resolve(fixture.equals("complete") ? "ok" : "crash"));
            try (final var h = new Harness(workerRoot, fixture)) {
                final var run = h.coordinator.runNow("owner", "worker", "audit", "task-v1", Map.of());
                final var records = new CoordinatorRecords(h.journal, h.mapper);
                assertTrue(records.read().terminals().isEmpty());
                h.coordinator.tick();
                assertFalse(records.read().terminals().containsKey(run.id()));
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                h.coordinator.tick();
                final var owner = new BestieControllerProducer().runRetention(h.journal, h.mapper, h.clock);
                if (fixture.equals("complete")) {
                    assertEquals(
                            RunStatus.SUCCEEDED, h.coordinator.task(run.id()).status());
                    final var terminal = records.read().terminals().get(run.id());
                    assertNotNull(terminal);
                    assertEquals(1, terminal.generation());
                    final var usage = h.ledger.state(run.id());
                    h.coordinator.close();
                    try (final var restarted = h.service()) {
                        restarted.tick();
                        assertEquals(terminal, records.read().terminals().get(run.id()));
                        assertEquals(usage, h.ledger.state(run.id()));
                    }
                } else {
                    assertEquals(
                            RunStatus.RECONCILIATION_REQUIRED,
                            h.coordinator.task(run.id()).status());
                    assertFalse(records.read().terminals().containsKey(run.id()));
                    assertTrue(owner.currentHolds().runs().contains(run.id()));
                    h.clock.advance(Duration.ofDays(8).toSeconds());
                    assertEquals(
                            0, owner.maintain(RetentionRules.defaults(), 128).fencedRuns());
                    assertTrue(h.coordinator.task(run.id()).claimsHeld());
                    assertFalse(h.ledger
                            .state(run.id())
                            .requests()
                            .values()
                            .iterator()
                            .next()
                            .settled());
                }
            }
        }
    }

    @Test
    void realWorkerReportPublicationIsIdempotentAndPurgeFollowsItsSelectedPin() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "reports")) {
            final var run = h.coordinator.runNow("owner", "report-run", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(
                    RunStatus.SUCCEEDED,
                    h.coordinator.task(run.id()).status(),
                    () -> h.coordinator.snapshot().toString());
            final var published = h.reports.list();
            assertEquals(1, published.size());
            final var report = published.getFirst();
            assertEquals(run.id(), report.context().runId());
            assertTrue(
                    new String(h.reports.content(report.reportId()), StandardCharsets.UTF_8).contains("Audit result"));
            final var usage = h.ledger.state(run.id());
            assertEquals(1, usage.invocations());
            assertEquals(1, usage.requests().size());
            final var pin = h.journal.snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("knowledge-pin"))
                    .findFirst()
                    .orElseThrow();
            h.journal.purge("purge-report-input", h.journal.snapshot().revision(), Set.copyOf(pin.digests()));
            assertThrows(BestieJournal.JournalException.class, () -> h.reports.content(report.reportId()));
            assertEquals(usage, h.ledger.state(run.id()));
            assertEquals(RunStatus.SUCCEEDED, h.coordinator.task(run.id()).status());
        }
    }

    @Test
    void unavailableOptionalReportsDoNotAbortExecutionOrChargePublication() throws Exception {
        for (final var fixture : List.of("report-disabled", "report-no-factory")) {
            try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), fixture)) {
                final var run = h.coordinator.runNow("owner", "optional-report", "audit", "task-v1", Map.of());
                h.coordinator.tick();
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                h.coordinator.tick();
                assertEquals(
                        RunStatus.SUCCEEDED,
                        h.coordinator.task(run.id()).status(),
                        h.coordinator.snapshot().toString());
                assertTrue(h.reports.list().isEmpty());
                assertTrue(h.journal.snapshot().entries().stream()
                        .noneMatch(entry -> entry.kind().equals("run-report-budget")));
                assertEquals(1, h.ledger.state(run.id()).requests().size());
            }
        }
    }

    @Test
    void learningFailureIsIndependentOfCommittedExecutionAndInboxDelivery() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var calls = new AtomicInteger();
            try (final var controller = new BestieController(
                    h.coordinator,
                    new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD),
                    8,
                    () -> {
                        calls.incrementAndGet();
                        throw new IllegalStateException("independent learner unavailable");
                    })) {
                final var admitted =
                        h.coordinator.runNow("owner", "admit-before-learning", "audit", "task-v1", Map.of());
                h.coordinator.cancel("owner", "cancel-before-learning", admitted.id(), admitted.generation());
                final var first = controller.tick();
                assertEquals("unavailable", first.learning().status());
                assertEquals(
                        RunStatus.CANCELLED, h.coordinator.task(admitted.id()).status());
                assertEquals(1, inbox.list("owner", false, false).size());
                controller.tick();
                assertEquals(2, calls.get());
                assertEquals(1, inbox.list("owner", false, false).size());
                assertNull(h.ledger.state(admitted.id()));
            }
        }
    }

    @Test
    void pausedMaintenanceDoesNotBlockNewDispatchOrStartAnotherPass() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "complete", 1, false, 3, workers);
                final var executor = Executors.newSingleThreadExecutor()) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var entered = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var completed = new CountDownLatch(1);
            final var passes = new AtomicInteger();
            try (final var controller = new BestieController(
                    h.coordinator,
                    new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD),
                    8,
                    () -> new BestieController.LearningObservation("disabled", 0, 0),
                    () -> {
                        passes.incrementAndGet();
                        entered.countDown();
                        try {
                            release.await();
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        throw new IllegalStateException("test maintenance failure");
                    })) {
                try {
                    controller.startServing(completed::countDown);
                    executor.submit(() -> controller.daemonTick(h.clock.instant(), true, false))
                            .get(5, TimeUnit.SECONDS);
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    final var run =
                            h.coordinator.runNow("owner", "dispatch-during-maintenance", "audit", "task-v1", Map.of());
                    executor.submit(() -> controller.daemonTick(h.clock.instant(), true, false))
                            .get(5, TimeUnit.SECONDS);
                    executor.submit(() -> controller.daemonTick(h.clock.instant(), true, false))
                            .get(5, TimeUnit.SECONDS);
                    assertEquals(1, workers.attempts().size());
                    assertEquals(run.id(), workers.attempts().getFirst().runId());
                    assertEquals(1, passes.get());
                    assertEquals(1, completed.getCount(), "Maintenance is still paused after dispatch");
                } finally {
                    release.countDown();
                }
                assertTrue(completed.await(5, TimeUnit.SECONDS));
                controller.daemonTick(h.clock.instant(), true, false);
                assertEquals(1, passes.get(), "Failure backs off even when a change is pending");
            }
        }
    }

    @Test
    void startupMaintenanceRunsAfterFirstDispatch() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "complete", 1, false, 3, workers)) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var observedDispatch = new CompletableFuture<List<String>>();
            final var lifecycle = new BestieControllerProducer().serviceControlServer(h.coordinator);
            try (final var controller = new BestieController(
                    h.coordinator,
                    new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD),
                    8,
                    ignored -> new BestieController.LearningObservation("disabled", 0, 0),
                    () -> {},
                    lifecycle,
                    current -> new BestieLearningService.Tick(0, 0, List.of()),
                    () -> Instant.MAX,
                    () -> observedDispatch.complete(workers.attempts().stream()
                            .map(attempt -> attempt.runId())
                            .toList()))) {
                final var run = h.coordinator.runNow("owner", "dispatch-before-startup", "audit", "task-v1", Map.of());
                controller.startServing();
                assertFalse(observedDispatch.isDone(), "Listener startup does not run optional maintenance");
                controller.daemonTick(h.clock.instant(), true, false);
                assertEquals(List.of(run.id()), observedDispatch.get(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void explicitServeLifecycleStopsTheSingleControllerWithoutLaunchingQueuedCancelledWork() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var controller = new BestieController(
                    h.coordinator,
                    new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD),
                    8);
            final var owner = new BestieManagement.Owner("authenticated-owner");
            final var run = h.coordinator.runNow(owner.id(), "serve-admit", "audit", "task-v1", Map.of());
            h.coordinator.cancel(owner.id(), "serve-cancel", run.id(), 0);
            final var viewer = new BestieViewerLifecycle(null, null, null, null, null, null, null, null, null) {
                @Override
                public void startDaemon() {
                    // This test isolates controller shutdown; viewer startup has its own lifecycle tests.
                }
            };
            final var command = new BestieServeCommand(
                    new BestieServeCommand.Conf(100),
                    controller,
                    owner,
                    viewer,
                    new BestieProductProfile(root, root.resolve("base.json"), h.root, h.root.resolve("overlay.json")),
                    h.journal,
                    h.clock);
            try (final var executor = Executors.newSingleThreadExecutor()) {
                try {
                    final var started = new CountDownLatch(1);
                    final var future = executor.submit(() -> {
                        started.countDown();
                        command.run();
                    });
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                    // Closing also works before the first iteration has started.
                    command.close();
                    try {
                        future.get(10, TimeUnit.SECONDS);
                    } catch (final ExecutionException failure) {
                        assertInstanceOf(IllegalStateException.class, failure.getCause());
                    }
                    assertThrows(IllegalStateException.class, command::run);
                    assertThrows(IllegalStateException.class, controller::tick);
                    assertEquals(
                            RunStatus.CANCELLED, h.coordinator.task(run.id()).status());
                    assertNull(h.ledger.state(run.id()));
                } finally {
                    command.close();
                }
            }
        }
    }

    @Test
    void managementUsesCoordinatorReceiptsAndExactGenerationsWithoutStartingWorkers() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var owner = new BestieManagement.Owner("authenticated-owner");
            final var run = h.coordinator.runNow(owner.id(), "ui-admit", "audit", "task-v1", Map.of());
            final var page = new BestieCoordinatorPages(h.coordinator, h.mapper).runs();
            final var view = page.read(owner, run.id()).toCompletableFuture().join();
            assertEquals("0", view.rows().getFirst().revision());
            assertTrue(view.rows().getFirst().actions().contains(BestieManagement.Action.CANCEL));
            final var cancel = new BestieManagement.Command(
                    "runs",
                    BestieManagement.Action.CANCEL,
                    run.id(),
                    view.revision(),
                    "0",
                    "ui-cancel",
                    false,
                    Map.of());
            page.mutate(owner, cancel).toCompletableFuture().join();
            page.mutate(owner, cancel).toCompletableFuture().join();
            assertEquals(RunStatus.CANCELLED, h.coordinator.task(run.id()).status());
            assertTrue(page.read(owner, run.id())
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .actions()
                    .isEmpty());
            assertFalse(Files.exists(h.root.resolve("control")));
            final var before = h.journal.snapshot().revision();
            final var recovery = page.mutate(
                            owner,
                            new BestieManagement.Command(
                                    "runs",
                                    BestieManagement.Action.RECONCILE,
                                    run.id(),
                                    view.revision(),
                                    "0",
                                    "ui-reconcile",
                                    true,
                                    Map.of()))
                    .toCompletableFuture()
                    .join();
            assertEquals("unknown", recovery.status());
            assertTrue(recovery.message().contains("Check this run and generation again"));
            assertFalse(recovery.data().containsKey("blockedBy"));
            assertEquals(before, h.journal.snapshot().revision());
        }
    }

    @Test
    void explicitControllerCommandAdmitsIdempotentlyWithoutStartingExecutionAndRequiresTickConsent() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            try (final var controller = new BestieController(
                    h.coordinator,
                    new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD),
                    8)) {
                final var owner = new BestieManagement.Owner("authenticated-owner");
                final var run = new BestieControllerCommand(
                        new BestieControllerCommand.Conf(
                                BestieControllerCommand.Operation.run,
                                "audit",
                                "task-v1",
                                "explicit-run",
                                -1,
                                null,
                                false),
                        h.coordinator,
                        controller,
                        owner,
                        h.mapper,
                        streams.stdout());
                run.run();
                run.run();
                assertEquals(1, h.coordinator.list().size());
                assertEquals(RunStatus.QUEUED, h.coordinator.list().getFirst().status());
                assertFalse(Files.exists(h.root.resolve("control")));
                final var denied = new BestieControllerCommand(
                        new BestieControllerCommand.Conf(
                                BestieControllerCommand.Operation.tick, null, null, null, -1, null, false),
                        h.coordinator,
                        controller,
                        owner,
                        h.mapper,
                        streams.stdout());
                assertThrows(IllegalArgumentException.class, denied::run);
                assertFalse(Files.exists(h.root.resolve("control")));
                final var admitted = h.coordinator.list().getFirst();
                new BestieControllerCommand(
                                new BestieControllerCommand.Conf(
                                        BestieControllerCommand.Operation.cancel,
                                        admitted.id(),
                                        null,
                                        "explicit-cancel",
                                        admitted.generation(),
                                        null,
                                        false),
                                h.coordinator,
                                controller,
                                owner,
                                h.mapper,
                                streams.stdout())
                        .run();
                assertEquals(
                        RunStatus.CANCELLED, h.coordinator.task(admitted.id()).status());
                new BestieControllerCommand(
                                new BestieControllerCommand.Conf(
                                        BestieControllerCommand.Operation.tick, null, null, null, -1, null, true),
                                h.coordinator,
                                controller,
                                owner,
                                h.mapper,
                                streams.stdout())
                        .run();
                assertEquals(1, inbox.list(owner.id(), true, false).size());
                assertNull(h.ledger.state(admitted.id()));
            }
        }
    }

    @Test
    void boundedControllerDeliveryDoesNotStarveRunsBeyondTheFirstPage() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var expected = new HashSet<String>();
            for (int i = 0; i < 3; i++) {
                final var run = h.coordinator.runNow("cli", "page-" + i, "audit", "task-v1", Map.of());
                h.coordinator.cancel("cli", "cancel-page-" + i, run.id(), 0);
                expected.add(run.id());
            }
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            try (final var controller = new BestieController(h.coordinator, delivery, 1)) {
                final var delivered = new HashSet<String>();
                for (int i = 0; i < 3; i++) {
                    final var iteration = controller.tick();
                    assertEquals(1, iteration.deliveries().size());
                    assertEquals(
                            BestieRunDelivery.Status.DELIVERED,
                            iteration.deliveries().values().iterator().next().status());
                    delivered.addAll(iteration.deliveries().keySet());
                }
                assertEquals(expected, delivered);
                assertEquals(3, inbox.list("owner", true, false).size());
                assertEquals(
                        BestieRunDelivery.Status.UNCHANGED,
                        controller
                                .tick()
                                .deliveries()
                                .values()
                                .iterator()
                                .next()
                                .status());
                expected.forEach(run -> assertNull(h.ledger.state(run)));
                final var expiry = expected.stream()
                        .map(run -> Instant.ofEpochMilli(
                                inbox.get("owner", delivery.inboxId(run)).expiresAt()))
                        .min(Instant::compareTo)
                        .orElseThrow();
                final var revision = h.journal.snapshot().revision();
                assertEquals(
                        expiry,
                        controller.daemonTick(h.clock.instant(), true, false),
                        "Settled candidates do not consume the fresh attempt budget");
                assertEquals(revision, h.journal.snapshot().revision(), "Settled delivery sweep is read-only");
                final var pending = h.coordinator.runNow("cli", "batch-new", "audit", "task-v1", Map.of());
                h.coordinator.cancel("cli", "cancel-batch-new", pending.id(), 0);
                final var existing = expected.stream().sorted().toList();
                final var outcomes = delivery.deliverBatch(
                        List.of(existing.getFirst(), pending.id(), existing.getLast()), ignored -> {});
                assertEquals(
                        BestieRunDelivery.Status.UNCHANGED,
                        outcomes.get(existing.getFirst()).status());
                assertEquals(
                        BestieRunDelivery.Status.DELIVERED,
                        outcomes.get(pending.id()).status());
                assertEquals(
                        BestieRunDelivery.Status.UNCHANGED,
                        outcomes.get(existing.getLast()).status());

                h.clock.advance(Duration.ofDays(8).toSeconds());
                final var expired = delivery.deliverBatch(existing, ignored -> {});
                assertTrue(expired.values().stream()
                        .allMatch(result -> result.status() == BestieRunDelivery.Status.SUPPRESSED));
                final var expiredRevision = h.journal.snapshot().revision();
                final var revoked = delivery.deliverBatch(existing, ignored -> {});
                assertTrue(revoked.values().stream().allMatch(result -> "revoked".equals(result.failureCode())));
                assertEquals(expiredRevision, h.journal.snapshot().revision(), "Excluded receipts cannot be recreated");
            }
        }
    }

    @Test
    void daemonDeliveryBoundsFreshAttemptsAndResumesAtTheNextCandidate() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            for (int i = 0; i < 3; i++) {
                final var run = h.coordinator.runNow("cli", "daemon-page-" + i, "audit", "task-v1", Map.of());
                h.coordinator.cancel("cli", "cancel-daemon-page-" + i, run.id(), 0);
            }
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            try (final var controller = new BestieController(h.coordinator, delivery, 1)) {
                for (int i = 1; i <= 3; i++) {
                    assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), i == 1, false));
                    assertEquals(i, inbox.list("owner", true, false).size());
                }
                assertTrue(
                        controller.daemonTick(h.clock.instant(), false, false).isAfter(h.clock.instant()),
                        "Settled sweep can sleep again");
            }
        }
    }

    @Test
    void daemonRotatesFailedDeliveryRetriesWithoutRecheckingSettledRuns() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var accept = new AtomicBoolean(true);
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> accept.get()), Duration.ofDays(7));
            final var events = new TestBestieEmitter();
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, events);
            final var pending = new ArrayList<String>();
            for (int i = 0; i < 6; i++) {
                final var run = h.coordinator.runNow("cli", "retry-page-" + i, "audit", "task-v1", Map.of());
                h.coordinator.cancel("cli", "cancel-retry-page-" + i, run.id(), 0);
                if (i < 4) {
                    assertEquals(
                            BestieRunDelivery.Status.DELIVERED,
                            delivery.deliver(run.id()).status());
                } else {
                    pending.add(run.id());
                }
            }
            pending.sort(String::compareTo);
            accept.set(false);
            try (final var controller = new BestieController(h.coordinator, delivery, 1)) {
                assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), true, false));
                assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), false, false));
                final var revision = h.journal.snapshot().revision();
                for (int i = 0; i < 4; i++) {
                    final var before = events.events().size();
                    assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), false, false));
                    assertEquals(
                            List.of(new DeliveryObserved(
                                    BestieEvents.id(pending.get(i % pending.size())), BestieRunDelivery.Status.FAILED)),
                            events.events().subList(before, events.events().size()));
                }
                assertEquals(revision, h.journal.snapshot().revision());

                accept.set(true);
                assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), false, false));
                assertEquals(5, inbox.list("owner", false, false).size());
                assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), false, false));
                assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), false, false));
                final var receipts = inbox.list("owner", false, false);
                assertEquals(6, receipts.size());
                assertEquals(
                        Instant.ofEpochMilli(receipts.stream()
                                .mapToLong(InboxService.View::expiresAt)
                                .min()
                                .orElseThrow()),
                        controller.daemonTick(h.clock.instant(), false, false));
                pending.forEach(id -> assertNull(h.ledger.state(id)));
            }
        }
    }

    @Test
    void controllerJoinsChildExecutionAndInboxAndRecoversLostDeliveryResponsesWithoutReplay() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            final var controller = new BestieController(h.coordinator, delivery, 2);
            assertFalse(Files.exists(h.root.resolve("control")));
            final var run = h.coordinator.runNow("cli", "joined", "audit", "task-v1", Map.of());
            controller.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            final var completed = controller.tick();
            final var observed = h.coordinator.task(run.id());
            assertEquals(RunStatus.SUCCEEDED, observed.status(), () -> "Controller result: " + observed);
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED,
                    completed.deliveries().get(run.id()).status());
            final var usage = h.ledger.state(run.id());
            final var item = inbox.get("owner", delivery.inboxId(run.id()));
            assertTrue(item.unread());
            inbox.acknowledge(
                    "joined-ack", h.journal.snapshot().revision(), "owner", item.id(), item.contentRevision());
            controller.close();
            try (final var restarted = new BestieController(
                    h.service(),
                    new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD),
                    2)) {
                assertEquals(
                        BestieRunDelivery.Status.UNCHANGED,
                        restarted.tick().deliveries().get(run.id()).status());
                assertEquals(usage, h.ledger.state(run.id()));
                assertFalse(inbox.get("owner", item.id()).unread());
                assertEquals(1, inbox.list("owner", false, false).size());
            }
            assertThrows(IllegalStateException.class, controller::tick);
        }
    }

    @Test
    void controllerMaintenanceFailureDoesNotPreventOrReplayDispatch() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var failed = new AtomicBoolean(true);
            try (final var controller = new BestieController(
                    h.coordinator,
                    new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD),
                    1,
                    () -> new BestieController.LearningObservation("not-configured", 0, 0),
                    () -> {
                        if (failed.get()) {
                            throw new IllegalStateException("Required durable storage unavailable");
                        }
                    })) {
                final var run = h.coordinator.runNow("cli", "maintenance-failed", "audit", "task-v1", Map.of());
                controller.tick();
                assertEquals(1, h.ledger.state(run.id()).invocations());
                failed.set(false);
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                controller.tick();
                assertEquals(RunStatus.SUCCEEDED, h.coordinator.task(run.id()).status());
                assertEquals(1, h.ledger.state(run.id()).invocations());
            }
        }
    }

    @Test
    void controllerDeliveryFailureRetainsCompletedExecutionAndSettledUsage() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var reject = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> false), Duration.ofDays(7));
            try (final var controller = new BestieController(
                    h.coordinator,
                    new BestieRunDelivery(h.journal, h.mapper, reject, h.clock, TestBestieEmitter.DISCARD),
                    1)) {
                final var run = h.coordinator.runNow("cli", "delivery-failed", "audit", "task-v1", Map.of());
                controller.tick();
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                assertEquals(
                        BestieRunDelivery.Status.FAILED,
                        controller.tick().deliveries().get(run.id()).status());
                final var usage = h.ledger.state(run.id());
                assertEquals(RunStatus.SUCCEEDED, h.coordinator.task(run.id()).status());
                assertEquals(
                        BestieRunDelivery.Status.FAILED,
                        controller.tick().deliveries().get(run.id()).status());
                assertEquals(usage, h.ledger.state(run.id()));
                assertEquals(1, usage.invocations());
            }
        }
    }

    @Test
    void inspectionAndAdmissionAreModelFreeRevisionSafeDurableAndCallerScoped() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            assertEquals(0, h.coordinator.snapshot().revision());
            assertFalse(Files.exists(h.root.resolve("control")));
            final var first = h.coordinator.runNow("cli", "same", "audit", "task-v1", Map.of());
            assertEquals(RunStatus.QUEUED, first.status());
            assertNull(h.ledger.state(first.id()));
            assertFalse(Files.exists(h.root.resolve("control")));
            assertEquals(first, h.coordinator.runNow("cli", "same", "audit", "task-v1", Map.of()));
            assertNotEquals(
                    first.id(),
                    h.coordinator
                            .runNow("web", "same", "audit", "task-v1", Map.of())
                            .id());
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.runNow("cli", "new", "audit", "old", Map.of()))
                            .code());
            assertEquals(
                    "invalid-definition",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.runNow("cli", "same", "audit", "old", Map.of()))
                            .code());
            assertFalse(h.mapper.toString(h.coordinator.snapshot()).contains("PRIVATE-PINNED-PROMPT"));
            try (final var other = h.service()) {
                assertEquals(h.coordinator.snapshot().runs(), other.snapshot().runs());
            }
            final var cancelled = h.coordinator.cancel("cli", "cancel", first.id(), 0);
            assertEquals(RunStatus.CANCELLED, cancelled.status());
            assertFalse(cancelled.claimsHeld());
            assertEquals(cancelled, h.coordinator.cancel("cli", "cancel", first.id(), 0));
        }
    }

    @Test
    void concurrentAdmissionsCommitOneIntentAndOneImmutablePin() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete");
                final var second = h.service();
                final var executor = Executors.newFixedThreadPool(2)) {
            final var left = executor.submit(() -> h.coordinator.runNow("cli", "one", "audit", "task-v1", Map.of()));
            final var right = executor.submit(() -> second.runNow("cli", "one", "audit", "task-v1", Map.of()));
            assertEquals(
                    left.get(10, TimeUnit.SECONDS).id(),
                    right.get(10, TimeUnit.SECONDS).id());
            assertEquals(1, h.coordinator.list().size());
        }
    }

    @Test
    void concurrentDuplicateResumeReturnsTheCommittedReceiptWithoutAnotherInvocation() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "waiting");
                final var second = h.service();
                final var executor = Executors.newFixedThreadPool(2)) {
            final var run = h.coordinator.runNow("cli", "waiting", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(RunStatus.WAITING, h.coordinator.task(run.id()).status());
            // Both frontends must finish their optimistic read before either can commit.
            h.clock.advance(121);
            h.authorizationBarrier.set(new CountDownLatch(2));
            final var left = executor.submit(() -> h.coordinator.resume("cli", "same-resume", run.id(), 1));
            final var right = executor.submit(() -> second.resume("cli", "same-resume", run.id(), 1));
            assertEquals(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
            assertEquals(RunStatus.QUEUED, h.coordinator.task(run.id()).status());
            assertEquals(1, h.ledger.state(run.id()).invocations());
        }
    }

    @Test
    @SuppressWarnings("try") // Publishing the fence requires holding the cross-process guard.
    void drainWinsWhileResumeAuthorityValidationIsPaused() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "resume-fence-"), "waiting")) {
            final var run = h.coordinator.runNow("cli", "waiting", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(RunStatus.WAITING, h.coordinator.task(run.id()).status());
            final var entered = new CompletableFuture<Void>();
            h.clock.advance(121);
            final var release = new CompletableFuture<Void>();
            final var paused = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String taskId,
                        final TaskDefinition task,
                        final Map<String, TaskDefinition.Value> inputs) {
                    return h.authority.authorize(catalog, taskId, task, inputs);
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    entered.complete(null);
                    release.join();
                    h.authority.revalidate(spec);
                }
            };
            try (final var independent = new BestieCoordinator(
                            h.journal,
                            h.mapper,
                            h.clock,
                            h.definitions::get,
                            paused,
                            WorkerLauncher.create(
                                    h.root.resolve("control"), h.mapper, h.command, TestBestieEmitter.DISCARD),
                            new ResultSanitizer(
                                    new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                            2,
                            64,
                            null,
                            TestBestieEmitter.DISCARD);
                    final var executor = Executors.newSingleThreadExecutor()) {
                final var resume = executor.submit(() -> independent.resume("cli", "fenced-resume", run.id(), 1));
                try {
                    entered.get(5, TimeUnit.SECONDS);
                    try (final var exclusion = h.coordinator.serviceGate().exclusive()) {
                        h.coordinator.serviceGate().publish("drain-generation", true, "drain-request", false);
                    }
                } finally {
                    release.complete(null);
                }
                assertThrows(ExecutionException.class, () -> resume.get(5, TimeUnit.SECONDS));
                assertEquals(RunStatus.WAITING, h.coordinator.task(run.id()).status());
                assertEquals(1, h.ledger.state(run.id()).invocations());
            }
        }
    }

    @Test
    void unreferencedCheckpointsCannotBypassBoundsOrIdentityValidation() throws Exception {
        for (final var fixture : List.of("oversized-checkpoint", "invalid-checkpoint", "empty-checkpoint")) {
            final var home = Files.createTempDirectory(root, "harness-");
            // Keep one malformed completion over the actual worker codec and control socket.
            final var workers = fixture.equals("invalid-checkpoint") ? null : new CoordinatorReceiptWorker(home);
            try (final var h = new Harness(home, fixture, 2, false, 3, workers)) {
                h.clock.freeze();
                final var run = h.coordinator.runNow("cli", "checkpoint", "audit", "task-v1", Map.of());
                h.coordinator.tick();
                if (workers == null) {
                    h.workers.onExit().get(15, TimeUnit.SECONDS);
                } else {
                    final var attempt = workers.attempts().getFirst();
                    assertTrue(attempt.send(
                                    WorkerProtocol.Operation.REGISTER,
                                    h.journal.snapshot().revision(),
                                    null,
                                    null)
                            .allowed());
                    final var completion = new WorkerProtocol.Completion(
                            new TaskOutcome(
                                    TaskOutcome.Status.COMPLETED,
                                    "Unreferenced checkpoint",
                                    List.of(),
                                    List.of(),
                                    null,
                                    null,
                                    null),
                            Map.of("checkpoint", fixture.equals("oversized-checkpoint") ? "x".repeat(65537) : ""),
                            true,
                            true);
                    final var rejected = attempt.send(
                            WorkerProtocol.Operation.COMPLETE,
                            h.journal.snapshot().revision(),
                            completion,
                            null);
                    assertFalse(rejected.allowed(), fixture);
                    assertNull(rejected.leaseUntil(), fixture);
                    final var held = h.coordinator.task(run.id());
                    assertEquals(RunStatus.RECONCILIATION_REQUIRED, held.status(), fixture);
                    assertEquals("invalid-completion", held.reason(), fixture);
                    assertTrue(held.claimsHeld(), fixture);
                    assertNull(h.coordinator.outcome(run.id()), fixture);
                    h.coordinator.tick();
                    assertEquals(held, h.coordinator.task(run.id()), fixture);
                    attempt.qualifiedExit(1, true);
                }
                h.coordinator.tick();
                assertEquals(RunStatus.FAILED, h.coordinator.task(run.id()).status(), fixture);
                assertFalse(h.coordinator.task(run.id()).claimsHeld(), fixture);
                assertNull(h.coordinator.outcome(run.id()), fixture);
                h.coordinator.tick();
                assertEquals(1, h.ledger.state(run.id()).invocations(), fixture);
            }
        }
    }

    @Test
    void realFusionLaunchedWorkerAuthenticatesReservesAndCompletesWithoutAModel() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            final var run = h.coordinator.runNow("cli", "execute", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(
                    RunStatus.SUCCEEDED,
                    h.coordinator.task(run.id()).status(),
                    h.coordinator.snapshot().toString());
            assertFalse(h.coordinator.task(run.id()).claimsHeld());
            final var usage = h.ledger.state(run.id());
            assertEquals(1, usage.invocations());
            assertEquals(1, usage.toolCalls());
            assertEquals(1, usage.requests().size());
            assertEquals(
                    new RunBudgetLedger.Reservation(10, 5, true),
                    usage.requests().values().iterator().next());
            assertEquals(1, h.coordinator.task(run.id()).generation());
            h.coordinator.tick();
            assertEquals(usage, h.ledger.state(run.id()));
        }
    }

    @Test
    void workerPreflightRequiresPrivatePermissionsOnAnExistingControlDirectory() throws Exception {
        final var control = Files.createDirectory(
                root.toRealPath().resolve("control"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        // Make the negative control independent of the test runner's umask.
        Files.setPosixFilePermissions(control, PosixFilePermissions.fromString("rwxr-xr-x"));
        try (final var workers = WorkerLauncher.create(control, null, List.of("unused"), TestBestieEmitter.DISCARD)) {
            final var failure = assertThrows(IllegalStateException.class, () -> workers.start(request -> null));
            assertEquals(
                    "Control directory must be private and canonical",
                    failure.getCause().getMessage());
            assertFalse(Files.exists(control.resolve("worker.sock")));
        }
        Files.setPosixFilePermissions(control, PosixFilePermissions.fromString("rwx------"));
        try (final var workers = WorkerLauncher.create(control, null, List.of("unused"), TestBestieEmitter.DISCARD)) {
            workers.start(request -> null);
            workers.verifyOwnership();
            assertTrue(Files.exists(control.resolve("worker.sock")));
        }
    }

    @Test
    void waitingReleasesCapacityOnlyAfterCleanupAndTrackedExitWhileWorkspaceClaimsRemainHeld() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "waiting-capacity", 1);
                final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            Files.createDirectories(
                    h.root.resolve("control"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            assertEquals(
                    PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(h.root.resolve("control")));
            server.bind(UnixDomainSocketAddress.of(h.root.resolve("control/capacity-barrier")));
            final var catalog = h.definitions.get();
            final var task = catalog.tasks().get("audit").definition();
            final var independentTask = h.mapper.fromString(
                    TaskDefinition.class,
                    h.mapper.toString(task).replace("\"project\":\"project\"", "\"project\":\"independent\""));
            assertEquals("independent", independentTask.project());
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of(
                            "audit",
                            catalog.tasks().get("audit"),
                            "independent",
                            new CoordinatorModels.Task("task-v1", independentTask)),
                    Map.of()));
            final var first = h.coordinator.runNow("cli", "first", "audit", "task-v1", Map.of());
            h.clock.advance(1);
            final var independent = h.coordinator.runNow("cli", "independent", "independent", "task-v1", Map.of());
            h.clock.advance(1);
            final var conflict = h.coordinator.runNow("cli", "conflict", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            try (final var barrier = capacityWorker(server)) {
                try {
                    assertEquals(1, capacityStage(barrier));
                    final var running = new CoordinatorRecords(h.journal, h.mapper)
                            .read()
                            .state()
                            .runs()
                            .get(first.id());
                    final var exit = h.workers.onExit();
                    assertEquals(RunStatus.RUNNING, running.status());
                    assertTrue(running.claimsHeld());
                    assertFalse(exit.isDone());
                    assertFalse(h.coordinator.serviceGate().workerKnownClosed(running.attempt(), running.generation()));
                    try (final var resource = FileChannel.open(
                            h.root.resolve("control/capacity-resource-" + first.id()), StandardOpenOption.WRITE)) {
                        assertNull(resource.tryLock(), "The actual child still owns its fixture resource");
                        h.coordinator.tick();
                        final var queued = h.coordinator.task(independent.id());
                        assertEquals(RunStatus.QUEUED, queued.status());
                        assertEquals(0, queued.generation());
                        assertNull(h.ledger.state(independent.id()));
                        assertEquals(
                                RunStatus.QUEUED,
                                h.coordinator.task(conflict.id()).status());

                        barrier.write(ByteBuffer.wrap(new byte[] {1}));
                        assertEquals(2, capacityStage(barrier));
                        try (final var released = resource.tryLock()) {
                            assertNotNull(released, "Authenticated cleanup follows actual resource release");
                        }
                    }
                    assertFalse(
                            h.coordinator.serviceGate().workerKnownClosed(running.attempt(), running.generation()),
                            "The authenticated cleanup acknowledgment is not yet a joined exit receipt");
                    assertNull(h.coordinator.serviceGate().workerExitCode(running.attempt(), running.generation()));
                    assertFalse(exit.isDone(), "Cleanup alone is not tracked process exit");
                    h.coordinator.tick();
                    assertEquals(
                            RunStatus.FINISHING, h.coordinator.task(first.id()).status());
                    final var queued = h.coordinator.task(independent.id());
                    assertEquals(RunStatus.QUEUED, queued.status());
                    assertEquals(0, queued.generation());
                    assertNull(h.ledger.state(independent.id()));
                    assertEquals(
                            RunStatus.QUEUED, h.coordinator.task(conflict.id()).status());
                    barrier.write(ByteBuffer.wrap(new byte[] {1}));
                    exit.get(15, TimeUnit.SECONDS);
                    h.coordinator.tick();
                    assertEquals(
                            0, h.coordinator.serviceGate().workerExitCode(running.attempt(), running.generation()));
                    assertTrue(
                            h.coordinator.serviceGate().workerEffectsResolved(running.attempt(), running.generation()));
                    final var waiting = h.coordinator.task(first.id());
                    assertEquals(RunStatus.WAITING, waiting.status());
                    assertTrue(waiting.claimsHeld());
                    try (final var next = capacityWorker(server)) {
                        try {
                            assertEquals(1, capacityStage(next));
                            assertEquals(
                                    RunStatus.RUNNING,
                                    h.coordinator.task(independent.id()).status());
                            assertEquals(1, h.ledger.state(independent.id()).invocations());
                            final var blocked = h.coordinator.task(conflict.id());
                            assertEquals(RunStatus.QUEUED, blocked.status());
                            assertEquals(0, blocked.generation());
                            assertNull(h.ledger.state(conflict.id()));
                            next.write(ByteBuffer.wrap(new byte[] {1}));
                            assertEquals(2, capacityStage(next));
                            final var nextExit = h.workers.onExit();
                            next.write(ByteBuffer.wrap(new byte[] {1}));
                            nextExit.get(15, TimeUnit.SECONDS);
                            h.coordinator.tick();
                            assertEquals(
                                    RunStatus.WAITING,
                                    h.coordinator.task(independent.id()).status());
                            assertEquals(
                                    RunStatus.QUEUED,
                                    h.coordinator.task(conflict.id()).status());
                            assertTrue(h.coordinator.task(first.id()).claimsHeld());
                        } finally {
                            next.shutdownOutput(); // EOF releases either child barrier even on assertion failure.
                        }
                    }
                } finally {
                    barrier.shutdownOutput();
                }
            }
        }
    }

    private SocketChannel capacityWorker(final ServerSocketChannel server) throws Exception {
        server.configureBlocking(false);
        try (final var selector = Selector.open()) {
            server.register(selector, SelectionKey.OP_ACCEPT);
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (true) {
                final var worker = server.accept();
                if (worker != null) {
                    return worker;
                }
                assertTrue(System.nanoTime() < deadline, "Capacity worker did not connect");
                selector.select(100);
                selector.selectedKeys().clear();
            }
        }
    }

    private int capacityStage(final SocketChannel worker) throws Exception {
        worker.configureBlocking(false);
        try (final var selector = Selector.open()) {
            worker.register(selector, SelectionKey.OP_READ);
            final var value = ByteBuffer.allocate(1);
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (value.hasRemaining()) {
                assertTrue(worker.read(value) >= 0, "Capacity worker exited before its barrier");
                if (value.hasRemaining()) {
                    assertTrue(System.nanoTime() < deadline, "Capacity worker did not reach its barrier");
                    selector.select(100);
                    selector.selectedKeys().clear();
                }
            }
            return value.get(0);
        } finally {
            worker.configureBlocking(true);
        }
    }

    @Test
    void waitingExitsRetainsClaimsAndUsesFreshProcessOriginalPinsAndCumulativeBudget() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "waiting")) {
            final var first = h.coordinator.runNow("cli", "first", "audit", "task-v1", Map.of());
            h.clock.advance(1);
            final var conflict = h.coordinator.runNow("cli", "second", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(
                    RunStatus.WAITING,
                    h.coordinator.task(first.id()).status(),
                    h.coordinator.snapshot().toString());
            assertTrue(h.coordinator.task(first.id()).claimsHeld());
            assertEquals(RunStatus.QUEUED, h.coordinator.task(conflict.id()).status());
            h.coordinator.cancel("cli", "cancel-second", conflict.id(), 0);
            h.clock.freeze();
            final var waiting = h.coordinator.task(first.id());
            final var usage = h.ledger.state(first.id());
            final var journal = h.journal.snapshot();
            assertEquals(
                    "not-ready",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.resume("cli", "resume", first.id(), waiting.generation()))
                            .code());
            assertEquals(waiting, h.coordinator.task(first.id()));
            assertEquals(journal, h.journal.snapshot());
            h.coordinator.tick();
            assertEquals(waiting, h.coordinator.task(first.id()));
            assertEquals(usage, h.ledger.state(first.id()));
            // A catalog edit must not replace the admitted prompt or its task revision.
            h.definitions.set(new CoordinatorModels.Catalog("config-v2", Map.of(), Map.of()));
            h.clock.advance(121);
            final var resumed = h.coordinator.resume("cli", "resume", first.id(), waiting.generation());
            assertEquals(RunStatus.QUEUED, resumed.status());
            assertEquals(waiting.generation(), resumed.generation());
            assertEquals(usage, h.ledger.state(first.id()));
            assertEquals(resumed, h.coordinator.resume("cli", "resume", first.id(), waiting.generation()));
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(
                    RunStatus.SUCCEEDED,
                    h.coordinator.task(first.id()).status(),
                    h.coordinator.snapshot().toString());
            assertEquals("task-v1", h.coordinator.task(first.id()).taskRevision());
            assertEquals(2, h.coordinator.task(first.id()).generation());
            assertEquals(2, h.ledger.state(first.id()).requests().size());
            assertEquals(2, h.ledger.state(first.id()).invocations());
            assertEquals(
                    h.coordinator.task(first.id()),
                    h.coordinator.resume("cli", "resume", first.id(), waiting.generation()));
            assertEquals(
                    "invalid-definition",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.resume("cli", "resume", first.id(), 2))
                            .code());
            h.coordinator.tick();
            assertEquals(2, h.ledger.state(first.id()).invocations());
        }
    }

    @Test
    void exhaustedWaitingOutcomeFailsAfterExitAndRetainsItsCheckpoint() throws Exception {
        try (final var h = new Harness(root, "waiting", 2, false, 1)) {
            final var admitted = h.coordinator.runNow("owner", "final-slot", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            final var finishing = h.coordinator.task(admitted.id());
            assertEquals(RunStatus.FINISHING, finishing.status());
            assertEquals("invocation-limit-exhausted", finishing.reason());
            assertTrue(finishing.claimsHeld());

            h.coordinator.tick();
            final var failed = h.coordinator.task(admitted.id());
            assertEquals(RunStatus.FAILED, failed.status());
            assertEquals(finishing.reason(), failed.reason());
            assertFalse(failed.claimsHeld());
            assertNull(failed.nextEligible());
            final var outcome = h.coordinator.outcome(admitted.id());
            assertEquals(TaskOutcome.Status.WAITING, outcome.status());
            assertNotNull(outcome.checkpoint());
            assertEquals(1, h.ledger.state(admitted.id()).invocations());
        }
    }

    @Test
    void waitingResumeCannotRenewOriginalAbsoluteLifetime() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "waiting")) {
            final var run = h.coordinator.runNow("cli", "waiting", "audit", "task-v1", Map.of());
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var originalSpec = records.read().state().runs().get(run.id()).spec();
            final var expiresAt = Instant.parse(originalSpec.budget().expiresAt());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            final var waiting = h.coordinator.task(run.id());
            assertEquals(RunStatus.WAITING, waiting.status());
            assertTrue(waiting.claimsHeld());
            final var usage = h.ledger.state(run.id());
            assertEquals(1, usage.invocations());
            assertEquals(1, usage.requests().size());
            final var journal = h.journal.snapshot();
            h.clock.freeze();
            final var remaining = Duration.between(h.clock.instant(), expiresAt);
            assertFalse(remaining.isNegative());
            h.clock.advance(remaining.toSeconds() + (remaining.getNano() == 0 ? 0 : 1));
            assertFalse(h.clock.instant().isBefore(expiresAt));
            assertFalse(h.clock.instant().isBefore(Instant.parse(waiting.nextEligible())));
            // Do not tick: refusal must enforce the original deadline while still WAITING.
            assertEquals(
                    "expired",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.resume("cli", "expired-resume", run.id(), waiting.generation()))
                            .code());
            assertEquals(waiting, h.coordinator.task(run.id()));
            assertEquals(usage, h.ledger.state(run.id()));
            final var afterDenial = h.journal.snapshot();
            assertEquals(journal.revision() + 1, afterDenial.revision());
            assertEquals(
                    journal.entries(),
                    afterDenial.entries().subList(0, journal.entries().size()));
            assertEquals("run-budget-denial", afterDenial.entries().getLast().kind());
            final var receipts =
                    new BudgetDenialHistory(h.journal, h.mapper).recent().receipts();
            assertEquals(1, receipts.size());
            assertEquals(run.id(), receipts.getFirst().runId());
            assertEquals("run-lifetime-expired", receipts.getFirst().limit());
            assertEquals(h.clock.instant().toString(), receipts.getFirst().observedAt());
            final var unchangedSpec =
                    records.read().state().runs().get(run.id()).spec();
            assertEquals(originalSpec, unchangedSpec);
            assertEquals(
                    originalSpec.budget().expiresAt(), unchangedSpec.budget().expiresAt());
            h.coordinator.tick();
            final var failed = h.coordinator.task(run.id());
            assertEquals(RunStatus.FAILED, failed.status());
            assertEquals("run-lifetime-expired", failed.reason());
            assertFalse(failed.claimsHeld());
        }
    }

    @Test
    void cancellingWaitingPreventsContinuationAndReleasesClaimsWithoutRenewingPinsOrBudget() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "waiting")) {
            final var run = h.coordinator.runNow("cli", "waiting", "audit", "task-v1", Map.of());
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var originalSpec = records.read().state().runs().get(run.id()).spec();
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            final var waiting = h.coordinator.task(run.id());
            assertEquals(RunStatus.WAITING, waiting.status());
            assertTrue(waiting.claimsHeld());
            final var usage = h.ledger.state(run.id());
            assertEquals(1, usage.invocations());
            assertEquals(1, usage.requests().size());
            final var cancelled = h.coordinator.cancel("cli", "cancel-waiting", run.id(), waiting.generation());
            assertEquals(RunStatus.CANCELLED, cancelled.status());
            assertFalse(cancelled.claimsHeld());
            assertEquals(waiting.generation(), cancelled.generation());
            h.clock.freeze();
            h.clock.advance(121);
            assertFalse(h.clock.instant().isBefore(Instant.parse(waiting.nextEligible())));
            final var journal = h.journal.snapshot();
            assertEquals(
                    "not-ready",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.resume(
                                            "cli", "resume-after-cancel", run.id(), cancelled.generation()))
                            .code());
            assertEquals(journal, h.journal.snapshot());
            h.coordinator.tick();
            assertEquals(cancelled, h.coordinator.task(run.id()));
            assertEquals(usage, h.ledger.state(run.id()));
            final var unchangedSpec =
                    records.read().state().runs().get(run.id()).spec();
            assertEquals(originalSpec, unchangedSpec);
            assertEquals(
                    originalSpec.budget().expiresAt(), unchangedSpec.budget().expiresAt());
        }
    }

    @Test
    void daemonPeriodicallyRechecksHeldManualClaimsWithoutRunningMaintenance() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "crash", 1)) {
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            final var housekeeping = new AtomicInteger();
            final var maintenanceCompleted = new Semaphore(0);
            final var learning = new AtomicInteger();
            try (final var controller = new BestieController(
                    h.coordinator,
                    delivery,
                    128,
                    () -> {
                        learning.incrementAndGet();
                        return new BestieController.LearningObservation("not-configured", 0, 0);
                    },
                    housekeeping::incrementAndGet)) {
                controller.startServing(maintenanceCompleted::release);
                final var held = h.coordinator.runNow("cli", "held", "audit", "task-v1", Map.of());
                assertEquals(Instant.MIN, controller.daemonTick(h.clock.instant(), true, false));
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                h.clock.freeze();
                assertTrue(maintenanceCompleted.tryAcquire(15, TimeUnit.SECONDS), "Initial maintenance did not finish");
                controller.daemonTick(h.clock.instant(), false, false);
                assertEquals(
                        RunStatus.RECONCILIATION_REQUIRED,
                        h.coordinator.task(held.id()).status());
                h.clock.advance(60);
                final var queued = h.coordinator.runNow("cli", "blocked", "audit", "task-v1", Map.of());
                final var expiry = Instant.parse(queued.expiresAt());
                final var firstCheck = h.clock.instant();
                final var firstWake = controller.daemonTick(firstCheck, true, false);
                assertTrue(firstWake.isAfter(firstCheck) && firstWake.isBefore(expiry));
                // Consume maintenance triggered by the enqueue before testing change-free wakes.
                assertTrue(maintenanceCompleted.tryAcquire(15, TimeUnit.SECONDS), "Enqueue maintenance did not finish");
                controller.daemonTick(h.clock.instant(), false, false);
                final var before = h.journal.snapshot();
                final var maintenanceCalls = housekeeping.get();
                final var learningCalls = learning.get();
                h.clock.advance(60);
                final var secondCheck = h.clock.instant();
                final var secondWake = controller.daemonTick(secondCheck, false, true);
                assertTrue(secondWake.isAfter(secondCheck) && secondWake.isBefore(expiry));
                assertEquals(before, h.journal.snapshot());
                assertEquals(maintenanceCalls, housekeeping.get());
                assertEquals(learningCalls, learning.get());
                h.clock.advance(Duration.between(h.clock.instant(), expiry).toSeconds() + 1);
                controller.daemonTick(h.clock.instant(), false, false);
                assertEquals(RunStatus.FAILED, h.coordinator.task(queued.id()).status());
                assertTrue(h.coordinator.task(held.id()).claimsHeld());
                assertEquals(maintenanceCalls, housekeeping.get());
            }
        }
    }

    @Test
    void abruptWorkerExitAndRestartNeverReleaseClaimsOrReplayPaidWork() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "crash")) {
            final var run = h.coordinator.runNow("cli", "crash", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(
                    RunStatus.RECONCILIATION_REQUIRED,
                    h.coordinator.task(run.id()).status());
            assertTrue(h.coordinator.task(run.id()).claimsHeld());
            h.coordinator.close();
            try (final var restarted = h.service()) {
                restarted.tick();
                assertTrue(restarted
                        .recoverFailedRun(run.id(), 1, false)
                        .blockers()
                        .contains("worker-termination-proof-unavailable"));
                assertEquals(
                        RunStatus.RECONCILIATION_REQUIRED,
                        restarted.task(run.id()).status());
                assertEquals(1, h.ledger.state(run.id()).invocations());
                assertEquals(
                        "not-ready",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> restarted.resume("cli", "resume", run.id(), 1))
                                .code());
            }
        }
    }

    @Test
    void provenNonStartReleasesGlobalSlotButDoesNotReleaseConflictingClaims() throws Exception {
        final var launches = new AtomicInteger();
        try (final var h = new Harness(root, "waiting-capacity", 1);
                final var coordinator = h.service(
                        WorkerLauncher.create(
                                root.resolve("control"),
                                h.mapper,
                                () -> launches.incrementAndGet() == 1
                                        ? List.of(root.resolve("missing-worker").toString())
                                        : List.of("/bin/sleep", "60"),
                                h.events),
                        1)) {
            final var catalog = h.definitions.get();
            final var independent = h.mapper.fromString(
                    TaskDefinition.class,
                    h.mapper
                            .toString(catalog.tasks().get("audit").definition())
                            .replace("\"project\":\"project\"", "\"project\":\"independent\""));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of(
                            "audit",
                            catalog.tasks().get("audit"),
                            "independent",
                            new CoordinatorModels.Task("task-v1", independent)),
                    Map.of()));
            final var first = coordinator.runNow("owner", "first", "audit", "task-v1", Map.of());
            coordinator.tick();
            assertEquals(
                    RunStatus.RECONCILIATION_REQUIRED,
                    coordinator.task(first.id()).status());
            assertTrue(coordinator.task(first.id()).claimsHeld());

            h.clock.advance(1);
            final var conflict = coordinator.runNow("owner", "conflict", "audit", "task-v1", Map.of());
            h.clock.advance(1);
            final var next = coordinator.runNow("owner", "next", "independent", "task-v1", Map.of());
            coordinator.tick();
            assertEquals(RunStatus.PREPARING, coordinator.task(next.id()).status());
            assertEquals(RunStatus.QUEUED, coordinator.task(conflict.id()).status());
            assertTrue(coordinator.task(first.id()).claimsHeld());
            assertEquals(2, launches.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"resolved", "unknown", "wrong-boot"})
    void restartProjectsOnlyQualifiedFinishingAndFreesDrainedCapacity(final String fixture) throws Exception {
        final var firstWorkers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "waiting-capacity", 1, false, 3, firstWorkers)) {
            h.clock.freeze();
            final var catalog = h.definitions.get();
            final var independent = h.mapper.fromString(
                    TaskDefinition.class,
                    h.mapper
                            .toString(catalog.tasks().get("audit").definition())
                            .replace("\"project\":\"project\"", "\"project\":\"independent\""));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of(
                            "audit",
                            catalog.tasks().get("audit"),
                            "independent",
                            new CoordinatorModels.Task("task-v1", independent)),
                    Map.of()));
            final var first = h.coordinator.runNow("owner", "first", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            final var worker = firstWorkers.attempts().getFirst();
            assertTrue(worker.send(
                            WorkerProtocol.Operation.REGISTER,
                            h.journal.snapshot().revision(),
                            null,
                            null)
                    .allowed());
            final var outcome = new TaskOutcome(
                    TaskOutcome.Status.COMPLETED, "Accepted outcome", List.of(), List.of(), null, null, null);
            assertTrue(worker.send(
                            WorkerProtocol.Operation.COMPLETE,
                            h.journal.snapshot().revision(),
                            new WorkerProtocol.Completion(outcome, Map.of(), true, true),
                            null)
                    .allowed());
            final var persisted = h.coordinator.outcome(first.id());
            final var charged = h.ledger.state(first.id());
            h.clock.advance(1);
            final var second = h.coordinator.runNow("owner", "second", "independent", "task-v1", Map.of());
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var run = records.read().state().runs().get(first.id());
            assertEquals(RunStatus.FINISHING, run.status());
            h.coordinator.close();
            recordProof(
                    h,
                    run,
                    fixture.equals("wrong-boot") ? "unrelated-boot" : run.boot(),
                    0,
                    !fixture.equals("unknown"));

            final var replacement = new CoordinatorReceiptWorker(root);
            try (final var restarted = h.service(replacement, 1)) {
                final var gate = restarted.serviceGate();
                final ServiceAdmissionGate.State fence;
                try (final var exclusion = gate.exclusive()) {
                    exclusion.verify();
                    fence = gate.publish(firstWorkers.boot(), true, "fixture-drain", false);
                }
                restarted.acquireServingOwnership();
                restarted.recoverOrphanedRuns();
                assertEquals(fence, gate.state());
                assertTrue(replacement.attempts().isEmpty());
                assertFalse(
                        gate.workerKnownClosed(run.attempt(), run.generation()), "Do not project a synthetic closure");
                final var projected = restarted.task(first.id());
                final var qualified = !fixture.equals("wrong-boot");
                assertEquals(qualified ? RunStatus.SUCCEEDED : RunStatus.FINISHING, projected.status());
                assertEquals(!qualified, projected.claimsHeld());
                if (fixture.equals("unknown")) {
                    assertEquals("effects-unconfirmed", projected.reason());
                }
                assertEquals(persisted, restarted.outcome(first.id()));
                try (final var exclusion = gate.exclusive()) {
                    exclusion.verify();
                    gate.publish(replacement.boot(), false, "", false);
                }
                restarted.tick();
                assertEquals(qualified ? 1 : 0, restarted.task(second.id()).generation());
                assertEquals(1, restarted.task(first.id()).generation());
                assertEquals(charged, h.ledger.state(first.id()));
                assertEquals(persisted, restarted.outcome(first.id()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fencedRecoveryOverActualControlSocketChecksAppliesAndRechecksLostReply(final boolean loseReply)
            throws Exception {
        final var firstWorkers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, firstWorkers)) {
            final var admitted = h.coordinator.runNow("owner", "orphan", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            final var gate = h.coordinator.serviceGate();
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                gate.publish(firstWorkers.boot(), true, "fixture-drain", false);
            }
            h.coordinator.drainService();
            h.coordinator.close();
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var run = records.read().state().runs().get(admitted.id());
            final var charged = h.ledger.state(run.id());
            final var replacement = new CoordinatorReceiptWorker(root);
            try (final var restarted = h.service(replacement);
                    final var client = h.service(new CoordinatorReceiptWorker(root));
                    final var socket = new ServiceControlServer(gate, () -> {}, () -> false)) {
                restarted.acquireServingOwnership();
                restarted.recoverOrphanedRuns(); // No proof yet: leave the orphan for the socket path.
                final var drop = new AtomicBoolean();
                socket.start(
                        replacement.boot(),
                        () -> {},
                        current -> {
                            throw new AssertionError("Not learning");
                        },
                        (expected, payload) -> {
                            final var result = restarted.localOwnerRecovery(expected, payload);
                            if (drop.getAndSet(false)) {
                                throw new IOException("Fixture dropped the reply after durable apply");
                            }
                            return result;
                        });
                final var fence = gate.state();
                assertTrue(fence.fenced());
                assertFalse(fence.closed());
                recordProof(h, run, run.boot(), 7, true);
                final var before = h.journal.snapshot();
                assertEquals(
                        "ready",
                        client.ownerRecovery(BestieCoordinator.RecoveryAction.CHECK, "owner", "check", run.id(), 1)
                                .status());
                assertEquals(
                        "stale-revision",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> client.ownerRecovery(
                                                BestieCoordinator.RecoveryAction.RELEASE,
                                                "owner",
                                                "stale",
                                                run.id(),
                                                2))
                                .code());
                assertEquals(before, h.journal.snapshot(), "Check and stale apply must not publish");

                drop.set(loseReply);
                final var apply =
                        client.ownerRecovery(BestieCoordinator.RecoveryAction.RELEASE, "owner", "apply", run.id(), 1);
                assertEquals(loseReply ? "unknown" : "released", apply.status());
                if (loseReply) {
                    assertEquals(List.of("owner-recovery-unavailable"), apply.blockers());
                    assertTrue(apply.guidance().getFirst().contains("check this generation again"));
                }
                assertEquals(
                        "released",
                        client.ownerRecovery(BestieCoordinator.RecoveryAction.CHECK, "owner", "recheck", run.id(), 1)
                                .status());
                assertEquals(RunStatus.FAILED, client.task(run.id()).status());
                assertFalse(client.task(run.id()).claimsHeld());
                assertEquals(
                        1,
                        records.read().state().receipts().values().stream()
                                .filter(receipt -> receipt.binding().startsWith("[\"failed-run-release-v1\""))
                                .count());
                assertEquals(charged, h.ledger.state(run.id()));
                assertEquals(fence, gate.state());
                assertTrue(replacement.attempts().isEmpty());
            }
        }
    }

    private void recordProof(
            final Harness h,
            final CoordinatorModels.Run run,
            final String boot,
            final int exit,
            final boolean resolved) {
        final var snapshot = h.journal.snapshot();
        final var launch = snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker")
                        && entry.entityId().equals(run.attempt()))
                .findFirst()
                .orElseThrow();
        // Crash-window fixture: trusted proof committed before the closure projection.
        final var proof = launch.sequence() + "\n" + launch.digests().getFirst() + "\n" + run.id() + "\n" + boot
                + "\nv2/" + "a".repeat(64) + "/" + exit + "/fixture/effects-" + (resolved ? "resolved" : "unknown");
        h.journal.commit(
                "service-worker-proof-" + launch.transactionId(),
                snapshot.revision(),
                "service-worker-proof",
                run.attempt(),
                proof.getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void recoverySocketReturnsAnExplicitBoundedSubsetOfClaimHolders() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "many-claims", 24, false, 3, workers);
                final var client = h.service(new CoordinatorReceiptWorker(root));
                final var socket = new ServiceControlServer(h.coordinator.serviceGate(), () -> {}, () -> false)) {
            h.clock.freeze();
            final var original = h.definitions.get();
            final var definition = original.tasks().get("audit");
            final var tasks = new LinkedHashMap<String, CoordinatorModels.Task>();
            for (int i = 0; i < 24; i++) {
                tasks.put("holder-" + i, definition);
            }
            tasks.put("queued", definition);
            h.definitions.set(new CoordinatorModels.Catalog(original.revision(), tasks, Map.of()));
            for (final var task : tasks.keySet()) {
                if (!"queued".equals(task)) {
                    h.coordinator.runNow("owner", task, task, "task-v1", Map.of());
                }
            }
            h.coordinator.tick();
            final var queued = h.coordinator.runNow("owner", "queued", "queued", "task-v1", Map.of());
            final var all =
                    h.coordinator.recoverFailedRun(queued.id(), 0, false).blockedBy();
            assertEquals(24, all.size());
            final var gate = h.coordinator.serviceGate();
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                gate.publish(workers.boot(), true, "fixture-drain", false);
            }
            socket.start(
                    workers.boot(),
                    () -> {},
                    current -> {
                        throw new AssertionError("Not learning");
                    },
                    h.coordinator::localOwnerRecovery);
            final var before = h.journal.snapshot();
            final var result =
                    client.ownerRecovery(BestieCoordinator.RecoveryAction.CHECK, "owner", "check", queued.id(), 0);
            assertEquals("blocked-by-claims", result.status());
            assertEquals(List.of("inspect-claim-holders", "claim-holders-truncated"), result.blockers());
            assertFalse(result.blockedBy().isEmpty());
            assertTrue(result.blockedBy().size() < all.size());
            assertEquals(all.subList(0, result.blockedBy().size()), result.blockedBy());
            assertEquals(before, h.journal.snapshot());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void daemonUsesPinnedRecoveryPolicyOnAnActiveScheduledExit(final boolean strict) throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, workers)) {
            h.clock.freeze();
            final var activation = h.clock.instant();
            final var anchor = activation.plusSeconds(60);
            final var recurring = h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"interval","anchor":"%s","interval":"PT5M"},
                     "action":{"type":"agent-task","task":"audit"}}
                    """.formatted(anchor));
            final var reminder =
                    h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                     "action":{"type":"reminder","text":"Unrelated scheduled work"}}
                    """.formatted(anchor.plusSeconds(300)));
            final var defaultTask = h.definitions.get().tasks().get("audit").definition();
            assertNull(defaultTask.recovery());
            final var json = h.mapper.toString(defaultTask);
            final var strictTask = h.mapper.fromString(
                    TaskDefinition.class,
                    "{\"recovery\":{\"onUnconfirmedEffects\":\"require-reconciliation\"}," + json.substring(1));
            final var automations = Map.of(
                    "audit-schedule", new CoordinatorModels.Automation("v1", activation.toString(), recurring),
                    "reminder", new CoordinatorModels.Automation("v1", activation.toString(), reminder));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of("audit", new CoordinatorModels.Task("task-v1", strict ? strictTask : defaultTask)),
                    automations));
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            try (final var controller = new BestieController(h.coordinator, delivery, 4)) {
                controller.startServing();
                controller.daemonTick(activation, true, false);
                h.clock.advance(60);
                controller.daemonTick(h.clock.instant(), false, false);
                final var first = workers.attempts().getFirst();
                assertTrue(h.coordinator.task(first.runId()).status().active());
                final var charged = h.ledger.state(first.runId());
                h.definitions.set(new CoordinatorModels.Catalog(
                        "config-v2",
                        Map.of("audit", new CoordinatorModels.Task("task-v2", strict ? defaultTask : strictTask)),
                        automations));
                first.qualifiedExit(7, false);
                h.clock.advance(300);
                controller.daemonTick(h.clock.instant(), true, false);
                final var failed = h.coordinator.task(first.runId());
                assertEquals(RunStatus.FAILED, failed.status());
                assertFalse(failed.claimsHeld());
                assertEquals("effects-unconfirmed", failed.reason());
                assertNull(h.coordinator.outcome(first.runId()));
                final var second = h.coordinator.list().stream()
                        .filter(run -> run.taskId().equals("audit") && !run.id().equals(first.runId()))
                        .findFirst()
                        .orElseThrow();
                assertEquals(RunStatus.PREPARING, second.status());
                assertTrue(h.coordinator.list().stream()
                        .anyMatch(run -> run.taskId().equals("reminder") && run.status() == RunStatus.SUCCEEDED));

                assertEquals(charged, h.ledger.state(first.runId()));
                assertEquals(
                        List.of(first.runId(), second.id()),
                        workers.attempts().stream()
                                .map(CoordinatorReceiptWorker.Attempt::runId)
                                .toList());
            }
        }
    }

    @Test
    void daemonKeepsIneligibleReusableOccurrencePendingWithoutBlockingLaterAutomation() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, workers)) {
            h.clock.freeze();
            final var activation = h.clock.instant();
            final var taskJson =
                    h.mapper.toString(h.definitions.get().tasks().get("audit").definition());
            final var reusable = h.mapper.fromString(
                    TaskDefinition.class, "{\"workspace\":{\"path\":\"/reused\"}," + taskJson.substring(1));
            final var task = new CoordinatorModels.Task("task-v1", reusable);
            final var scheduled =
                    h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                     "action":{"type":"agent-task","task":"audit"}}
                    """.formatted(activation.plusSeconds(60)));
            final var reminder =
                    h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                     "action":{"type":"reminder","text":"Unrelated scheduled work"}}
                    """.formatted(activation.plusSeconds(180)));
            final var automations = Map.of(
                    "audit-schedule", new CoordinatorModels.Automation("v1", activation.toString(), scheduled),
                    "reminder", new CoordinatorModels.Automation("v1", activation.toString(), reminder));
            final var projects = Map.<String, Supplier<Path>>of(reusable.project(), () -> root);
            final var privateProject = new TaskProjectMembership(projects, Map.of("audit", reusable.project()));
            final var initial =
                    new CoordinatorModels.Catalog("config-v1", Map.of("audit", task), automations, privateProject);
            h.definitions.set(initial);
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            try (final var controller = new BestieController(h.coordinator, delivery, 4)) {
                controller.startServing();
                controller.daemonTick(activation, true, false);
                h.definitions.set(new CoordinatorModels.Catalog(
                        "config-v2",
                        Map.of("audit", task, "other", task),
                        automations,
                        new TaskProjectMembership(
                                projects, Map.of("audit", reusable.project(), "other", reusable.project()))));
                h.clock.advance(60);
                controller.daemonTick(h.clock.instant(), true, false);
                final var blocked = h.coordinator.snapshot().schedules().getFirst();
                assertEquals("audit-schedule", blocked.id());
                assertNotNull(blocked.pendingOccurrence());
                assertEquals(AdmissionRejection.Reason.PRIVATE_PROJECT_REQUIRED, blocked.pendingReason());
                assertTrue(h.coordinator.list().isEmpty());
                final var blockedRevision = h.journal.snapshot().revision();
                h.clock.advance(60);
                controller.daemonTick(h.clock.instant(), false, false);
                assertEquals(blockedRevision, h.journal.snapshot().revision(), "Retry must not rewrite pending");
                h.clock.advance(60);
                controller.daemonTick(h.clock.instant(), false, false);
                assertEquals(blocked, h.coordinator.snapshot().schedules().getFirst());
                final var unrelated = h.coordinator.list().getFirst();
                assertEquals("reminder", unrelated.taskId());
                assertEquals(RunStatus.SUCCEEDED, unrelated.status());
                assertTrue(workers.attempts().isEmpty());

                h.definitions.set(
                        new CoordinatorModels.Catalog("config-v3", initial.tasks(), automations, privateProject));
                controller.daemonTick(h.clock.instant(), true, false);
                final var admitted = h.coordinator.list().stream()
                        .filter(run -> run.taskId().equals("audit"))
                        .findFirst()
                        .orElseThrow();
                assertTrue(admitted.independentRuns());
                final var records = new CoordinatorRecords(h.journal, h.mapper);
                assertEquals(
                        blocked.pendingOccurrence(),
                        records.read().state().runs().get(admitted.id()).intent());
                assertEquals(admitted.id(), workers.attempts().getFirst().runId());
                assertNull(h.coordinator.snapshot().schedules().getFirst().pendingReason());
                controller.daemonTick(h.clock.instant(), true, false);
                assertEquals(2, h.coordinator.list().size());
                assertEquals(1, workers.attempts().size());
            }
        }
    }

    @Test
    void missingScheduledTaskDoesNotStopLaterAutomationOrQueuedWork() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "complete", 1, false, 3, workers)) {
            h.clock.freeze();
            final var activation = h.clock.instant();
            final var due = activation.plusSeconds(60);
            final var missing = h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                     "action":{"type":"agent-task","task":"missing"}}
                    """.formatted(due));
            final var reminder = h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                     "action":{"type":"reminder","text":"Still running"}}
                    """.formatted(due));
            final var tasks = h.definitions.get().tasks();
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    tasks,
                    Map.of(
                            "a-missing", new CoordinatorModels.Automation("v1", activation.toString(), missing),
                            "z-reminder", new CoordinatorModels.Automation("v1", activation.toString(), reminder))));
            h.coordinator.tick();
            final var queued = h.coordinator.runNow("cli", "queued", "audit", "task-v1", Map.of());
            h.clock.advance(60);
            h.coordinator.tick(ignored -> {});

            final var pending = h.coordinator.snapshot().schedules().getFirst();
            assertEquals("a-missing", pending.id());
            assertEquals(AdmissionRejection.Reason.INVALID_TASK, pending.pendingReason());
            assertNotNull(pending.pendingOccurrence());
            assertTrue(h.coordinator.list().stream()
                    .anyMatch(run -> "z-reminder".equals(run.taskId()) && run.status() == RunStatus.SUCCEEDED));
            assertEquals(queued.id(), workers.attempts().getFirst().runId());
        }
    }

    @Test
    void unavailableScheduleCatalogDoesNotStopAlreadyAdmittedWork() throws Exception {
        final var workers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "complete", 1, false, 3, workers)) {
            h.clock.freeze();
            final var queued = h.coordinator.runNow("cli", "queued", "audit", "task-v1", Map.of());
            h.catalogUnavailable.set(true);
            final var wakes = new ArrayList<Instant>();
            h.coordinator.tick(wakes::add);
            assertTrue(wakes.contains(h.clock.instant().plusSeconds(60)));
            assertEquals(queued.id(), workers.attempts().getFirst().runId());
        }
    }

    private enum HeldOccurrence {
        PRIOR_BOOT,
        SAME_OWNER,
        STRICT_POLICY,
        MISSING_PROOF
    }

    @ParameterizedTest
    @EnumSource(HeldOccurrence.class)
    void daemonRechecksHeldOccurrencesWithoutReplay(final HeldOccurrence fixture) throws Exception {
        final var firstWorkers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, firstWorkers)) {
            h.clock.freeze();
            final var activation = h.clock.instant();
            final var anchor = activation.plusSeconds(60);
            final var recurring = h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"interval","anchor":"%s","interval":"PT5M"},
                     "action":{"type":"agent-task","task":"audit"}}
                    """.formatted(anchor));
            final var reminder =
                    h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"interval","anchor":"%s","interval":"PT5M"},
                     "action":{"type":"reminder","text":"Unrelated scheduled work"}}
                    """.formatted(anchor.plusSeconds(300)));
            final var current = h.definitions.get();
            final var strict = fixture == HeldOccurrence.STRICT_POLICY;
            final var taskJson = h.mapper.toString(current.tasks().get("audit").definition());
            final var task = h.mapper.fromString(
                    TaskDefinition.class,
                    "{\"recovery\":{\"onUnconfirmedEffects\":\"%s\"},%s"
                            .formatted(strict ? "require-reconciliation" : "allow-next-run", taskJson.substring(1)));
            h.definitions.set(new CoordinatorModels.Catalog(
                    current.revision(),
                    Map.of("audit", new CoordinatorModels.Task("task-v1", task)),
                    Map.of(
                            "audit-schedule", new CoordinatorModels.Automation("v1", activation.toString(), recurring),
                            "reminder", new CoordinatorModels.Automation("v1", activation.toString(), reminder))));
            h.coordinator.tick();
            h.clock.advance(60);
            h.coordinator.tick();
            final var firstWorker = firstWorkers.attempts().getFirst();
            final var firstId = firstWorker.runId();
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var first = records.read().state().runs().get(firstId);
            final var sameOwner = fixture == HeldOccurrence.SAME_OWNER;
            if (sameOwner) {
                assertTrue(firstWorker
                        .send(
                                WorkerProtocol.Operation.REGISTER,
                                h.journal.snapshot().revision(),
                                null,
                                null)
                        .allowed());
                assertTrue(firstWorker
                        .account(
                                WorkerProtocol.Operation.REQUEST,
                                h.journal.snapshot().revision(),
                                false,
                                "late-accounting",
                                10,
                                10)
                        .allowed());
            } else {
                h.coordinator.close();
            }
            final var activeWorkers = sameOwner ? firstWorkers : new CoordinatorReceiptWorker(root);
            final var owner = sameOwner ? h.coordinator : h.service(activeWorkers);
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            try (final var controller = new BestieController(owner, delivery, 4)) {
                controller.startServing();
                final var fence = owner.serviceGate().state();
                final var charged = h.ledger.state(firstId);
                h.clock.advance(300);
                final var due = h.clock.instant();
                controller.daemonTick(due, true, false);
                assertEquals(due.plusSeconds(60), controller.daemonTick(due, false, false));
                assertEquals(
                        RunStatus.RECONCILIATION_REQUIRED, owner.task(firstId).status());
                final var second = owner.list().stream()
                        .filter(run -> run.taskId().equals("audit") && !run.id().equals(firstId))
                        .findFirst()
                        .orElseThrow();
                assertEquals(RunStatus.QUEUED, second.status());
                assertEquals(0, second.generation());
                assertNull(h.ledger.state(second.id()));
                assertTrue(owner.list().stream()
                        .anyMatch(run -> run.taskId().equals("reminder") && run.status() == RunStatus.SUCCEEDED));

                if (sameOwner) {
                    firstWorker.qualifiedExit(7, true); // No provider receipt is needed once effects are resolved.
                } else if (fixture != HeldOccurrence.MISSING_PROOF) {
                    recordProof(h, first, first.boot(), 7, !strict);
                }

                // There is no restart, owner action, or change hint on this retry.
                h.clock.advance(60);
                controller.daemonTick(h.clock.instant(), false, true);
                final var mayRelease = fixture != HeldOccurrence.MISSING_PROOF;
                assertEquals(
                        sameOwner
                                ? RunStatus.CANCELLED
                                : mayRelease ? RunStatus.FAILED : RunStatus.RECONCILIATION_REQUIRED,
                        owner.task(firstId).status());
                assertEquals(!mayRelease, owner.task(firstId).claimsHeld());
                assertEquals(1, owner.task(firstId).generation());
                assertEquals(1, h.ledger.state(firstId).invocations());
                assertNull(owner.outcome(firstId));
                assertEquals(mayRelease ? 1 : 0, owner.task(second.id()).generation());
                assertEquals(fence, owner.serviceGate().state());

                h.clock.advance(240);
                controller.daemonTick(h.clock.instant(), true, false);
                final var third = owner.list().stream()
                        .filter(run -> run.taskId().equals("audit")
                                && !Set.of(firstId, second.id()).contains(run.id()))
                        .findFirst()
                        .orElseThrow();
                if (mayRelease) {
                    final var secondWorker = activeWorkers.attempts().getLast();
                    assertEquals(second.id(), secondWorker.runId());
                    // This owner also recovers the next failed occurrence during operation.
                    h.clock.advance(60);
                    controller.daemonTick(h.clock.instant(), false, false);
                    assertEquals(
                            RunStatus.RECONCILIATION_REQUIRED,
                            owner.task(second.id()).status());
                    secondWorker.qualifiedExit(7, false);
                    h.clock.advance(60);
                    controller.daemonTick(h.clock.instant(), false, true);
                    assertEquals(RunStatus.FAILED, owner.task(second.id()).status());
                    assertEquals(1, h.ledger.state(second.id()).invocations());
                    assertEquals(1, owner.task(third.id()).generation());
                } else {
                    assertTrue(activeWorkers.attempts().isEmpty());
                    assertEquals(RunStatus.QUEUED, owner.task(third.id()).status());
                    assertNull(h.ledger.state(third.id()));
                }
                controller.daemonTick(h.clock.instant(), true, false);
                assertEquals(
                        3,
                        owner.list().stream()
                                .filter(run -> run.taskId().equals("audit"))
                                .count());
                assertEquals(
                        2,
                        owner.list().stream()
                                .filter(run -> run.taskId().equals("reminder") && run.status() == RunStatus.SUCCEEDED)
                                .count());
                assertEquals(
                        mayRelease
                                ? (sameOwner
                                        ? List.of(firstId, second.id(), third.id())
                                        : List.of(second.id(), third.id()))
                                : List.of(),
                        activeWorkers.attempts().stream()
                                .map(CoordinatorReceiptWorker.Attempt::runId)
                                .toList());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"proof", "closure", "missing", "wrong-boot", "zero-exit", "strict-policy", "accounting"})
    void fencedOrphanRecoveryUsesOnlyExactDurableEvidence(final String fixture) throws Exception {
        final var firstWorkers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, firstWorkers)) {
            if (fixture.equals("strict-policy")) {
                final var original = h.definitions.get();
                final var taskJson =
                        h.mapper.toString(original.tasks().get("audit").definition());
                final var strict = h.mapper.fromString(
                        TaskDefinition.class,
                        taskJson.contains("allow-next-run")
                                ? taskJson.replace("allow-next-run", "require-reconciliation")
                                : taskJson.replaceFirst(
                                        "^\\{",
                                        "{\"recovery\":{\"onUnconfirmedEffects\":\"require-reconciliation\"},"));
                h.definitions.set(new CoordinatorModels.Catalog(
                        "config-v1", Map.of("audit", new CoordinatorModels.Task("task-v1", strict)), Map.of()));
            }
            final var admitted = h.coordinator.runNow("owner", "orphan", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            if (fixture.equals("accounting")) {
                final var worker = firstWorkers.attempts().getFirst();
                assertTrue(worker.send(
                                WorkerProtocol.Operation.REGISTER,
                                h.journal.snapshot().revision(),
                                null,
                                null)
                        .allowed());
                assertTrue(worker.account(
                                WorkerProtocol.Operation.REQUEST,
                                h.journal.snapshot().revision(),
                                false,
                                "orphan-request",
                                10,
                                10)
                        .allowed());
            }
            final var gate = h.coordinator.serviceGate();
            final ServiceAdmissionGate.State fence;
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                fence = gate.publish(firstWorkers.boot(), true, "fixture-drain", false);
            }
            h.coordinator.drainService();
            h.coordinator.close();
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var run = records.read().state().runs().get(admitted.id());
            final var charged = h.ledger.state(run.id());
            assertEquals("service-drain-termination-unconfirmed", run.reason());
            assertTrue(run.claimsHeld());
            if (fixture.equals("closure")) {
                firstWorkers.attempts().getFirst().qualifiedExit(7, true);
            } else if (!fixture.equals("missing")) {
                recordProof(
                        h,
                        run,
                        fixture.equals("wrong-boot") ? "unrelated-boot" : run.boot(),
                        fixture.equals("zero-exit") ? 0 : 7,
                        !fixture.equals("strict-policy"));
            }
            final var nextWorkers = new CoordinatorReceiptWorker(root);
            try (final var restarted = h.service(nextWorkers)) {
                restarted.acquireServingOwnership();
                restarted.recoverOrphanedRuns();
                assertEquals(fence, gate.state());
                assertTrue(nextWorkers.attempts().isEmpty());
                assertEquals(charged, h.ledger.state(run.id()));
                assertEquals(
                        fixture.equals("closure"),
                        gate.workerKnownClosed(run.attempt(), 1),
                        "Recovery does not forge a closure");
                final var check =
                        restarted.ownerRecovery(BestieCoordinator.RecoveryAction.CHECK, "owner", "check", run.id(), 1);
                assertEquals(
                        "stale-revision",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> restarted.ownerRecovery(
                                                BestieCoordinator.RecoveryAction.RELEASE,
                                                "owner",
                                                "stale",
                                                run.id(),
                                                2))
                                .code());
                if (!fixture.equals("missing") && !fixture.equals("wrong-boot")) {
                    assertEquals("released", check.status());
                    assertEquals(
                            fixture.equals("strict-policy") ? "effects-unconfirmed" : "orphan-recovery-verified",
                            check.reason());
                    final var audits = records.read().state().receipts().values().stream()
                            .filter(receipt -> receipt.binding().startsWith("[\"failed-run-release-v1\""))
                            .toList();
                    assertEquals(1, audits.size());
                    final var audit = (List<?>)
                            h.mapper.fromString(Object.class, audits.getFirst().binding());
                    assertEquals("startup", audit.get(1));
                    assertEquals(nextWorkers.boot(), audit.get(2));
                    assertEquals(run.attempt(), audit.get(4));
                    assertTrue(audit.get(7)
                            .toString()
                            .startsWith(
                                    fixture.equals("closure") ? "service-worker-closure:" : "service-worker-proof:"));
                    final var revision = h.journal.snapshot().revision();
                    assertEquals(check, restarted.recoverFailedRun(run.id(), 1, true));
                    assertEquals(revision, h.journal.snapshot().revision());
                    assertFalse(restarted.task(run.id()).claimsHeld());
                } else {
                    assertEquals("held", check.status());
                    if (fixture.equals("missing")) {
                        assertTrue(check.blockers().contains("worker-process-identity-unverified"), check::toString);
                    }
                    assertTrue(
                            check.blockers()
                                    .contains(
                                            switch (fixture) {
                                                default -> "worker-termination-proof-unavailable";
                                            }),
                            check::toString);
                    final var acknowledgment = restarted.ownerRecovery(
                            BestieCoordinator.RecoveryAction.ACKNOWLEDGE, "owner", "ack", run.id(), 1);
                    assertEquals(fixture.equals("strict-policy") ? "released" : "held", acknowledgment.status());
                    assertEquals(
                            !fixture.equals("strict-policy"),
                            restarted.task(run.id()).claimsHeld());
                }
                assertEquals(1, restarted.task(run.id()).generation());
                assertEquals(fence, gate.state());
                assertTrue(nextWorkers.attempts().isEmpty());
            }
        }
    }

    @Test
    void automaticRecoveryWarnsOnlyWhenTheHoldChanges() throws Exception {
        final var firstWorkers = new CoordinatorReceiptWorker(root);
        try (final var h = new Harness(root, "drain-exit-unknown", 2, false, 3, firstWorkers)) {
            final var admitted = h.coordinator.runNow("owner", "orphan", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            final var gate = h.coordinator.serviceGate();
            try (final var exclusion = gate.exclusive()) {
                exclusion.verify();
                gate.publish(firstWorkers.boot(), true, "fixture-drain", false);
            }
            h.coordinator.drainService();
            h.coordinator.close();
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var run = records.read().state().runs().get(admitted.id());
            final var warnings = new CopyOnWriteArrayList<LogRecord>();
            final var prefix = "RECOVERY_HELD run=" + run.id() + " ";
            final var logger = Logger.getLogger(BestieCoordinator.class.getName());
            final var capture = new Handler() {
                @Override
                public void publish(final LogRecord record) {
                    if (record.getLevel() == Level.WARNING
                            && record.getMessage().startsWith(prefix)) {
                        warnings.add(record);
                    }
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            };
            final var replacement = new CoordinatorReceiptWorker(root);
            logger.addHandler(capture);
            try (final var restarted = h.service(replacement)) {
                restarted.acquireServingOwnership();
                restarted.recoverOrphanedRuns();
                assertEquals(1, warnings.size());
                final var first = warnings.getFirst().getMessage();
                assertTrue(first.contains("generation=1 code=held origin=startup source=manual"), first);
                assertTrue(first.contains("status=reconciliation-required"), first);
                assertTrue(first.contains("attempt=" + BestieCoordinator.hash(run.attempt())), first);
                assertTrue(first.contains("worker-termination-proof-unavailable"), first);
                assertFalse(first.contains(run.attempt()), first);
                assertNull(warnings.getFirst().getThrown());

                try (final var exclusion = gate.exclusive()) {
                    exclusion.verify();
                    gate.publish(replacement.boot(), false, "", false);
                }
                assertEquals(
                        "held", restarted.recoverFailedRun(run.id(), 1, false).status());
                restarted.tick();
                restarted.tick();
                assertEquals(1, warnings.size(), "Operator checks and duplicate ticks must not warn");

                recordProof(h, run, run.boot(), 0, true);
                restarted.tick();
                restarted.tick();
                assertEquals(1, warnings.size(), "Verified zero exit now releases without another warning");
                assertEquals(RunStatus.FAILED, restarted.task(run.id()).status());
                assertFalse(restarted.task(run.id()).claimsHeld());
                assertTrue(replacement.attempts().isEmpty());
            } finally {
                logger.removeHandler(capture);
            }
        }
    }

    @Test
    void deniedAdmissionAndStaleResumeDoNotConsumeInvocationOrProviderBudget() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "waiting")) {
            h.denied.set(true);
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> h.coordinator.runNow("cli", "denied", "audit", "task-v1", Map.of()));
            assertTrue(h.coordinator.list().isEmpty());
            h.denied.set(false);
            final var run = h.coordinator.runNow("cli", "allowed", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            final var before = h.ledger.state(run.id());
            h.clock.advance(121);
            h.denied.set(true);
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> h.coordinator.resume("cli", "denied-resume", run.id(), 1));
            assertEquals(before, h.ledger.state(run.id()));
            h.denied.set(false);
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.resume("cli", "stale-resume", run.id(), 0))
                            .code());
        }
    }

    @Test
    void storageReserveDefersOnlyNewRunsAndPreservesTheScheduledOccurrence() throws Exception {
        try (final var h = new Harness(root, "complete")) {
            h.clock.freeze();
            final var now = h.clock.instant();
            final var automation = h.mapper.fromString(AutomationDefinition.class, """
                {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                 "action":{"type":"reminder","text":"Due at the storage reserve"}}
                """.formatted(now));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    h.definitions.get().tasks(),
                    Map.of("reminder", new CoordinatorModels.Automation("schedule-v1", now.toString(), automation))));
            final var task = h.coordinator.runNow("owner", "task", "audit", "task-v1", Map.of());
            final var manual = h.coordinator.runAutomationNow("owner", "manual", "reminder", "schedule-v1");
            final var usage = h.journal.storageUsage();
            final var pressure = Files.createFile(
                    h.root.resolve("state/blobs/pending-capacity-test.blob"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (final var file = FileChannel.open(pressure, StandardOpenOption.WRITE)) {
                // Private sparse preparation: cross the soft admission boundary without filling the disk.
                file.position(usage.limitBytes() - usage.reservedBytes() - usage.usedBytes() - 1);
                file.write(ByteBuffer.wrap(new byte[1]));
            }
            assertEquals(
                    task.id(),
                    h.coordinator
                            .runNow("owner", "task", "audit", "task-v1", Map.of())
                            .id());
            assertEquals(
                    manual.id(),
                    h.coordinator
                            .runAutomationNow("owner", "manual", "reminder", "schedule-v1")
                            .id());
            assertEquals(
                    "invalid-definition",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.runNow("owner", "task", "audit", "changed", Map.of()))
                            .code());
            assertEquals(
                    "capacity-exhausted",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.runNow("owner", "new-task", "audit", "task-v1", Map.of()))
                            .code());
            assertEquals(
                    "capacity-exhausted",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.runAutomationNow(
                                            "owner", "new-manual", "reminder", "schedule-v1"))
                            .code());

            assertEquals(
                    RunStatus.CANCELLED,
                    h.coordinator.cancel("owner", "cancel", task.id(), 0).status());
            final var deadlines = new ArrayList<Instant>();
            final var blocked = h.coordinator.tick(deadlines::add);
            assertEquals(2, blocked.runs().size());
            assertNotNull(blocked.schedules().getFirst().pendingOccurrence());
            assertTrue(deadlines.contains(now.plusSeconds(60)), "Retry should have a future deadline");
            assertTrue(deadlines.stream().allMatch(deadline -> deadline.isAfter(now)));
            assertEquals(RunStatus.SUCCEEDED, h.coordinator.task(manual.id()).status());

            Files.delete(pressure);
            h.clock.advance(60);
            final var admitted = h.coordinator.tick(ignored -> {});
            assertNull(admitted.schedules().getFirst().pendingOccurrence());
            assertEquals(
                    1,
                    admitted.runs().stream()
                            .filter(run -> run.source().equals("scheduled"))
                            .count());
            assertEquals(3, h.coordinator.tick(ignored -> {}).runs().size());
        }
    }

    @Test
    void remindersAreDurableAndDeduplicatedAcrossTicksManualRunsAndClockRollback() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            h.clock.freeze();
            final var scheduledAt = h.clock.instant().toString();
            final var automation = h.mapper.fromString(AutomationDefinition.class, """
                {"enabled":true,"trigger":{"type":"interval","anchor":"%s","interval":"PT1H"},
                 "action":{"type":"reminder","text":"Private reminder"}}
                """.formatted(scheduledAt));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of(),
                    Map.of("reminder", new CoordinatorModels.Automation("schedule-v1", scheduledAt, automation))));
            h.coordinator.tick();
            assertEquals(1, h.coordinator.list().size());
            assertEquals(RunStatus.SUCCEEDED, h.coordinator.list().getFirst().status());
            final var next = h.coordinator.snapshot().schedules().getFirst().evaluatedThrough();
            h.coordinator.runAutomationNow("cli", "manual-reminder", "reminder", "schedule-v1");
            h.coordinator.tick();
            assertEquals(2, h.coordinator.list().size());
            assertEquals(next, h.coordinator.snapshot().schedules().getFirst().evaluatedThrough());
            h.clock.advance(-30);
            h.coordinator.tick();
            assertEquals(2, h.coordinator.list().size());
            h.clock.advance(3630);
            h.coordinator.tick();
            assertEquals(3, h.coordinator.list().size());
            h.coordinator.tick();
            assertEquals(3, h.coordinator.list().size());
        }
    }

    @Test
    void daemonDoesNotCommitEmptyScheduleWatermarksButWakesAtNextOccurrence() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            h.clock.freeze();
            final var initial = h.clock.instant();
            final var automation = h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"interval","anchor":"%s","interval":"PT1H"},
                     "action":{"type":"reminder","text":"Private reminder"}}
                    """.formatted(initial));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v1",
                    Map.of(),
                    Map.of(
                            "reminder",
                            new CoordinatorModels.Automation("schedule-v1", initial.toString(), automation))));
            final var wakes = new ArrayList<Instant>();
            h.coordinator.tick(wakes::add);
            assertEquals(List.of(initial.plusSeconds(3600)), wakes);
            final var revision = h.journal.snapshot().revision();
            h.clock.advance(30);
            wakes.clear();
            h.coordinator.tick(wakes::add);
            assertEquals(revision, h.journal.snapshot().revision());
            assertEquals(List.of(initial.plusSeconds(3600)), wakes);
            h.clock.advance(-60);
            h.coordinator.tick(wakes::add);
            assertEquals(1, h.coordinator.list().size());
            h.clock.advance(3630);
            h.coordinator.tick(wakes::add);
            assertEquals(2, h.coordinator.list().size());
        }
    }

    @Test
    void cronDstReceiptsSurviveRestartAndManualDeliveryWithoutReplayingTheOccurrence() throws Exception {
        for (final var occurrence : List.of("2026-03-29T01:00:00Z", "2026-10-25T00:30:00Z")) {
            try (final var h = new Harness(Files.createTempDirectory(root, "calendar-"), "complete")) {
                final var due = Instant.parse(occurrence);
                h.clock.frozen = due.minusSeconds(1);
                final var automation = h.mapper.fromString(AutomationDefinition.class, """
                    {"enabled":true,"trigger":{"type":"cron","expression":"30 2 * * *","timezone":"Europe/Paris"},
                     "action":{"type":"reminder","text":"DST reminder"}}
                    """);
                h.definitions.set(new CoordinatorModels.Catalog(
                        "calendar-v1",
                        Map.of(),
                        Map.of(
                                "dst",
                                new CoordinatorModels.Automation(
                                        "dst-v1", h.clock.instant().toString(), automation))));
                h.coordinator.tick();
                assertTrue(h.coordinator.list().isEmpty());
                h.clock.advance(1);
                h.coordinator.tick();
                final var scheduled = h.coordinator.list().getFirst();
                assertEquals(RunStatus.SUCCEEDED, scheduled.status());
                assertEquals(
                        occurrence,
                        h.coordinator.snapshot().schedules().getFirst().evaluatedThrough());
                assertNull(h.ledger.state(scheduled.id()));
                h.coordinator.close();

                try (final var restarted = h.service()) {
                    restarted.tick();
                    assertEquals(List.of(scheduled), restarted.list());
                    final var manual = restarted.runAutomationNow("cli", "manual-dst", "dst", "dst-v1");
                    assertEquals(manual, restarted.runAutomationNow("cli", "manual-dst", "dst", "dst-v1"));
                    restarted.tick();
                    assertEquals(2, restarted.list().size());
                    assertEquals(
                            occurrence,
                            restarted.snapshot().schedules().getFirst().evaluatedThrough());
                    h.clock.advance(3600);
                    restarted.tick();
                    assertEquals(2, restarted.list().size());
                    assertTrue(restarted.list().stream().allMatch(run -> run.status() == RunStatus.SUCCEEDED));
                    assertTrue(restarted.list().stream().allMatch(run -> h.ledger.state(run.id()) == null));
                    h.clock.advance(-3600);
                    restarted.tick();
                    assertEquals(2, restarted.list().size());
                    assertEquals(
                            due.plusSeconds(3600).toString(),
                            restarted.snapshot().schedules().getFirst().evaluatedThrough());
                }
            }
        }
    }

    @Test
    void forgedCredentialsAndObsoleteGenerationsNeverGetExecutionPermission() throws Exception {
        for (final var fixture : List.of("bad-credential", "stale-generation")) {
            try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), fixture)) {
                final var run = h.coordinator.runNow("cli", fixture, "audit", "task-v1", Map.of());
                h.coordinator.tick();
                h.workers.onExit().get(15, TimeUnit.SECONDS);
                h.coordinator.tick();
                assertEquals(RunStatus.FAILED, h.coordinator.task(run.id()).status());
                assertFalse(h.coordinator.task(run.id()).claimsHeld());
                assertEquals("worker-failed", h.coordinator.task(run.id()).reason());
                assertTrue(h.ledger.state(run.id()).requests().isEmpty());
                assertEquals(0, h.ledger.state(run.id()).toolCalls());
            }
        }
    }

    @Test
    void unknownProviderUsageIsNeverRefundedAfterAWorkerCrash() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "crash-after-reservation")) {
            final var run = h.coordinator.runNow("cli", "uncertain", "audit", "task-v1", Map.of());
            h.coordinator.tick();
            h.workers.onExit().get(15, TimeUnit.SECONDS);
            h.coordinator.tick();
            assertEquals(
                    RunStatus.RECONCILIATION_REQUIRED,
                    h.coordinator.task(run.id()).status());
            final var usage = h.ledger.state(run.id());
            assertEquals(
                    new RunBudgetLedger.Reservation(100, 20, false),
                    usage.requests().values().iterator().next());
            final var budgetEvents = h.events.events().stream()
                    .filter(BestieObservation.BudgetChanged.class::isInstance)
                    .map(BestieObservation.BudgetChanged.class::cast)
                    .toList();
            assertEquals(
                    List.of(BestieObservation.BudgetStage.RESERVED, BestieObservation.BudgetStage.UNCERTAIN),
                    budgetEvents.stream()
                            .map(BestieObservation.BudgetChanged::stage)
                            .toList());
            h.coordinator.close();
            try (final var restarted = h.service()) {
                restarted.tick();
                assertEquals(usage, h.ledger.state(run.id()));
                assertTrue(restarted.task(run.id()).claimsHeld());
                assertEquals(1, restarted.task(run.id()).generation());
            }
        }
    }

    @Test
    void fullAdmissionQueueRetainsThenExpiresAOneShotOccurrenceWithoutLaunching() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete");
                final var small = new BestieCoordinator(
                        h.journal,
                        h.mapper,
                        h.clock,
                        h.definitions::get,
                        h.authority,
                        WorkerLauncher.create(
                                h.root.resolve("control"), h.mapper, h.command, TestBestieEmitter.DISCARD),
                        new ResultSanitizer(
                                new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                        1,
                        1,
                        null,
                        TestBestieEmitter.DISCARD)) {
            final var blocker = small.runNow("cli", "fill", "audit", "task-v1", Map.of());
            h.clock.freeze();
            small.cancel("cli", "cancel-fill", blocker.id(), 0);
            final var scheduledAt = h.clock.instant().toString();
            final var automation = h.mapper.fromString(AutomationDefinition.class, """
                {"enabled":true,"trigger":{"type":"once","instant":"%s"},
                 "action":{"type":"reminder","text":"Due while full"}}
                """.formatted(scheduledAt));
            h.definitions.set(new CoordinatorModels.Catalog(
                    "config-v2",
                    Map.of(),
                    Map.of("once", new CoordinatorModels.Automation("once-v1", scheduledAt, automation))));
            small.tick();
            assertNotNull(small.snapshot().schedules().getFirst().pendingOccurrence());
            small.tick();
            assertNotNull(small.snapshot().schedules().getFirst().pendingOccurrence());
            h.clock.advance(25 * 3600);
            small.tick();
            assertNull(small.snapshot().schedules().getFirst().pendingOccurrence());
            assertNotNull(small.snapshot().schedules().getFirst().expiredOccurrence());
            assertEquals(1, small.list().size());
            assertNull(h.ledger.state(blocker.id()));
        }
    }

    @Test
    void fullCoordinatorRollsOverOnlyRetainedTerminalRunsAndReplaysAcrossRestart() throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            h.clock.freeze();
            final var rules = new RetentionRules(Duration.ofSeconds(1));
            final var retention = new BestieRunRetention(h.journal, h.mapper, h.clock, 1);
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            final String first;
            final String last;
            BestieJournal.Entry preliminary = null;
            BestieJournal.Entry unmatched = null;
            try (final var small = rolloverService(h)) {
                final var held = small.runNow("cli", "live", "audit", "task-v1", Map.of());
                var current = small.runNow("cli", "work-0", "audit", "task-v1", Map.of());
                first = current.id();
                small.cancel("cli", "cancel-0", first, 0);
                h.clock.advance(1);
                retention.maintain(rules, 1);
                assertEquals(
                        "capacity-exhausted",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> small.runNow("cli", "work-1", "audit", "task-v1", Map.of()))
                                .code(),
                        "Expiry is not proof of terminal delivery");
                for (int i = 1; i <= 10; i++) {
                    assertEquals(
                            BestieRunDelivery.Status.DELIVERED,
                            delivery.deliver(current.id()).status());
                    retention.maintain(rules, 1);
                    if (i == 1) {
                        final var loaded = new CoordinatorRecords(h.journal, h.mapper).read();
                        final var ownerReceipts = loaded.state().receipts().entrySet().stream()
                                .filter(entry -> first.equals(entry.getValue().runId()))
                                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
                        final var preparation = new CoordinatorModels.Commit(
                                Map.of(first, loaded.state().runs().get(first)),
                                Map.of(),
                                ownerReceipts,
                                Map.of(first, loaded.terminals().get(first)));
                        final var different = new TreeMap<>(ownerReceipts);
                        different.put("unmatched-key", new CoordinatorModels.Receipt("unmatched-binding", first));
                        unmatched = h.journal.commit(
                                "unmatched-preparation",
                                loaded.revision(),
                                BestieJournal.TERMINAL_ARCHIVE_KIND,
                                first,
                                h.mapper.toBytes(new CoordinatorModels.Commit(
                                        preparation.runs(), Map.of(), different, preparation.terminals())));
                        preliminary = h.journal.commit(
                                "terminal-preparation",
                                unmatched.sequence(),
                                BestieJournal.TERMINAL_ARCHIVE_KIND,
                                first,
                                h.mapper.toBytes(preparation));
                        assertEquals(
                                Set.of(),
                                retention.reclaimTerminalArchives(rules).deleted());
                        small.cancel("cli", "cancel-again", first, 0);
                    }
                    current = small.runNow("cli", "work-" + i, "audit", "task-v1", Map.of());
                    assertEquals(
                            Set.of(held.id(), current.id()),
                            small.list().stream()
                                    .map(CoordinatorModels.RunView::id)
                                    .collect(Collectors.toSet()));
                    small.cancel("cli", "cancel-" + i, current.id(), 0);
                    h.clock.advance(1);
                }
                last = current.id();
                assertEquals(RunStatus.QUEUED, small.task(held.id()).status());
            }
            assertNotNull(preliminary);
            final var obsolete = preliminary;
            final var digest = obsolete.digests().getFirst();
            final var reclaimed = retention.reclaimTerminalArchives(rules);
            assertEquals(Set.of(digest), reclaimed.deleted());
            assertTrue(reclaimed.deletedBytes() > 0);
            assertEquals(
                    "revoked",
                    assertThrows(BestieJournal.JournalException.class, () -> h.journal.readBlob(digest))
                            .code());
            assertEquals(0, retention.reclaimTerminalArchives(rules).deletedBytes());
            assertNotNull(unmatched);
            assertNotNull(h.journal.readBlob(unmatched.digests().getFirst()));
            assertTrue(h.journal.checkpoint().entries().contains(obsolete));
            try (final var restarted = rolloverService(h)) {
                final var revision = h.journal.snapshot().revision();
                assertEquals(
                        first,
                        restarted
                                .runNow("cli", "work-0", "audit", "task-v1", Map.of())
                                .id());
                assertEquals(
                        RunStatus.CANCELLED,
                        restarted.cancel("cli", "cancel-0", first, 0).status());
                assertEquals(
                        RunStatus.CANCELLED,
                        restarted.cancel("cli", "cancel-again", first, 0).status());
                assertEquals(
                        "invalid-definition",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> restarted.cancel("cli", "cancel-0", last, 0))
                                .code());
                assertEquals(
                        "invalid-definition",
                        assertThrows(
                                        BestieJournal.JournalException.class,
                                        () -> restarted.runNow("cli", "work-0", "audit", "changed", Map.of()))
                                .code());
                assertEquals(revision, h.journal.snapshot().revision(), "Replays are read-only");
                assertEquals(
                        BestieRunDelivery.Status.SUPPRESSED,
                        delivery.deliver(first).status());
                final var retained = new CoordinatorRecords(h.journal, h.mapper).read();
                assertEquals(retained.state().runs().keySet(), retained.isolatedRuns(), "No unbounded hot index");
                final var anchor = h.journal.snapshot().entries().reversed().stream()
                        .filter(entry -> entry.kind().equals(BestieJournal.TERMINAL_ARCHIVE_KIND)
                                && first.equals(entry.entityId()))
                        .findFirst()
                        .orElseThrow();
                // Explicit journal purge simulates a revoked replay anchor. Older preparations
                // must not replace it, and replay must never become a new admission.
                final var excluded = h.journal.purge("revoke-anchor", revision, Set.copyOf(anchor.digests()));
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> restarted.runNow("cli", "work-0", "audit", "task-v1", Map.of()));
                assertEquals(excluded.sequence(), h.journal.snapshot().revision());
            }
        }
    }

    @Test
    void expiresLatestTerminalReplayButNeverReusesItsKeys() throws Exception {
        terminalReplayExpiry(false);
    }

    @Test
    void resumesTerminalReplayPurgeAfterDurableTombstone() throws Exception {
        terminalReplayExpiry(true);
    }

    private void terminalReplayExpiry(final boolean interrupted) throws Exception {
        try (final var h = new Harness(Files.createTempDirectory(root, "harness-"), "complete")) {
            h.clock.freeze();
            final var rules = new RetentionRules(Duration.ofSeconds(1));
            final var retention = new BestieRunRetention(h.journal, h.mapper, h.clock, 1);
            final var inbox = new InboxService(
                    h.journal, h.mapper, h.clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(h.journal, h.mapper, inbox, h.clock, TestBestieEmitter.DISCARD);
            final var records = new CoordinatorRecords(h.journal, h.mapper);
            final var replayAge = Duration.ofDays(30).toSeconds();
            try (final var small = rolloverService(h)) {
                final var live = small.runNow("cli", "live", "audit", "task-v1", Map.of());
                final var run = small.runNow("cli", "first", "audit", "task-v1", Map.of());
                small.cancel("cli", "cancel-first", run.id(), 0);
                final var keys = records.read().state().receipts().entrySet().stream()
                        .filter(entry -> entry.getValue().runId().equals(run.id()))
                        .map(Map.Entry::getKey)
                        .sorted()
                        .toList();
                assertEquals(2, keys.size());
                assertEquals(
                        BestieRunDelivery.Status.DELIVERED,
                        delivery.deliver(run.id()).status());
                h.clock.advance(1);
                retention.maintain(rules, 1);
                final var held = small.runNow("cli", "held", "audit", "task-v1", Map.of());
                small.cancel("cli", "cancel-held", held.id(), 0);
                assertEquals(
                        BestieRunDelivery.Status.DELIVERED,
                        delivery.deliver(held.id()).status());
                h.clock.advance(1);
                retention.maintain(rules, 1);
                final var next = small.runNow("cli", "next", "audit", "task-v1", Map.of());
                final var heldArchive = h.journal.snapshot().entries().stream()
                        .filter(entry -> BestieJournal.TERMINAL_ARCHIVE_KIND.equals(entry.kind())
                                && held.id().equals(entry.entityId()))
                        .findFirst()
                        .orElseThrow();
                final var heldDigest = heldArchive.digests().getFirst();
                if (interrupted) {
                    h.journal.commit(
                            "archive-alias",
                            h.journal.snapshot().revision(),
                            "independent-record",
                            "alias",
                            h.journal.readBlob(heldDigest));
                } else {
                    h.journal.commit(
                            "archive-hold", h.journal.snapshot().revision(), "run-hold", held.id(), new byte[] {1});
                }
                final var anchor = h.journal.snapshot().entries().stream()
                        .filter(entry -> BestieJournal.TERMINAL_ARCHIVE_KIND.equals(entry.kind())
                                && run.id().equals(entry.entityId()))
                        .findFirst()
                        .orElseThrow();
                final var source = anchor.digests().getFirst();
                h.clock.advance(replayAge - 3);
                assertTrue(retention.reclaimTerminalArchives(rules).deleted().isEmpty());
                assertEquals(RunStatus.CANCELLED, small.task(run.id()).status());
                assertEquals(
                        run.id(),
                        small.runNow("cli", "first", "audit", "task-v1", Map.of())
                                .id());
                h.clock.advance(1);
                final var tombstone = new CoordinatorRecords.TerminalReplayTombstone(1, source, keys);
                if (interrupted) {
                    // The marker is durable, but no purge intent has been made yet.
                    h.journal.commit(
                            "interrupted-terminal-expiry",
                            h.journal.snapshot().revision(),
                            BestieJournal.TERMINAL_ARCHIVE_KIND,
                            run.id(),
                            h.mapper.toBytes(tombstone));
                    assertNotNull(h.journal.readBlob(source));
                    assertEquals(
                            "receipt-expired",
                            assertThrows(BestieJournal.JournalException.class, () -> small.task(run.id()))
                                    .code());
                }
                final var cleaned = retention.reclaimTerminalArchives(rules);
                assertEquals(Set.of(source), cleaned.deleted());
                assertTrue(cleaned.deletedBytes() > 0);
                assertEquals(
                        "revoked",
                        assertThrows(BestieJournal.JournalException.class, () -> h.journal.readBlob(source))
                                .code());
                final var checkpoint = h.journal.checkpoint();
                assertTrue(checkpoint.entries().contains(anchor));
                final var marker = checkpoint.entries().reversed().stream()
                        .filter(entry -> BestieJournal.TERMINAL_ARCHIVE_KIND.equals(entry.kind())
                                && run.id().equals(entry.entityId()))
                        .findFirst()
                        .orElseThrow();
                assertEquals(
                        tombstone,
                        records.terminalReplayTombstone(
                                run.id(), h.journal.readBlob(marker.digests().getFirst())));
                h.clock.advance(1);
                final var heldCleanup = retention.reclaimTerminalArchives(rules);
                assertTrue(heldCleanup.deleted().isEmpty());
                assertEquals(interrupted ? Set.of(heldDigest) : Set.of(), heldCleanup.blocked());
                assertEquals(RunStatus.CANCELLED, small.task(held.id()).status());

                h.clock.advance(-replayAge);
                try (final var restarted = rolloverService(h)) {
                    final var revision = h.journal.snapshot().revision();
                    assertEquals(
                            "receipt-expired",
                            assertThrows(BestieJournal.JournalException.class, () -> restarted.task(run.id()))
                                    .code());
                    assertEquals(
                            "receipt-expired",
                            assertThrows(
                                            BestieJournal.JournalException.class,
                                            () -> restarted.runNow("cli", "first", "audit", "task-v1", Map.of()))
                                    .code());
                    assertEquals(
                            "receipt-expired",
                            assertThrows(
                                            BestieJournal.JournalException.class,
                                            () -> restarted.runNow("cli", "first", "audit", "changed", Map.of()))
                                    .code());
                    assertEquals(
                            "receipt-expired",
                            assertThrows(
                                            BestieJournal.JournalException.class,
                                            () -> restarted.cancel("cli", "cancel-first", next.id(), 0))
                                    .code());
                    assertEquals(revision, h.journal.snapshot().revision());
                    assertEquals(RunStatus.QUEUED, restarted.task(live.id()).status());
                    assertEquals(
                            RunStatus.CANCELLED,
                            restarted.cancel("cli", "cancel-next", next.id(), 0).status());

                    final var revoked = h.journal.purge(
                            "revoke-tombstone", h.journal.snapshot().revision(), Set.copyOf(marker.digests()));
                    assertEquals(
                            "reconciliation-required",
                            assertThrows(
                                            BestieJournal.JournalException.class,
                                            () -> restarted.runNow("cli", "first", "audit", "task-v1", Map.of()))
                                    .code());
                    assertEquals(revoked.sequence(), h.journal.snapshot().revision());
                }
            }
        }
    }

    private BestieCoordinator rolloverService(final Harness h) {
        return new BestieCoordinator(
                h.journal,
                h.mapper,
                h.clock,
                h.definitions::get,
                h.authority,
                WorkerLauncher.create(h.root.resolve("control"), h.mapper, h.command, TestBestieEmitter.DISCARD),
                new ResultSanitizer(new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                1,
                2,
                null,
                TestBestieEmitter.DISCARD);
    }

    private static final class Harness implements AutoCloseable {
        private final Path root;
        private final RuntimeContainer container;
        private final Instance<JsonMapper> mapperHandle;
        private final JsonMapper mapper;
        private final MutableClock clock = new MutableClock();
        private final TestBestieEmitter events = new TestBestieEmitter();
        private final BestieJournal journal;
        private final RunBudgetLedger ledger;
        private final AtomicReference<CoordinatorModels.Catalog> definitions = new AtomicReference<>();
        private final AtomicBoolean denied = new AtomicBoolean();
        private final AtomicBoolean catalogUnavailable = new AtomicBoolean();
        private final AtomicReference<CountDownLatch> authorizationBarrier = new AtomicReference<>();
        private final AdmissionAuthority authority;
        private final List<String> command;
        private final WorkerLauncher workers;
        private final BestieCoordinator coordinator;
        private final ReportService reports;

        private Harness(final Path root, final String fixture) throws Exception {
            this(root, fixture, 2);
        }

        private Harness(final Path root, final String fixture, final int capacity) throws Exception {
            this(root, fixture, capacity, false);
        }

        private Harness(final Path root, final String fixture, final int capacity, final boolean withGit)
                throws Exception {
            this(root, fixture, capacity, withGit, 3);
        }

        private Harness(
                final Path root,
                final String fixture,
                final int capacity,
                final boolean withGit,
                final int invocationSlots)
                throws Exception {
            this(root, fixture, capacity, withGit, invocationSlots, null);
        }

        private Harness(
                final Path root,
                final String fixture,
                final int capacity,
                final boolean withGit,
                final int invocationSlots,
                final CoordinatorReceiptWorker receiptWorker)
                throws Exception {
            // The caller owns deletion even if construction or shutdown fails.
            this.root = root.toRealPath();
            journal = new BestieJournal(this.root.resolve("state"));
            ledger = new RunBudgetLedger(journal, clock);
            final var codecs = new FusionModule() {
                @Override
                public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                    return (runtime, bean) ->
                            bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                            && (bean.type().getTypeName().contains("io.yupiik.ia.agent.bestie.")
                                                    || bean.type()
                                                            .getTypeName()
                                                            .contains("io.yupiik.ia.agent.core.configuration."))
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
            container = ConfiguringContainer.of().register(codecs).start();
            mapperHandle = container.lookup(JsonMapper.class);
            mapper = mapperHandle.instance();
            final var completionPolicy = fixture.equals("drain-exit-unknown")
                    ? "\"independentRuns\":true"
                    : "\"continuation\":{\"maxInvocations\":%d,\"minDelay\":\"PT1M\",\"defaultDelay\":\"PT2M\"}"
                            .formatted(invocationSlots);
            final var task = mapper.fromString(TaskDefinition.class, """
                {"name":"Audit","agent":"auditor","project":"project","prompt":"PRIVATE-PINNED-PROMPT",
                 "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
                 "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                           "maxRequests":8,"maxInputTokens":1000,"maxOutputTokens":1000,"maxToolCalls":8,
                           "maxResultBytes":65536,"maxArtifactBytes":65536},
                 %s%s}
                """.formatted(
                            fixture.startsWith("report") || fixture.equals("drain-exit-report")
                                    ? "\"reports\":{\"enabled\":" + !fixture.equals("report-disabled") + "},"
                                    : "",
                            completionPolicy));
            definitions.set(new CoordinatorModels.Catalog(
                    "config-v1", Map.of("audit", new CoordinatorModels.Task("task-v1", task)), Map.of()));
            authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String taskId,
                        final TaskDefinition task,
                        final Map<String, TaskDefinition.Value> inputs) {
                    check();
                    return new Pin(
                            new TaskValidationService.Bindings(
                                    Set.of("auditor"),
                                    fixture.equals("waiting-capacity")
                                            ? Set.of("project", "independent")
                                            : Set.of("project"),
                                    Set.of("audit"),
                                    Set.of("model"),
                                    Set.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    "admission"),
                            fixture.startsWith("report")
                                    ? Map.of(
                                            "fixture",
                                            fixture,
                                            BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY,
                                            "report-pin")
                                    : fixture.equals("interrupted-cleanup")
                                            ? Map.of(
                                                    "fixture",
                                                    fixture,
                                                    "fixture-cleanup-directory",
                                                    Harness.this.root.toString())
                                            : Map.of("fixture", fixture),
                            switch (fixture) {
                                case "many-claims" ->
                                    "queued".equals(taskId)
                                            ? java.util.stream.IntStream.range(0, 24)
                                                    .mapToObj(i -> "workspace:holder-" + i)
                                                    .toList()
                                            : List.of("workspace:" + taskId);
                                case "waiting-capacity" -> List.of("workspace:" + task.project());
                                default -> List.of("workspace:project");
                            });
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    check();
                }

                private void check() {
                    final var barrier = authorizationBarrier.get();
                    if (barrier != null) {
                        barrier.countDown();
                        try {
                            if (!barrier.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Concurrent authorization did not arrive");
                            }
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    if (denied.get()) {
                        throw new BestieJournal.JournalException("revoked", "Fixture denied");
                    }
                }
            };
            final var directChild = List.of(
                            "bad-credential",
                            "stale-generation",
                            "late-settlement",
                            "late-settlement-unknown",
                            "late-settlement-generation",
                            "waiting-capacity")
                    .contains(fixture);
            final var startupCrash = fixture.equals("startup-crash");
            if (receiptWorker == null && !directChild && !startupCrash) {
                final var serviceFile = root.resolve("spi/META-INF/services/" + FusionModule.class.getName());
                Files.createDirectories(serviceFile.getParent());
                Files.writeString(serviceFile, WorkerFixtureModule.class.getName());
            }
            // Startup recovery only needs a real nonzero exit before registration. Drain the launch pipe first.
            command = startupCrash
                    ? List.of("/bin/sh", "-c", "/bin/cat >/dev/null || exit 1; exit 23")
                    : List.of(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-Dbestie.worker.fixture=" + fixture,
                            "-cp",
                            directChild
                                    ? System.getProperty("java.class.path")
                                    : root.resolve("spi")
                                            + java.io.File.pathSeparator
                                            + System.getProperty("java.class.path"),
                            directChild
                                    ? WorkerFixtureBootstrap.class.getName()
                                    : "io.yupiik.fusion.framework.api.main.Launcher");
            workers = receiptWorker == null
                    ? WorkerLauncher.create(root.resolve("control"), mapper, command, events)
                    : receiptWorker;
            final BestieCoordinator.ReportFactory reportFactory;
            if (fixture.startsWith("report")) {
                journal.commit(
                        "report-input",
                        journal.snapshot().revision(),
                        "knowledge-pin",
                        "report-pin",
                        "PRIVATE-SELECTED-CONTEXT".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                final var policy = new ReportService.Policy(
                        1024, 3, 65536, 16, Duration.ofDays(7).toMillis(), "config-v1");
                final var budget = new ReportRunBudget(journal, mapper, clock, authority, () -> true, policy);
                reports = new ReportService(
                        journal,
                        mapper,
                        clock,
                        new StaticReportSanitizer(value -> true),
                        policy,
                        budget,
                        root.resolve("artifacts"));
                reportFactory = fixture.equals("report-no-factory")
                        ? null
                        : new BestieWorkerReportProducer()
                                .factory(journal, budget, reports, policy, clock, root.resolve("staging"));
            } else {
                reports = null;
                reportFactory = null;
            }
            coordinator = new BestieCoordinator(
                    journal,
                    mapper,
                    clock,
                    () -> {
                        if (catalogUnavailable.get()) {
                            throw new IllegalArgumentException("Invalid edited configuration");
                        }
                        return definitions.get();
                    },
                    authority,
                    workers,
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    capacity,
                    64,
                    reportFactory,
                    withGit
                            ? new BestieGitService(
                                    this.root,
                                    null,
                                    new SecretRegistry(null, List.of(), null, List.of()),
                                    clock,
                                    null,
                                    new KnowledgeRecords(journal, mapper),
                                    new ServiceAdmissionGate(this.root, journal, mapper),
                                    new BestieGitPublicationLedger(journal, mapper, clock),
                                    () -> {
                                        throw new AssertionError("No Git publication expected");
                                    })
                            : null,
                    events);
        }

        private BestieCoordinator service() {
            return service(WorkerLauncher.create(root.resolve("control"), mapper, command, TestBestieEmitter.DISCARD));
        }

        private BestieCoordinator service(final WorkerLauncher launcher) {
            return service(launcher, 2);
        }

        private BestieCoordinator service(final WorkerLauncher launcher, final int capacity) {
            return new BestieCoordinator(
                    journal,
                    mapper,
                    clock,
                    definitions::get,
                    authority,
                    launcher,
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    capacity,
                    64,
                    null,
                    TestBestieEmitter.DISCARD);
        }

        @Override
        public void close() {
            coordinator.close();
            try {
                workers.onExit().get(15, TimeUnit.SECONDS);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while draining test workers", interrupted);
            } catch (final ExecutionException | TimeoutException failure) {
                throw new IllegalStateException("Test workers did not drain", failure);
            } finally {
                mapperHandle.close();
                container.close();
            }
        }
    }

    private static final class MutableClock extends Clock {
        // Real subprocess workers use system UTC. Keep elapsed time aligned instead of
        // letting a frozen parent clock issue leases already expired in the child.
        private final AtomicLong offsetSeconds = new AtomicLong();
        private volatile Instant frozen;

        private void freeze() {
            frozen = Instant.now();
        }

        private void advance(final long seconds) {
            offsetSeconds.addAndGet(seconds);
        }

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
            final var fixed = frozen;
            return (fixed == null ? Instant.now() : fixed).plusSeconds(offsetSeconds.get());
        }
    }
}
