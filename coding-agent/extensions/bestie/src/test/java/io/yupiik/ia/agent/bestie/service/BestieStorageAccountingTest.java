/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Quality;
import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations.Storage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieStorageAccountingTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void countsSharedStateOnceWithoutInventingLogicalAttribution(@TempDir final Path home) throws IOException {
        Files.createDirectories(home.resolve("state/journal/blobs"));
        Files.write(home.resolve("state/journal/journal.bin"), new byte[7]);
        Files.write(home.resolve("state/journal/blobs/shared"), new byte[13]);
        Files.createDirectories(home.resolve("reports/tasks/task"));
        Files.write(home.resolve("reports/tasks/task/report.html"), new byte[11]);
        final var storage = storage(home);
        assertEquals(5, storage.size());
        assertEquals(20L, storage.get("state").observedBytes());
        assertEquals(2L, storage.get("state").observedFiles());
        assertEquals(11L, storage.get("reports").observedBytes());
        assertEquals(0L, storage.get("sessions").observedBytes());
        assertFalse(Files.exists(home.resolve("sessions")));
        assertFalse(storage.containsKey("knowledge"));
        assertFalse(storage.containsKey("inbox"));
        for (final var item : storage.values()) {
            assertEquals(Quality.MEASURED, item.quality());
            assertEquals(clock.instant().toString(), item.sampledAt());
            assertNull(item.reclaimableBytes());
            assertNull(item.protectedBytes());
        }
    }

    @Test
    void refusesSymlinkedHomeAndDoesNotCreateMissingHome(@TempDir final Path directory) throws IOException {
        final var home = Files.createDirectory(directory.resolve("home"));
        final var link = Files.createSymbolicLink(directory.resolve("link"), home);
        for (final var path : new Path[] {link, directory.resolve("missing")}) {
            for (final var item : storage(path).values()) {
                assertEquals(Quality.UNAVAILABLE, item.quality());
                assertNull(item.observedBytes());
                assertNull(item.observedFiles());
            }
        }
        assertFalse(Files.exists(directory.resolve("missing")));
    }

    @Test
    void skipsCategoryAndNestedLinksIncludingCycles(@TempDir final Path directory) throws IOException {
        final var home = Files.createDirectory(directory.resolve("home"));
        final var outside = Files.createDirectory(directory.resolve("outside"));
        Files.write(outside.resolve("secret"), new byte[999]);
        Files.createSymbolicLink(home.resolve("reports"), outside);
        Files.createDirectories(home.resolve("state/journal"));
        Files.write(home.resolve("state/journal/journal.bin"), new byte[5]);
        Files.createSymbolicLink(home.resolve("state/journal/cycle"), home.resolve("state"));
        Files.createSymbolicLink(home.resolve("state/journal/external"), outside);
        final var storage = storage(home);
        assertEquals(Quality.PARTIAL, storage.get("reports").quality());
        assertEquals(0L, storage.get("reports").observedBytes());
        assertEquals(Quality.PARTIAL, storage.get("state").quality());
        assertEquals(5L, storage.get("state").observedBytes());
        assertEquals(1L, storage.get("state").observedFiles());
        assertEquals(999, Files.size(outside.resolve("secret")));
    }

    @Test
    void sharesEntryBudgetAcrossCategoriesAndDoesNotLabelUnvisitedPathsEmpty(@TempDir final Path home)
            throws IOException {
        Files.createDirectories(home.resolve("state"));
        for (int i = 0; i < 1100; i++) {
            Files.write(home.resolve("state/file-" + i), new byte[1]);
        }
        Files.createDirectories(home.resolve("reports"));
        Files.write(home.resolve("reports/report"), new byte[23]);
        final var storage = storage(home);
        assertEquals(Quality.PARTIAL, storage.get("state").quality());
        assertTrue(storage.get("state").observedFiles() < 1100);
        assertEquals(Quality.PARTIAL, storage.get("reports").quality());
        assertNull(storage.get("reports").observedBytes());
        assertNull(storage.get("reports").observedFiles());
    }

    @Test
    void boundsDepthWithoutCountingUnvisitedDescendants(@TempDir final Path home) throws IOException {
        Path path = Files.createDirectory(home.resolve("state"));
        for (int i = 0; i < 40; i++) {
            path = Files.createDirectory(path.resolve("child"));
        }
        Files.write(path.resolve("deep-file"), new byte[50]);
        final var state = storage(home).get("state");
        assertEquals(Quality.PARTIAL, state.quality());
        assertEquals(0L, state.observedBytes());
    }

    private Map<String, Storage> storage(final Path home) {
        return new BestieStorageAccounting(home, clock)
                .get().storage().stream().collect(Collectors.toMap(Storage::category, Function.identity()));
    }
}
