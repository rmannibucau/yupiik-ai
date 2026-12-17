/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieInboxCommandsTest {
    private final TestStandardStreams streams = new TestStandardStreams();

    @Test
    void listIsReadOnlyJsonWithIndependentUnreadAndAttentionFilters(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support);
            final var summary = "Blocked: \"quoted\" <b>plain text</b> \\ path";
            inbox.put("put1", 0, "blocked", 0, content(summary, "blocked", true), null);
            inbox.put("put2", 1, "done", 0, content("Finished", "completed", false), null);
            inbox.acknowledge("read", 2, "owner", "blocked", 1);
            final var before = support.journal().snapshot();

            final var all = list(support, inbox, "owner", false, false);
            assertEquals(3, ((Number) all.get("journalRevision")).longValue());
            final var items = (List<?>) all.get("items");
            assertEquals(2, items.size());
            final var blocked = (Map<?, ?>) items.getFirst();
            assertEquals("blocked", blocked.get("id"));
            assertEquals(1, ((Number) blocked.get("contentRevision")).longValue());
            assertEquals(false, blocked.get("unread"));
            final var content = (Map<?, ?>) blocked.get("content");
            assertEquals(summary, content.get("summary"));
            assertEquals("blocked", content.get("outcome"));
            assertEquals(true, content.get("needsAttention"));
            assertEquals(List.of("report"), content.get("reportIds"));
            assertEquals(List.of("event"), content.get("diagnosticIds"));
            assertEquals(
                    1, ((List<?>) list(support, inbox, "owner", true, false).get("items")).size());
            assertEquals(
                    1, ((List<?>) list(support, inbox, "owner", false, true).get("items")).size());
            assertTrue(((List<?>) list(support, inbox, "owner", true, true).get("items")).isEmpty());
            assertEquals(
                    1, ((List<?>) list(support, inbox, "otherOwner", true, true).get("items")).size());
            assertEquals(before, support.journal().snapshot());
            assertTrue(inbox.get("owner", "done").unread());
        }
    }

    @Test
    void acknowledgmentIsExplicitIdempotentAndNeverResolvesAttentionOrOutcome(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support);
            final var content = content("Effect uncertain", "reconciliation-required", true);
            inbox.put("put", 0, "item", 0, content, null);
            final var command = new BestieInboxAcknowledgeCommand(
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 1, 1, "ack"),
                    inbox,
                    support.mapper(),
                    streams.stdout());
            final var first = capture(command);
            final var after = support.journal().snapshot();
            assertEquals(first, capture(command));
            assertEquals(after, support.journal().snapshot());
            final var receipt = (Map<?, ?>) support.mapper().fromString(Object.class, first);
            assertEquals("ack", receipt.get("transactionId"));
            assertEquals(1, ((Number) receipt.get("acknowledgedRevision")).longValue());
            assertEquals(2, ((Number) receipt.get("journalRevision")).longValue());
            assertFalse(first.contains("Effect uncertain"));
            assertFalse(inbox.get("owner", "item").unread());
            assertTrue(inbox.get("otherOwner", "item").unread());
            assertEquals(content, inbox.get("owner", "item").content());

            final var reused = assertThrows(
                    JournalException.class,
                    () -> capture(new BestieInboxAcknowledgeCommand(
                            new BestieInboxAcknowledgeCommand.Conf("otherOwner", "item", 1, 2, "ack"),
                            inbox,
                            support.mapper(),
                            streams.stdout())));
            assertEquals("invalid-definition", reused.code());
            assertEquals(after, support.journal().snapshot());
        }
    }

    @Test
    void delayedPresentedRevisionNeverAcknowledgesNewContentOrRegressesMarker(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support);
            inbox.put("put1", 0, "item", 0, content("Blocked", "blocked", true), null);
            inbox.put("put2", 1, "item", 1, content("Uncertain", "uncertain", true), null);
            capture(new BestieInboxAcknowledgeCommand(
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 1, 2, "delayed"),
                    inbox,
                    support.mapper(),
                    streams.stdout()));
            assertTrue(inbox.get("owner", "item").unread());
            assertEquals(1, inbox.get("owner", "item").readThroughRevision());
            capture(new BestieInboxAcknowledgeCommand(
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 2, 3, "current"),
                    inbox,
                    support.mapper(),
                    streams.stdout()));
            capture(new BestieInboxAcknowledgeCommand(
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 1, 4, "lateAgain"),
                    inbox,
                    support.mapper(),
                    streams.stdout()));
            assertFalse(inbox.get("owner", "item").unread());
            assertEquals(2, inbox.get("owner", "item").readThroughRevision());
            assertEquals("uncertain", inbox.get("owner", "item").content().outcome());
            assertTrue(inbox.get("owner", "item").content().needsAttention());
        }
    }

    @Test
    void staleJournalAndFutureContentRevisionsFailWithoutRetryOrMutation(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support);
            inbox.put("put", 0, "item", 0, content("Blocked", "blocked", true), null);
            final var before = support.journal().snapshot();
            final var stale = assertThrows(
                    JournalException.class,
                    () -> capture(new BestieInboxAcknowledgeCommand(
                            new BestieInboxAcknowledgeCommand.Conf("owner", "item", 1, 0, "stale"),
                            inbox,
                            support.mapper(),
                            streams.stdout())));
            assertEquals("stale-revision", stale.code());
            final var future = assertThrows(
                    JournalException.class,
                    () -> capture(new BestieInboxAcknowledgeCommand(
                            new BestieInboxAcknowledgeCommand.Conf("owner", "item", 2, 1, "future"),
                            inbox,
                            support.mapper(),
                            streams.stdout())));
            assertEquals("stale-revision", future.code());
            assertEquals(before, support.journal().snapshot());
            assertTrue(inbox.get("owner", "item").unread());
        }
    }

    @Test
    void missingOrInvalidExplicitInputsFailBeforeJournalAccess(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support);
            for (final var owner : new String[] {null, "", " "}) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> capture(new BestieInboxListCommand(
                                new BestieInboxListCommand.Conf(owner, false, false),
                                inbox,
                                support.journal(),
                                support.mapper(),
                                streams.stdout())));
            }
            for (final var owner : List.of("../owner", "owner\u001b")) {
                final var failure = assertThrows(
                        JournalException.class,
                        () -> capture(new BestieInboxListCommand(
                                new BestieInboxListCommand.Conf(owner, false, false),
                                inbox,
                                support.journal(),
                                support.mapper(),
                                streams.stdout())));
                assertEquals("invalid-definition", failure.code());
            }
            for (final var options : List.of(
                    new BestieInboxAcknowledgeCommand.Conf(null, "item", 1, 0, "ack"),
                    new BestieInboxAcknowledgeCommand.Conf("owner", null, 1, 0, "ack"),
                    new BestieInboxAcknowledgeCommand.Conf("owner", "", 1, 0, "ack"),
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", -1, 0, "ack"),
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 0, 0, "ack"),
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 1, -1, "ack"),
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 1, 0, null),
                    new BestieInboxAcknowledgeCommand.Conf("owner", "item", 1, 0, " "))) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> capture(
                                new BestieInboxAcknowledgeCommand(options, inbox, support.mapper(), streams.stdout())));
            }
        }
        assertFalse(Files.exists(directory.resolve("journal")));
    }

    @Test
    void expiredPurgedAndMissingContentIsNotListedOrAcknowledged(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support);
            inbox.put("put1", 0, "expired", 0, content("Expired", "completed", false), Duration.ofMillis(1));
            inbox.put("put2", 1, "purged", 0, content("Purged", "blocked", true), null);
            inbox.purge("purge", 2, "purged");
            support.clock().set(1001);
            final var before = support.journal().snapshot();
            final var listed = list(support, inbox, "owner", false, false);
            assertTrue(((List<?>) listed.get("items")).isEmpty());
            final var expired = support.journal().snapshot();
            assertEquals(before.revision() + 1, expired.revision());
            assertEquals(
                    before.entries(),
                    expired.entries().subList(0, before.entries().size()));
            assertEquals("inbox-expired", expired.entries().getLast().kind());
            assertEquals(
                    before.revision(),
                    ((Number) listed.get("journalRevision")).longValue(),
                    "Listing retains its conservative pre-read CAS revision, even when it fences expiry");
            support.clock().set(1000);
            assertTrue(((List<?>) list(support, inbox, "owner", false, false).get("items")).isEmpty());
            for (final var id : List.of("expired", "purged", "missing")) {
                final var failure = assertThrows(
                        JournalException.class,
                        () -> capture(new BestieInboxAcknowledgeCommand(
                                new BestieInboxAcknowledgeCommand.Conf("owner", id, 1, before.revision(), "ack-" + id),
                                inbox,
                                support.mapper(),
                                streams.stdout())));
                assertEquals("not-found", failure.code());
            }
            assertEquals(expired, support.journal().snapshot(), "Expiry does not acknowledge or recreate content");
        }
    }

    @Test
    void missingDeliveryLeavesExistingInboxAndJournalUnchanged(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var inbox = inbox(support);
            inbox.put("put", 0, "item", 0, content("Needs reconciliation", "reconciliation-required", true), null);
            final var item = inbox.get("owner", "item");
            final var journal = support.journal().snapshot();
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var output = capture(new BestieInboxDeliverCommand(
                    new BestieInboxDeliverCommand.Conf("missing"), delivery, support.mapper(), streams.stdout()));
            assertEquals("NOT_FOUND", ((Map<?, ?>) support.mapper().fromString(Object.class, output)).get("status"));
            assertEquals(journal, support.journal().snapshot());
            assertEquals(List.of(item), inbox.list("owner", false, false));
        }
    }

    private InboxService inbox(final ArtifactTestSupport support) {
        return new InboxService(
                support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
    }

    private InboxService.Content content(final String summary, final String outcome, final boolean attention) {
        return new InboxService.Content("run", summary, outcome, attention, List.of("report"), List.of("event"));
    }

    private Map<?, ?> list(
            final ArtifactTestSupport support,
            final InboxService inbox,
            final String owner,
            final boolean unread,
            final boolean attention) {
        return (Map<?, ?>) support.mapper()
                .fromString(
                        Object.class,
                        capture(new BestieInboxListCommand(
                                new BestieInboxListCommand.Conf(owner, unread, attention),
                                inbox,
                                support.journal(),
                                support.mapper(),
                                streams.stdout())));
    }

    private String capture(final Runnable action) {
        return streams.capture(action).strip();
    }
}
