/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Receipt;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Schedule;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetention;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetentions;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.SeparatedCommit;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger.Limits;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.Entry;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorStorageMigrationTest {
    private static final Instant START = Instant.parse("2026-01-05T08:00:00Z");
    private static final String ACTIVE = "active-review";
    private static final String REDACTED = "settled-0";
    private static final String RETAINED = "settled-1";
    private static final int HISTORICAL_SNAPSHOTS = 10;
    private static final int BATCH_SIZE = 3;

    @Test
    void compactsRawV2HistoryAcrossRestartsWithoutChangingReplay(@TempDir final Path directory) throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var root = directory.resolve("journal");
            final var mapper = support.mapper();
            final var writer = support.journal();
            final var records = new CoordinatorRecords(writer, mapper);
            final var task = mapper.fromString(TaskDefinition.class, """
                    {
                      "name": "Release readiness review",
                      "agent": "reviewer",
                      "mode": "PLAN",
                      "prompt": "Summarize unresolved readiness checks using the pinned build and owner decisions.",
                      "executionPolicy": "read-only-review",
                      "project": "sample-catalog",
                      "instructions": ["release-checklist", "evidence-policy"],
                      "skills": ["review-build-evidence"]
                    }
                    """);
            final var runs = new HashMap<String, Run>();
            final var terminals = new HashMap<String, TerminalTransition>();
            // Ten status snapshots of 32 settled runs plus an active run exercise hundreds of spec
            // occurrences without paying for hundreds of fsync-heavy coordinator publications.
            for (int i = 0; i < 32; i++) {
                final var id = "settled-" + i;
                runs.put(id, settledRun(id, spec(task, i)));
                terminals.put(id, new TerminalTransition(1, at(600 + i)));
            }
            final var activeSpec = spec(task, 32);
            final var schedules =
                    Map.of("nightly", new Schedule("nightly", "schedule-v3", at(0), at(720), null, null, null, false));
            final var receipt = new Receipt("manual-review-binding", ACTIVE);
            final var activeReceipts = Map.of("start-review", receipt);
            final var fence = new ContentRetention(1, at(600), at(900), true);

            runs.put(ACTIVE, activeRun(activeSpec, 0));
            records.publish(0, new Commit(runs, schedules, activeReceipts, terminals));
            final var earlySnapshot = writer.snapshot();
            final var early = records.read();
            assertEquals(runs.get(REDACTED), early.state().runs().get(REDACTED));
            writer.commit(
                    "retention-fence",
                    earlySnapshot.revision(),
                    "run-retention",
                    REDACTED,
                    mapper.toBytes(new ContentRetentions(Map.of(REDACTED, fence))));
            for (int step = 1; step < HISTORICAL_SNAPSHOTS; step++) {
                runs.put(ACTIVE, activeRun(activeSpec, step));
                records.publish(writer.snapshot().revision(), new Commit(runs, schedules, activeReceipts, terminals));
            }

            final var rawHistory = writer.readEntries("coordinator");
            assertEquals(HISTORICAL_SNAPSHOTS, rawHistory.size());
            for (final var historical : rawHistory.entrySet()) {
                // Simulate the old physical writer without reserializing: the exact logical v2 bytes
                // already belong to this journal entry and must hash to its unchanged digest.
                final var v2 = mapper.fromBytes(SeparatedCommit.class, historical.getValue());
                assertEquals(Integer.valueOf(2), v2.contentVersion());
                assertEquals(activeSpec, v2.runs().get(ACTIVE).spec());
                Files.write(blob(root, historical.getKey()), historical.getValue(), WRITE, TRUNCATE_EXISTING);
            }
            assertEquals(HISTORICAL_SNAPSHOTS, rawCount(root, rawHistory));

            final var mixedWriter = new BestieJournal(root);
            final var mixedRecords = new CoordinatorRecords(mixedWriter, mapper);
            final var legacyTip = mixedWriter.checkpoint();
            final var rawUsage = mixedWriter.storageUsage().usedBytes();
            runs.put(ACTIVE, activeRun(activeSpec, HISTORICAL_SNAPSHOTS));
            mixedRecords.publish(legacyTip.revision(), new Commit(runs, schedules, activeReceipts, terminals));
            final var before = mixedWriter.verifyIntegrity();
            final var mixedUsage = mixedWriter.storageUsage().usedBytes();
            final var latest =
                    mixedWriter.readBlob(before.entries().getLast().digests().getFirst());
            assertEquals(legacyTip.revision() + 1, before.revision(), "Status-only update must not append run content");
            assertTrue(
                    mixedUsage > rawUsage && mixedUsage - rawUsage < latest.length,
                    "A new status update should reuse stored specs instead of growing by a full envelope");
            assertEquals(HISTORICAL_SNAPSHOTS, rawCount(root, rawHistory));

            final var current = mixedRecords.read();
            assertEquals(runs.get(ACTIVE), current.state().runs().get(ACTIVE));
            assertEquals(runs.get(RETAINED), current.state().runs().get(RETAINED));
            assertNull(current.state().runs().get(REDACTED).outcome().summary());
            assertEquals(activeReceipts, current.state().receipts());
            assertEquals(terminals, current.terminals());
            assertEquals(Map.of(REDACTED, fence), mixedRecords.retention(before));

            assertTrue(mixedWriter.compactCoordinatorHistory(BATCH_SIZE) > 0);
            int remaining = rawCount(root, rawHistory);
            assertTrue(
                    remaining < HISTORICAL_SNAPSHOTS && remaining >= HISTORICAL_SNAPSHOTS - BATCH_SIZE,
                    "A bounded pass must convert some, but not all, old snapshots");

            BestieJournal reopened = new BestieJournal(root);
            assertEquals(before, reopened.verifyIntegrity(), "Mixed storage must replay after reopening");
            assertEquals(current, new CoordinatorRecords(reopened, mapper).read());

            long previousUsage = reopened.storageUsage().usedBytes();
            assertTrue(previousUsage < mixedUsage);
            // A pass may return zero while scanning already converted entries. A restart must not
            // send every subsequent pass back to the same converted prefix indefinitely.
            for (int pass = 0; pass < HISTORICAL_SNAPSHOTS && remaining > 0; pass++) {
                final var reclaimed = reopened.compactCoordinatorHistory(BATCH_SIZE);
                reopened = new BestieJournal(root);
                final var usage = reopened.storageUsage().usedBytes();
                final var left = rawCount(root, rawHistory);
                assertTrue(left <= remaining && remaining - left <= BATCH_SIZE, "Pass exceeded its bound");
                if (left < remaining) {
                    assertTrue(reclaimed > 0 && usage < previousUsage, "Savings must survive reopening");
                }
                remaining = left;
                previousUsage = usage;
                assertEquals(before, reopened.snapshot(), "Physical compaction must not change any entry or revision");
            }
            assertEquals(0, remaining, "Bounded passes must reach later raw snapshots even across restarts");
            assertEquals(0L, reopened.compactCoordinatorHistory(BATCH_SIZE));
            assertEquals(previousUsage, reopened.storageUsage().usedBytes(), "A completed migration is a no-op");

            final var reader = new BestieJournal(root);
            assertEquals(before, reader.verifyIntegrity());
            final var replay = new CoordinatorRecords(reader, mapper);
            assertEquals(current, replay.read());
            assertEquals(early, replay.read(earlySnapshot, reader::readBlob), "Replay before the retention fence");
            assertEquals(Map.of(REDACTED, fence), replay.retention(before));
            final var historyAfter = reader.readEntries("coordinator");
            assertEquals(HISTORICAL_SNAPSHOTS + 1, historyAfter.size());
            assertArrayEquals(latest, historyAfter.get(before.entries().getLast()));
            rawHistory.forEach((entry, bytes) -> assertArrayEquals(bytes, historyAfter.get(entry), "Entry " + entry));
        }
    }

    private static Path blob(final Path root, final Entry entry) {
        return root.resolve("blobs").resolve(entry.digests().getFirst());
    }

    private static int rawCount(final Path root, final Map<Entry, byte[]> history) throws IOException {
        int count = 0;
        for (final var entry : history.entrySet()) {
            final var path = blob(root, entry.getKey());
            if (Files.size(path) == entry.getValue().length
                    && Arrays.equals(Files.readAllBytes(path), entry.getValue())) {
                count++;
            }
        }
        return count;
    }

    private static RunSpec spec(final TaskDefinition task, final int index) {
        return new RunSpec(
                "readiness-review",
                "task-v4",
                "policy-v7",
                task,
                Map.of("release", new TaskDefinition.Value("string", "release-" + index, null, null)),
                Map.of("build", "catalog-build-" + index, "checklist", "readiness-v2"),
                List.of("release:catalog"),
                at(index),
                new Limits(at(86400), 8, 24, 24000, 4000, 40),
                "review",
                """
                Review the attached build evidence for release %d. Identify the last successful validation, compare
                the checklist with the pinned release manifest, and note any owner decision that has not landed.
                Keep observed failures separate from missing evidence and leave the release gate unchanged.
                """.formatted(index));
    }

    private static Run settledRun(final String id, final RunSpec spec) {
        return new Run(
                id,
                spec,
                "schedule",
                "nightly",
                RunStatus.SUCCEEDED,
                1,
                1,
                false,
                false,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                new TaskOutcome(
                        TaskOutcome.Status.COMPLETED,
                        "Reviewed the pinned release checks for " + id,
                        List.of("report-" + id),
                        List.of(new TaskOutcome.Evidence("build-report", "Verified against the pinned build")),
                        "final-checks",
                        "All available build evidence reviewed",
                        null),
                Map.of("final-checks", "Saved checklist for " + id),
                "completed");
    }

    private static Run activeRun(final RunSpec spec, final int step) {
        final var status = step == 0
                ? RunStatus.QUEUED
                : switch (step % 3) {
                    case 1 -> RunStatus.PREPARING;
                    case 2 -> RunStatus.RUNNING;
                    default -> RunStatus.WAITING;
                };
        final var invocation = (step + 2) / 3;
        return new Run(
                ACTIVE,
                spec,
                "manual",
                "manual-review-binding",
                status,
                step == 0 ? 0 : 1,
                invocation,
                status.active(),
                false,
                status.active() ? "attempt-" + invocation : null,
                status == RunStatus.RUNNING ? "worker-boot" : null,
                status == RunStatus.RUNNING ? 123 : 0,
                status == RunStatus.RUNNING ? at(720 + step) : null,
                status.active() ? at(750 + step) : null,
                status.active() ? at(780 + step) : null,
                status == RunStatus.WAITING ? at(720 + step + 1) : null,
                null,
                Map.of(),
                null);
    }

    private static String at(final long seconds) {
        return START.plusSeconds(seconds).toString();
    }
}
