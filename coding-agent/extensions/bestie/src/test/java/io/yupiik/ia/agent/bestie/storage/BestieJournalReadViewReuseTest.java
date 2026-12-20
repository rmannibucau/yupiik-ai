/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieJournalReadViewReuseTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selectedAliasesReuseOnlyTheBytesValidatedInThisOperation(final boolean readEntries) throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        final var value = "shared selected bytes".getBytes(UTF_8);
        final var first = journal.commit("unselected-alias", 0, "other", "first", value);
        final var selected = journal.commit("selected", 1, "selected", "second", value);
        final var alias = journal.commit("selected-alias", 2, "selected", "third", value);
        final var other = journal.commit("other", 3, "other", "fourth", "other bytes".getBytes(UTF_8));
        journal.checkpoint();
        final var file = temporary.resolve("reads.jfr");
        try (final var recording = new Recording()) {
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withoutStackTrace();
            recording.start();
            for (int i = 0; i < 2; i++) {
                if (readEntries) {
                    final var content = journal.readEntries("selected");
                    assertEquals(List.of(selected, alias), List.copyOf(content.keySet()));
                    assertArrayEquals(value, content.get(selected));
                    content.get(selected)[0] = '!';
                    assertArrayEquals(value, content.get(alias));
                } else {
                    final var view = journal.readView(Set.of("selected"));
                    assertEquals(
                            List.of(selected, alias), List.copyOf(view.content().keySet()));
                    final var copy = view.content();
                    copy.get(selected)[0] = '!';
                    assertArrayEquals(value, copy.get(alias));
                    assertArrayEquals(value, view.content().get(selected));
                }
            }
            recording.stop();
            recording.dump(file);
        }
        final var reads = new HashMap<String, Long>();
        try (final var events = new RecordingFile(file)) {
            while (events.hasMoreEvents()) {
                final var event = events.readEvent();
                if (event.getEventType().getName().equals("jdk.FileRead")) {
                    final var path = event.getString("path");
                    if (path != null
                            && path.startsWith(directory.resolve("blobs").toString() + "/")) {
                        reads.merge(path, event.getLong("bytesRead"), Long::sum);
                    }
                }
            }
        }
        assertEquals(2L * value.length, reads.get(blob(directory, first).toString()));
        assertEquals(
                0L, reads.getOrDefault(blob(directory, other).toString(), 0L), "Unselected bytes must not be read");
        assertEquals(1, reads.size());
    }

    @Test
    void eachCallRevalidatesSelectedContentAndAppliesPurge() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        final var selected = journal.commit("selected", 0, "selected", "selected", "selected".getBytes(UTF_8));
        final var unselected = journal.commit("other", 1, "other", "other", "other".getBytes(UTF_8));
        final var retained = journal.readView(Set.of("selected"));
        Files.writeString(blob(directory, unselected), "broken");
        assertEquals(1, journal.readView(Set.of("selected")).content().size());
        assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
        Files.writeString(blob(directory, unselected), "other");
        Files.writeString(blob(directory, selected), "broken");
        assertThrows(BestieJournal.JournalException.class, () -> journal.readView(Set.of("selected")));
        Files.writeString(blob(directory, selected), "selected");
        assertEquals(1, journal.readView(Set.of("selected")).content().size());
        final var writer = new BestieJournal(directory);
        writer.purge("purge", 2, Set.copyOf(selected.digests()));
        writer.checkpoint();
        assertTrue(journal.readView(Set.of("selected")).content().isEmpty());
        assertArrayEquals(
                "selected".getBytes(UTF_8),
                retained.content().get(selected),
                "A detached old observation is not refreshed or repurposed as current authority");
        assertFalse(Files.exists(blob(directory, selected)));
    }

    private Path blob(final Path directory, final BestieJournal.Entry entry) {
        return directory.resolve("blobs").resolve(entry.digests().getFirst());
    }
}
