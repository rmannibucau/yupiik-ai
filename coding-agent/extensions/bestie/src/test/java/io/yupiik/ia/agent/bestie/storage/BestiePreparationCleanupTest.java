/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog.claimDigest;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestiePreparationCleanupTest {
    @Test
    void noOpStorageMaintenanceDoesNotReadUnrelatedContentOrAdvanceRevision(@TempDir final Path home) throws Exception {
        final var journalHome = home.resolve("journal");
        final var journal = new BestieJournal(journalHome);
        final var content = "unrelated safety authority".getBytes(UTF_8);
        final var receipt = journal.commit("safety", 0, "safety", "receipt", content);
        final var blob = journalHome.resolve("blobs").resolve(receipt.digests().getFirst());
        final var recordingPath = home.resolve("maintenance.jfr");
        try (final var recording = new Recording()) {
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withoutStackTrace();
            recording.start();
            final var result = journal.maintainStorage(RetentionRules.defaults(), Instant.EPOCH, 128);
            assertEquals(1, result.revision());
            assertTrue(result.deleted().isEmpty());
            assertTrue(result.blocked().isEmpty());
            recording.stop();
            recording.dump(recordingPath);
        }
        assertEquals(
                0L,
                RecordingFile.readAllEvents(recordingPath).stream()
                        .filter(event ->
                                "jdk.FileRead".equals(event.getEventType().getName()))
                        .filter(event -> blob.toString().equals(event.getString("path")))
                        .mapToLong(event -> event.getLong("bytesRead"))
                        .sum());

        Files.writeString(blob, "corrupt");
        final var result = journal.maintainStorage(RetentionRules.defaults(), Instant.EPOCH, 128);
        assertEquals(1, result.revision());
        assertTrue(result.deleted().isEmpty());
        assertTrue(result.blocked().isEmpty());
        assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
    }

    @Test
    void routineSweepHoldsCodecGarbageUntilHistoryCanBeVerified(@TempDir final Path home) throws Exception {
        final var journal = new BestieJournal(home);
        final var original = "verified history";
        final var history = journal.commit("history", 0, "coordinator", "runtime", original.getBytes(UTF_8));
        final var historicalBlob =
                home.resolve("blobs").resolve(history.digests().getFirst());
        final var parts = Files.createDirectory(
                home.resolve("coordinator-parts"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var orphan = Files.createFile(
                parts.resolve("pending-123.pack"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(historicalBlob, "corrupt history");

        final var result = journal.sweepStorage(RetentionRules.defaults(), Instant.EPOCH, 128);
        assertEquals(history.sequence(), result.preparations().revision());
        assertTrue(result.preparations().deleted().isEmpty());
        assertTrue(result.preparations().blocked().isEmpty(), "Codec holds are not preparation holds");
        assertFalse(result.pending(), "Corruption waits for the regular scan, not a batch continuation");
        assertTrue(Files.exists(orphan));
        assertEquals("corrupt history", Files.readString(historicalBlob));

        Files.writeString(historicalBlob, original);
        journal.sweepStorage(RetentionRules.defaults(), Instant.EPOCH, 128);
        assertFalse(Files.exists(orphan));
    }

    @Test
    void storageMaintenanceCleansPreparationsAfterBackupExpiryWithoutRemovingItsSource(@TempDir final Path home)
            throws Exception {
        final var journal = new BestieJournal(home);
        final var source = journal.commit("live", 0, "safety", "receipt", "live safety".getBytes(UTF_8));
        final var rules = RetentionRules.defaults();
        final var backup = journal.createBackup(
                "backup", 1, "copy", Set.copyOf(source.digests()), Instant.EPOCH, rules, Duration.ofSeconds(1));
        assertEquals(
                Instant.EPOCH.plusSeconds(1),
                journal.sweepStorage(rules, Instant.EPOCH, 128).nextBackupExpiry());
        final var orphan = prepare(home, "uncommitted bytes");
        final var sweep = journal.sweepStorage(rules, Instant.EPOCH.plusSeconds(1), 128);
        final var result = sweep.preparations().deleted().isEmpty() && sweep.pending()
                ? journal.maintainStorage(rules, Instant.EPOCH.plusSeconds(1), 128)
                : sweep.preparations();
        assertEquals(Set.of(orphan.getFileName().toString()), result.deleted());
        assertTrue(result.blocked().isEmpty());
        assertFalse(Files.exists(orphan));
        final var after = journal.snapshot();
        assertEquals(result.revision(), after.revision());
        assertTrue(after.exclusions().containsAll(backup.digests()));
        assertArrayEquals(
                "live safety".getBytes(UTF_8), journal.readBlob(source.digests().getFirst()));
    }

    @Test
    void detachedNoOpDoesNotAskForAWriterAndAPositivePlanDefersOnBusy(@TempDir final Path home) throws Exception {
        final var journal = new BestieJournal(home);
        final var before = journal.snapshot();
        final var rules = RetentionRules.defaults();
        final var background = journal.forMaintenance(() -> true);
        final var empty = background.sweepStorage(before, rules, Instant.EPOCH, 128);
        assertFalse(empty.pending());
        assertEquals(before.revision(), empty.preparations().revision());

        final var orphan = prepare(home, "untracked");
        final var busy = assertThrows(
                BestieJournal.JournalException.class, () -> background.sweepStorage(before, rules, Instant.EPOCH, 128));
        assertEquals("busy", busy.code());
        assertTrue(Files.exists(orphan));
        assertEquals(before, journal.snapshot());
    }

    @Test
    void stalePlanCannotReclaimAPreparationNowOwnedBySafety(@TempDir final Path home) throws Exception {
        final var journal = new BestieJournal(home);
        final var before = journal.snapshot();
        final var orphan = prepare(home, "later committed");
        journal.commit("safety", before.revision(), "effect-receipt", "safety", "later committed".getBytes(UTF_8));

        final var stale = journal.sweepStorage(before, RetentionRules.defaults(), Instant.EPOCH, 128);
        assertTrue(stale.pending());
        assertTrue(stale.preparations().deleted().isEmpty());
        assertTrue(Files.exists(orphan));
        assertFalse(journal.sweepStorage(RetentionRules.defaults(), Instant.EPOCH, 128)
                .pending());
    }

    @Test
    void untrackedContentIdentityIsRecheckedBeforePublishingDisposal(@TempDir final Path home) throws Exception {
        final var normal = new BestieJournal(home);
        final var before = normal.snapshot();
        final var orphan = prepare(home, "original preparation");
        final var changed = new AtomicBoolean();
        final var journal = new BestieJournal(home, path -> {
            if (path.equals(home.getParent()) && changed.compareAndSet(false, true)) {
                Files.writeString(orphan, "different bytes at the same name");
            }
        });

        assertThrows(
                BestieJournal.JournalException.class,
                () -> journal.sweepStorage(before, RetentionRules.defaults(), Instant.EPOCH, 128));
        assertTrue(changed.get());
        assertEquals("different bytes at the same name", Files.readString(orphan));
        assertEquals(before, normal.snapshot());
    }

    @Test
    void slowFirstAtomicItemMakesProgressAndLeavesAContinuation(@TempDir final Path home) throws Exception {
        final var normal = new BestieJournal(home);
        final var before = normal.snapshot();
        final var first = prepare(home, "one");
        final var second = prepare(home, "two");
        final var waited = new AtomicBoolean();
        final var journal = new BestieJournal(home, path -> {
            if (path.equals(home.resolve("blobs")) && waited.compareAndSet(false, true)) {
                try {
                    Thread.sleep(60); // Deliberately exceed the 50 ms budget inside the first item.
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
        });
        final var rules = RetentionRules.defaults();
        final var batch = journal.sweepStorage(before, rules, Instant.EPOCH, 128);
        assertTrue(waited.get());
        assertTrue(batch.pending());
        assertEquals(1, batch.preparations().deleted().size());
        assertNotEquals(Files.exists(first), Files.exists(second));

        final var continuation = normal.sweepStorage(rules, Instant.EPOCH, 128);
        assertFalse(continuation.pending());
        assertEquals(1, continuation.preparations().deleted().size());
        assertFalse(Files.exists(first));
        assertFalse(Files.exists(second));
    }

    @Test
    void executionPendingYieldsAfterTheFirstAtomicItem(@TempDir final Path home) throws Exception {
        final var normal = new BestieJournal(home);
        final var before = normal.snapshot();
        final var first = prepare(home, "first pending");
        final var second = prepare(home, "second pending");
        final var pending = new AtomicBoolean();
        final var journal = new BestieJournal(home, path -> {
            if (path.equals(home.resolve("blobs"))) {
                pending.set(true); // Arrives during the first atomic item's durability work.
            }
        });
        final var rules = RetentionRules.defaults();
        final var batch = journal.forMaintenance(pending::get).sweepStorage(before, rules, Instant.EPOCH, 128);
        assertTrue(batch.pending());
        assertEquals(1, batch.preparations().deleted().size());
        assertTrue(pending.get());
        assertNotEquals(Files.exists(first), Files.exists(second));
        assertFalse(normal.sweepStorage(rules, Instant.EPOCH, 128).pending());
    }

    @Test
    void orphanFinalNamesAreOwnedBeforeIntentAndExcludedBeforeRestartValidation(@TempDir final Path home)
            throws Exception {
        final var journal = new BestieJournal(home);
        final var live = journal.commit("live", 0, "safety", "receipt", "live safety".getBytes(UTF_8));
        final var orphan = prepare(home, "uncommitted private text");
        final var result = journal.purgePreparations(journal.snapshot().revision(), 256);
        assertEquals(Set.of(orphan.getFileName().toString()), result.deleted());
        assertTrue(result.blocked().isEmpty());
        assertEquals("uncommitted private text".getBytes(UTF_8).length, result.deletedBytes());
        assertFalse(Files.exists(orphan));
        assertArrayEquals(
                "live safety".getBytes(UTF_8), journal.readBlob(live.digests().getFirst()));
        final var snapshot = journal.snapshot();
        final var owner = snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("storage-preparation"))
                .findFirst()
                .orElseThrow();
        final var intent = snapshot.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PURGE_INTENT)
                .findFirst()
                .orElseThrow();
        assertTrue(owner.sequence() < intent.sequence());
        journal.checkpoint();
        prepare(home, "uncommitted private text");
        final var restarted = new BestieJournal(home);
        assertTrue(
                restarted.snapshot().exclusions().contains(orphan.getFileName().toString()));
        assertFalse(Files.exists(orphan));
    }

    @Test
    void interruptedUnlinkRecoversThroughOrdinaryPurgeIntent(@TempDir final Path home) throws Exception {
        final var normal = new BestieJournal(home);
        normal.snapshot();
        final var orphan = prepare(home, "interrupted private text");
        final var fail = new AtomicBoolean(true);
        final var journal = new BestieJournal(home, path -> {
            if (path.getFileName().toString().equals("blobs") && !Files.exists(orphan) && fail.get()) {
                throw new IOException("unlink durability interrupted");
            }
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        assertThrows(
                BestieJournal.JournalException.class,
                () -> journal.purgePreparations(journal.snapshot().revision(), 256));
        fail.set(false);
        final var restarted = new BestieJournal(home);
        final var snapshot = restarted.snapshot();
        assertTrue(snapshot.exclusions().contains(orphan.getFileName().toString()));
        assertFalse(Files.exists(orphan));
        assertTrue(snapshot.entries().stream()
                .anyMatch(entry -> entry.operation() == BestieJournal.Operation.PURGE_COMPLETE));
    }

    @Test
    void unknownNamesCapacityAndProtectedAliasesAreVisibleHolds(@TempDir final Path home) throws Exception {
        final var journal = new BestieJournal(home);
        journal.snapshot();
        final var first = prepare(home, "first orphan");
        final var second = prepare(home, "second orphan");
        final var unknown = home.resolve("blobs/pending-unknown.blob");
        Files.writeString(unknown, "unknown representation");
        Files.setPosixFilePermissions(unknown, PosixFilePermissions.fromString("rw-------"));
        final var result = journal.purgePreparations(journal.snapshot().revision(), 1);
        assertEquals(1, result.deleted().size());
        assertEquals(2, result.blocked().size());
        assertTrue(result.blocked().contains(claimDigest(unknown.getFileName().toString())));
        assertTrue(Files.exists(unknown));
        assertTrue(Files.exists(first) || Files.exists(second));
        final var protectedBlob = journal.commit(
                "prepared", journal.snapshot().revision(), "storage-preparation", "copy", "protected".getBytes(UTF_8));
        journal.commit("alias", journal.snapshot().revision(), "safety", "alias", "protected".getBytes(UTF_8));
        final var cleanup = journal.purgePreparations(journal.snapshot().revision(), 256);
        assertTrue(cleanup.blocked().contains(protectedBlob.digests().getFirst()));
        assertTrue(Files.exists(
                home.resolve("blobs").resolve(protectedBlob.digests().getFirst())));
    }

    private Path prepare(final Path home, final String content) throws IOException {
        final var path = home.resolve("blobs").resolve(claimDigest(content));
        Files.writeString(path, content);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        return path;
    }
}
