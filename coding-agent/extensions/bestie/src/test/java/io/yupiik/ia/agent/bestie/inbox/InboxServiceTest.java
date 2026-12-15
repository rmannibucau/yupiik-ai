/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.inbox;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InboxServiceTest {
    @Test
    void currentCeilingShortensContentAndObservedExpirySurvivesRestartAndPolicyIncrease(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var age = new AtomicReference<>(Duration.ofDays(7));
            final var inbox = InboxService.withRetentionCeiling(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), age::get);
            final var content =
                    new InboxService.Content("run", "Bounded summary", "completed", false, List.of(), List.of());
            inbox.put("publish", 0, "item", 0, content, null);
            age.set(Duration.ofDays(1));
            assertEquals(
                    1000 + Duration.ofDays(1).toMillis(),
                    inbox.get("owner", "item").expiresAt());
            support.clock().set(1000 + Duration.ofDays(2).toMillis());
            assertTrue(inbox.list("owner", false, false).isEmpty());
            final var fenced = support.journal().snapshot();
            assertEquals(2, fenced.revision());
            assertEquals("inbox-expired", fenced.entries().getLast().kind());
            assertFalse(new String(
                            support.journal()
                                    .readBlob(
                                            fenced.entries().getLast().digests().getFirst()),
                            StandardCharsets.UTF_8)
                    .contains(content.summary()));
            age.set(Duration.ofDays(7));
            support.clock().set(1001);
            final var restarted = InboxService.withRetentionCeiling(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), age::get);
            assertTrue(restarted.list("owner", false, false).isEmpty());
            assertEquals(fenced, support.journal().snapshot(), "Repeated observations must not add expiry receipts");
            assertThrows(
                    JournalException.class,
                    () -> restarted.put(
                            "freshen",
                            fenced.revision(),
                            "item",
                            1,
                            new InboxService.Content("run", "Replacement", "completed", false, List.of(), List.of()),
                            null));
            assertThrows(
                    JournalException.class, () -> restarted.acknowledge("ack", fenced.revision(), "owner", "item", 1));
            assertEquals(fenced, support.journal().snapshot());
        }
    }

    @Test
    void admittedShorterAgeCannotBeExtendedAndUnexpiredReadsRemainPure(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var age = new AtomicReference<>(Duration.ofDays(1));
            final var inbox = InboxService.withRetentionCeiling(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), age::get);
            inbox.put(
                    "publish",
                    0,
                    "item",
                    0,
                    new InboxService.Content("run", "Summary", "completed", false, List.of(), List.of()),
                    Duration.ofHours(1));
            final var before = support.journal().snapshot();
            age.set(Duration.ofDays(7));
            assertEquals(
                    1000 + Duration.ofHours(1).toMillis(),
                    inbox.get("owner", "item").expiresAt());
            assertEquals(before, support.journal().snapshot());
        }
    }

    @Test
    void acknowledgmentIsOwnerAndPresentedRevisionSpecificAndIndependentOfOutcome(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            final var first =
                    new InboxService.Content("run", "Blocked", "blocked", true, List.of("report"), List.of("event"));
            inbox.put("put1", 0, "item", 0, first, null);
            assertTrue(inbox.get("owner", "item").unread());
            assertTrue(inbox.list("owner", false, false).getFirst().unread());
            assertTrue(inbox.get("owner", "item").unread()); // fetch/preload alone is not acknowledgment
            inbox.acknowledge("ack1", 1, "owner", "item", 1);
            final var revision = support.journal().snapshot().revision();
            inbox.acknowledge("ack1", 1, "owner", "item", 1);
            assertEquals(revision, support.journal().snapshot().revision());
            assertFalse(inbox.get("owner", "item").unread());
            assertTrue(inbox.get("owner", "item").content().needsAttention());
            assertEquals("blocked", inbox.get("owner", "item").content().outcome());
            assertTrue(inbox.get("otherOwner", "item").unread());
            final var second = new InboxService.Content(
                    "run", "Effect uncertain", "reconciliation-required", true, List.of("report"), List.of("event"));
            inbox.put("put2", revision, "item", 1, second, null);
            inbox.acknowledge("delayed1", support.journal().snapshot().revision(), "owner", "item", 1);
            assertTrue(inbox.get("owner", "item").unread());
            assertEquals(1, inbox.get("owner", "item").readThroughRevision());
            assertEquals(1, inbox.list("owner", true, true).size());
            inbox.acknowledge("ack2", support.journal().snapshot().revision(), "owner", "item", 2);
            inbox.acknowledge("lateAgain", support.journal().snapshot().revision(), "owner", "item", 1);
            assertEquals(2, inbox.get("owner", "item").readThroughRevision());
            assertFalse(inbox.get("owner", "item").unread());
            assertEquals(1, inbox.list("owner", false, true).size());
            assertThrows(
                    JournalException.class,
                    () -> inbox.acknowledge(
                            "future", support.journal().snapshot().revision(), "owner", "item", 3));
        }
    }

    @Test
    void purgingOneItemDoesNotInvalidateIdenticalContentOrAcknowledgmentsOfAnother(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            final var content =
                    new InboxService.Content("run", "Same summary", "completed", false, List.of(), List.of());
            inbox.put("putA", 0, "itemA", 0, content, null);
            inbox.put("putB", 1, "itemB", 0, content, null);
            inbox.acknowledge("ackA", 2, "owner", "itemA", 1);
            inbox.acknowledge("ackB", 3, "owner", "itemB", 1);
            inbox.purge("purgeA", 4, "itemA");
            assertFalse(inbox.get("owner", "itemB").unread());
            assertEquals(content, inbox.get("owner", "itemB").content());
            assertThrows(JournalException.class, () -> inbox.get("owner", "itemA"));
        }
    }

    @Test
    void expiryPinsAndPrivacyPurgeDoNotResurrectContent(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofMillis(100));
            final var content =
                    new InboxService.Content("run", "Uncertain", "uncertain", true, List.of("report"), List.of());
            inbox.put("put", 0, "item", 0, content, null);
            support.clock().set(1100);
            assertTrue(inbox.list("owner", false, false).isEmpty());
            assertEquals(0, inbox.retain(new InboxService.Holds() {
                @Override
                public boolean pinned(final String id) {
                    return true;
                }

                @Override
                public boolean unresolvedSafety(final String id) {
                    return true;
                }
            }));
            inbox.purge("forget", support.journal().snapshot().revision(), "item");
            support.clock().set(1001);
            assertTrue(inbox.list("owner", false, false).isEmpty());
            assertThrows(
                    JournalException.class,
                    () -> inbox.put("recreate", support.journal().snapshot().revision(), "item", 0, content, null));
        }
    }
}
