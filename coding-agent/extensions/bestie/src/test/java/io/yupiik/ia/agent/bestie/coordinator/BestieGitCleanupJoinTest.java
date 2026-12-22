/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPolicy;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitReadOnlyReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitResourceReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitService;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Synthetic worker receipts isolate the independent controller cleanup gate; no process-death claim. */
class BestieGitCleanupJoinTest {
    @TempDir
    Path home;

    @ParameterizedTest
    @ValueSource(strings = {"completed", "waiting", "failed", "cancelled", "unaccepted", "orphan-unaccepted"})
    void workerClosureCannotPublishAnOutcomeUntilExactGitCleanupIsDurable(final String mode) throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        support.mapper(),
                        () -> {
                            throw new AssertionError("Accepted work must not launch again");
                        },
                        TestBestieEmitter.DISCARD)) {
            final var mapper = support.mapper();
            final var clock = Clock.systemUTC();
            final var now = clock.instant();
            final var journal = support.journal();
            final var records = new KnowledgeRecords(journal, mapper);
            final var gate = new ServiceAdmissionGate(home, journal, mapper);
            final var secrets = new SecretRegistry(null, List.of(), null, List.of());
            final var policy = new BestieGitPolicy(
                    () -> {
                        throw new AssertionError("No Git admission during recovery");
                    },
                    () -> {
                        throw new AssertionError("No vault during recovery");
                    },
                    mapper);
            final var task = mapper.fromString(TaskDefinition.class, """
                {"name":"Audit","agent":"auditor","project":"project","prompt":"Audit",
                 "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
                 "restrictions":{"tools":["read"]},
                 "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                           "maxRequests":8,"maxInputTokens":1000,"maxOutputTokens":1000,"maxToolCalls":8,
                           "maxResultBytes":65536,"maxArtifactBytes":65536},
                 "continuation":{"maxInvocations":3,"minDelay":"PT1M","defaultDelay":"PT2M"}}
                """);
            final var limits = new RunBudgetLedger.Limits(now.plusSeconds(3600).toString(), 3, 8, 1000, 1000, 8);
            final var spec = new CoordinatorModels.RunSpec(
                    "audit",
                    "task-v1",
                    "config-v1",
                    task,
                    Map.of(),
                    Map.of(
                            BestieGitPolicy.PIN,
                            mapper.toString(new BestieGitPolicy.Pin(Map.of(
                                    "origin",
                                    new BestieGitPolicy.Selected(
                                            new BestieGitPolicy.Grant(
                                                    "v1",
                                                    true,
                                                    "origin",
                                                    "https://127.0.0.1/repo.git",
                                                    "read",
                                                    true,
                                                    null,
                                                    null,
                                                    null),
                                            null))))),
                    List.of("workspace:project"),
                    now.toString(),
                    limits,
                    "agent-task",
                    null);
            final var outcome = new TaskOutcome(
                    mode.equals("waiting")
                            ? TaskOutcome.Status.WAITING
                            : mode.equals("failed") ? TaskOutcome.Status.FAILED : TaskOutcome.Status.COMPLETED,
                    "Accepted result",
                    List.of(),
                    List.of(),
                    null,
                    null,
                    null);
            final var unaccepted = mode.endsWith("unaccepted");
            final var accepted = new CoordinatorModels.Run(
                    "run",
                    spec,
                    "manual",
                    "intent",
                    unaccepted ? RunStatus.RECONCILIATION_REQUIRED : RunStatus.FINISHING,
                    1,
                    1,
                    true,
                    mode.equals("cancelled") || unaccepted,
                    "attempt",
                    mode.equals("unaccepted") ? workers.boot() : "old-boot",
                    123,
                    now.toString(),
                    now.plusSeconds(30).toString(),
                    now.plusSeconds(300).toString(),
                    mode.equals("waiting") ? now.plusSeconds(120).toString() : null,
                    unaccepted ? null : outcome,
                    Map.of(),
                    null);
            final var identity = new BestieGitSessionBinding.InvocationIdentity(
                    accepted.id(),
                    accepted.attempt(),
                    accepted.generation(),
                    accepted.boot(),
                    accepted.pid(),
                    accepted.processStart());
            final var ledger = new RunBudgetLedger(journal, clock);
            ledger.open("open", "run", limits);
            ledger.beginInvocation("invocation", "run");
            final var charged = ledger.state("run");
            gate.workerHandoff("attempt", 1)
                    .closeVerified(() -> "v2/" + "a".repeat(64) + "/0/yca-task-scope/effects-resolved");
            new CoordinatorRecords(journal, mapper)
                    .publish(
                            journal.snapshot().revision(),
                            new CoordinatorModels.Commit(Map.of("run", accepted), Map.of(), Map.of(), Map.of()));
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    BestieGitResourceReceipt.KIND,
                    "attempt",
                    new BestieGitResourceReceipt(1, identity, false));
            final var authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String id,
                        final TaskDefinition definition,
                        final Map<String, TaskDefinition.Value> inputs) {
                    throw new AssertionError("Accepted work must not be readmitted");
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec selected) {
                    throw new AssertionError("Accepted work must not dispatch");
                }
            };
            try (final var git = new BestieGitService(
                            home,
                            policy,
                            secrets,
                            clock,
                            null,
                            records,
                            gate,
                            new BestieGitPublicationLedger(journal, mapper, clock),
                            () -> {
                                throw new AssertionError("Read must not construct publisher");
                            });
                    final var owner = new BestieCoordinator(
                            journal,
                            mapper,
                            clock,
                            () -> new CoordinatorModels.Catalog("config-v1", Map.of(), Map.of()),
                            authority,
                            workers,
                            new ResultSanitizer(new PersistentContentSecrets(secrets)),
                            1,
                            64,
                            git,
                            TestBestieEmitter.DISCARD)) {
                owner.tick();
                assertEquals(accepted.status(), owner.task("run").status());
                assertTrue(owner.task("run").claimsHeld());
                assertTrue(owner.serviceGate().workerKnownClosed("attempt", 1));
                assertFalse(owner.serviceWorkersKnownEmpty(), "Worker closure cannot discharge controller sockets");
                final var substituted = new BestieGitSessionBinding.InvocationIdentity(
                        identity.run(),
                        identity.attempt(),
                        identity.generation() + 1,
                        identity.boot(),
                        identity.pid(),
                        identity.processStart());
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        BestieGitResourceReceipt.KIND,
                        "attempt",
                        new BestieGitResourceReceipt(1, substituted, true));
                owner.tick();
                assertEquals(
                        accepted.status(), owner.task("run").status(), "Wrong-generation cleanup is not authority");
                assertFalse(owner.serviceWorkersKnownEmpty(), "Service proof must match the exact worker too");
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        BestieGitResourceReceipt.KIND,
                        "attempt",
                        new BestieGitResourceReceipt(1, identity, true));
                owner.tick();
                assertEquals(
                        accepted.status(), owner.task("run").status(), "Resource-only proof is not effect authority");
                assertTrue(owner.task("run").claimsHeld(), "Worker effects-resolved cannot bypass Git debt");
                final var upstream = URI.create("https://127.0.0.1/repo.git").toASCIIString();
                final var fingerprint = KnowledgeCatalog.claimDigest(
                        "git-actual-grants-v1\n6:origin:" + upstream.length() + ":" + upstream + ":false\n");
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        BestieGitReadOnlyReceipt.KIND,
                        "attempt",
                        new BestieGitReadOnlyReceipt(
                                1,
                                identity,
                                "session",
                                fingerprint,
                                "scope-user",
                                BestieGitReadOnlyReceipt.State.PENDING));
                owner.tick();
                assertEquals(accepted.status(), owner.task("run").status(), "Lost pending scope stays debt");
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        BestieGitReadOnlyReceipt.KIND,
                        "attempt",
                        new BestieGitReadOnlyReceipt(
                                1,
                                identity,
                                "session",
                                fingerprint,
                                "scope-user",
                                BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY));
                owner.tick();
                assertEquals(
                        switch (mode) {
                            case "waiting" -> RunStatus.WAITING;
                            case "failed" -> RunStatus.FAILED;
                            case "cancelled", "unaccepted" -> RunStatus.CANCELLED;
                            case "orphan-unaccepted" -> RunStatus.RECONCILIATION_REQUIRED;
                            default -> RunStatus.SUCCEEDED;
                        },
                        owner.task("run").status());
                assertEquals(
                        mode.equals("waiting") || mode.equals("orphan-unaccepted"),
                        owner.task("run").claimsHeld());
                assertTrue(owner.serviceWorkersKnownEmpty());
                assertEquals(charged, ledger.state("run"));
                if (!unaccepted) {
                    assertEquals(outcome, owner.outcome("run"));
                }
            }
        }
    }
}
