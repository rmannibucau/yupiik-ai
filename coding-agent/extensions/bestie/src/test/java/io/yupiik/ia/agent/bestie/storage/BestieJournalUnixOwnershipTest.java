/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJournalUnixOwnershipTest {
    @TempDir
    Path temporary;

    @Test
    void warmInstanceRejectsPermissionChangesWithoutRepairingThem() throws Exception {
        final var state = unixState();
        final var journal = new BestieJournal(state);
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        for (final var path : protectedPaths(state, entry)) {
            final var original = Files.getPosixFilePermissions(path);
            final var unsafe = PosixFilePermissions.fromString(Files.isDirectory(path) ? "rwxr-x---" : "rw-r-----");
            try {
                Files.setPosixFilePermissions(path, unsafe);
                assertNotReady(journal);
                assertEquals(unsafe, Files.getPosixFilePermissions(path), "Validation must not repair permissions");
            } finally {
                Files.setPosixFilePermissions(path, original);
            }
            assertEquals(1, journal.snapshot().revision());
        }
    }

    @Test
    void warmInstanceRejectsSymbolicLinkReplacementsEvenWithPrivateTargets() throws Exception {
        final var state = unixState();
        final var journal = new BestieJournal(state);
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        for (final var path : protectedPaths(state, entry)) {
            final var target = path.resolveSibling(path.getFileName() + ".saved");
            Files.move(path, target);
            try {
                Files.createSymbolicLink(path, target);
                assertNotReady(journal);
                assertTrue(Files.isSymbolicLink(path), "Validation must not replace unsafe names");
            } finally {
                Files.deleteIfExists(path);
                Files.move(target, path);
            }
            assertEquals(1, journal.snapshot().revision());
        }
    }

    @Test
    void warmInstanceRejectsForeignNumericOwnersWhenChownIsPermitted() throws Exception {
        final var state = unixState();
        // Ordinary users cannot assign a foreign UID. Do not require privileged test execution.
        assumeTrue((int) Files.getAttribute(temporary, "unix:uid") == 0, "Foreign UID tampering requires root");
        final var journal = new BestieJournal(state);
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        for (final var path : protectedPaths(state, entry)) {
            final var original = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            try {
                Files.setAttribute(path, "unix:uid", 65534, LinkOption.NOFOLLOW_LINKS);
            } catch (final IOException denied) {
                assumeTrue(false, "Foreign UID tampering requires chown capability: " + denied);
            }
            try {
                assertNotReady(journal);
                assertEquals(65534, Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS));
            } finally {
                Files.setAttribute(path, "unix:uid", original, LinkOption.NOFOLLOW_LINKS);
            }
            assertEquals(1, journal.snapshot().revision());
        }
    }

    @Test
    void warmInstanceStillRejectsOversizedPrivateOwnedBlobs() throws Exception {
        final var state = unixState();
        final var journal = new BestieJournal(state);
        final var entry = journal.commit("one", 0, "memory", "one", new byte[] {1});
        final var blob = state.resolve("blobs").resolve(entry.digests().getFirst());
        try (final var channel = FileChannel.open(blob, StandardOpenOption.WRITE)) {
            channel.position(8L * 1024 * 1024);
            channel.write(ByteBuffer.wrap(new byte[] {1}));
            assertEquals(
                    "reconciliation-required",
                    assertThrows(BestieJournal.JournalException.class, () -> journal.readEntries("memory"))
                            .code());
            channel.truncate(1);
        }
        assertEquals(1, journal.snapshot().revision());
    }

    private Path unixState() throws IOException {
        assumeTrue(temporary.getFileSystem().supportedFileAttributeViews().contains("unix"));
        assumeTrue(Path.of(System.getProperty("user.home"))
                .getFileSystem()
                .supportedFileAttributeViews()
                .contains("unix"));
        return temporary.toRealPath().resolve("state");
    }

    private List<Path> protectedPaths(final Path state, final BestieJournal.Entry entry) {
        return List.of(
                state,
                state.resolve("blobs"),
                state.resolve("writer.lock"),
                state.resolve("journal.bin"),
                state.resolve("blobs").resolve(entry.digests().getFirst()));
    }

    private void assertNotReady(final BestieJournal journal) {
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, () -> journal.readEntries("memory"))
                        .code());
    }
}
