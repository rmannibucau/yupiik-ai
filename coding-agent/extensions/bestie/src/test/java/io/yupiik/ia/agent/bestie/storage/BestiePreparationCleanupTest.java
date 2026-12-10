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
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestiePreparationCleanupTest {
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
