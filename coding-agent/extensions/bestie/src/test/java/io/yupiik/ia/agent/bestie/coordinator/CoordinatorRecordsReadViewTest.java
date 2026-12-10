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
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorRecordsReadViewTest {
    @Test
    void oneRecoveryReconstructsSeparatedRunsAndRetentionRegardlessOfRunCount(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory.resolve("codecs"))) {
            for (final var size : List.of(1, 8)) {
                final var syncs = new AtomicInteger();
                final var journal = new BestieJournal(directory.resolve("runs-" + size), path -> {
                    syncs.incrementAndGet();
                    try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                        channel.force(true);
                    }
                });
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
                    syncs.set(0);
                    final var loaded = records.read();
                    assertEquals(4, syncs.get(), "One recovery retains all four namespace syncs for " + size + " runs");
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
    void tamperedUnselectedBlobStillFailsFullValidation(@TempDir final Path directory) throws Exception {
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
            assertThrows(BestieJournal.JournalException.class, records::read);
        }
    }

    @Test
    void purgeIsFreshAndRequiresRoutineFenceWithoutRestoringProse(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var run = run("run", RunStatus.SUCCEEDED, false);
            publish(records, journal, run);
            final var original = records.read();
            assertEquals(run, original.state().runs().get(run.id()));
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
        final var spec = new CoordinatorModels.RunSpec(
                "task",
                "task-v1",
                "policy-v1",
                null,
                Map.of(),
                Map.of(),
                List.of("claim"),
                "1970-01-01T00:00:00Z",
                null,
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
                        TaskOutcome.Status.COMPLETED,
                        "summary " + id,
                        List.of("artifact"),
                        List.of(new TaskOutcome.Evidence("reference", "qualification " + id)),
                        "checkpoint-reference",
                        "reason " + id,
                        "next-evaluation"),
                Map.of("checkpoint", "checkpoint body " + id),
                "trusted disposition");
    }
}
