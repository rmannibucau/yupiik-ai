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
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJournalNamespaceTest {
    @TempDir
    Path temporary;

    @Test
    void stableLookupsDoNotForceAnAlreadyAcknowledgedNamespace() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var calls = new ArrayList<Path>();
        final var journal = observed(state, calls);
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        journal.snapshot();
        calls.clear();
        for (int i = 0; i < 100; i++) {
            assertEquals(1, journal.snapshot().revision());
            assertArrayEquals(new byte[] {1}, journal.readBlob(entry.digests().getFirst()));
        }
        if (state.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            assertTrue(calls.isEmpty(), "Stable warm reads must not force the namespace");
        }
    }

    @Test
    void existingDirectoriesAndSameInodeRebindingCannotSkipNamespaceDurability() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var calls = new ArrayList<Path>();
        final var fail = new AtomicBoolean();
        final var journal = new BestieJournal(state, path -> {
            calls.add(path);
            if (path.equals(state.getParent()) && fail.get()) {
                throw new IOException("Injected state-name durability failure");
            }
            sync(path);
        });
        journal.snapshot();
        // Names can need flushing without an inode change. An inode-only cache is not authority.
        final var key = Files.readAttributes(state, BasicFileAttributes.class).fileKey();
        final var moved = state.resolveSibling("moved");
        Files.move(state, moved);
        Files.move(moved, state);
        assertEquals(key, Files.readAttributes(state, BasicFileAttributes.class).fileKey());
        fail.set(true);
        for (int i = 0; i < 2; i++) {
            calls.clear();
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> journal.commit("one", 0, "memory", "one", new byte[] {1}));
            assertTrue(calls.contains(state.getParent()));
            assertEquals(0, Files.size(state.resolve("journal.bin")));
        }
        fail.set(false);
        calls.clear();
        assertEquals(
                1, journal.commit("one", 0, "memory", "one", new byte[] {1}).sequence());
        assertTrue(calls.contains(state.getParent()));
    }

    @Test
    void firstUseOfExternallyProvisionedExistingDirectoriesPrecedesCommit() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        Files.createDirectory(
                state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.createDirectory(
                state.resolve("blobs"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var calls = new ArrayList<Path>();
        final var journal = new BestieJournal(state, path -> {
            if (Files.exists(state.resolve("journal.bin"))) {
                assertEquals(0, Files.size(state.resolve("journal.bin")), "Namespace barriers precede the commit");
            }
            calls.add(path);
            sync(path);
        });
        assertEquals(
                1, journal.commit("one", 0, "memory", "one", new byte[] {1}).sequence());
        assertEquals(state.getParent(), calls.getFirst());
        assertTrue(calls.contains(state));
        assertTrue(calls.contains(state.resolve("blobs")), "Blob installation precedes journal publication");
        assertEquals(1, new BestieJournal(state).snapshot().revision());
    }

    @Test
    void replacedDirectoryAndParentInodesNeverPinAnOldNamespace() throws Exception {
        final var parent = temporary.toRealPath().resolve("parent");
        final var state = parent.resolve("state");
        final var calls = new ArrayList<Path>();
        final var journal = observed(state, calls);
        journal.snapshot();
        Files.move(state.resolve("blobs"), state.resolve("old-blobs"));
        Files.createDirectory(
                state.resolve("blobs"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        calls.clear();
        journal.snapshot();
        assertTrue(calls.contains(state));
        final var oldParent = parent.resolveSibling("old-parent");
        Files.move(parent, oldParent);
        // Recreate the missing parent through provisioning, which must flush its own name too.
        calls.clear();
        assertEquals(0, journal.snapshot().revision());
        assertTrue(calls.contains(parent.getParent()));
        assertTrue(calls.contains(parent));
    }

    @Test
    void warmReadsRetryNamespaceSyncAfterAnotherInstanceRestoresExcludedBytes() throws Exception {
        final var state = temporary.toRealPath().resolve("state with spaces");
        final var blobs = state.resolve("blobs");
        final var calls = new ArrayList<Path>();
        final var journal = observed(state, calls);
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        final var hash = entry.digests().getFirst();
        journal.purge("forget", 1, Set.of(hash));
        assertEquals(3, journal.snapshot().revision());
        calls.clear();
        assertEquals(3, journal.snapshot().revision());
        if (state.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            assertTrue(calls.isEmpty(), "An unchanged blob namespace does not need exclusion replay");
        }

        final var restored = blobs.resolve(hash);
        Files.createFile(restored, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(restored, new byte[] {1});
        final var other = new BestieJournal(state, path -> {
            if (path.equals(blobs)) {
                throw new IOException("Injected sync failure after unlinking restored content");
            }
            sync(path);
        });
        assertThrows(BestieJournal.JournalException.class, other::snapshot);
        assertFalse(Files.exists(restored));
        calls.clear();
        assertEquals(3, journal.snapshot().revision());
        assertTrue(calls.contains(blobs), "The last unlink must be acknowledged even with no remaining name");
    }

    @Test
    void warmLookupsNeverSkipBlobPublicationOrFailedPurgeDeletionBarriers() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var fail = new AtomicBoolean();
        final var calls = new ArrayList<Path>();
        final var journal = new BestieJournal(state, path -> {
            calls.add(path);
            if (path.equals(state.resolve("blobs")) && fail.get()) {
                throw new IOException("Injected blob namespace failure");
            }
            sync(path);
        });
        journal.snapshot();
        fail.set(true);
        assertThrows(
                BestieJournal.JournalException.class, () -> journal.commit("one", 0, "memory", "one", new byte[] {1}));
        assertEquals(0, Files.size(state.resolve("journal.bin")));
        fail.set(false);
        calls.clear();
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        assertTrue(calls.contains(state.resolve("blobs")), "Retry must synchronize the already installed blob name");
        fail.set(true);
        assertThrows(
                BestieJournal.JournalException.class, () -> journal.purge("forget", 1, Set.copyOf(entry.digests())));
        assertFalse(Files.exists(state.resolve("blobs").resolve(entry.digests().getFirst())));
        for (int i = 0; i < 2; i++) {
            calls.clear();
            assertThrows(BestieJournal.JournalException.class, journal::snapshot);
            assertTrue(
                    calls.contains(state.resolve("blobs")), "Failed unlink durability is retried even without a name");
        }
        fail.set(false);
        assertEquals(3, journal.snapshot().revision());
    }

    @Test
    void pendingCheckpointDeletionStillRequiresDurabilityAndRetriesAfterItsNameIsGone() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var pending = state.resolve("checkpoint.pending");
        final var fail = new AtomicBoolean();
        final var journal = new BestieJournal(state, path -> {
            if (path.equals(state) && fail.get() && !Files.exists(pending)) {
                throw new IOException("Injected pending checkpoint deletion durability failure");
            }
            sync(path);
        });
        journal.snapshot();
        Files.createFile(pending, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        fail.set(true);
        assertThrows(BestieJournal.JournalException.class, journal::snapshot);
        assertFalse(Files.exists(pending));
        assertThrows(BestieJournal.JournalException.class, journal::snapshot);
        fail.set(false);
        assertEquals(0, journal.snapshot().revision());
    }

    @Test
    void consolidatedAttributesStillRevalidatePermissionsAndContentOnEveryRead() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        Files.setPosixFilePermissions(state.resolve("blobs"), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(BestieJournal.JournalException.class, journal::snapshot);
        Files.setPosixFilePermissions(state.resolve("blobs"), PosixFilePermissions.fromString("rwx------"));
        final var blob = state.resolve("blobs").resolve(entry.digests().getFirst());
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-r-----"));
        assertEquals(1, journal.snapshot().revision());
        assertThrows(BestieJournal.JournalException.class, () -> journal.readEntries("memory"));
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
        Files.write(blob, new byte[] {2});
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> journal.readEntries("memory"))
                        .code());
    }

    @Test
    void warmInstanceReopensCrossProcessCheckpointAndEnforcesPurge() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        journal.snapshot();
        child(state, "commit");
        final var entry = journal.snapshot().entries().getFirst();
        assertArrayEquals(new byte[] {1}, journal.readBlob(entry.digests().getFirst()));
        child(state, "purge");
        assertEquals(3, journal.snapshot().revision());
        assertEquals(
                "revoked",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.readBlob(entry.digests().getFirst()))
                        .code());
    }

    private BestieJournal observed(final Path state, final List<Path> calls) {
        return new BestieJournal(state, path -> {
            calls.add(path);
            sync(path);
        });
    }

    private void child(final Path state, final String action) throws Exception {
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        ProcessClient.class.getName(),
                        state.toString(),
                        action)
                .redirectErrorStream(true)
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Child JVM did not finish");
            assertEquals(
                    0, process.exitValue(), new String(process.getInputStream().readAllBytes(), UTF_8));
        } finally {
            process.destroyForcibly();
            process.waitFor();
        }
    }

    /** Independent JVM fixture; uses the same public operations as an external writer. */
    public static class ProcessClient {
        public static void main(final String[] args) {
            final var journal = new BestieJournal(Path.of(args[0]));
            if (args[1].equals("commit")) {
                journal.commit("one", 0, "memory", "one", new byte[] {1});
            } else {
                journal.purge(
                        "forget",
                        1,
                        Set.of(journal.snapshot().entries().getFirst().digests().getFirst()));
            }
            journal.checkpoint();
        }
    }

    private static void sync(final Path path) throws IOException {
        try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
