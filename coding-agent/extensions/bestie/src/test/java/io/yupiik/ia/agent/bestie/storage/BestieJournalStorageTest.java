/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJournalStorageTest {
    private static final long MIB = 1024L * 1024;

    @TempDir
    Path temporary;

    @Test
    void packingIsTransparentToReceiptsAndBackupDependencies() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var firstBytes = snapshot(1, 200_000);
        final var first = journal.commit("first", 0, "coordinator", "runtime", firstBytes);
        final var firstHash = first.digests().getFirst();
        assertTrue(Files.size(blob(directory, first)) < firstBytes.length);

        final var secondBytes = snapshot(2, 200_000);
        final var second = journal.commit("second", first.sequence(), "coordinator", "runtime", secondBytes);
        assertEquals(first, journal.commit("first", 0, "coordinator", "runtime", firstBytes));
        final var restarted = new BestieJournal(directory);
        assertArrayEquals(firstBytes, restarted.readBlob(firstHash));
        assertArrayEquals(firstBytes, restarted.readEntries("coordinator").get(first));
        assertArrayEquals(
                secondBytes,
                restarted.readView(Set.of(), Set.of("coordinator")).content().get(second));
        restarted.inspect(inspection -> {
            assertEquals(firstBytes.length, inspection.blobSize(firstHash));
            assertArrayEquals(firstBytes, inspection.readBlob(firstHash));
            return null;
        });
        assertEquals(restarted.snapshot(), restarted.verifyIntegrity());

        final var now = Instant.parse("2026-07-01T00:00:00Z");
        final var rules = RetentionRules.defaults();
        final var backup = restarted.createBackup(
                "backup", second.sequence(), "backup-id", Set.of(firstHash), now, rules, Duration.ofDays(1));
        Files.delete(blob(directory, first));
        restarted.restoreBackup(backup.sequence(), backup.digests().getFirst(), now, rules);
        assertArrayEquals(firstBytes, restarted.readBlob(firstHash));
        assertTrue(restarted.compactCoordinatorHistory(2) > 0);
        restarted.purge("forget", backup.sequence(), Set.of(firstHash));
        assertFalse(Files.exists(blob(directory, first)));
        assertFalse(Files.exists(blob(directory, backup)));
        assertEquals(
                "revoked",
                assertThrows(BestieJournal.JournalException.class, () -> restarted.readBlob(firstHash))
                        .code());
        assertArrayEquals(secondBytes, restarted.readBlob(second.digests().getFirst()));
    }

    @Test
    void boundedCompactionMakesProgressPastPackedReceiptsAndCountsNetBytes() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        journal.commit("packed", 0, "coordinator", "runtime", snapshot(0, 100_000));
        final var legacyBytes = snapshot(1, 300_000);
        final var legacy = journal.commit("legacy", 1, "coordinator", "runtime", legacyBytes);
        // Simulate the legacy representation of the exact committed logical blob.
        Files.write(blob(directory, legacy), legacyBytes);
        assertTrue(journal.storageUsage().reclaimableBytes() > 0);
        final var receipts = journal.snapshot();
        new BestieJournal(directory).compactCoordinatorHistory(1);
        assertEquals(legacyBytes.length, Files.size(blob(directory, legacy)));
        final var before = journal.storageUsage();
        final var reclaimed = new BestieJournal(directory).compactCoordinatorHistory(1);
        assertTrue(reclaimed > 0);
        final var after = journal.storageUsage();
        assertEquals(before.usedBytes() - reclaimed, after.usedBytes());
        assertTrue(before.reclaimableBytes() <= reclaimed);
        assertEquals(0, after.reclaimableBytes());
        assertEquals(receipts, journal.verifyIntegrity());
        assertArrayEquals(legacyBytes, journal.readBlob(legacy.digests().getFirst()));
        assertEquals(0, journal.compactCoordinatorHistory(2));
    }

    @Test
    void repairReplacesManifestsButDoesNotRecreateMissingSharedPart() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var firstBytes = snapshot(1, 200_000);
        final var secondBytes = snapshot(2, 200_000);
        final var first = journal.commit("first", 0, "coordinator", "runtime", firstBytes);
        final var second = journal.commit("second", first.sequence(), "coordinator", "runtime", secondBytes);
        final var now = Instant.parse("2026-07-01T00:00:00Z");
        final var rules = RetentionRules.defaults();
        final var backup = journal.createBackup(
                "backup",
                second.sequence(),
                "backup-id",
                Set.of(hash(first), hash(second)),
                now,
                rules,
                Duration.ofDays(1));
        final var part = onlyPart(directory);
        Files.delete(part);
        assertThrows(BestieJournal.JournalException.class, () -> journal.readBlob(hash(first)));
        assertThrows(BestieJournal.JournalException.class, () -> journal.readBlob(hash(second)));
        final var priorReceipts = journal.snapshot();

        final var restarted = new BestieJournal(directory);
        final var manifest = blob(directory, first);
        final var stored = Files.readAllBytes(manifest);
        final var damaged = stored.clone();
        damaged[damaged.length - 1] ^= 1;
        Files.write(manifest, damaged);
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> restarted.restoreBackup(backup.sequence(), hash(backup), now, rules))
                        .code());
        assertArrayEquals(damaged, Files.readAllBytes(manifest));
        Files.write(manifest, stored);

        assertEquals(priorReceipts, restarted.restoreBackup(backup.sequence(), hash(backup), now, rules));
        assertArrayEquals(firstBytes, Files.readAllBytes(blob(directory, first)));
        assertArrayEquals(secondBytes, Files.readAllBytes(blob(directory, second)));
        assertFalse(Files.exists(part));
        assertEquals(priorReceipts, restarted.verifyIntegrity());
    }

    @Test
    void rawPurgeRetriesBlobSyncWithoutReadingDamagedParts() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var history = journal.commit("history", 0, "coordinator", "runtime", snapshot(1, 200_000));
        final var raw = journal.commit("raw", history.sequence(), "memory", "raw", new byte[] {1});
        final var part = onlyPart(directory);
        Files.write(part, new byte[] {2});
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("blobs"))) {
                throw new IOException("Injected blob unlink sync failure");
            }
            sync(path);
        });
        assertThrows(
                BestieJournal.JournalException.class, () -> failing.purge("forget", raw.sequence(), Set.of(hash(raw))));
        assertFalse(Files.exists(blob(directory, raw)));
        assertEquals(
                BestieJournal.Operation.PURGE_INTENT,
                journal.inspect(
                        inspection -> inspection.snapshot().entries().getLast().operation()));

        final var reopened = new BestieJournal(directory);
        final var done = reopened.purge("forget", raw.sequence(), Set.of(hash(raw)));
        assertEquals(BestieJournal.Operation.PURGE_COMPLETE, done.operation());
        assertEquals(raw.sequence() + 2, done.sequence());
        assertArrayEquals(new byte[] {2}, Files.readAllBytes(part));
        assertThrows(BestieJournal.JournalException.class, () -> reopened.verifyIntegrity());
    }

    @Test
    void packedPurgeHoldsBeforeIntentAndAnInterruptedPurgeRemainsRetryable() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var first = journal.commit("first", 0, "coordinator", "runtime", snapshot(1, 200_000));
        final var survivor =
                journal.commit("survivor", first.sequence(), "coordinator", "runtime", snapshot(2, 200_000));
        final var part = onlyPart(directory);
        final var intact = Files.readAllBytes(part);
        final var selected = Set.of(hash(first));
        Files.write(part, new byte[] {2});
        assertThrows(
                BestieJournal.JournalException.class, () -> journal.purge("forget", survivor.sequence(), selected));
        assertEquals(survivor.sequence(), journal.snapshot().revision());
        assertTrue(Files.exists(blob(directory, first)));
        assertArrayEquals(new byte[] {2}, Files.readAllBytes(part));

        Files.write(part, intact);
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("blobs"))) {
                throw new IOException("Injected blob unlink sync failure");
            }
            sync(path);
        });
        assertThrows(
                BestieJournal.JournalException.class, () -> failing.purge("forget", survivor.sequence(), selected));
        assertFalse(Files.exists(blob(directory, first)));
        Files.write(part, new byte[] {2});
        final var reopened = new BestieJournal(directory);
        assertEquals(
                BestieJournal.Operation.PURGE_INTENT,
                reopened.snapshot().entries().getLast().operation());
        assertThrows(
                BestieJournal.JournalException.class, () -> reopened.purge("forget", survivor.sequence(), selected));
        assertArrayEquals(new byte[] {2}, Files.readAllBytes(part));

        Files.write(part, intact);
        assertEquals(
                BestieJournal.Operation.PURGE_COMPLETE,
                reopened.purge("forget", survivor.sequence(), selected).operation());
        assertArrayEquals(snapshot(2, 200_000), reopened.readBlob(hash(survivor)));
        assertArrayEquals(intact, Files.readAllBytes(part));
    }

    @Test
    void purgeCompletionWaitsForAllPartUnlinksAndTheirSyncEvenOnRetry() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var parts = directory.resolve("coordinator-parts");
        final var fail = new AtomicBoolean();
        final var journal = new BestieJournal(directory, path -> {
            if (path.equals(parts) && fail.get()) {
                throw new IOException("Injected part unlink sync failure");
            }
            sync(path);
        });
        final var entry = journal.commit("first", 0, "coordinator", "runtime", snapshot(1, 200_000));
        final var part = onlyPart(directory);
        for (int i = 0; i < 257; i++) {
            privateFile(parts.resolve("pending-" + i + ".pack"));
        }
        fail.set(true);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(
                    "not-ready",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> journal.purge("forget", entry.sequence(), Set.of(hash(entry))))
                            .code());
            assertFalse(Files.exists(blob(directory, entry)));
            assertFalse(Files.exists(part));
            try (final var files = Files.list(parts)) {
                assertEquals(0, files.count());
            }
            assertEquals(
                    BestieJournal.Operation.PURGE_INTENT,
                    journal.inspect(inspection ->
                            inspection.snapshot().entries().getLast().operation()));
            journal.storageUsage();
        }
        fail.set(false);
        final var done = new BestieJournal(directory).purge("forget", entry.sequence(), Set.of(hash(entry)));
        assertEquals(BestieJournal.Operation.PURGE_COMPLETE, done.operation());
        assertEquals(entry.sequence() + 2, done.sequence());
    }

    @Test
    void storageUsageDoesNotInitializeOrCleanCheckpointPreparation() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var usageOnly = new BestieJournal(directory, path -> {
            throw new AssertionError("Usage must not sync " + path);
        });
        assertEquals(0, usageOnly.storageUsage().usedBytes());
        assertFalse(Files.exists(directory));

        final var journal = new BestieJournal(directory);
        journal.snapshot();
        final var checkpoint = privateFile(directory.resolve("checkpoint.pending"));
        Files.writeString(checkpoint, "staged");
        assertEquals(6, usageOnly.storageUsage().usedBytes());
        assertEquals("staged", Files.readString(checkpoint));
        Files.delete(directory.resolve("journal.bin"));
        assertEquals(6, usageOnly.storageUsage().usedBytes());
        assertFalse(Files.exists(directory.resolve("journal.bin")));
    }

    @Test
    void preparationCleanupAcceptsMoreThanTenThousandFinalNames() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        journal.snapshot();
        final var sha = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i <= 10_000; i++) {
            final var bytes = Integer.toString(i).getBytes(UTF_8);
            final var hash = HexFormat.of().formatHex(sha.digest(bytes));
            Files.write(privateFile(directory.resolve("blobs").resolve(hash)), bytes);
        }
        final var result = journal.purgePreparations(0, 1);
        assertEquals(1, result.deleted().size());
        assertEquals(10_000, result.blocked().size());
    }

    @Test
    void pressureCompactsBeforeAdmissionAndPreservesSpaceForReconciliation() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var bytes = snapshot(0, 200_000);
        final var old = journal.commit("old", 0, "coordinator", "runtime", bytes);
        Files.write(blob(directory, old), bytes);
        final var preparation = directory.resolve("blobs/pending-123.blob");
        privateFile(preparation);
        final var orphan = privateFile(directory.resolve("coordinator-parts/pending-123.pack"));
        try (final var file = FileChannel.open(preparation, StandardOpenOption.WRITE)) {
            file.position(768 * MIB - 1);
            file.write(ByteBuffer.wrap(new byte[] {1}));
            journal.requireAdmissionCapacity();
            assertTrue(Files.size(blob(directory, old)) < bytes.length);
            assertTrue(Files.exists(orphan));

            file.position(900 * MIB - 1);
            file.write(ByteBuffer.wrap(new byte[] {1}));
            final var usage = journal.storageUsage();
            assertEquals(1024 * MIB, usage.limitBytes());
            assertTrue(usage.usedBytes() >= 900 * MIB);
            assertTrue(usage.usedBytes() > usage.limitBytes() - usage.reservedBytes());
            assertEquals(
                    "capacity-exhausted",
                    assertThrows(BestieJournal.JournalException.class, journal::requireAdmissionCapacity)
                            .code());
            final var alreadyAdmitted =
                    journal.commit("reconcile", old.sequence(), "coordinator", "runtime", snapshot(1, 20_000));
            assertTrue(Files.exists(orphan));
            journal.purge(
                    "cleanup", alreadyAdmitted.sequence(), Set.of(old.digests().getFirst()));
            assertTrue(journal.verifyIntegrity()
                    .exclusions()
                    .contains(old.digests().getFirst()));
        }
    }

    @Test
    void inspectionCeilingCountsDecodedBytes() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        for (var i = 0; i < 5; i++) {
            journal.commit("snapshot-" + i, i, "coordinator", "runtime", snapshot(i, (int) (7 * MIB)));
        }
        assertTrue(journal.storageUsage().usedBytes() < MIB);
        journal.inspect(inspection -> {
            final var entries = inspection.snapshot().entries();
            for (var i = 0; i < 4; i++) {
                assertTrue(inspection.readBlob(entries.get(i).digests().getFirst()).length > 7 * MIB);
            }
            assertEquals(
                    "capacity-exhausted",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> inspection.readBlob(
                                            entries.getLast().digests().getFirst()))
                            .code());
            return null;
        });
    }

    @Test
    void failedPackCannotPublishAnOrphanReference() throws IOException {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("coordinator-parts"))) {
                throw new IOException("Injected part namespace sync failure");
            }
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        final var bytes = snapshot(1, 100_000);
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.commit("retry", 0, "coordinator", "runtime", bytes))
                        .code());
        final var restarted = new BestieJournal(directory);
        assertEquals(0, restarted.snapshot().revision());
        final var recovered = restarted.commit("retry", 0, "coordinator", "runtime", bytes);
        assertArrayEquals(bytes, restarted.readBlob(recovered.digests().getFirst()));
        restarted.verifyIntegrity();
    }

    private static byte[] snapshot(final int revision, final int length) {
        return ("{\"revision\":" + revision + ",\"runs\":{\"run\":{\"spec\":{\"text\":\"" + "a".repeat(length)
                        + "\"}}}}")
                .getBytes(UTF_8);
    }

    private static Path blob(final Path directory, final BestieJournal.Entry entry) {
        return directory.resolve("blobs").resolve(hash(entry));
    }

    private static String hash(final BestieJournal.Entry entry) {
        return entry.digests().getFirst();
    }

    private static Path onlyPart(final Path directory) throws IOException {
        try (final var files = Files.list(directory.resolve("coordinator-parts"))) {
            final var paths = files.toList();
            assertEquals(1, paths.size());
            return paths.getFirst();
        }
    }

    private static Path privateFile(final Path path) throws IOException {
        return Files.createFile(
                path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    private static void sync(final Path path) throws IOException {
        try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
