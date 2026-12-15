/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerReportSubmissionTest {
    @TempDir
    private Path directory;

    @Test
    void publicationDiagnosticsKeepKnownCodesButDoNotEchoUnknownValues() {
        final var rejected = WorkerReportProtocol.rejection("unsafe-report");
        assertEquals(WorkerReportProtocol.Status.REJECTED, rejected.status());
        assertEquals("unsafe-report", rejected.failureCode());
        final var unknown = WorkerReportProtocol.rejection("private report payload");
        assertEquals(WorkerReportProtocol.Status.FAILED, unknown.status());
        assertEquals("report-publication-failed", unknown.failureCode());
        assertNull(unknown.report());
    }

    @Test
    void requestedRetentionIsCappedAtTheFixedAdmissionDeadline() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                support.clock().set(1001);
                final var submission = submission("result", "<p>Result</p>", 1000L);
                final var published = adapter.submit(fixture.request(submission));
                assertEquals(WorkerReportProtocol.Status.COMMITTED, published.status());
                assertEquals(2000L, published.report().expiresAt());
                assertEquals(
                        published.report(),
                        adapter.submit(fixture.request(submission)).report());
            }
        }
    }

    @Test
    void typedFramesAndLostResponseRecoverOneImmutableReceiptWithoutPaidWork() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                final var submission = submission("result", "<p>Result<script>unsafe()</script></p>", null);
                final var encoded = new ByteArrayOutputStream();
                WorkerProtocol.write(support.mapper(), fixture.request(submission), new DataOutputStream(encoded));
                final var request = WorkerProtocol.read(
                        support.mapper(),
                        WorkerReportProtocol.Request.class,
                        new DataInputStream(new ByteArrayInputStream(encoded.toByteArray())));
                final var first = adapter.submit(request); // simulate losing this response
                assertEquals(WorkerReportProtocol.Status.COMMITTED, first.status());
                final var revision = fixture.revision();
                support.clock().set(1001);
                final var duplicate = adapter.submit(fixture.request(submission));
                assertEquals(first.report(), duplicate.report());
                assertEquals(revision, fixture.revision());
                assertEquals(2, fixture.charges()); // staging plus publication envelope
                assertEquals(2, fixture.authenticated.get());
                assertTrue(duplicate.projectionReady());
                final var safe =
                        new String(fixture.reports.content(first.report().reportId()), StandardCharsets.UTF_8);
                assertFalse(safe.contains("unsafe()"));
                assertTrue(safe.contains("Content-Security-Policy"));
                assertEquals(List.of(first.report().reportId()), fixture.budget.references("run"));
                assertEquals(RunStatus.RUNNING, fixture.run().status());
                assertTrue(new RunBudgetLedger(support.journal(), support.clock())
                        .state("run")
                        .requests()
                        .isEmpty());
                final var changed = adapter.submit(fixture.request(submission("result", "Changed", null)));
                assertEquals(WorkerReportProtocol.Status.REJECTED, changed.status());
                assertEquals(revision, fixture.revision());
            }
            try (final var staged = Files.list(directory.resolve("stage"))) {
                assertEquals(0, staged.count());
            }
        }
    }

    @Test
    void authenticatedEnvelopeAndCurrentAttemptAreBothMandatoryEvenForDuplicateReceipts() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                final var submission = submission("result", "<p>Result</p>", null);
                final var original = fixture.request(submission).authority();
                for (final var bad : List.of(
                        fixture.envelope("wrong", "attempt", 1),
                        fixture.envelope("credential", "old-attempt", 1),
                        fixture.envelope("credential", "attempt", 2))) {
                    final var denial = adapter.submit(new WorkerReportProtocol.Request(bad, submission));
                    assertEquals(WorkerReportProtocol.Status.UNAVAILABLE, denial.status());
                    assertEquals(ReportRevocation.Reason.CONTROL_BINDING_MISMATCH, denial.revocationReason());
                    final var workerReply =
                            WorkerProtocol.ReportResult.of(denial).result();
                    assertEquals("revoked", workerReply.failureCode());
                    assertNull(workerReply.revocationReason());
                    assertNull(workerReply.report());
                }
                assertEquals(0, fixture.charges());
                assertTrue(fixture.reports.list().isEmpty());
                fixture.authenticatedPeer.set(false);
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(new WorkerReportProtocol.Request(original, submission))
                                .status());
                assertEquals(0, fixture.charges());
                fixture.authenticatedPeer.set(true);
                assertEquals(
                        WorkerReportProtocol.Status.COMMITTED,
                        adapter.submit(fixture.request(submission)).status());
                fixture.generation = 2;
                fixture.record();
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(fixture.request(submission)).status());
                fixture.generation = 1;
                fixture.attempt = "replacement";
                fixture.record();
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(fixture.request(submission)).status());
                assertEquals(2, fixture.charges());
            }
        }
    }

    @Test
    void revocationCancellationLeaseAndAdmissionExpiryDenyNewAndDuplicateOutput() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                final var request = fixture.request(submission("result", "Result", null));
                assertEquals(
                        WorkerReportProtocol.Status.COMMITTED,
                        adapter.submit(request).status());
                fixture.enabled.set(false);
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                fixture.enabled.set(true);
                fixture.cancelled = true;
                fixture.record();
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                fixture.cancelled = false;
                fixture.lease = "1970-01-01T00:00:01Z";
                fixture.record();
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                fixture.lease = "1970-01-01T00:01:00Z";
                fixture.record();
                support.clock().set(2000);
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                support.clock().set(1001);
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                assertEquals(2, fixture.charges());
            }
        }
    }

    @Test
    void expiryAndParentPurgeCannotResurrectPublicationOrIndependentSafetyAccounting() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var parent = support.journal().commit("source", 0, "knowledge", "source", new byte[] {1});
            final var fixture = new Fixture(support, 100000);
            try (final var adapter = fixture.adapter(Set.copyOf(parent.digests()), fixture::revision)) {
                final var request = fixture.request(submission("result", "Private-derived result", null));
                final var result = adapter.submit(request);
                assertEquals(WorkerReportProtocol.Status.COMMITTED, result.status());
                support.journal().purge("purge-source", fixture.revision(), Set.copyOf(parent.digests()));
                fixture.reports.recover();
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> fixture.reports.content(result.report().reportId()));
                final var denied = adapter.submit(request);
                assertEquals(WorkerReportProtocol.Status.UNAVAILABLE, denied.status());
                assertEquals(ReportRevocation.Reason.INPUT_PURGED, denied.revocationReason());
                assertEquals(2, fixture.charges());
                assertEquals(RunStatus.RUNNING, fixture.run().status());
            }
        }
    }

    @Test
    void reportExpiryIsIndependentOfActiveAttemptAndLostResponseDoesNotRefreshIt() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                final var request = fixture.request(submission("result", "Result", 100L));
                final var result = adapter.submit(request);
                assertEquals(1100, result.report().expiresAt());
                support.clock().set(1100);
                // The retry itself must observe and durably fence expiry, without an earlier content read.
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> fixture.reports.content(result.report().reportId()));
                support.clock().set(1001);
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                assertEquals(2, fixture.charges());
            }
        }
    }

    @Test
    void oversizedUnsafeMetadataAndContentCannotEscapeQuotaOrBecomePublishedReferences() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                assertEquals(
                        "report-too-large",
                        adapter.submit(fixture.request(submission("big", "x".repeat(4097), null)))
                                .failureCode());
                assertEquals(
                        "report-too-large",
                        adapter.submit(fixture.request(submission("utf8", "\u20ac".repeat(1400), null)))
                                .failureCode());
                assertEquals(0, fixture.charges());
                final var unsafe = adapter.submit(fixture.request(submission("secret", "<p>owner-secret</p>", null)));
                assertEquals(WorkerReportProtocol.Status.REJECTED, unsafe.status());
                assertEquals("secret-bearing-content", unsafe.failureCode());
                assertNull(unsafe.report());
                assertEquals(2, fixture.charges()); // rejected sanitizer processing remains charged
                assertTrue(fixture.budget.references("run").isEmpty());
                assertEquals(
                        WorkerReportProtocol.Status.COMMITTED,
                        adapter.submit(fixture.request(submission("good", "Safe", null)))
                                .status());
                final var exhausted = adapter.submit(fixture.request(submission("third", "Safe", null)));
                assertEquals("budget-exhausted", exhausted.failureCode());
                assertEquals(1, fixture.budget.references("run").size());
                assertFalse(support.journal().snapshot().entries().toString().contains("owner-secret"));
            }
        }
    }

    @Test
    void conflictRetryAndProjectionFailureHaveIndependentPublicationStatus() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            final var stale = new AtomicBoolean(true);
            try (final var adapter = fixture.adapter(Set.of(), () -> stale.get() ? 0 : fixture.revision())) {
                final var request = fixture.request(submission("result", "Result", null));
                assertEquals(
                        WorkerReportProtocol.Status.CONFLICT,
                        adapter.submit(request).status());
                assertEquals(1, fixture.charges());
                final var obstruction = directory.resolve("home/state/reports.json");
                Files.createDirectories(obstruction);
                Files.setPosixFilePermissions(directory.resolve("home"), PosixFilePermissions.fromString("rwx------"));
                Files.setPosixFilePermissions(obstruction.getParent(), PosixFilePermissions.fromString("rwx------"));
                stale.set(false);
                final var committed = adapter.submit(request);
                assertEquals(WorkerReportProtocol.Status.COMMITTED, committed.status());
                assertEquals("projection-pending", committed.failureCode());
                assertFalse(committed.projectionReady());
                assertNotNull(committed.report());
                assertEquals(RunStatus.RUNNING, fixture.run().status());
                assertEquals(2, fixture.charges());
                Files.delete(obstruction);
                final var repaired = adapter.submit(request);
                assertEquals(WorkerReportProtocol.Status.COMMITTED, repaired.status());
                assertEquals(committed.report(), repaired.report());
                assertTrue(repaired.projectionReady());
                assertEquals(2, fixture.charges());
            }
        }
    }

    @Test
    void insufficientSharedArtifactBudgetRejectsBeforePublicationAndCloseDoesNotRefund() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100);
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                final var result = adapter.submit(fixture.request(submission("result", "Result", null)));
                assertEquals(WorkerReportProtocol.Status.REJECTED, result.status());
                assertEquals("budget-exhausted", result.failureCode());
                assertEquals(1, fixture.charges());
                assertTrue(fixture.budget.references("run").isEmpty());
            }
            assertEquals(1, fixture.charges());
        }
    }

    @Test
    void retryAfterAdapterRecreationRecoversDurablePublicationWithoutAnotherPublicationCharge() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            final var request = fixture.request(submission("result", "Result", null));
            final ReportService.Reference committed;
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                committed = adapter.submit(request).report();
            }
            support.clock().set(1500);
            try (final var restarted = fixture.adapter(Set.of(), fixture::revision)) {
                final var recovered = restarted.submit(request);
                assertEquals(WorkerReportProtocol.Status.COMMITTED, recovered.status());
                assertEquals(committed, recovered.report());
                assertEquals(2, fixture.charges()); // recovered receipt allocates no new stage or publication
                assertEquals(1, fixture.budget.references("run").size());
            }
        }
    }

    @Test
    void recreatedProtocolRejectsChangedDurableRequestEvenWhenEarlierExpiryWouldFit() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            final var original = submission("result", "Result", 100L);
            final ReportService.Reference committed;
            try (final var adapter = fixture.adapter(Set.of(), fixture::revision)) {
                committed = adapter.submit(fixture.request(original)).report();
                assertNotNull(committed);
            }
            support.clock().set(1050);
            for (final var changed : List.of(
                    submission("result", "Result", null),
                    submission("result", "Result", 101L),
                    submission("result", "Changed", 100L),
                    new WorkerReportProtocol.Submission("result", "Result", "Title ", "Summary", 100L),
                    new WorkerReportProtocol.Submission("result", "Result", "Title", "Summary ", 100L))) {
                try (final var restarted = fixture.adapter(Set.of(), fixture::revision)) {
                    assertEquals(
                            WorkerReportProtocol.Status.REJECTED,
                            restarted.submit(fixture.request(changed)).status());
                }
            }
            try (final var restarted = fixture.adapter(Set.of("changed"), fixture::revision)) {
                assertEquals(
                        WorkerReportProtocol.Status.REJECTED,
                        restarted.submit(fixture.request(original)).status());
            }
            try (final var restarted = fixture.adapter(Set.of(), fixture::revision)) {
                assertEquals(
                        committed, restarted.submit(fixture.request(original)).report());
            }
            assertEquals(2, fixture.charges());
            assertEquals(1, fixture.budget.references("run").size());
        }
    }

    @Test
    void noWorkerPathsAndUnsafeControllerStageLinksOrOversizedSnapshotsAreNeverFollowed() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            final var stale = new AtomicBoolean(true);
            try (final var adapter = fixture.adapter(Set.of(), () -> stale.get() ? 0 : fixture.revision())) {
                final var request = fixture.request(submission("result", "Result", null));
                assertEquals(
                        WorkerReportProtocol.Status.CONFLICT,
                        adapter.submit(request).status());
                final Path stage;
                try (final var staged = Files.list(directory.resolve("stage"))) {
                    stage = staged.findFirst().orElseThrow();
                }
                stale.set(false);
                Files.writeString(stage, "x".repeat(4097));
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                final var outside = directory.resolve("outside.html");
                Files.writeString(outside, "Do not read or overwrite");
                Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("rw-------"));
                Files.delete(stage);
                Files.createSymbolicLink(stage, outside);
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                assertEquals("Do not read or overwrite", Files.readString(outside));
                Files.delete(stage);
                Files.createLink(stage, outside);
                assertEquals(
                        WorkerReportProtocol.Status.UNAVAILABLE,
                        adapter.submit(request).status());
                assertEquals("Do not read or overwrite", Files.readString(outside));
                Files.delete(stage);
                assertTrue(fixture.budget.references("run").isEmpty());
                assertEquals(1, fixture.charges());
            }
        }
    }

    private WorkerReportProtocol.Submission submission(final String id, final String html, final Long retention) {
        return new WorkerReportProtocol.Submission(id, html, "Title", "Summary", retention);
    }

    @Test
    void replayedEnvelopeAndClosedCapabilityCannotRecoverEvenCommittedOutput() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fixture = new Fixture(support, 100000);
            final var request = fixture.request(submission("result", "Result", null));
            final var adapter = fixture.adapter(Set.of(), fixture::revision);
            try (adapter) {
                assertEquals(
                        WorkerReportProtocol.Status.COMMITTED,
                        adapter.submit(request).status());
                fixture.replayedEnvelope.set(true);
                final var denied = adapter.submit(request);
                assertEquals(WorkerReportProtocol.Status.UNAVAILABLE, denied.status());
                assertNull(denied.report());
                assertEquals(2, fixture.charges());
            }
            fixture.replayedEnvelope.set(false);
            final var authenticated = fixture.authenticated.get();
            final var denied = adapter.submit(request);
            assertEquals(WorkerReportProtocol.Status.UNAVAILABLE, denied.status());
            assertNull(denied.report());
            assertEquals(authenticated, fixture.authenticated.get());
            assertEquals(2, fixture.charges());
        }
    }

    private final class Fixture {
        private final ArtifactTestSupport support;
        private final CoordinatorModels.RunSpec spec;
        private final AtomicBoolean enabled = new AtomicBoolean(true);
        private final AtomicBoolean authenticatedPeer = new AtomicBoolean(true);
        private final AtomicBoolean replayedEnvelope = new AtomicBoolean();
        private final AtomicInteger authenticated = new AtomicInteger();
        private final ReportRunBudget budget;
        private final ReportService reports;
        private long generation = 1;
        private String attempt = "attempt";
        private String lease = "1970-01-01T00:01:00Z";
        private boolean cancelled;

        private Fixture(final ArtifactTestSupport support, final long bytes) {
            this.support = support;
            final var task = support.mapper().fromString(TaskDefinition.class, """
                {"name":"Read","agent":"reader","project":"project","prompt":"Read",
                 "executionPolicy":"read","mode":"PLAN","modelRef":"$p/m",
                 "limits":{"maxArtifactBytes":%d},
                 "reports":{"enabled":true,"maxReportBytes":4096,"retention":"PT1S"}}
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
            record();
            budget = new ReportRunBudget(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    new AdmissionAuthority() {
                        @Override
                        public Pin authorize(
                                final CoordinatorModels.Catalog catalog,
                                final String taskId,
                                final TaskDefinition definition,
                                final Map<String, TaskDefinition.Value> inputs) {
                            throw new AssertionError("Report submission must not activate work");
                        }

                        @Override
                        public void revalidate(final CoordinatorModels.RunSpec admitted) {
                            assertEquals(spec, admitted);
                        }
                    },
                    enabled::get,
                    new ReportService.Policy(4096, 2, 1048576, 20, 1000, "v1"));
            reports = support.reports(directory.resolve("home"), budget);
        }

        private WorkerReportProtocol adapter(final Set<String> parents, final LongSupplier revision) {
            return new WorkerReportProtocol(
                    new WorkerProtocol.Launch(1, "unused", "credential", "boot", "run", "attempt", 1, revision()),
                    budget,
                    new ReportOutputService(reports, budget, support.clock()),
                    directory.resolve("stage"),
                    new ReportOutputService.OutputContext(
                            true, "/reports", ReportService.MEDIA_TYPE, 4096, 100000, 5, 2000, null, "http-disabled"),
                    parents,
                    request -> {
                        authenticated.incrementAndGet();
                        if (!authenticatedPeer.get()) {
                            throw new BestieJournal.JournalException("revoked", "Unregistered control peer");
                        }
                        if (replayedEnvelope.get()) {
                            throw new BestieJournal.JournalException("revoked", "Replayed control envelope");
                        }
                    },
                    revision);
        }

        private WorkerReportProtocol.Request request(final WorkerReportProtocol.Submission submission) {
            return new WorkerReportProtocol.Request(envelope("credential", "attempt", 1), submission);
        }

        private WorkerProtocol.Request envelope(final String credential, final String attempt, final long generation) {
            return new WorkerProtocol.Request(
                    1,
                    credential,
                    "boot",
                    "run",
                    attempt,
                    generation,
                    revision(),
                    1,
                    "request",
                    WorkerReportProtocol.OPERATION,
                    1,
                    "1970-01-01T00:00:01Z",
                    null,
                    0,
                    0,
                    null,
                    null);
        }

        private long revision() {
            return support.journal().snapshot().revision();
        }

        private long charges() {
            return support.journal().snapshot().entries().stream()
                    .filter(e -> e.kind().equals("run-report-budget"))
                    .count();
        }

        private CoordinatorModels.Run run() {
            return new CoordinatorRecords(support.journal(), support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get("run");
        }

        private void record() {
            final var run = new CoordinatorModels.Run(
                    "run",
                    spec,
                    "manual",
                    "intent",
                    RunStatus.RUNNING,
                    generation,
                    1,
                    true,
                    cancelled,
                    attempt,
                    "boot",
                    0,
                    null,
                    lease,
                    "1970-01-01T00:02:00Z",
                    null,
                    null,
                    Map.of(),
                    null);
            support.journal()
                    .commit(
                            "state-" + revision(),
                            revision(),
                            "coordinator",
                            "state",
                            support.mapper()
                                    .toBytes(new CoordinatorModels.State(Map.of("run", run), Map.of(), Map.of())));
        }
    }
}
