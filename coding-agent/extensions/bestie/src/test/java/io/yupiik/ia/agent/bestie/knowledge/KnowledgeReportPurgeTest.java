/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieKnowledgeProducer;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgeReportPurgeTest {
    @TempDir
    private Path home;

    @Test
    void productionForgetCleansDependentReportProjectionBeforeAcknowledgment() {
        exercise(false);
    }

    @Test
    void failedProjectionCleanupRemainsPendingAndResumesAfterRestart() {
        exercise(true);
    }

    private void exercise(final boolean failCleanup) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var sources = new LearningSources(records, support.mapper());
            final var reportsHome = home.resolve("bestie");
            final var reports = support.reports(reportsHome, ArtifactTestSupport.budget());
            final var destination = new KnowledgePolicy.Destination("fixture", "account");
            final var policy = new KnowledgePolicy(
                    List.of(new KnowledgePolicy.Binding("private", "1", List.of(destination), true, true, 100000)));
            final var item = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "human", "Prefer narrow tests.", "owner-global"),
                            policy,
                            destination,
                            support.clock().instant())
                    .itemId();
            knowledge.pin(
                    "pin",
                    "pin",
                    "project",
                    "",
                    destination,
                    Set.of(item),
                    24000,
                    support.clock().instant());
            final var parents =
                    Set.copyOf(records.entries("knowledge-pin").getFirst().digests());
            final var report = reports.publishDependent(
                    "report",
                    records.revision(),
                    new ReportService.Context("task", "run", "invocation", "attempt", "r1"),
                    "Derived report",
                    "Summary",
                    null,
                    "<html><body><p>Controlled derived text.</p></body></html>".getBytes(StandardCharsets.UTF_8),
                    parents);
            final var projection = reportsHome
                    .resolve("reports/tasks/task/runs/run")
                    .resolve(report.reportId())
                    .resolve("index.html");
            assertTrue(Files.exists(projection));
            final var owner = new BestieKnowledgeManagementService.OwnerIntent("forget", "owner-action");
            final var gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
            final var management = failCleanup
                    ? new BestieKnowledgeManagementService(
                            records,
                            knowledge,
                            sources,
                            () -> {
                                throw new IllegalStateException("projection participant unavailable");
                            },
                            new BestieOwnedSessionPurge(records, gate))
                    : new BestieKnowledgeProducer().knowledgeManagement(records, knowledge, sources, reports, gate);
            final BestieKnowledgeManagementService.Receipt receipt;
            if (failCleanup) {
                assertThrows(IllegalStateException.class, () -> management.forget(owner, records.revision(), item));
                assertTrue(Files.exists(projection), "Cleanup has not been acknowledged");
                assertTrue(records.entries("knowledge-management-receipt").isEmpty());
                assertThrows(RuntimeException.class, () -> reports.content(report.reportId()));
                final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
                final var restarted = new BestieKnowledgeProducer()
                        .knowledgeManagement(
                                restored,
                                new BestieKnowledgeService(restored),
                                new LearningSources(restored, support.mapper()),
                                reports,
                                new ServiceAdmissionGate(
                                        home, new BestieJournal(home.resolve("journal")), support.mapper()));
                receipt = restarted.forget(owner, restored.revision(), item);
                assertEquals(receipt, restarted.forget(owner, 0, item));
            } else {
                receipt = management.forget(owner, records.revision(), item);
                assertEquals(receipt, management.forget(owner, 0, item));
            }
            assertEquals("forget", receipt.operation());
            assertFalse(Files.exists(projection), "No maintenance tick is needed to remove the controlled HTML copy");
            reports.recover();
            assertFalse(Files.exists(projection), "Recovery cannot resurrect excluded report content");
            assertThrows(RuntimeException.class, () -> reports.content(report.reportId()));
        }
    }
}
