/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieRetentionBatchTest {
    @Test
    void heldCandidatesCannotStarveOtherExpiredInboxContent(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support, support.clock());
            for (int i = 1; i <= 3; i++) {
                inbox.put(
                        "put-" + i,
                        support.journal().snapshot().revision(),
                        "item-" + i,
                        0,
                        content("Summary " + i),
                        null);
            }
            support.clock().set(1100);
            final var holds = holds(id -> id.equals("item-1"));
            assertEquals(0, inbox.retain(holds, 1));
            assertEquals(1, inbox.retain(holds, 1));
            assertEquals(1, inbox.retain(holds, 1));
            assertEquals(0, inbox.retain(holds, 1));
            assertEquals(1, inbox.retain(holds(id -> false), 1));
            assertEquals(0, inbox.retain(holds(id -> false), 1));
        }
    }

    @Test
    void heldCandidatesCannotStarveOtherExpiredDiagnostics(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = diagnostics(support);
            for (int i = 1; i <= 3; i++) {
                diagnostics.append(
                        "append-" + i,
                        support.journal().snapshot().revision(),
                        "event-" + i,
                        "run-" + i,
                        "v1",
                        "tool",
                        "denied",
                        "blocked",
                        "Detail " + i,
                        null);
            }
            support.clock().set(1100);
            final Predicate<String> held = id -> id.equals("run-1");
            assertEquals(0, diagnostics.retain(held, 1));
            assertEquals(1, diagnostics.retain(held, 1));
            assertEquals(1, diagnostics.retain(held, 1));
            assertEquals(0, diagnostics.retain(held, 1));
            assertEquals(1, diagnostics.retain(id -> false, 1));
            assertEquals(0, diagnostics.retain(id -> false, 1));
        }
    }

    @Test
    void concurrentHoldPublicationCannotBeRebasedIntoInboxDeletion(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support, support.clock());
            final var content = inbox.put("put", 0, "item", 0, content("Required evidence"), null);
            support.clock().set(1100);
            final var conflict = assertThrows(
                    JournalException.class,
                    () -> inbox.retain(
                            holds(id -> {
                                support.journal()
                                        .commit(
                                                "hold",
                                                support.journal().snapshot().revision(),
                                                "safety-hold",
                                                "item",
                                                new byte[] {1});
                                return false;
                            }),
                            1));
            assertEquals("stale-revision", conflict.code());
            assertNotNull(support.journal().readBlob(content.digests().getFirst()));
            assertEquals(0, inbox.retain(holds(id -> true), 1));
            assertTrue(inbox.list("owner", false, false).isEmpty());
        }
    }

    @Test
    void concurrentHoldPublicationCannotBeRebasedIntoDiagnosticDeletion(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = diagnostics(support);
            final var content = diagnostics.append(
                    "append", 0, "event", "run", "v1", "tool", "denied", "blocked", "Evidence", null);
            support.clock().set(1100);
            final var conflict = assertThrows(
                    JournalException.class,
                    () -> diagnostics.retain(
                            id -> {
                                support.journal()
                                        .commit(
                                                "hold",
                                                support.journal().snapshot().revision(),
                                                "safety-hold",
                                                "run",
                                                new byte[] {1});
                                return false;
                            },
                            1));
            assertEquals("stale-revision", conflict.code());
            assertNotNull(support.journal().readBlob(content.digests().getFirst()));
            assertEquals(0, diagnostics.retain(id -> true, 1));
            assertTrue(diagnostics.list("run", 10).isEmpty());
        }
    }

    @Test
    void expiryObservationCannotDeleteANewerContentRevision(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var writer = inbox(support, support.clock());
            writer.put("original", 0, "item", 0, content("Old summary"), null);
            support.clock().set(1001);
            final var once = new AtomicBoolean();
            final Clock concurrentClock = new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final ZoneId zone) {
                    return Clock.fixed(Instant.ofEpochMilli(1100), zone);
                }

                @Override
                public Instant instant() {
                    if (once.compareAndSet(false, true)) {
                        writer.put(
                                "replacement",
                                support.journal().snapshot().revision(),
                                "item",
                                1,
                                content("New summary"),
                                null);
                    }
                    return Instant.ofEpochMilli(1100);
                }
            };
            final var retention = inbox(support, concurrentClock);
            assertEquals(0, retention.retain(holds(id -> false), 1));
            final var available = retention.get("owner", "item");
            assertEquals(2, available.contentRevision());
            assertEquals("New summary", available.content().summary());
        }
    }

    @Test
    void futureContentAndInvalidBatchLimitsCannotTriggerDeletion(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support, support.clock());
            final var diagnostics = diagnostics(support);
            inbox.put("put", 0, "item", 0, content("Summary"), null);
            diagnostics.append("append", 1, "event", "run", "v1", "tool", "denied", "blocked", "Detail", null);
            final var before = support.journal().snapshot();
            support.clock().set(999);
            assertEquals(0, inbox.retain(holds(id -> false), 1));
            assertEquals(0, diagnostics.retain(id -> false, 1));
            for (final var invalid : List.of(0, 129)) {
                assertThrows(JournalException.class, () -> inbox.retain(holds(id -> false), invalid));
                assertThrows(JournalException.class, () -> diagnostics.retain(id -> false, invalid));
            }
            assertEquals(before, support.journal().snapshot());
        }
    }

    private InboxService inbox(final ArtifactTestSupport support, final Clock clock) {
        return new InboxService(support.journal(), support.mapper(), clock, support.scanner(), Duration.ofMillis(100));
    }

    private DiagnosticService diagnostics(final ArtifactTestSupport support) {
        return new DiagnosticService(
                support.journal(),
                support.mapper(),
                support.clock(),
                support.scanner(),
                Duration.ofMillis(100),
                8192,
                16384);
    }

    private InboxService.Content content(final String summary) {
        return new InboxService.Content("run", summary, "completed", false, List.of(), List.of());
    }

    private InboxService.Holds holds(final Predicate<String> predicate) {
        return new InboxService.Holds() {
            @Override
            public boolean pinned(final String id) {
                return predicate.test(id);
            }

            @Override
            public boolean unresolvedSafety(final String id) {
                return false;
            }
        };
    }
}
