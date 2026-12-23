/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger.Limits;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportRunBudget;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.JournalReadEvents;
import io.yupiik.ia.agent.bestie.task.TaskFailure;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorRecordsReadViewTest {
    @Test
    void newestRunsAreCappedBeforeProjectionAndDetailsCanReadOutsideTheCap(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var runs = new HashMap<String, Run>();
            for (int i = 0; i < 1001; i++) {
                final var id = "run-" + i;
                runs.put(
                        id,
                        run(
                                id,
                                RunStatus.SUCCEEDED,
                                false,
                                Instant.EPOCH.plusSeconds(i).toString(),
                                i < 2 ? "old-task" : "task"));
            }
            // Same second with finer precision, a tie, and an unknown date.
            final var latest = "1970-01-01T00:16:40.001Z";
            runs.put("a", run("a", RunStatus.SUCCEEDED, false, latest));
            runs.put("b", run("b", RunStatus.SUCCEEDED, false, latest));
            runs.put("undated", run("undated", RunStatus.SUCCEEDED, false, null));
            journal.commit(
                    "coordinator",
                    0,
                    "coordinator",
                    "state",
                    support.mapper()
                            .toBytes(new CoordinatorRecords.SeparatedCommit(
                                    runs,
                                    Map.of(),
                                    Map.of(),
                                    Map.of(),
                                    Map.of("a", "0".repeat(64)),
                                    runs.keySet(),
                                    2)));
            journal.commit("privacy", 1, "run-privacy-fence", "b", new byte[] {1});

            // Missing disposable content must not block reading admission metadata.
            final var recent = records.observeRuns("", 1000);
            assertEquals(2, recent.revision());
            assertEquals(1000, recent.runs().size());
            assertEquals(
                    List.of("a", "b", "run-1000"),
                    recent.runs().subList(0, 3).stream()
                            .map(CoordinatorModels.RunView::id)
                            .toList());
            assertTrue(recent.runs().get(1).cancelRequested());
            assertEquals("run-3", recent.runs().getLast().id());
            assertEquals(
                    "run-0", records.observeRuns("run-0", 1).runs().getFirst().id());
            assertTrue(records.observeRuns("missing", 1).runs().isEmpty());
            final var correlation = BestieEvents.id("run-0");
            final var correlated = records.runsByLogCorrelation(correlation);
            assertEquals(recent.revision(), correlated.revision());
            assertEquals(
                    List.of("run-0"),
                    correlated.runs().stream()
                            .map(CoordinatorModels.RunView::id)
                            .toList());
            assertThrows(IllegalArgumentException.class, () -> records.runsByLogCorrelation(correlation.substring(1)));
            assertTrue(records.runsByLogCorrelation(BestieEvents.id("missing"))
                    .runs()
                    .isEmpty());
            assertTrue(records.runsByLogCorrelation(BestieEvents.id("b"))
                    .runs()
                    .getFirst()
                    .cancelRequested());
            assertEquals(
                    "run-1",
                    records.latestRunForTask("old-task").runs().getFirst().id());
            assertEquals("a", records.latestRunForTask("task").runs().getFirst().id());
            assertTrue(records.latestRunForTask("missing").runs().isEmpty());
        }
    }

    @Test
    void queuedCancellationReusesValidatedPublisherInputsButStillCommitsFresh(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory.resolve("codecs"));
                final var reads = new JournalReadEvents(directory)) {
            final var journalDirectory = directory.resolve("runs");
            final var blobs = journalDirectory.resolve("blobs");
            final var parts = journalDirectory.resolve("coordinator-parts");
            final var syncs = new ArrayList<Path>();
            final var journal = new BestieJournal(journalDirectory, path -> {
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
                syncs.add(path);
            });
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var previous = run("previous", RunStatus.SUCCEEDED, false);
            final var queued = cancellationRun(RunStatus.QUEUED);
            final var cancelled = cancellationRun(RunStatus.CANCELLED);
            final var terminals =
                    Map.of(queued.id(), new CoordinatorModels.TerminalTransition(0, "1970-01-01T00:00:02Z"));
            final var receipts = Map.of("cancel", new CoordinatorModels.Receipt("binding", queued.id()));
            final var initial =
                    new Commit(Map.of(previous.id(), previous, queued.id(), queued), Map.of(), Map.of(), Map.of());
            records.publish(0, initial);
            retain(support, journal, previous.id(), false, "1970-01-01T00:00:03Z");
            retain(support, journal, previous.id(), false, "1970-01-01T00:00:02Z");
            final var observed = records.readForPublish();
            final var next = new Commit(
                    Map.of(previous.id(), previous, cancelled.id(), cancelled), Map.of(), receipts, terminals);

            journal.commit("privacy", observed.loaded().revision(), "run-privacy-fence", previous.id(), new byte[] {1});
            purgeKind(journal, "run-content");
            assertEquals(
                    "stale-revision",
                    assertThrows(BestieJournal.JournalException.class, () -> records.publish(observed, next))
                            .code());

            reads.reset();
            final var fresh = records.readForPublish();
            assertEquals(1, reads.count(), "Publisher inputs use one journal observation");
            final var redacted = fresh.loaded().state().runs().get(previous.id());
            assertNull(redacted.outcome().summary());
            reads.reset();
            syncs.clear();
            records.publish(fresh, next);
            assertEquals(0, reads.count(), "Publication reuses the validated inputs");
            // Writer entry syncs the journal parent, then the blob directory, lock and journal names.
            // A single literal envelope is installed before packing.
            // Packing syncs the parts and their parent, then both sides of the replacement rename.
            assertEquals(
                    List.of(
                            directory,
                            journalDirectory,
                            journalDirectory,
                            journalDirectory,
                            blobs,
                            parts,
                            journalDirectory,
                            blobs,
                            parts),
                    syncs,
                    "One writer commit with no run-content publication");
            final var saved = records.read();
            assertEquals(fresh.loaded().revision() + 1, saved.revision());
            assertEquals(
                    Map.of(previous.id(), redacted, cancelled.id(), cancelled),
                    saved.state().runs());
            assertEquals(receipts, saved.state().receipts());
            assertEquals(terminals, saved.terminals());
            assertEquals(Set.of(previous.id(), queued.id()), saved.isolatedRuns());
        }
    }

    @Test
    void oneRecoveryReconstructsSeparatedRunsAndRetentionRegardlessOfRunCount(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory.resolve("codecs"));
                final var reads = new JournalReadEvents(directory)) {
            for (final var size : List.of(1, 8)) {
                final var journal = new BestieJournal(directory.resolve("runs-" + size));
                final var records = new CoordinatorRecords(journal, support.mapper());
                final var runs = new HashMap<String, Run>();
                final var terminals = new HashMap<String, CoordinatorModels.TerminalTransition>();
                for (var i = 0; i < size; i++) {
                    final var run = run("run-" + i, RunStatus.SUCCEEDED, false);
                    runs.put(run.id(), run);
                    terminals.put(run.id(), new CoordinatorModels.TerminalTransition(1, "1970-01-01T00:00:01Z"));
                    // Multiple independent historical retention blobs must not add recoveries to read().
                    retain(support, journal, run.id(), false, "1970-01-01T00:00:03Z");
                    retain(support, journal, run.id(), false, "1970-01-01T00:00:02Z");
                }
                final var receipts = Map.of("request", new CoordinatorModels.Receipt("fingerprint", "run-0"));
                records.publish(journal.snapshot().revision(), new Commit(runs, Map.of(), receipts, terminals));
                final var snapshot = journal.snapshot();
                final var envelopeEntry = snapshot.entries().getLast();
                final var envelope = support.mapper()
                        .fromBytes(
                                CoordinatorRecords.SeparatedCommit.class,
                                journal.readBlob(envelopeEntry.digests().getFirst()));
                assertEquals(size, envelope.contents().size());
                envelope.runs().values().forEach(run -> {
                    assertNull(run.outcome().summary());
                    assertNull(run.outcome().reason());
                    assertTrue(run.checkpoints().isEmpty());
                });
                for (var attempt = 0; attempt < 2; attempt++) {
                    reads.reset();
                    final var loaded = records.read();
                    assertEquals(1, reads.count(), "One journal observation for " + size + " runs");
                    assertEquals(snapshot.revision(), loaded.revision());
                    assertTrue(loaded.recorded());
                    assertEquals(runs, loaded.state().runs());
                    assertEquals(receipts, loaded.state().receipts());
                    assertEquals(terminals, loaded.terminals());
                    assertEquals(runs.keySet(), loaded.isolatedRuns());
                }
            }
        }
    }

    @Test
    void onlyCommittedRunContentIsReadEvenWithNewerOrphanPuts(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var run = run("run", RunStatus.SUCCEEDED, false);
            publish(records, journal, run);
            final var before = journal.snapshot();
            final var selected = before.entries().stream()
                    .filter(entry -> entry.kind().equals("run-content"))
                    .findFirst()
                    .orElseThrow();
            final var orphan = journal.commit("orphan", before.revision(), "run-content", run.id(), new byte[] {1});
            final var blobs = directory.resolve("journal/blobs");
            Files.write(blobs.resolve(orphan.digests().getFirst()), new byte[] {2});
            assertEquals(run, records.read().state().runs().get(run.id()));
            assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
            Files.write(blobs.resolve(selected.digests().getFirst()), new byte[] {3});
            assertThrows(BestieJournal.JournalException.class, records::read);
        }
    }

    @Test
    void tamperedUnselectedBlobFailsOnlyExplicitIntegrityCheck(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            publish(records, journal, run("run", RunStatus.SUCCEEDED, false));
            final var unrelated = journal.commit(
                    "unrelated", journal.snapshot().revision(), "unselected-kind", "other", new byte[] {1, 2});
            assertTrue(records.read().recorded());
            Files.write(
                    directory
                            .resolve("journal/blobs")
                            .resolve(unrelated.digests().getFirst()),
                    new byte[] {9, 9});
            assertTrue(records.read().recorded());
            assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
        }
    }

    @Test
    void detailSeparatesRetainedWorkerOutcomeFromTheControlDisposition(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var run = run("run", RunStatus.CANCELLED, false);
            publish(records, journal, run);
            final var detail = records.observeRuns(run.id(), 1).runs().getFirst();
            assertEquals(RunStatus.CANCELLED, detail.status());
            assertEquals("trusted disposition", detail.reason());
            assertEquals(
                    new CoordinatorModels.WorkerOutcome(TaskOutcome.Status.COMPLETED, "summary run", "reason run"),
                    detail.workerOutcome());
            final var json = (Map<?, ?>)
                    support.mapper().fromString(Object.class, support.mapper().toString(detail));
            assertEquals(
                    Map.of("status", "completed", "summary", "summary run", "reason", "reason run"),
                    json.get("workerOutcome"));
            assertNull(records.observeRuns("", 1).runs().getFirst().workerOutcome());
            assertNull(records.latestRunForTask("task").runs().getFirst().workerOutcome());
            assertNull(records.runsByLogCorrelation(BestieEvents.id(run.id()))
                    .runs()
                    .getFirst()
                    .workerOutcome());

            // A committed routine fence hides prose even while the old bytes are still present.
            retain(support, journal, run.id(), true, "1970-01-01T00:00:02Z");
            assertNull(records.observeRuns(run.id(), 1).runs().getFirst().workerOutcome());
        }
    }

    @Test
    void reportPublicationRequiresExactControllerReservationAndRespectsPrivacy(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var run = run("run", RunStatus.FAILED, false);
            publish(records, journal, run);
            recordReportCharge(support, journal, "unpublished", "g1-i3", "attempt");
            assertNull(records.observeRuns(run.id(), 1).runs().getFirst().reportPublicationStatus());

            recordReportCharge(support, journal, "older", "g0-i2", "older-attempt");
            journal.commit("publish-older", journal.snapshot().revision(), "report", "older", new byte[] {1});
            assertNull(records.observeRuns(run.id(), 1).runs().getFirst().reportPublicationStatus());

            recordReportCharge(support, journal, "exact", "g1-i3", "attempt");
            journal.commit("publish-exact", journal.snapshot().revision(), "report", "exact", new byte[] {2});
            assertEquals(
                    "publication-recorded",
                    records.observeRuns(run.id(), 1).runs().getFirst().reportPublicationStatus());
            assertNull(records.observeRuns("", 1).runs().getFirst().reportPublicationStatus());
            purgeKind(journal, "report");
            assertEquals(
                    "publication-recorded",
                    records.observeRuns(run.id(), 1).runs().getFirst().reportPublicationStatus(),
                    "A committed publication is not a promise that content is still available");

            journal.commit("privacy", journal.snapshot().revision(), "run-privacy-fence", run.id(), new byte[] {3});
            final var fenced = records.observeRuns(run.id(), 1).runs().getFirst();
            assertNull(fenced.workerOutcome());
            assertNull(fenced.failureExcerpt());
            assertNull(fenced.reportPublicationStatus());
            assertEquals(TaskFailure.TURN_INTERNAL, fenced.failure());
        }
    }

    private void recordReportCharge(
            final ArtifactTestSupport support,
            final BestieJournal journal,
            final String reportId,
            final String invocation,
            final String attempt) {
        final var context = new ReportService.Context("task", "run", invocation, attempt, "task-v1");
        final var charge = new ReportRunBudget.Charge(context, 100, 1, reportId);
        journal.commit(
                "reserve-" + reportId,
                journal.snapshot().revision(),
                "run-report-budget",
                "run",
                support.mapper().toBytes(charge));
    }

    @Test
    void purgeIsFreshAndRequiresRoutineFenceWithoutRestoringProse(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var run = run("run", RunStatus.FAILED, false);
            publish(records, journal, run);
            final var original = records.read();
            assertEquals(run, original.state().runs().get(run.id()));
            assertNotNull(run.outcome().failureExcerpt());
            assertEquals(
                    run.outcome().failureExcerpt(),
                    new CoordinatorRecords(journal, support.mapper())
                            .observeRuns(run.id(), 1)
                            .runs()
                            .getFirst()
                            .failureExcerpt());
            assertNull(records.observeRuns("", 1).runs().getFirst().failureExcerpt());
            purgeKind(journal, "run-content");
            assertEquals(
                    "reconciliation-required",
                    assertThrows(BestieJournal.JournalException.class, records::read)
                            .code());
            retain(support, journal, run.id(), true, "1970-01-01T00:00:02Z");
            // A later unredacted fence cannot undo the earlier redaction or lengthen its deadline.
            retain(support, journal, run.id(), false, "1970-01-01T00:00:03Z");
            assertEquals(
                    new CoordinatorRecords.ContentRetention(1, "1970-01-01T00:00:01Z", "1970-01-01T00:00:02Z", true),
                    records.retention(journal.snapshot()).get(run.id()));
            final var loaded = records.read();
            assertTrue(loaded.revision() > original.revision());
            final var redacted = loaded.state().runs().get(run.id());
            assertNull(redacted.outcome().summary());
            assertNull(redacted.outcome().reason());
            assertEquals(TaskFailure.TURN_INTERNAL, redacted.outcome().failure());
            assertNull(redacted.outcome().failureExcerpt());
            assertNull(records.observeRuns(run.id(), 1).runs().getFirst().failureExcerpt());
            assertEquals(
                    redacted.outcome().failure(),
                    new CoordinatorRecords(journal, support.mapper())
                            .observeRuns(run.id(), 1)
                            .runs()
                            .getFirst()
                            .failure());
            assertNull(redacted.outcome().evidence().getFirst().qualification());
            assertTrue(redacted.checkpoints().isEmpty());
            assertEquals(run.status(), redacted.status());
            assertEquals(run.generation(), redacted.generation());
            assertEquals(run.outcome().artifacts(), redacted.outcome().artifacts());
            assertEquals(run.outcome().checkpoint(), redacted.outcome().checkpoint());
            assertEquals(run.spec(), redacted.spec());
            assertEquals(run, original.state().runs().get(run.id()), "Earlier operation remains detached");
        }
    }

    @Test
    void privacyFenceStripsPurgedContentWithoutReleasingLiveClaims(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var run = run("run", RunStatus.RUNNING, true);
            publish(records, journal, run);
            journal.commit("privacy", journal.snapshot().revision(), "run-privacy-fence", run.id(), new byte[] {1});
            purgeKind(journal, "run-content");
            final var redacted = records.read().state().runs().get(run.id());
            assertEquals(RunStatus.RUNNING, redacted.status());
            assertTrue(redacted.claimsHeld());
            assertTrue(redacted.cancelRequested());
            assertNull(redacted.outcome().summary());
            assertTrue(redacted.checkpoints().isEmpty());
        }
    }

    @Test
    void excludedSafetyMetadataCannotBeSkippedOrFallBackToOlderCoordinator(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory.resolve("codecs"))) {
            for (final var kind : List.of("coordinator", "run-retention")) {
                final var journal = new BestieJournal(directory.resolve(kind));
                final var records = new CoordinatorRecords(journal, support.mapper());
                publish(records, journal, run("older", RunStatus.SUCCEEDED, false));
                publish(records, journal, run("newer", RunStatus.SUCCEEDED, false));
                retain(support, journal, "newer", true, "1970-01-01T00:00:02Z");
                purgeKind(journal, kind);
                assertEquals(
                        "revoked",
                        assertThrows(BestieJournal.JournalException.class, records::read)
                                .code());
            }
        }
    }

    @Test
    void routineFenceCannotReleaseLiveClaims(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            publish(records, journal, run("run", RunStatus.RUNNING, true));
            retain(support, journal, "run", true, "1970-01-01T00:00:02Z");
            assertEquals(
                    "reconciliation-required",
                    assertThrows(BestieJournal.JournalException.class, records::read)
                            .code());
        }
    }

    @Test
    void missingOrMismatchedContentCannotBeReconstructed(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory.resolve("codecs"))) {
            for (final var failure : List.of("missing", "identity", "generation")) {
                final var journal = new BestieJournal(directory.resolve(failure));
                final var records = new CoordinatorRecords(journal, support.mapper());
                final var run = run("run", RunStatus.SUCCEEDED, false);
                final String digest;
                if (failure.equals("missing")) {
                    digest = "0".repeat(64);
                } else {
                    digest = journal.commit(
                                    "content",
                                    0,
                                    "run-content",
                                    run.id(),
                                    support.mapper()
                                            .toBytes(new CoordinatorRecords.RunContent(
                                                    failure.equals("identity") ? "other-run" : run.id(),
                                                    failure.equals("generation") ? 2 : 1,
                                                    "summary",
                                                    Map.of(),
                                                    null)))
                            .digests()
                            .getFirst();
                }
                journal.commit(
                        "coordinator",
                        journal.snapshot().revision(),
                        "coordinator",
                        "state",
                        support.mapper()
                                .toBytes(new CoordinatorRecords.SeparatedCommit(
                                        Map.of(run.id(), run),
                                        Map.of(),
                                        Map.of(),
                                        Map.of(),
                                        Map.of(run.id(), digest),
                                        Set.of(run.id()),
                                        2)));
                assertEquals(
                        failure.equals("missing") ? "not-ready" : "reconciliation-required",
                        assertThrows(BestieJournal.JournalException.class, records::read)
                                .code());
                assertNull(records.observeRuns(run.id(), 1).runs().getFirst().workerOutcome());
            }
        }
    }

    private void publish(final CoordinatorRecords records, final BestieJournal journal, final Run run) {
        records.publish(journal.snapshot().revision(), new Commit(Map.of(run.id(), run), Map.of(), Map.of(), Map.of()));
    }

    private void retain(
            final ArtifactTestSupport support,
            final BestieJournal journal,
            final String id,
            final boolean redacted,
            final String expiresAt) {
        final var revision = journal.snapshot().revision();
        journal.commit(
                "retention-" + revision,
                revision,
                "run-retention",
                id,
                support.mapper()
                        .toBytes(new CoordinatorRecords.ContentRetentions(Map.of(
                                id,
                                new CoordinatorRecords.ContentRetention(
                                        1, "1970-01-01T00:00:01Z", expiresAt, redacted)))));
    }

    private void purgeKind(final BestieJournal journal, final String kind) {
        final var snapshot = journal.snapshot();
        final var entry = snapshot.entries().reversed().stream()
                .filter(candidate -> candidate.operation() == BestieJournal.Operation.PUT
                        && candidate.kind().equals(kind))
                .findFirst()
                .orElseThrow();
        journal.purge("purge-" + kind, snapshot.revision(), Set.copyOf(entry.digests()));
    }

    private Run run(final String id, final RunStatus status, final boolean claimsHeld) {
        return run(id, status, claimsHeld, "1970-01-01T00:00:00Z");
    }

    private Run run(final String id, final RunStatus status, final boolean claimsHeld, final String admittedAt) {
        return run(id, status, claimsHeld, admittedAt, "task");
    }

    private Run run(
            final String id,
            final RunStatus status,
            final boolean claimsHeld,
            final String admittedAt,
            final String taskId) {
        final var spec = new CoordinatorModels.RunSpec(
                taskId,
                "task-v1",
                "policy-v1",
                null,
                Map.of(),
                Map.of(),
                List.of("claim"),
                admittedAt,
                new Limits("1970-01-02T00:00:00Z", 3, 5, 100, 100, 5),
                "reminder",
                "admitted specification");
        return new Run(
                id,
                spec,
                "manual",
                "binding",
                status,
                1,
                3,
                claimsHeld,
                false,
                "attempt",
                "boot",
                123,
                "start",
                "lease",
                "deadline",
                "next-eligible",
                new TaskOutcome(
                        status == RunStatus.FAILED ? TaskOutcome.Status.FAILED : TaskOutcome.Status.COMPLETED,
                        "summary " + id,
                        List.of("artifact"),
                        List.of(new TaskOutcome.Evidence("reference", "qualification " + id)),
                        "checkpoint-reference",
                        "reason " + id,
                        "next-evaluation",
                        status == RunStatus.FAILED ? TaskFailure.TURN_INTERNAL : null,
                        status == RunStatus.FAILED
                                ? List.of(
                                        "io.yupiik.ia.agent.bestie.storage.BestieJournal$WriterLockException",
                                        "Lock acquisition: OS_DEADLOCK",
                                        "    at io.yupiik.ia.agent.bestie.storage.BestieJournal.snapshot:550",
                                        "    at io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.observeRuns:1000")
                                : null),
                Map.of("checkpoint", "checkpoint body " + id),
                "trusted disposition");
    }

    private Run cancellationRun(final RunStatus status) {
        return new Run(
                "queued",
                run("queued", status, false).spec(),
                "manual",
                "binding",
                status,
                0,
                0,
                false,
                status == RunStatus.CANCELLED,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                status == RunStatus.CANCELLED ? "cancelled" : null);
    }
}
