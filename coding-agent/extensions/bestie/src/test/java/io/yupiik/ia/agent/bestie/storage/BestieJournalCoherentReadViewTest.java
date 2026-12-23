/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJournalCoherentReadViewTest {
    @Test
    void competingWriterCannotSplitMetadataFromContent(@TempDir final Path directory) throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var armed = new AtomicBoolean();
        final var journal = new BestieJournal(directory.resolve("journal"), path -> {
            if (path.equals(directory) && armed.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("Read test fence not released");
                    }
                } catch (final InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IOException(failure);
                }
            }
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        final var first = journal.commit("first", 0, "selected", "first", new byte[] {1});
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            armed.set(true);
            final var read = executor.submit(() -> journal.readView(Set.of("selected")));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                final var writerStarted = new CountDownLatch(1);
                final var write = executor.submit(() -> {
                    writerStarted.countDown();
                    return new BestieJournal(directory.resolve("journal"))
                            .commit("second", 1, "selected", "second", new byte[] {2});
                });
                assertTrue(writerStarted.await(5, TimeUnit.SECONDS));
                assertFalse(write.isDone(), "The existing writer fence covers the complete read");
                release.countDown();
                final var view = read.get(5, TimeUnit.SECONDS);
                final var second = write.get(5, TimeUnit.SECONDS);
                assertEquals(List.of(first), view.snapshot().entries());
                assertEquals(Set.of(first), view.content().keySet());
                assertArrayEquals(new byte[] {1}, view.content().get(first));
                final var fresh = journal.readView(Set.of("selected"));
                assertEquals(List.of(first, second), fresh.snapshot().entries());
                assertEquals(Set.of(first, second), fresh.content().keySet());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void ownsMetadataAndBytesAndKeepsExcludedIdentities(@TempDir final Path directory) throws Exception {
        final var syncs = new AtomicInteger();
        final var root = directory.toRealPath().resolve("journal");
        final var journal = new BestieJournal(root, path -> {
            syncs.incrementAndGet();
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        final var a = journal.commit("a", 0, "selected-a", "a", new byte[] {1, 2});
        final var b = journal.commit("b", 1, "selected-b", "b", new byte[] {3, 4});
        journal.commit("c", 2, "other", "c", new byte[] {5});
        syncs.set(0);
        final var view = journal.readView(Set.of("selected-a", "selected-b"));
        assertEquals(2, syncs.get(), "The changed journal gets one namespace acknowledgement");
        assertEquals(3, view.snapshot().revision());
        assertEquals(List.of(a, b), List.copyOf(view.content().keySet()));
        view.content().get(a)[0] = 99;
        assertArrayEquals(new byte[] {1, 2}, view.content().get(a));
        assertThrows(UnsupportedOperationException.class, () -> view.content().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> view.snapshot().entries().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.digests().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> view.snapshot().exclusions().clear());
        journal.purge("purge", 3, Set.copyOf(a.digests()));
        final var fresh = new BestieJournal(root).readView(Set.of("selected-a", "selected-b"));
        assertTrue(fresh.snapshot().entries().contains(a));
        assertTrue(fresh.snapshot().exclusions().containsAll(a.digests()));
        assertFalse(fresh.content().containsKey(a));
        assertArrayEquals(new byte[] {1, 2}, view.content().get(a), "Detached observations are not mutated");
    }

    @Test
    void readViewValidatesOnlySelectedBlobs(@TempDir final Path directory) throws Exception {
        for (final var kind : List.of("selected", "unselected")) {
            final var root = directory.resolve(kind);
            final var journal = new BestieJournal(root);
            final var entry = journal.commit("put", 0, kind, "item", new byte[] {1, 2});
            Files.write(root.resolve("blobs").resolve(entry.digests().getFirst()), new byte[] {9, 9});
            assertEquals(1, journal.snapshot().revision());
            if (kind.equals("selected")) {
                assertThrows(BestieJournal.JournalException.class, () -> journal.readView(Set.of("selected")));
            } else {
                final var view = journal.readView(Set.of("selected"));
                assertEquals(List.of(entry), view.snapshot().entries());
                assertEquals(0, view.content().size());
            }
            assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
        }
    }

    @Test
    void ordinaryRecoveryRepairsInterruptedAppendAndRejectsUnknownOperation(@TempDir final Path directory)
            throws Exception {
        final var journal = new BestieJournal(directory.resolve("journal"));
        journal.commit("put", 0, "selected", "item", new byte[] {1});
        final var path = directory.resolve("journal/journal.bin");
        final var size = Files.size(path);
        Files.write(path, new byte[] {0, 1, 2}, StandardOpenOption.APPEND);
        assertEquals(1, journal.readView(Set.of("selected")).snapshot().revision());
        assertEquals(size, Files.size(path));
        final var frame = Files.readAllBytes(path);
        final var buffer = ByteBuffer.wrap(frame);
        final var length = buffer.getInt(4);
        // Two sequence longs, a UTF transaction, then the UTF operation: same-size unknown opcode.
        final var operation = 8 + 16 + 2 + "put".length() + 2;
        frame[operation] = 'N';
        frame[operation + 1] = 'E';
        frame[operation + 2] = 'W';
        final var crc = new CRC32C();
        crc.update(frame, 8, length);
        buffer.putInt(8 + length, (int) crc.getValue());
        Files.write(path, frame);
        assertThrows(BestieJournal.JournalException.class, () -> journal.readView(Set.of("selected")));
    }
}
