/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessionTiming;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTranscriptPurge;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieRoutineMaintenanceTest {
    @Test
    void explicitSweepDeletesExpiredReportsAndBackupsWithoutDiscardingSourceOrSafety(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var receipt =
                    journal.commit("effect", 0, "effect-receipt", "run", "uncertain effect".getBytes(UTF_8));
            final var hash = receipt.digests().getFirst();
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var report = reports.publish(
                    "report",
                    journal.snapshot().revision(),
                    new ReportService.Context("task", "run", "invocation", "attempt", "v1"),
                    "Report",
                    "Summary",
                    Duration.ofMillis(100),
                    "<html><body><p>Private report</p></body></html>".getBytes(UTF_8));
            final var backup = journal.createBackup(
                    "backup",
                    journal.snapshot().revision(),
                    "backup-id",
                    Set.of(hash),
                    support.clock().instant(),
                    RetentionRules.defaults(),
                    Duration.ofMillis(100));
            final var before = journal.snapshot();
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    reports,
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);
            assertEquals(before, journal.snapshot(), "Construction must not sweep");
            support.clock().set(2000);
            maintenance.run();
            assertTrue(journal.snapshot().exclusions().contains(backup.digests().getFirst()));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> journal.readBlob(backup.digests().getFirst()));
            assertThrows(BestieJournal.JournalException.class, () -> reports.content(report.reportId()));
            assertFalse(Files.exists(
                    directory.resolve("bestie/reports/tasks/task/runs/run/" + report.reportId() + "/index.html")));
            assertArrayEquals("uncertain effect".getBytes(UTF_8), journal.readBlob(hash));
            support.clock().set(1000);
            new BestieRoutineMaintenance(
                            journal,
                            reports,
                            new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                            sessions(support, directory),
                            foreground(support, directory),
                            support.clock(),
                            RetentionRules::defaults)
                    .run();
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> journal.readBlob(backup.digests().getFirst()));
            assertArrayEquals("uncertain effect".getBytes(UTF_8), journal.readBlob(hash));
        }
    }

    @Test
    void expiredReportProjectionHoldDoesNotBlockBackupCleanupAndRetriesOnItsDeadline(@TempDir final Path directory)
            throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var safety = journal.commit("effect", 0, "effect-receipt", "run", "safety".getBytes(UTF_8));
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var report = reports.publish(
                    "report",
                    journal.snapshot().revision(),
                    new ReportService.Context("task", "run", "invocation", "attempt", "v1"),
                    "Report",
                    "Summary",
                    Duration.ofMillis(100),
                    "<html><body><p>Private report</p></body></html>".getBytes(UTF_8));
            final var backup = journal.createBackup(
                    "backup",
                    journal.snapshot().revision(),
                    "backup-id",
                    Set.copyOf(safety.digests()),
                    support.clock().instant(),
                    RetentionRules.defaults(),
                    Duration.ofMillis(100));
            final var projection =
                    directory.resolve("bestie/reports/tasks/task/runs/run/" + report.reportId() + "/index.html");
            Files.delete(projection);
            Files.createDirectory(projection); // The private projection owner must refuse to unlink this.
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    reports,
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);

            support.clock().set(2000);
            maintenance.run();
            assertTrue(Files.isDirectory(projection));
            assertTrue(journal.snapshot().exclusions().contains(backup.digests().getFirst()));
            assertArrayEquals(
                    "safety".getBytes(UTF_8), journal.readBlob(safety.digests().getFirst()));
            assertEquals(Instant.ofEpochMilli(62_000), maintenance.nextDeadline());

            Files.delete(projection);
            Files.writeString(projection, "interrupted projection");
            Files.setPosixFilePermissions(projection, PosixFilePermissions.fromString("rw-------"));
            support.clock().set(62_000);
            maintenance.run(); // No report read or external journal event drives the retry.
            assertFalse(Files.exists(projection));
        }
    }

    @Test
    void startupAndDeadlineCompactBoundedHistoryEvenAfterAZeroPass(@TempDir final Path directory) throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var state = """
                {"runs":{},"schedules":{},"receipts":{},"terminals":{},"contents":{},"isolatedRuns":[],"contentVersion":2}
                """;
            // The first pass has no reclaimable bytes; the physical cursor must still be revisited.
            for (int i = 0; i < 32; i++) {
                journal.commit("other-" + i, i, "coordinator", "runtime", state.getBytes(UTF_8));
            }
            final var batch = (state + " ".repeat(8192)).getBytes(UTF_8);
            final var record = journal.commit("historical", 32, "coordinator", "runtime", batch);
            // Recreate the legacy on-disk encoding without changing the committed digest.
            final var path =
                    directory.resolve("journal/blobs").resolve(record.digests().getFirst());
            Files.write(path, batch);
            final var before = journal.snapshot();
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);

            maintenance.compactOnStartup();
            maintenance.run();
            assertEquals(before, journal.snapshot());
            assertEquals(batch.length, Files.size(path));
            final var next = maintenance.nextDeadline();
            assertTrue(next.isAfter(support.clock().instant()));
            maintenance.run();
            assertEquals(batch.length, Files.size(path), "No unthrottled retry");

            support.clock().set(next.toEpochMilli());
            maintenance.run();
            assertTrue(Files.size(path) < batch.length);
            assertEquals(before, journal.snapshot(), "Physical compaction must not publish a logical revision");
            assertArrayEquals(batch, journal.readBlob(record.digests().getFirst()));
            assertTrue(maintenance.nextDeadline().isAfter(next));
        }
    }

    @Test
    void corruptHistoryHoldsPartDeletionWithoutStoppingBackupRetention(@TempDir final Path directory)
            throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var state = """
                {"runs":{},"schedules":{},"receipts":{},"terminals":{},"contents":{},"isolatedRuns":[],"contentVersion":2}
                """;
            final var historicalBytes =
                    ("{\"runs\":{\"old\":{\"spec\":{\"text\":\"" + "a".repeat(8192) + "\"}}}}").getBytes(UTF_8);
            final var historical = journal.commit("historical", 0, "coordinator", "runtime", historicalBytes);
            final var current =
                    journal.commit("current", historical.sequence(), "coordinator", "runtime", state.getBytes(UTF_8));
            final var source = journal.commit("effect", current.sequence(), "effect-receipt", "run", new byte[] {1});
            final var backup = journal.createBackup(
                    "backup",
                    source.sequence(),
                    "backup-id",
                    Set.copyOf(source.digests()),
                    support.clock().instant(),
                    RetentionRules.defaults(),
                    Duration.ofMillis(100));
            final var parts = directory.resolve("journal/coordinator-parts");
            final Path part;
            try (final var files = Files.list(parts)) {
                part = files.findFirst().orElseThrow();
            }
            final var intact = Files.readAllBytes(part);
            final var corrupt = "private corrupt history".getBytes(UTF_8);
            Files.write(part, corrupt);
            final var orphan = Files.createFile(
                    parts.resolve("pending-123.pack"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);

            support.clock().set(2000);
            maintenance.compactOnStartup();
            assertEquals(backup.sequence(), journal.snapshot().revision());
            maintenance.run();
            final var reopened = new BestieJournal(directory.resolve("journal"));
            assertTrue(
                    reopened.snapshot().exclusions().contains(backup.digests().getFirst()));
            assertEquals(
                    BestieJournal.Operation.PURGE_COMPLETE,
                    reopened.snapshot().entries().getLast().operation());
            assertFalse(Files.exists(
                    directory.resolve("journal/blobs").resolve(backup.digests().getFirst())));
            final var retry = support.clock().instant().plus(Duration.ofMinutes(5));
            support.clock().set(retry.toEpochMilli());
            maintenance.run();
            assertTrue(Files.exists(orphan), "Unknown references must hold codec garbage");
            assertArrayEquals(corrupt, Files.readAllBytes(part));
            assertArrayEquals(
                    state.getBytes(UTF_8), journal.readBlob(current.digests().getFirst()));
            assertEquals(retry.plus(Duration.ofMinutes(5)), maintenance.nextDeadline());

            Files.write(part, intact);
            support.clock().set(maintenance.nextDeadline().toEpochMilli());
            maintenance.run();
            assertFalse(Files.exists(orphan), "The scheduled retry can reclaim proven garbage");
            assertArrayEquals(
                    historicalBytes, journal.readBlob(historical.digests().getFirst()));
        }
    }

    @Test
    void routineStorageHoldRetriesWithoutAcknowledgingBackupPurge(@TempDir final Path directory) throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var source = journal.commit("effect", 0, "effect-receipt", "run", new byte[] {1});
            final var backup = journal.createBackup(
                    "backup",
                    source.sequence(),
                    "copy",
                    Set.copyOf(source.digests()),
                    support.clock().instant(),
                    RetentionRules.defaults(),
                    Duration.ofMillis(100));
            final var path =
                    directory.resolve("journal/blobs").resolve(backup.digests().getFirst());
            final var intact = Files.readAllBytes(path);
            Files.write(path, new byte[] {2});
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);

            support.clock().set(2000);
            maintenance.run();
            assertEquals(backup.sequence(), journal.snapshot().revision());
            assertArrayEquals(new byte[] {2}, Files.readAllBytes(path));
            assertEquals(Instant.ofEpochMilli(62_000), maintenance.nextDeadline());

            Files.write(path, intact);
            support.clock().set(62_000);
            maintenance.run();
            assertFalse(Files.exists(path));
            assertEquals(
                    BestieJournal.Operation.PURGE_COMPLETE,
                    journal.snapshot().entries().getLast().operation());
        }
    }

    @Test
    void idleTicksThrottleOnlySuccessfulMaintenanceAndNeverReopenAfterClockRollback(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var calls = new AtomicInteger();
            final var maintenance = new BestieRoutineMaintenance(
                    support.journal(),
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(support.journal(), support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    () -> {
                        calls.incrementAndGet();
                        return RetentionRules.defaults();
                    });
            maintenance.run();
            support.clock().set(100);
            maintenance.run();
            support.clock().set(60999);
            maintenance.run();
            assertEquals(1, calls.get());
            support.clock().set(61000);
            maintenance.run();
            assertEquals(2, calls.get());
        }
    }

    @Test
    void staleRetentionPassDoesNotStopTheControllerAndIsRetried(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var calls = new AtomicInteger();
            final var journal = support.journal();
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    () -> {
                        if (calls.getAndIncrement() == 0) {
                            throw new BestieJournal.JournalException("stale-revision", "Retention inputs changed");
                        }
                        return RetentionRules.defaults();
                    });
            maintenance.run();
            assertEquals(Instant.MIN, maintenance.nextDeadline());
            maintenance.run();
            assertEquals(2, calls.get());
            assertTrue(maintenance.nextDeadline().isAfter(support.clock().instant()));
        }
    }

    @Test
    void emptySessionSweepReobservesCandidatesFromAnotherWriterAfterTheThrottle(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var holds = new AtomicInteger();
            final var journal = support.journal();
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory, holds::incrementAndGet),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);
            maintenance.run();
            assertEquals(0, holds.get());

            // Timing without trusted ownership cannot be rewritten, but must enter the owner path.
            final var timing = new BestieTaskSessionTiming(
                    new BestieTaskTranscriptPurge.Ownership("root", "source", "directory", "run", "file"),
                    null,
                    null,
                    null,
                    null);
            new BestieJournal(directory.resolve("journal"))
                    .commit(
                            "timing",
                            journal.snapshot().revision(),
                            "task-transcript-time",
                            "session",
                            support.mapper().toBytes(timing));
            support.clock().set(30_000);
            maintenance.run();
            assertEquals(0, holds.get());
            assertEquals(Instant.ofEpochMilli(61_000), maintenance.nextDeadline());
            support.clock().set(61_000);
            maintenance.run();
            // Both the expiry pass and the retained-compression pass recheck task holds.
            assertEquals(2, holds.get());
            assertEquals(Instant.ofEpochMilli(3_661_000), maintenance.nextDeadline());

            support.clock().set(121_000);
            maintenance.run();
            assertEquals(2, holds.get(), "Unchanged minute ticks must not sweep owners");
            assertEquals(Instant.ofEpochMilli(3_661_000), maintenance.nextDeadline());

            support.clock().set(3_661_000);
            maintenance.run();
            assertEquals(2, holds.get(), "Hourly storage reconciliation must not run unchanged owners");
            assertEquals(Instant.ofEpochMilli(7_261_000), maintenance.nextDeadline());
        }
    }

    @Test
    void storageDeadlinesSkipUnchangedOwnersButReactToPolicyChanges(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var holds = new AtomicInteger();
            final var rules = new AtomicReference<>(RetentionRules.defaults());
            final var receipt = journal.commit("effect", 0, "effect-receipt", "run", "safety".getBytes(UTF_8));
            final var backup = journal.createBackup(
                    "backup",
                    receipt.sequence(),
                    "copy",
                    Set.of(receipt.digests().getFirst()),
                    support.clock().instant(),
                    rules.get(),
                    Duration.ofHours(2));
            final var timing = new BestieTaskSessionTiming(
                    new BestieTaskTranscriptPurge.Ownership("root", "source", "directory", "run", "file"),
                    null,
                    null,
                    null,
                    null);
            journal.commit(
                    "timing",
                    backup.sequence(),
                    "task-transcript-time",
                    "session",
                    support.mapper().toBytes(timing));
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory, holds::incrementAndGet),
                    foreground(support, directory),
                    support.clock(),
                    rules::get);
            maintenance.run();
            assertEquals(2, holds.get());
            assertEquals(Instant.ofEpochMilli(3_601_000), maintenance.nextDeadline());

            support.clock().set(3_601_000);
            maintenance.run();
            assertEquals(2, holds.get(), "The preparation deadline should only run storage");
            assertFalse(
                    journal.snapshot().exclusions().contains(backup.digests().getFirst()));

            rules.set(new RetentionRules(Duration.ofSeconds(3_690)));
            support.clock().set(3_661_000);
            maintenance.run();
            assertEquals(4, holds.get(), "Policy changes invalidate the owner observations");
            assertEquals(Instant.ofEpochMilli(3_691_000), maintenance.nextDeadline());
            support.clock().set(3_691_000);
            maintenance.run();
            assertEquals(4, holds.get(), "An exact backup expiry must not sweep unchanged owners");
            assertTrue(journal.snapshot().exclusions().contains(backup.digests().getFirst()));
            assertArrayEquals(
                    "safety".getBytes(UTF_8), journal.readBlob(receipt.digests().getFirst()));
        }
    }

    @Test
    void reportExpiryWakesMaintenanceBeforeTheMinuteThrottle(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var report = reports.publish(
                    "report",
                    journal.snapshot().revision(),
                    new ReportService.Context("task", "run", "invocation", "attempt", "v1"),
                    "Report",
                    "Summary",
                    Duration.ofMillis(100),
                    "<html><body><p>Private report</p></body></html>".getBytes(UTF_8));
            final var projection =
                    directory.resolve("bestie/reports/tasks/task/runs/run/" + report.reportId() + "/index.html");
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    reports,
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);
            maintenance.run();
            assertTrue(Files.exists(projection));
            assertEquals(Instant.ofEpochMilli(report.expiresAt()), maintenance.nextDeadline());

            support.clock().set(report.expiresAt());
            maintenance.run();
            assertFalse(Files.exists(projection));
            assertThrows(BestieJournal.JournalException.class, () -> reports.content(report.reportId()));
        }
    }

    @Test
    void busyStorageWorkIsRetriedAtTheMaintenanceDeadline(@TempDir final Path directory) throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            journal.snapshot();
            final var content = "untracked preparation";
            final var orphan = directory.resolve("journal/blobs").resolve(claimDigest(content));
            Files.createFile(
                    orphan, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(orphan, content);
            final var pending = new AtomicBoolean(true);
            final var maintenance = new BestieRoutineMaintenance(
                    journal.forMaintenance(pending::get),
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(journal, support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    RetentionRules::defaults);

            maintenance.run();
            pending.set(false);
            assertTrue(Files.exists(orphan));
            assertEquals(Instant.ofEpochMilli(61_000), maintenance.nextDeadline());
            support.clock().set(61_000);
            maintenance.run();
            assertFalse(Files.exists(orphan));
        }
    }

    @Test
    void failedMaintenanceIsNotAcknowledgedOrDelayedByTheThrottle(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var fail = new AtomicBoolean();
            final var maintenance = new BestieRoutineMaintenance(
                    support.journal(),
                    support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget()),
                    new BestieRunRetention(support.journal(), support.mapper(), support.clock(), 1000),
                    sessions(support, directory),
                    foreground(support, directory),
                    support.clock(),
                    () -> {
                        if (fail.get()) {
                            throw new IllegalStateException("Owner configuration unavailable");
                        }
                        return RetentionRules.defaults();
                    });
            maintenance.run();
            support.clock().set(61_000);
            fail.set(true);
            final var before = support.journal().snapshot();
            assertThrows(IllegalStateException.class, maintenance::run);
            assertEquals(Instant.MIN, maintenance.nextDeadline());
            assertEquals(before, support.journal().snapshot());
            fail.set(false);
            assertDoesNotThrow(maintenance::run);
            assertNotEquals(Instant.MIN, maintenance.nextDeadline());
        }
    }

    private BestieForegroundSessionRetention foreground(final ArtifactTestSupport support, final Path directory) {
        final var records = new KnowledgeRecords(support.journal(), support.mapper());
        final var configuration = support.mapper()
                .fromString(CodingAgentConfiguration.class, "{\"storageHome\":\"" + directory.toAbsolutePath() + "\"}");
        return new BestieForegroundSessionRetention(
                records,
                new LearningSources(records, support.mapper()),
                new FileSessionStore(configuration, support.mapper(), support.clock()),
                new ServiceAdmissionGate(directory.toAbsolutePath(), support.journal(), support.mapper()),
                support.mapper(),
                support.clock());
    }

    private BestieTaskSessionRetention sessions(final ArtifactTestSupport support, final Path directory) {
        return sessions(support, directory, () -> {});
    }

    private BestieTaskSessionRetention sessions(
            final ArtifactTestSupport support, final Path directory, final Runnable observedHolds) {
        final var records = new KnowledgeRecords(support.journal(), support.mapper());
        final var configuration = support.mapper()
                .fromString(CodingAgentConfiguration.class, "{\"storageHome\":\"" + directory.toAbsolutePath() + "\"}");
        return new BestieTaskSessionRetention(
                records,
                new LearningSources(records, support.mapper()),
                new FileSessionStore(configuration, support.mapper(), support.clock()),
                new ServiceAdmissionGate(directory.toAbsolutePath(), support.journal(), support.mapper()),
                support.mapper(),
                support.clock(),
                () -> {
                    observedHolds.run();
                    return new BestieTaskSessionRetention.Holds(records.revision(), Set.of());
                });
    }
}
