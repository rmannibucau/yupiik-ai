/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestiePublicationReadBatchingTest {
    @TempDir
    private Path home;

    @Test
    void publicationUsesOneBoundaryForOldLatestMissingAndExcludedMatches() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var barriers = new AtomicInteger();
            final var journal = new BestieJournal(home.toRealPath().resolve("journal"), path -> {
                barriers.incrementAndGet();
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var first = publication("first", document("first", Map.of()));
            final var entry = KnowledgePublicationTestSupport.publish(records, "first", "first", first, Set.of());
            final var oneRead = oneRead(journal, barriers);
            assertLookup(knowledge, barriers, oneRead, "first", first);
            assertLookup(knowledge, barriers, oneRead, "missing", null);
            for (var i = 0; i < 12; i++) {
                KnowledgePublicationTestSupport.publish(
                        records,
                        "history-" + i,
                        "history-" + i,
                        publication("history-" + i, document("history-" + i, Map.of())),
                        Set.of());
            }
            assertLookup(knowledge, barriers, oneRead, "first", first);
            assertLookup(
                    knowledge,
                    barriers,
                    oneRead,
                    "history-11",
                    publication("history-11", document("history-11", Map.of())));
            assertLookup(knowledge, barriers, oneRead, "missing", null);
            journal.purge("purge-first", records.revision(), Set.copyOf(entry.digests()));
            journal.checkpoint();
            final var purgedRead = oneRead(journal, barriers);
            assertLookup(knowledge, barriers, purgedRead, "first", null);
            assertLookup(
                    knowledge,
                    barriers,
                    purgedRead,
                    "history-0",
                    publication("history-0", document("history-0", Map.of())));
            assertLookup(knowledge, barriers, purgedRead, "missing", null);
        }
    }

    @Test
    void nextCallSeesExternalPublicationReplacementAndPurgeAfterCheckpoint() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var reader = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(reader);
            final var writerJournal = new BestieJournal(home.resolve("journal"));
            final var writer = new KnowledgeRecords(writerJournal, support.mapper());
            assertNull(knowledge.publication("assessment"));
            final var original = publication("assessment", document("original", Map.of()));
            KnowledgePublicationTestSupport.publish(writer, "original", "original", original, Set.of());
            assertEquals(original, knowledge.publication("assessment"));
            final var replacement = publication("assessment", document("replacement", Map.of()));
            final var latest = KnowledgePublicationTestSupport.publish(
                    writer, "replacement", "replacement", replacement, Set.of());
            writerJournal.checkpoint();
            assertEquals(replacement, knowledge.publication("assessment"));
            writerJournal.purge("purge-replacement", writer.revision(), Set.copyOf(latest.digests()));
            writerJournal.checkpoint();
            assertEquals(original, knowledge.publication("assessment"), "Newest excluded match is skipped");
            assertEquals(
                    original,
                    new BestieKnowledgeService(
                                    new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper()))
                            .publication("assessment"));
        }
    }

    @Test
    void everyLookupAndForgetValidateUnselectedBlobsAndDetectTampering() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            KnowledgePublicationTestSupport.publish(
                    records, "item", "item", publication("item", document("item", Map.of())), Set.of());
            final var other =
                    records.commit("other", records.revision(), "unknown-kind", "other", Map.of("value", "original"));
            final var revision = records.revision();
            assertNotNull(knowledge.publication("item"));
            final var blob =
                    home.resolve("journal/blobs").resolve(other.digests().getFirst());
            Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-r-----"));
            assertReadFailures(knowledge, revision, "not-ready");
            Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
            assertNotNull(knowledge.publication("item"));
            Files.writeString(blob, "corrupt");
            assertReadFailures(knowledge, revision, "reconciliation-required");
        }
    }

    @Test
    void lookupStillDecodesOnlyVisitedPublicationsButValidatesAllBlobBytes() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var malformed = support.journal()
                    .commit("malformed", 0, "canonical-publication", "old", "not-json".getBytes(UTF_8));
            final var newest = publication("newest", document("newest", Map.of()));
            KnowledgePublicationTestSupport.publish(records, "newest", "newest", newest, Set.of());
            assertEquals(newest, knowledge.publication("newest"));
            assertThrows(RuntimeException.class, () -> knowledge.publication("missing"));
            support.journal().purge("purge-malformed", records.revision(), Set.copyOf(malformed.digests()));
            assertNull(knowledge.publication("missing"));
            assertEquals(newest, knowledge.publication("newest"));
            final var entry = records.entries("canonical-publication").getLast();
            Files.writeString(
                    home.resolve("journal/blobs").resolve(entry.digests().getFirst()), "corrupt");
            assertEquals(
                    "reconciliation-required",
                    assertThrows(BestieJournal.JournalException.class, () -> knowledge.publication("newest"))
                            .code());
        }
    }

    @Test
    void forgetPreservesSurvivorsAndBodyFreeTombstonesWhilePurgingPinsAndAssessmentMetadata() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var target = document("target", Map.of());
            final var child = document("child", Map.of(target.id(), "digest"));
            final var survivor = document("survivor", Map.of());
            final var shared = KnowledgePublicationTestSupport.publish(
                    records, "shared", "shared", publication("shared", target, child, survivor), Set.of());
            final var destination = new KnowledgePolicy.Destination("fixture", "account");
            final var pin = new BestieKnowledgeService.Pin(
                    "pin", records.revision(), destination, "scope", List.of(target, child));
            final var pinEntry = records.commit("pin", records.revision(), "knowledge-pin", "pin", pin);
            final var response = records.commit(
                    "response", records.revision(), "learner-response", "shared", Map.of("value", "response"));
            final var assessed = records.commit(
                    "assessed", records.revision(), "learner-assessed", "shared", Map.of("value", "assessed"));
            // Excluded metadata must still be selected without attempting to decode its bytes.
            support.journal().purge("purge-response", records.revision(), Set.copyOf(response.digests()));
            final var writer = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            assertNotNull(knowledge.publication("shared"));
            KnowledgePublicationTestSupport.publish(
                    writer,
                    "unrelated",
                    "unrelated",
                    publication("unrelated", document("unrelated", Map.of())),
                    Set.of());
            knowledge.forget("forget", records.revision(), target.id());
            final var current = knowledge.current();
            assertEquals(survivor, current.get(survivor.id()));
            assertEquals(document("unrelated", Map.of()), current.get(KnowledgeCatalog.claimDigest("unrelated")));
            for (final var id : List.of(target.id(), child.id())) {
                assertEquals(
                        BestieKnowledgeService.State.FORGOTTEN, current.get(id).state());
                assertEquals("", current.get(id).body());
                assertTrue(current.get(id).dependencies().isEmpty());
            }
            final var excluded = records.exclusions();
            for (final var entry : List.of(shared, pinEntry, response, assessed)) {
                assertTrue(excluded.containsAll(entry.digests()));
            }
            assertNull(knowledge.publication("shared"));
            assertNotNull(knowledge.publication("forget-" + target.id()));
            assertThrows(BestieJournal.JournalException.class, () -> knowledge.loadPin("pin"));
            support.journal().checkpoint();
            final var restarted = new BestieKnowledgeService(
                    new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper()));
            assertEquals(current, restarted.current());
            restarted.forget("forget", records.revision(), target.id());
            assertEquals(current, restarted.current(), "Retry must not resurrect purged content or delete survivors");
        }
    }

    @Test
    void readViewsDoNotAuthorizeStaleForgetOrPublicationWrites() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            KnowledgePublicationTestSupport.publish(
                    records, "item", "item", publication("item", document("item", Map.of())), Set.of());
            final var stale = records.revision();
            assertNotNull(knowledge.publication("item"));
            final var writer = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            writer.commit("external", stale, "unknown-kind", "external", Map.of("value", "external"));
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> knowledge.forget("forget", stale, KnowledgeCatalog.claimDigest("item")))
                            .code());
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> knowledge.publish(
                                            "publish",
                                            stale,
                                            "new",
                                            List.of(),
                                            BestieKnowledgeService.Mode.REVIEW,
                                            new KnowledgePolicy.Destination("fixture", "account"),
                                            Instant.EPOCH))
                            .code());
            assertEquals(
                    BestieKnowledgeService.State.ACTIVE,
                    knowledge
                            .current()
                            .get(KnowledgeCatalog.claimDigest("item"))
                            .state());
            assertTrue(records.exclusions().isEmpty());
            assertNull(knowledge.publication("new"));
        }
    }

    private void assertReadFailures(final BestieKnowledgeService knowledge, final long revision, final String code) {
        assertEquals(
                code,
                assertThrows(BestieJournal.JournalException.class, () -> knowledge.publication("item"))
                        .code());
        assertEquals(
                code,
                assertThrows(BestieJournal.JournalException.class, () -> knowledge.publication("missing"))
                        .code());
        assertEquals(
                code,
                assertThrows(BestieJournal.JournalException.class, () -> knowledge.forget("forget", revision, "item"))
                        .code());
    }

    private int oneRead(final BestieJournal journal, final AtomicInteger barriers) {
        barriers.set(0);
        journal.snapshot();
        final var count = barriers.get();
        assertTrue(count > 0);
        return count;
    }

    private void assertLookup(
            final BestieKnowledgeService knowledge,
            final AtomicInteger barriers,
            final int expectedBoundaries,
            final String assessment,
            final BestieKnowledgeService.Publication expected) {
        barriers.set(0);
        assertEquals(expected, knowledge.publication(assessment));
        assertEquals(expectedBoundaries, barriers.get(), "Publication count must not add recovery boundaries");
    }

    private BestieKnowledgeService.Publication publication(
            final String assessment, final BestieKnowledgeService.Document... documents) {
        return new BestieKnowledgeService.Publication(assessment, List.of(documents));
    }

    private BestieKnowledgeService.Document document(final String id, final Map<String, String> dependencies) {
        return new BestieKnowledgeService.Document(
                KnowledgeCatalog.claimDigest(id),
                BestieKnowledgeService.Kind.MEMORY,
                "body " + id,
                "scope",
                "applicability",
                new KnowledgePolicy(
                        List.of(new KnowledgePolicy.Binding("policy", "1", List.of(), true, true, Long.MAX_VALUE))),
                BestieKnowledgeService.Qualification.EXPLICIT,
                false,
                BestieKnowledgeService.State.ACTIVE,
                List.of(),
                dependencies,
                "test");
    }
}
