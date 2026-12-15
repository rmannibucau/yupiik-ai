/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PrivateArtifactsTest {
    @Test
    void privateDurableFilesRejectTraversalSymlinksHardlinksAndUnsafePermissions(@TempDir final Path directory)
            throws Exception {
        final var root = directory.resolve("owned");
        final var artifacts = new PrivateArtifacts(root);
        artifacts.replace(Path.of("a", "file.html"), new byte[] {1, 2});
        assertArrayEquals(new byte[] {1, 2}, artifacts.read(Path.of("a", "file.html"), 10));
        assertEquals(
                PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(root.resolve("a/file.html")));
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(root.resolve("a")));
        assertThrows(JournalException.class, () -> artifacts.read(Path.of("a", "file.html"), 1));
        assertThrows(JournalException.class, () -> artifacts.replace(Path.of("..", "escape"), new byte[0]));
        assertThrows(JournalException.class, () -> artifacts.replace(directory.resolve("escape"), new byte[0]));
        Files.createSymbolicLink(root.resolve("symlink"), root.resolve("a/file.html"));
        assertThrows(JournalException.class, () -> artifacts.read(Path.of("symlink"), 10));
        assertThrows(JournalException.class, () -> artifacts.replace(Path.of("symlink"), new byte[0]));
        Files.createLink(root.resolve("hardlink"), root.resolve("a/file.html"));
        assertThrows(JournalException.class, () -> artifacts.read(Path.of("a", "file.html"), 10));
        assertThrows(JournalException.class, () -> artifacts.delete(Path.of("hardlink")));
        Files.delete(root.resolve("hardlink"));
        Files.setPosixFilePermissions(root.resolve("a"), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(JournalException.class, () -> artifacts.replace(Path.of("a", "file.html"), new byte[0]));
        Files.setPosixFilePermissions(root.resolve("a"), PosixFilePermissions.fromString("rwx------"));
        artifacts.delete(Path.of("a", "file.html"));
        assertFalse(Files.exists(root.resolve("a/file.html")));
    }

    @Test
    void longOpaqueIdsHaveBoundedDeterministicReceiptKeys() {
        final var id = "a".repeat(64);
        final var key = PrivateArtifacts.transactionKey("diagnostic-retention", id);
        assertEquals(64, key.length());
        assertEquals(key, PrivateArtifacts.transactionKey("diagnostic-retention", id));
        assertNotEquals(key, PrivateArtifacts.transactionKey("inbox-retention", id));
        assertEquals(key, PrivateArtifacts.identifier(key));
    }
}
