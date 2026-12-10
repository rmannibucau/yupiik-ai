/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieActivityTest {
    @TempDir
    Path directory;

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-26T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void readOnlyRefreshDoesNotCreateAHomeOrTreatOfflineWorkAsZero() throws Exception {
        final var home = directory.toRealPath().resolve("not-created");
        final var service = new BestieActivity(home, clock, BestieActivity.Work::unavailable);
        final var snapshot = service.snapshot();
        assertFalse(Files.exists(home));
        assertEquals("unavailable", snapshot.work().status());
        assertNull(snapshot.work().active());
        assertNull(snapshot.work().queued());
        assertNull(snapshot.work().waiting());
        assertNull(snapshot.work().blocked());
        assertNull(snapshot.work().uncertain());
        assertEquals(9, snapshot.storage().size());
        assertTrue(snapshot.storage().stream().allMatch(value -> value.status().equals("absent")));
        assertTrue(snapshot.heap().usedBytes() >= 0);
        assertThrows(
                UnsupportedOperationException.class, () -> snapshot.storage().clear());
    }

    @Test
    void usesOneExistingStatusSnapshotAndScansOnlyOwnedStorageWithoutFollowingLinks() throws Exception {
        final var home = Files.createDirectory(directory.toRealPath().resolve("bestie"));
        final var ordinary = Files.createDirectory(directory.resolve("ordinary-sessions"));
        Files.writeString(ordinary.resolve("must-not-read"), "ordinary data");
        Files.createDirectories(home.resolve("memory"));
        Files.writeString(home.resolve("memory/MEMORY.md"), "12345");
        Files.createSymbolicLink(home.resolve("sessions"), ordinary);
        final var samples = new AtomicInteger();
        final var service = new BestieActivity(home, clock, () -> {
            samples.incrementAndGet();
            return new BestieActivity.Work("stale", "2026-11-26T09:59:00Z", 1L, 2L, 3L, 4L, 5L);
        });
        final var snapshot = service.snapshot();
        assertEquals(1, samples.get());
        assertEquals("stale", snapshot.work().status());
        assertEquals(5, snapshot.work().uncertain());
        assertEquals("partial", snapshot.storageStatus());
        final var memory = snapshot.storage().stream()
                .filter(value -> value.category().equals("memory"))
                .findFirst()
                .orElseThrow();
        assertEquals(5, memory.observedBytes());
        assertEquals(1, memory.observedFiles());
        final var sessions = snapshot.storage().stream()
                .filter(value -> value.category().equals("sessions"))
                .findFirst()
                .orElseThrow();
        assertEquals("link-not-followed", sessions.status());
        assertEquals(0, sessions.observedBytes());
        assertEquals("ordinary data", Files.readString(ordinary.resolve("must-not-read")));
    }

    @Test
    void unsafeHomeOrUnavailableStatusCannotCauseAProbeDispatchOrDataScan() throws Exception {
        final var target = Files.createDirectory(directory.toRealPath().resolve("target"));
        final var link = directory.resolve("home-link");
        Files.createSymbolicLink(link, target);
        final var service = new BestieActivity(link, clock, () -> {
            throw new IllegalStateException("No coordinator connection");
        });
        final var snapshot = service.snapshot();
        assertEquals("unsafe-home", snapshot.storageStatus());
        assertTrue(snapshot.storage().isEmpty());
        assertEquals("unavailable", snapshot.work().status());
        assertFalse(Files.exists(target.resolve("state")));
    }
}
