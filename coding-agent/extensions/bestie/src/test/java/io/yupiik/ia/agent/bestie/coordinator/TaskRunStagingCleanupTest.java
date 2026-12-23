/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Catalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportOutputService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.service.BestieRunRetention;
import io.yupiik.ia.agent.bestie.service.TaskRunCleanup;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskRunStagingCleanupTest {
    @TempDir
    Path home;

    @Test
    void taskGcRequiresCleanupProofForEarlierStagingAfterRestart() throws Exception {
        final var unowned = Files.createDirectories(
                        home.resolve("report-staging").resolve("other-owner"))
                .resolve("keep.html");
        Files.writeString(unowned, "other owner");
        try (final var support = new ArtifactTestSupport(home)) {
            final var journal = support.journal();
            final var mapper = support.mapper();
            final var now = support.clock().instant();
            final var task = mapper.fromString(TaskDefinition.class, """
                    {"name":"Report","reports":{"enabled":true}}
                    """);
            final var spec = new RunSpec(
                    "task",
                    "r1",
                    "config",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of(),
                    now.toString(),
                    new RunBudgetLedger.Limits(now.plus(Duration.ofDays(1)).toString(), 2, 2, 100, 100, 0),
                    "task",
                    null);
            final var specification = BestieConfigurationFingerprint.digest(mapper, spec);
            final var records = new CoordinatorRecords(journal, mapper);
            final var id = BestieCoordinator.hash("run");
            final var first = run(id, spec, RunStatus.RUNNING, 1, "first");
            final var last = run(id, spec, RunStatus.CANCELLED, 2, "second");
            final var firstBinding = BestieCoordinator.hash(mapper.toString(List.of(
                    "report-staging-cleanup-v1",
                    id,
                    first.generation(),
                    first.invocation(),
                    first.attempt(),
                    specification)));
            final var lastBinding = BestieCoordinator.hash(mapper.toString(List.of(
                    "report-staging-cleanup-v1",
                    id,
                    last.generation(),
                    last.invocation(),
                    last.attempt(),
                    specification)));
            final var receipts = Map.of(id, new CoordinatorModels.Receipt("request-binding", id));
            records.publish(journal.snapshot().revision(), new Commit(Map.of(id, first), Map.of(), receipts, Map.of()));
            stage(support, firstBinding, "report-staging-tracked", false);
            stage(support, firstBinding, "report-staging-intent", false);
            stage(support, lastBinding, "report-staging-tracked", false);
            records.publish(
                    journal.snapshot().revision(),
                    new Commit(
                            Map.of(id, last),
                            Map.of(),
                            receipts,
                            Map.of(id, new TerminalTransition(2, now.toString()))));
            final var inbox = new InboxService(journal, mapper, support.clock(), support.scanner(), Duration.ofDays(7));
            new BestieRunDelivery(journal, mapper, inbox, support.clock(), TestBestieEmitter.DISCARD).deliver(id);
            final var sequence = TaskRunCleanup.prepareDeletion(journal, mapper, "remove", "task");
            journal.commit(
                    "ci-remove",
                    journal.snapshot().revision(),
                    "config-intent",
                    "remove",
                    mapper.toBytes(Map.of("cleanupSequence", sequence)));
            journal.commit(
                    "applied",
                    journal.snapshot().revision(),
                    "config-result",
                    "remove",
                    mapper.toBytes(Map.of("status", "applied")));

            try (final var coordinator = new BestieCoordinator(
                    journal,
                    mapper,
                    support.clock(),
                    () -> new Catalog("config", Map.of(), Map.of()),
                    new AdmissionAuthority() {
                        @Override
                        public Pin authorize(
                                final Catalog catalog,
                                final String taskId,
                                final TaskDefinition definition,
                                final Map<String, TaskDefinition.Value> inputs) {
                            throw new AssertionError("Cleanup must not admit work");
                        }

                        @Override
                        public void revalidate(final RunSpec runSpec) {
                            throw new AssertionError("Cleanup must not dispatch work");
                        }
                    },
                    WorkerLauncher.create(
                            home.resolve("control"),
                            mapper,
                            () -> {
                                throw new AssertionError("Cleanup must not launch workers");
                            },
                            TestBestieEmitter.DISCARD),
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    1,
                    4,
                    null,
                    TestBestieEmitter.DISCARD)) {
                final var cleanup = new TaskRunCleanup(
                        journal,
                        mapper,
                        new BestieRunRetention(journal, mapper, support.clock(), 1000),
                        coordinator,
                        support.reports(home, ArtifactTestSupport.budget()),
                        inbox,
                        new BestieOwnedSessionPurge(new KnowledgeRecords(journal, mapper), coordinator.serviceGate()));
                final var rules = new RetentionRules(Duration.ofDays(7));
                assertTrue(cleanup.resume(journal.snapshot(), rules), "The prior intent has no cleanup receipt");
                assertTrue(records.read().state().runs().containsKey(id));
                assertFalse(coordinator.retireExpiredRun(id, true), "Retirement cannot bypass the staging hold");
                assertEquals("other owner", Files.readString(unowned));
                assertFalse(journal.snapshot().entries().stream()
                        .anyMatch(e -> e.kind().equals("report-staging-cleanup")));

                // Simulate observing a durable receipt from the original staging owner, not a sweep by GC.
                stage(support, firstBinding, "report-staging-cleanup", true);
                assertFalse(coordinator.cleanupSettledReportStaging(id, 1, specification));
                final var proved = journal.snapshot().revision();
                assertTrue(coordinator.cleanupSettledReportStaging(id, 2, specification));
                assertTrue(coordinator.cleanupSettledReportStaging(id, 2, specification));
                assertEquals(proved, journal.snapshot().revision(), "Reading settled proof must be idempotent");
                final var limit = journal.snapshot().entries().size();
                int turns = 0;
                while (cleanup.resume(journal.snapshot(), rules)) {
                    assertTrue(++turns <= limit, "History cleanup failed to converge");
                }
                assertFalse(records.read().state().runs().containsKey(id));
                assertEquals("other owner", Files.readString(unowned));
            }
        }
    }

    @Test
    void ownedStagingCloseWaitsForDeletionAndCanBeRetried() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var budget = ArtifactTestSupport.budget();
            final var output = new ReportOutputService(support.reports(home, budget), budget, support.clock());
            final var root = home.resolve("staging");
            final var context = new ReportService.Context("task", "run", "inv", "attempt", "v1");
            final var limits = new ReportOutputService.OutputContext(
                    true, "/reports", ReportService.MEDIA_TYPE, 4096, 16384, 5, 2000, null, "http-disabled");
            try (final var attempt = output.admit(context, root, limits)) {
                final var stage = attempt.write("result.html", "<p>Result</p>".getBytes(StandardCharsets.UTF_8));
                final var staged = root.resolve(stage.id() + ".html");
                final var link = Files.createLink(home.resolve("hold.html"), staged);
                try {
                    assertThrows(BestieJournal.JournalException.class, attempt::close);
                    assertTrue(Files.exists(staged));
                } finally {
                    Files.delete(link);
                }
                final var unknown = Files.writeString(root.resolve("unknown.html"), "not owned");
                try {
                    assertThrows(BestieJournal.JournalException.class, attempt::close);
                    assertFalse(Files.exists(staged));
                    assertEquals("not owned", Files.readString(unknown));
                } finally {
                    Files.delete(unknown);
                }
                assertDoesNotThrow(attempt::close);
                assertDoesNotThrow(attempt::close);
            }
        }
    }

    private static Run run(
            final String id, final RunSpec spec, final RunStatus status, final int generation, final String attempt) {
        return new Run(
                id,
                spec,
                "manual",
                id,
                status,
                generation,
                generation,
                !status.terminal(),
                false,
                attempt,
                "previous-boot",
                0,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                null);
    }

    private static void stage(
            final ArtifactTestSupport support, final String binding, final String kind, final boolean deleted) {
        final BestieJournal journal = support.journal();
        journal.commit(
                BestieCoordinator.hash(kind + ":" + binding),
                journal.snapshot().revision(),
                kind,
                binding,
                support.mapper()
                        .toBytes(
                                deleted
                                        ? Map.of("version", 1, "binding", binding, "deleted", true)
                                        : Map.of("version", 1, "binding", binding)));
    }
}
