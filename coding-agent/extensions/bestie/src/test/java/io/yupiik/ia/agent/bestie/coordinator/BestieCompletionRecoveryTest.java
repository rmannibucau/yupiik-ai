/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.ControllerBudgetDenial;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

// Harness child-exit allowance plus recovery/cleanup; invocation and continuation deadlines are unchanged.
@Timeout(180)
class BestieCompletionRecoveryTest {
    @TempDir
    private Path home;

    @Test
    // Three sequential child exits can each use 60s; leave another 60s for setup and recovery.
    @Timeout(240)
    void drainedReadOnlyFailuresStillHaveOnlyTwoRetriesAndKeepInvocationDeadline() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            final var clock = Clock.systemUTC();
            try (final var workers = WorkerLauncher.create(
                            home.resolve("control"),
                            mapper,
                            List.of(
                                    Path.of(System.getProperty("java.home"), "bin/java")
                                            .toString(),
                                    "-XX:TieredStopAtLevel=1",
                                    "-XX:ActiveProcessorCount=2",
                                    "-XX:+UseSerialGC",
                                    "-cp",
                                    System.getProperty("java.class.path"),
                                    CompletionRecoveryWorkerProcess.class.getName(),
                                    home.toString(),
                                    "read-failure"),
                            TestBestieEmitter.DISCARD);
                    final var owner = coordinator(support.journal(), mapper, clock, catalog(mapper), workers)) {
                final var admitted = owner.runNow("owner", "read-failure", "audit", "task-v1", Map.of());
                owner.tick();
                final var records = new CoordinatorRecords(support.journal(), mapper);
                final var first = records.read().state().runs().get(admitted.id());
                for (int attempt = 1; attempt <= 3; attempt++) {
                    workers.onExit().get(60, TimeUnit.SECONDS);
                    owner.tick();
                    final var observed = records.read().state().runs().get(admitted.id());
                    assertEquals(first.spec(), observed.spec());
                    assertEquals(first.invocationDeadline(), observed.invocationDeadline());
                    assertEquals(Math.min(attempt + 1, 3), observed.generation());
                }
                assertEquals(RunStatus.FAILED, owner.task(admitted.id()).status());
                assertFalse(owner.task(admitted.id()).claimsHeld());
                assertEquals(
                        3,
                        new RunBudgetLedger(support.journal(), clock)
                                .state(admitted.id())
                                .invocations());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "completed",
                "waiting",
                "nonzero",
                "expired-completed",
                "expired-missing-cleanup",
                "missing-cleanup",
                "uncertain-effects",
                "independent-completed",
                "independent-nonzero",
                "independent-unsettled",
                "independent-missing-cleanup"
            })
    void restartProjectsAcceptedOutcomeWithoutRedispatch(final String mode) throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            final var independent = mode.startsWith("independent-");
            final var expired = mode.startsWith("expired-");
            final var catalog = catalog(mapper, independent);
            final var dispatches = new AtomicInteger();
            final var clock = Clock.systemUTC();
            final var journal = support.journal();
            final CoordinatorModels.Run accepted;
            final RunBudgetLedger.State charged;
            try (final var workers = WorkerLauncher.create(
                    home.resolve("control"),
                    mapper,
                    () -> {
                        dispatches.incrementAndGet();
                        return List.of(
                                Path.of(System.getProperty("java.home"), "bin/java")
                                        .toString(),
                                "-XX:TieredStopAtLevel=1",
                                "-cp",
                                System.getProperty("java.class.path"),
                                CompletionRecoveryWorkerProcess.class.getName(),
                                home.toString(),
                                mode);
                    },
                    TestBestieEmitter.DISCARD)) {
                final var owner = coordinator(journal, mapper, clock, catalog, workers);
                final var admitted = owner.runNow("owner", "accepted", "audit", "task-v1", Map.of());
                owner.tick();
                workers.onExit().get(60, TimeUnit.SECONDS);
                workers.reconcileClosures();
                accepted = new CoordinatorRecords(journal, mapper)
                        .read()
                        .state()
                        .runs()
                        .get(admitted.id());
                assertEquals(RunStatus.FINISHING, accepted.status(), "Completion must actually be durably accepted");
                assertNotNull(accepted.outcome());
                assertEquals(
                        independent ? Map.of() : Map.of("checkpoint", "Resume from accepted checkpoint"),
                        accepted.checkpoints());
                assertEquals(mode.equals("waiting"), accepted.nextEligible() != null);
                assertEquals(
                        !mode.endsWith("missing-cleanup"),
                        owner.serviceGate().workerKnownClosed(accepted.attempt(), 1));
                assertEquals(
                        mode.endsWith("missing-cleanup") ? null : Integer.valueOf(mode.endsWith("nonzero") ? 7 : 0),
                        owner.serviceGate().workerExitCode(accepted.attempt(), 1));
                charged = new RunBudgetLedger(journal, clock).state(accepted.id());
                assertEquals(1, charged.invocations());
                assertEquals(1, charged.requests().size());
                if (mode.equals("independent-unsettled")) {
                    assertEquals(
                            new RunBudgetLedger.Reservation(20, 10, false),
                            charged.requests().values().iterator().next());
                }
                // Abandon the owner BEFORE tick/close can commit terminal projection. Only release
                // launcher resources; coordinator.close() is orderly shutdown, not a crash boundary.
            }
            final var restartedJournal = new BestieJournal(home.resolve("journal"));
            final var recoveryClock =
                    expired ? Clock.fixed(Instant.parse(accepted.spec().budget().expiresAt()), clock.getZone()) : clock;
            try (final var workers = WorkerLauncher.create(
                            home.resolve("control"),
                            mapper,
                            () -> {
                                dispatches.incrementAndGet();
                                throw new AssertionError("Accepted work must not dispatch a child/model after restart");
                            },
                            TestBestieEmitter.DISCARD);
                    final var recovered = coordinator(restartedJournal, mapper, recoveryClock, catalog, workers)) {
                recovered.tick();
                recovered.tick();
                final var observed = new CoordinatorRecords(restartedJournal, mapper)
                        .read()
                        .state()
                        .runs()
                        .get(accepted.id());
                assertEquals(
                        switch (mode) {
                            case "completed", "uncertain-effects", "independent-completed", "independent-unsettled" ->
                                RunStatus.SUCCEEDED;
                            case "waiting" -> RunStatus.WAITING;
                            case "nonzero", "independent-nonzero", "expired-completed" -> RunStatus.FAILED;
                            default -> RunStatus.FINISHING;
                        },
                        observed.status());
                assertEquals(mode.equals("waiting") || mode.endsWith("missing-cleanup"), observed.claimsHeld());
                if (independent || mode.equals("uncertain-effects")) {
                    assertEquals("effects-unconfirmed", observed.reason());
                    assertFalse(recovered.serviceGate().workerEffectsResolved(observed.attempt(), 1));
                } else if (expired) {
                    // Expiry changes the disposition only after a qualified cleanup/exit join.
                    assertEquals(
                            mode.endsWith("missing-cleanup")
                                    ? accepted.reason()
                                    : ControllerBudgetDenial.LIFETIME_EXPIRED.code(),
                            observed.reason());
                }
                assertPreserved(accepted, observed);
                assertEquals(charged, new RunBudgetLedger(restartedJournal, clock).state(accepted.id()));
                assertEquals(1, dispatches.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"legacy", "unknown-format", "wrong-generation", "old-recovery"})
    void ambiguousOldReceiptsHoldAcceptedWorkWithoutReplay(final String mode) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            final var clock = Clock.systemUTC();
            final var catalog = catalog(mapper);
            final var task = catalog.tasks().get("audit").definition();
            final var now = clock.instant();
            final var limits = new RunBudgetLedger.Limits(now.plusSeconds(3600).toString(), 3, 8, 1000, 1000, 8);
            final var spec = new CoordinatorModels.RunSpec(
                    "audit",
                    "task-v1",
                    "config-v1",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of("workspace:project"),
                    now.toString(),
                    limits,
                    "agent-task",
                    null);
            final var outcome = new TaskOutcome(
                    TaskOutcome.Status.WAITING,
                    "Accepted before restart",
                    List.of(),
                    List.of(),
                    "checkpoint",
                    null,
                    null);
            final var accepted = new CoordinatorModels.Run(
                    "run",
                    spec,
                    "manual",
                    "intent",
                    mode.equals("old-recovery") ? RunStatus.RECONCILIATION_REQUIRED : RunStatus.FINISHING,
                    1,
                    1,
                    true,
                    false,
                    "attempt",
                    "old-boot",
                    123,
                    now.toString(),
                    now.plusSeconds(30).toString(),
                    now.plusSeconds(300).toString(),
                    now.plusSeconds(120).toString(),
                    outcome,
                    Map.of("checkpoint", "Accepted checkpoint"),
                    null);
            final var ledger = new RunBudgetLedger(support.journal(), clock);
            ledger.open("open", "run", limits);
            ledger.beginInvocation("invocation", "run");
            final var gate = new ServiceAdmissionGate(home, support.journal(), mapper);
            gate.workerHandoff("attempt", mode.equals("wrong-generation") ? 2 : 1)
                    .closeVerified(() -> mode.equals("legacy")
                            ? "v1/" + "a".repeat(64) + "/yca-task-scope/effects-resolved"
                            : mode.equals("unknown-format")
                                    ? "v9/" + "a".repeat(64) + "/0/yca-task-scope/effects-resolved"
                                    : "v2/" + "a".repeat(64) + "/0/yca-task-scope/effects-resolved");
            new CoordinatorRecords(support.journal(), mapper)
                    .publish(
                            support.journal().snapshot().revision(),
                            new CoordinatorModels.Commit(Map.of("run", accepted), Map.of(), Map.of(), Map.of()));
            final var charged = ledger.state("run");
            final var journal = new BestieJournal(home.resolve("journal"));
            try (final var workers = WorkerLauncher.create(
                            home.resolve("control"),
                            mapper,
                            () -> {
                                throw new AssertionError("Unknown historic evidence must hold without replay");
                            },
                            TestBestieEmitter.DISCARD);
                    final var recovered = coordinator(journal, mapper, clock, catalog, workers)) {
                assertEquals(
                        mode.equals("old-recovery") ? Integer.valueOf(0) : null,
                        recovered.serviceGate().workerExitCode("attempt", 1),
                        mode);
                recovered.tick();
                recovered.tick();
                final var observed = new CoordinatorRecords(journal, mapper)
                        .read()
                        .state()
                        .runs()
                        .get("run");
                assertEquals(accepted.status(), observed.status());
                assertTrue(observed.claimsHeld());
                assertPreserved(accepted, observed);
                assertEquals(charged, new RunBudgetLedger(journal, clock).state("run"));
            }
        }
    }

    private void assertPreserved(final CoordinatorModels.Run accepted, final CoordinatorModels.Run observed) {
        assertEquals(accepted.spec(), observed.spec());
        assertEquals(accepted.generation(), observed.generation());
        assertEquals(accepted.invocation(), observed.invocation());
        assertEquals(accepted.attempt(), observed.attempt());
        assertEquals(accepted.invocationDeadline(), observed.invocationDeadline());
        assertEquals(accepted.nextEligible(), observed.nextEligible());
        assertEquals(accepted.outcome(), observed.outcome());
        assertEquals(accepted.checkpoints(), observed.checkpoints());
    }

    private CoordinatorModels.Catalog catalog(final JsonMapper mapper) {
        return catalog(mapper, false);
    }

    private CoordinatorModels.Catalog catalog(final JsonMapper mapper, final boolean independent) {
        return new CoordinatorModels.Catalog(
                "config-v1",
                Map.of(
                        "audit",
                        new CoordinatorModels.Task(
                                "task-v1",
                                mapper.fromString(
                                        TaskDefinition.class,
                                        """
                    {"name":"Audit","agent":"auditor","project":"project","prompt":"Audit",
                     "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
                     "restrictions":{"tools":["read","glob","grep"]},
                     "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                               "maxRequests":8,"maxInputTokens":1000,"maxOutputTokens":1000,"maxToolCalls":8,
                               "maxResultBytes":65536,"maxArtifactBytes":65536},
                     %s}
                    """.formatted(
                                                        independent
                                                                ? "\"independentRuns\":true"
                                                                : "\"continuation\":{\"maxInvocations\":3,\"minDelay\":\"PT1M\",\"defaultDelay\":\"PT2M\"}")))),
                Map.of());
    }

    private BestieCoordinator coordinator(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final CoordinatorModels.Catalog catalog,
            final WorkerLauncher workers) {
        final var authority = new AdmissionAuthority() {
            @Override
            public Pin authorize(
                    final CoordinatorModels.Catalog definitions,
                    final String id,
                    final TaskDefinition task,
                    final Map<String, TaskDefinition.Value> inputs) {
                return new Pin(
                        new TaskValidationService.Bindings(
                                Set.of("auditor"),
                                Set.of("project"),
                                Set.of("audit"),
                                Set.of("model"),
                                Set.of(),
                                Set.of(),
                                Map.of(),
                                Map.of(),
                                "admission"),
                        Map.of(),
                        List.of("workspace:project"));
            }

            @Override
            public void revalidate(final CoordinatorModels.RunSpec spec) {}
        };
        return new BestieCoordinator(
                journal,
                mapper,
                clock,
                () -> catalog,
                authority,
                workers,
                new ResultSanitizer(new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                2,
                64,
                null,
                TestBestieEmitter.DISCARD);
    }
}
