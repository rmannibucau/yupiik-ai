/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJournalReadEntriesTest {
    @TempDir
    Path temporary;

    @Test
    void orderedLiveRecordsUseOneDurableReadBoundaryRegardlessOfRecordCount() throws Exception {
        final var barriers = new AtomicInteger();
        final var journal = new BestieJournal(temporary.toRealPath().resolve("journal"), path -> {
            barriers.incrementAndGet();
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        final var first = journal.commit("first", 0, "source", "same", "first".getBytes(UTF_8));
        journal.commit("other", 1, "other", "other", "other".getBytes(UTF_8));
        final var second = journal.commit("second", 2, "source", "same", "second".getBytes(UTF_8));
        barriers.set(0);
        journal.snapshot();
        final var oneRead = barriers.get();
        assertTrue(oneRead > 0);
        barriers.set(0);
        final var records = journal.readEntries("source");
        assertTrue(barriers.get() <= oneRead, "Batch reads must not recover separately for each record");
        assertEquals(List.of(first, second), List.copyOf(records.keySet()));
        assertArrayEquals("first".getBytes(UTF_8), records.get(first));
        assertArrayEquals("second".getBytes(UTF_8), records.get(second));
        assertThrows(UnsupportedOperationException.class, records::clear);
        records.get(second)[0] = '!';
        assertArrayEquals(
                "second".getBytes(UTF_8), journal.readEntries("source").get(second));

        journal.purge("purge", 3, Set.copyOf(first.digests()));
        assertEquals(List.of(second), List.copyOf(journal.readEntries("source").keySet()));
        final var third =
                journal.commit("third", journal.snapshot().revision(), "source", "same", "third".getBytes(UTF_8));
        assertEquals(
                List.of(second, third),
                List.copyOf(journal.readEntries("source").keySet()));
        assertTrue(journal.readEntries("missing").isEmpty());
    }

    @Test
    void distinctVisitorUsesFirstLiveReceiptAndChecksRevisionBeforeDeliveringBytes() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        final var first = journal.commit("first", 0, "source", "same", "first".getBytes(UTF_8));
        final var removed = journal.commit("removed", 1, "source", "same", "removed".getBytes(UTF_8));
        final var last = journal.commit("last", 2, "source", "same", "last".getBytes(UTF_8));
        journal.commit("alias", 3, "source", "same", "first".getBytes(UTF_8));
        final var revision =
                journal.purge("purge", 4, Set.copyOf(removed.digests())).sequence();
        final var visited = new ArrayList<BestieJournal.Entry>();
        journal.visitDistinctEntries("source", revision, (entry, bytes) -> {
            visited.add(entry);
            assertEquals(entry.transactionId(), new String(bytes, UTF_8));
        });
        assertEquals(List.of(first, last), visited);
        assertEquals(
                "stale-revision",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.visitDistinctEntries(
                                        "source", revision - 1, (entry, bytes) -> fail("Stale scan delivered bytes")))
                        .code());
        Files.writeString(directory.resolve("blobs").resolve(last.digests().getFirst()), "corrupt");
        visited.clear();
        assertEquals(
                "reconciliation-required",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.visitDistinctEntries(
                                        "source", revision, (entry, bytes) -> visited.add(entry)))
                        .code());
        assertEquals(List.of(first), visited, "The visitor must never receive unverified bytes");
    }

    @Test
    void everyBatchRevalidatesPermissionsOfSelectedKinds() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.commit("selected", 0, "source", "selected", "selected".getBytes(UTF_8));
        final var other = journal.commit("other", 1, "other", "other", "other".getBytes(UTF_8));
        assertEquals(1, journal.readEntries("source").size());
        final var path = directory.resolve("blobs").resolve(other.digests().getFirst());
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r-----"));
        assertEquals(1, journal.readEntries("source").size());
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, () -> journal.readEntries("other"))
                        .code());
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        assertEquals(1, journal.readEntries("source").size());
    }

    @Test
    void everyBatchRevalidatesDigestsOfSelectedKinds() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.commit("selected", 0, "source", "selected", "selected".getBytes(UTF_8));
        final var other = journal.commit("other", 1, "other", "other", "other".getBytes(UTF_8));
        assertEquals(1, journal.readEntries("source").size());
        Files.writeString(directory.resolve("blobs").resolve(other.digests().getFirst()), "changed");
        assertEquals(1, journal.readEntries("source").size());
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> journal.readEntries("other"))
                        .code());
    }
}
