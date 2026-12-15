/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieLegacyMigrationTest {
    private static final byte[] SOURCE = "known historical content and safety".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SAFETY = "independent historical safety".getBytes(StandardCharsets.UTF_8);

    @Test
    void replacementNamespaceFailureCannotExcludeOriginal(@TempDir final Path directory) throws Exception {
        final var normal = new BestieJournal(directory);
        final var source = normal.commit("original", 0, "coordinator", "runtime", SOURCE);
        normal.commit("latest", 1, "coordinator", "runtime", new byte[] {2});
        final var safetyPath = directory.resolve("blobs").resolve(hash(SAFETY));
        final var fail = new AtomicBoolean(true);
        final var journal = new BestieJournal(directory, path -> {
            if (path.getFileName().toString().equals("blobs") && Files.exists(safetyPath) && fail.get()) {
                throw new IOException("replacement namespace failure");
            }
            sync(path);
        });
        assertThrows(
                BestieJournal.JournalException.class,
                () -> journal.migrateHistoricalCoordinator(2, source, SAFETY, Map.of(), 256));
        assertArrayEquals(SOURCE, normal.readBlob(source.digests().getFirst()));
        assertTrue(normal.snapshot().exclusions().isEmpty());
        assertTrue(normal.readEntries("coordinator-retention-safety").isEmpty());
        fail.set(false);
        final var result = journal.migrateHistoricalCoordinator(2, source, SAFETY, Map.of(), 256);
        assertEquals(SOURCE.length, result.deletedBytes());
        assertEquals(Set.of(source.digests().getFirst()), result.deleted());
        assertEquals(1, normal.readEntries("coordinator-retention-safety").size());
    }

    @Test
    void deletionFailureLeavesProtectedReplacementAndRecoverableIntent(@TempDir final Path directory) throws Exception {
        final var normal = new BestieJournal(directory);
        final var source = normal.commit("original", 0, "coordinator", "runtime", SOURCE);
        final var latest = normal.commit("latest", 1, "coordinator", "runtime", new byte[] {2});
        final var sourcePath =
                directory.resolve("blobs").resolve(source.digests().getFirst());
        final var safetyPath = directory.resolve("blobs").resolve(hash(SAFETY));
        final var fail = new AtomicBoolean(true);
        final var journal = new BestieJournal(directory, path -> {
            if (path.getFileName().toString().equals("blobs") && !Files.exists(sourcePath) && fail.get()) {
                assertTrue(Files.exists(safetyPath), "Replacement must exist before original unlink");
                assertArrayEquals(SAFETY, Files.readAllBytes(safetyPath));
                throw new IOException("deletion namespace failure");
            }
            sync(path);
        });
        assertThrows(
                BestieJournal.JournalException.class,
                () -> journal.migrateHistoricalCoordinator(2, source, SAFETY, Map.of(), 256));
        assertFalse(Files.exists(sourcePath));
        assertThrows(BestieJournal.JournalException.class, journal::snapshot);
        fail.set(false);
        final var recovered = journal.snapshot();
        final var archive = recovered.entries().stream()
                .filter(entry -> entry.kind().equals("coordinator-retention-safety"))
                .findFirst()
                .orElseThrow();
        final var intent = recovered.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PURGE_INTENT)
                .findFirst()
                .orElseThrow();
        final var complete = recovered.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PURGE_COMPLETE)
                .findFirst()
                .orElseThrow();
        assertTrue(archive.sequence() < intent.sequence());
        assertTrue(intent.sequence() < complete.sequence());
        assertEquals(source.digests().getFirst(), archive.entityId());
        assertArrayEquals(SAFETY, normal.readBlob(archive.digests().getFirst()));
        assertArrayEquals(new byte[] {2}, normal.readBlob(latest.digests().getFirst()));
        assertTrue(recovered.entries().contains(source));
        assertEquals(
                "revoked",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> normal.readBlob(source.digests().getFirst()))
                        .code());
        assertEquals(
                0,
                normal.migrateHistoricalCoordinator(recovered.revision(), source, SAFETY, Map.of(), 256)
                        .deletedBytes());
        normal.checkpoint();
        assertEquals(
                1,
                new BestieJournal(directory)
                        .readEntries("coordinator-retention-safety")
                        .size());
    }

    @Test
    void archivePreparationDoesNotAuthorizeReusingOldHolds(@TempDir final Path directory) throws Exception {
        final var journal = new BestieJournal(directory);
        final var source = journal.commit("original", 0, "coordinator", "runtime", SOURCE);
        journal.commit("latest", 1, "coordinator", "runtime", new byte[] {2});
        // A crash after the normal archive PUT but before intent is harmless. A fresh check is required.
        final var archiveId =
                hash(("coordinator-retention-safety:" + source.digests().getFirst()).getBytes(StandardCharsets.UTF_8));
        journal.commit(
                archiveId, 2, "coordinator-retention-safety", source.digests().getFirst(), SAFETY);
        assertEquals(
                "stale-revision",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.migrateHistoricalCoordinator(2, source, SAFETY, Map.of(), 256))
                        .code());
        assertArrayEquals(SOURCE, journal.readBlob(source.digests().getFirst()));
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.migrateHistoricalCoordinator(3, source, new byte[] {3}, Map.of(), 256))
                        .code());
        assertEquals(
                SOURCE.length,
                journal.migrateHistoricalCoordinator(3, source, SAFETY, Map.of(), 256)
                        .deletedBytes());
        assertEquals(1, journal.readEntries("coordinator-retention-safety").size());
    }

    @Test
    void unknownDependentsAndSharedAliasesAreHeldBeforeArchivePublication(@TempDir final Path directory) {
        final var journal = new BestieJournal(directory);
        final var source = journal.commit("original", 0, "coordinator", "runtime", SOURCE);
        journal.commit("latest", 1, "coordinator", "runtime", new byte[] {2});
        journal.commitDependent(
                "unknown-dependent",
                2,
                "independent-effect-proof",
                "older-generation",
                new byte[] {4},
                Set.of(source.digests().getFirst()));
        final var revision = journal.snapshot().revision();
        final var result = journal.migrateHistoricalCoordinator(revision, source, SAFETY, Map.of(), 256);
        assertEquals(Set.of(source.digests().getFirst()), result.blocked());
        assertEquals(revision, result.revision());
        assertTrue(journal.readEntries("coordinator-retention-safety").isEmpty());
        assertArrayEquals(SOURCE, journal.readBlob(source.digests().getFirst()));
    }

    @Test
    void requiredLatestAndDeletionBudgetRemainHardHolds(@TempDir final Path directory) {
        final var journal = new BestieJournal(directory);
        final var source = journal.commit("original", 0, "coordinator", "runtime", SOURCE);
        assertEquals(
                Set.of(source.digests().getFirst()),
                journal.migrateHistoricalCoordinator(1, source, SAFETY, Map.of(), 256)
                        .blocked());
        journal.commit("latest", 1, "coordinator", "runtime", new byte[] {2});
        journal.createBackup(
                "backup",
                2,
                "copy",
                Set.of(source.digests().getFirst()),
                Instant.EPOCH,
                RetentionRules.defaults(),
                null);
        final var revision = journal.snapshot().revision();
        assertEquals(
                Set.of(source.digests().getFirst()),
                journal.migrateHistoricalCoordinator(revision, source, SAFETY, Map.of(), 1)
                        .blocked());
        assertEquals(revision, journal.snapshot().revision());
        assertTrue(journal.readEntries("coordinator-retention-safety").isEmpty());
    }

    private String hash(final byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void sync(final Path path) throws IOException {
        try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
