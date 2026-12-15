/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportRunBudgetTest {
    @TempDir
    private Path directory;

    @Test
    void publicationAndDeliveryUseCommittedReferencesWithoutReexecution() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            final var budget = fixture.budget();
            final var reports = support.reports(directory.resolve("home"), budget);
            final var context = budget.context("run", 1);
            final var before = support.journal().snapshot().revision();
            final var reference = reports.publish(
                    "publish",
                    before,
                    context,
                    "Owner result",
                    "Summary",
                    Duration.ofMillis(500),
                    "<p>Safe report</p>".getBytes(StandardCharsets.UTF_8));
            assertEquals(
                    reference,
                    reports.publish(
                            "publish",
                            before,
                            context,
                            "Owner result",
                            "Summary",
                            Duration.ofMillis(500),
                            "<p>Safe report</p>".getBytes(StandardCharsets.UTF_8)));
            assertEquals(List.of(reference.reportId()), budget.references("run"));
            assertEquals(
                    1,
                    support.journal().snapshot().entries().stream()
                            .filter(entry -> entry.kind().equals("run-report-budget"))
                            .count());
            fixture.record(RunStatus.SUCCEEDED, false, true);
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofSeconds(20));
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED, delivery.deliver("run").status());
            assertEquals(
                    BestieRunDelivery.Status.UNCHANGED, delivery.deliver("run").status());
            assertEquals(1, inbox.list("owner", false, false).size());
            assertTrue(inbox.list("owner", false, false).toString().contains(reference.reportId()));
            assertEquals(
                    0,
                    new RunBudgetLedger(support.journal(), support.clock())
                            .state("run")
                            .requests()
                            .size());
        }
    }

    @Test
    void failedOrClosedReservationsRemainChargedAndCannotBeRefundedByRestart() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100);
            final var budget = fixture.budget();
            final var context = budget.context("run", 1);
            try (final var reservation = budget.reserve(context, 70, 0)) {
                assertThrows(BestieJournal.JournalException.class, () -> reservation.committed("forged", 1));
            }
            final var restarted = fixture.budget();
            final var failure =
                    assertThrows(BestieJournal.JournalException.class, () -> restarted.reserve(context, 31, 0));
            assertEquals("budget-exhausted", failure.code());
            try (final var remainder = restarted.reserve(context, 30, 0)) {
                assertEquals(support.journal().snapshot().revision(), remainder.publicationRevision(0));
            }
        }
    }

    @Test
    void generationCancellationLeaseAndRevocationFenceNewReservations() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 10000);
            final var budget = fixture.budget();
            assertThrows(BestieJournal.JournalException.class, () -> budget.context("run", 2));
            final var context = budget.context("run", 1);
            fixture.record(RunStatus.CANCELLATION_PENDING, true, true);
            final var before = support.journal().snapshot().revision();
            assertThrows(BestieJournal.JournalException.class, () -> budget.reserve(context, 1, 1));
            assertEquals(before, support.journal().snapshot().revision());
            fixture.record(RunStatus.RUNNING, false, true);
            fixture.enabled.set(false);
            assertThrows(BestieJournal.JournalException.class, () -> budget.reserve(context, 1, 1));
            fixture.enabled.set(true);
            support.clock().set(62000);
            assertThrows(BestieJournal.JournalException.class, () -> budget.reserve(context, 1, 1));
        }
    }

    private static final class Fixture {
        private final ArtifactTestSupport support;
        private final CoordinatorModels.RunSpec spec;
        private final AtomicBoolean enabled = new AtomicBoolean(true);

        private Fixture(final ArtifactTestSupport support, final long bytes) {
            this.support = support;
            final var task = support.mapper().fromString(TaskDefinition.class, """
                {"name":"Read","agent":"reader","project":"project","prompt":"Read",
                 "executionPolicy":"read","mode":"BUILD","modelRef":"$p/m",
                 "limits":{"maxArtifactBytes":%d},
                 "reports":{"enabled":true,"maxReportBytes":4096,"retention":"PT10S"}}
                """.formatted(bytes));
            final var limits = new RunBudgetLedger.Limits("1970-01-01T00:05:00Z", 2, 2, 100, 100, 2);
            spec = new CoordinatorModels.RunSpec(
                    "task",
                    "task-v1",
                    "config-v1",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of("workspace:project"),
                    "1970-01-01T00:00:01Z",
                    limits,
                    "agent",
                    null);
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.open("budget-open", "run", limits);
            ledger.beginInvocation("budget-start", "run");
            record(RunStatus.RUNNING, false, true);
        }

        private ReportRunBudget budget() {
            return new ReportRunBudget(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    new AdmissionAuthority() {
                        @Override
                        public Pin authorize(
                                final CoordinatorModels.Catalog catalog,
                                final String taskId,
                                final TaskDefinition task,
                                final Map<String, TaskDefinition.Value> inputs) {
                            throw new AssertionError("Report publication must not admit or execute another run");
                        }

                        @Override
                        public void revalidate(final CoordinatorModels.RunSpec admitted) {
                            assertEquals(spec, admitted);
                        }
                    },
                    enabled::get,
                    new ReportService.Policy(4096, 2, 1048576, 20, 1000, "policy-v1"));
        }

        private void record(final RunStatus status, final boolean cancelled, final boolean claims) {
            final var run = new CoordinatorModels.Run(
                    "run",
                    spec,
                    "manual",
                    "intent",
                    status,
                    1,
                    1,
                    claims,
                    cancelled,
                    "attempt",
                    "boot",
                    0,
                    null,
                    "1970-01-01T00:01:00Z",
                    "1970-01-01T00:02:00Z",
                    null,
                    new TaskOutcome(
                            TaskOutcome.Status.COMPLETED,
                            "Result",
                            List.of("forged-report"),
                            List.of(),
                            null,
                            null,
                            null),
                    Map.of(),
                    null);
            final var revision = support.journal().snapshot().revision();
            support.journal()
                    .commit(
                            "state-" + revision,
                            revision,
                            "coordinator",
                            "state",
                            support.mapper()
                                    .toBytes(new CoordinatorModels.State(Map.of("run", run), Map.of(), Map.of())));
        }
    }
}
