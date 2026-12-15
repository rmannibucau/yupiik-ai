/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toMap;
import static org.junit.jupiter.api.Assertions.*;

import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

class BestieJournalDistinctBlobValidationTest {
    @TempDir
    Path temporary;

    @Test
    void readsEachDistinctBlobOnceAcrossCheckpointAndAppendedAliases() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        final var shared = "shared content".getBytes(UTF_8);
        final var other = "different content".getBytes(UTF_8);
        final var first = journal.commit("first", 0, "selected", "first", shared);
        final var distinct = journal.commit("distinct", 1, "unselected", "distinct", other);
        journal.commit("alias", 2, "unselected", "alias", shared);
        journal.checkpoint();
        for (int i = 0; i < 8; i++) {
            journal.commit("appended-" + i, 3 + i, "selected", "alias", shared);
        }

        final var anonymousFile = temporary.resolve("anonymous-read");
        Files.writeString(anonymousFile, "x");
        // Observe actual filesystem reads, not timing or private implementation state. Filtering
        // paths isolates the recording from other tests, even when JUnit executes concurrently.
        try (final var recording = new Recording()) {
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withoutStackTrace();
            recording.start();
            try (final var owner = new FileInputStream(anonymousFile.toFile());
                    final var anonymous = new FileInputStream(owner.getFD())) {
                assertEquals('x', anonymous.read());
            }
            assertEquals(11, journal.snapshot().revision());
            assertEquals(11, new BestieJournal(directory).snapshot().revision());
            assertEquals(11, journal.verifyIntegrity().revision());
            assertEquals(11, new BestieJournal(directory).verifyIntegrity().revision());
            recording.stop();
            final var file = temporary.resolve("reads.jfr");
            recording.dump(file);
            final var bytes = new HashMap<String, Long>();
            boolean pathlessRead = false;
            try (final var events = new RecordingFile(file)) {
                while (events.hasMoreEvents()) {
                    final var event = events.readEvent();
                    if (event.getEventType().getName().equals("jdk.FileRead")) {
                        final var path = event.getString("path");
                        if (path == null) {
                            pathlessRead = true;
                        } else {
                            bytes.merge(path, event.getLong("bytesRead"), Long::sum);
                        }
                    }
                }
            }
            assertTrue(pathlessRead, "Descriptor-based reads have no path and cannot belong to the journal");
            assertEquals(
                    Map.of(
                            blob(directory, first).toString(),
                            2L * shared.length,
                            blob(directory, distinct).toString(),
                            2L * other.length),
                    bytes.entrySet().stream()
                            .filter(entry -> entry.getKey()
                                    .startsWith(directory.resolve("blobs").toString() + "/"))
                            .collect(toMap(Map.Entry::getKey, Map.Entry::getValue)),
                    "Only explicit integrity checks read blobs, once per distinct live digest per check");
        }
    }

    @Test
    void explicitIntegrityChecksRevalidateDormantSharedBlobs() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        final var content = "shared".getBytes(UTF_8);
        final var first = journal.commit("first", 0, "unselected", "first", content);
        journal.commit("alias", 1, "unselected", "alias", content);
        journal.commit("selected", 2, "selected", "selected", "selected".getBytes(UTF_8));
        final var path = blob(directory, first);
        assertEquals(1, journal.readEntries("selected").size());
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r-----"));
        assertEquals(1, journal.readEntries("selected").size());
        assertCode("not-ready", journal::verifyIntegrity);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        assertEquals(1, journal.readEntries("selected").size());
        Files.writeString(path, "broken");
        assertEquals(1, journal.readEntries("selected").size());
        assertCode("reconciliation-required", journal::verifyIntegrity);
        Files.write(path, content);
        assertEquals(1, journal.readEntries("selected").size());
        Files.delete(path);
        assertEquals(3, journal.snapshot().revision());
        assertCode("not-ready", journal::verifyIntegrity);
    }

    @Test
    void aliasBytesAreIndependentAndOtherWriterPurgeAndCheckpointRemainFresh() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        final var first = journal.commit("first", 0, "selected", "first", "shared".getBytes(UTF_8));
        final var alias = journal.commit("alias", 1, "selected", "alias", "shared".getBytes(UTF_8));
        final var read = journal.readEntries("selected");
        read.get(first)[0] = '!';
        assertArrayEquals("shared".getBytes(UTF_8), read.get(alias));
        assertArrayEquals(
                "shared".getBytes(UTF_8), journal.readBlob(first.digests().getFirst()));
        final var writer = new BestieJournal(directory);
        writer.purge("purge", 2, Set.copyOf(first.digests()));
        writer.checkpoint();
        // Restored excluded bytes must still be deleted, despite multiple historical aliases.
        Files.write(blob(directory, first), "shared".getBytes(UTF_8));
        Files.setPosixFilePermissions(blob(directory, first), PosixFilePermissions.fromString("rw-------"));
        assertTrue(journal.readEntries("selected").isEmpty());
        assertFalse(Files.exists(blob(directory, first)));
        assertCode("revoked", () -> journal.readBlob(first.digests().getFirst()));
        assertCode("stale-revision", () -> journal.commit("stale", 2, "selected", "stale", new byte[] {1}));
        final var fresh = writer.commit("fresh", 4, "selected", "fresh", "fresh".getBytes(UTF_8));
        assertEquals(Set.of(fresh), journal.readEntries("selected").keySet());
    }

    private Path blob(final Path directory, final BestieJournal.Entry entry) {
        return directory.resolve("blobs").resolve(entry.digests().getFirst());
    }

    private void assertCode(final String code, final Executable action) {
        assertEquals(
                code, assertThrows(BestieJournal.JournalException.class, action).code());
    }
}
