/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.shell.ShellOutcome;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieActivityViewsTest {
    @TempDir
    Path directory;

    @Test
    void terminalPageUsesTheReadOnlySnapshotWithoutAttachingASession() throws Exception {
        final var calls = new AtomicInteger();
        final var activity = new BestieActivity(
                directory, Clock.fixed(Instant.parse("2026-11-26T12:00:00Z"), ZoneOffset.UTC), () -> {
                    calls.incrementAndGet();
                    return BestieActivity.Work.unavailable();
                });
        final var contribution = new BestieActivityViews().terminal(activity);
        assertEquals("Bestie", contribution.title());
        assertEquals(1, contribution.pages().size());
        final var page = contribution.pages().getFirst();
        assertEquals("activity", page.id());
        assertEquals("Activity and storage monitoring", page.label());
        final var outcome = page.action().open(null).toCompletableFuture().get();
        final var transcript =
                assertInstanceOf(ShellOutcome.Transcript.class, outcome).markdown();
        assertTrue(transcript.contains("| Active | Queued | Waiting | Blocked | Uncertain |"));
        assertTrue(transcript.contains("| unknown | unknown | unknown | unknown | unknown |"));
        assertTrue(transcript.contains("Imported ordinary YCA sources are read-only"));
        assertEquals(1, calls.get());
    }
}
