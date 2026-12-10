/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieSourceReadBatchingTest {
    @TempDir
    Path temporary;

    @Test
    void allAndGetUseOneReadBoundaryRegardlessOfRegistrationHistory() throws Exception {
        try (final var support = new ArtifactTestSupport(temporary)) {
            final var barriers = new AtomicInteger();
            final var journal = countedJournal(barriers);
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var sources = new LearningSources(records, support.mapper());
            records.commit("first", 0, "learning-source", "a", registration("a", "first"));
            final var oneRead = oneRead(journal, barriers);
            barriers.set(0);
            assertEquals("first", sources.all().getFirst().authorizationRevision());
            assertEquals(oneRead, barriers.get());
            for (var i = 0; i < 8; i++) {
                records.commit("history-" + i, records.revision(), "learning-source", "a", registration("a", "v" + i));
            }
            records.commit("b", records.revision(), "learning-source", "b", registration("b", "1"));
            barriers.set(0);
            assertEquals(2, sources.all().size());
            assertEquals(oneRead, barriers.get(), "Registration growth must not add read boundaries");
            records.commit("expiry", records.revision(), "learning-source-expired", "a", Map.of("sourceId", "a"));
            final var revocation = records.commit(
                    "revocation", records.revision(), "learning-source-revocation", "b", Map.of("sourceId", "b"));
            // Metadata fences survive exclusion of the marker's content, just as before batching.
            journal.purge("purge-marker", records.revision(), Set.copyOf(revocation.digests()));
            final var purgedRead = oneRead(journal, barriers);
            barriers.set(0);
            final var all = sources.all();
            assertEquals(purgedRead, barriers.get());
            assertEquals(
                    List.of("a", "b"),
                    all.stream().map(LearningSources.Registration::id).toList());
            assertEquals("v7", all.getFirst().authorizationRevision());
            assertTrue(all.stream().noneMatch(LearningSources.Registration::eligible));
            assertThrows(UnsupportedOperationException.class, all::clear);
            barriers.set(0);
            assertFalse(sources.get("b").eligible());
            assertEquals(purgedRead, barriers.get());
            assertTrue(sources.expired("a"));
            assertNull(sources.get("unknown"));
        }
    }

    @Test
    void nextCallSeesSecondInstanceExpiryRevocationCheckpointAndPurge() throws Exception {
        try (final var support = new ArtifactTestSupport(temporary)) {
            final var directory = temporary.resolve("journal");
            final var reader = new KnowledgeRecords(new BestieJournal(directory), support.mapper());
            final var sources = new LearningSources(reader, support.mapper());
            final var writerJournal = new BestieJournal(directory);
            final var writer = new KnowledgeRecords(writerJournal, support.mapper());
            writer.commit("a", 0, "learning-source", "a", registration("a", "1"));
            final var b = writer.commit("b", writer.revision(), "learning-source", "b", registration("b", "1"));
            assertTrue(sources.get("a").eligible());
            assertTrue(sources.get("b").eligible());
            writer.commit("expire", writer.revision(), "learning-source-expired", "a", Map.of("sourceId", "a"));
            writerJournal.checkpoint();
            assertFalse(sources.get("a").eligible());
            writer.commit("revoke", writer.revision(), "learning-source-revocation", "b", Map.of("sourceId", "b"));
            writer.commit("reenable", writer.revision(), "learning-source", "b", registration("b", "2"));
            writerJournal.checkpoint();
            assertFalse(sources.get("b").eligible());
            writerJournal.purge("purge-b", writer.revision(), Set.copyOf(b.digests()));
            assertEquals("2", sources.get("b").authorizationRevision());
            final var latest = writer.entries("learning-source").getLast();
            writerJournal.purge("purge-latest-b", writer.revision(), Set.copyOf(latest.digests()));
            writerJournal.checkpoint();
            assertNull(sources.get("b"));
            final var restarted = new LearningSources(
                    new KnowledgeRecords(new BestieJournal(directory), support.mapper()), support.mapper());
            assertEquals(sources.all(), restarted.all());
        }
    }

    @Test
    void provenanceUsesOneCoherentBoundaryAndRetainsExcludedSourceAndWitnessLineage() throws Exception {
        try (final var support = new ArtifactTestSupport(temporary)) {
            final var barriers = new AtomicInteger();
            final var journal = countedJournal(barriers);
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var source = records.commit("source", 0, "learning-source", "source", registration("source", "1"));
            final var old = witnessedPublication(records, "old");
            final var oneRead = oneRead(journal, barriers);
            barriers.set(0);
            assertEquals(Set.copyOf(old.digests()), knowledge.provenance(Set.of(documentId("old") + "@1"), Set.of()));
            assertEquals(oneRead, barriers.get());
            for (var i = 0; i < 8; i++) {
                KnowledgePublicationTestSupport.publish(
                        records, "publication-" + i, "p" + i, publication("p" + i), Set.of());
            }
            barriers.set(0);
            assertEquals(Set.copyOf(old.digests()), knowledge.provenance(Set.of(documentId("old")), Set.of()));
            assertEquals(oneRead, barriers.get(), "Publication growth must not add read boundaries");
            journal.purge("purge-old", records.revision(), Set.copyOf(old.digests()));
            journal.purge("purge-source", records.revision(), Set.copyOf(source.digests()));
            journal.checkpoint();
            // A second instance publishes after this service's earlier reads and after both purges.
            final var writer = new KnowledgeRecords(new BestieJournal(temporary.resolve("journal")), support.mapper());
            final var last = witnessedPublication(writer, "last");
            final var expected = new HashSet<>(old.digests());
            expected.addAll(source.digests());
            expected.addAll(last.digests());
            final var purgedRead = oneRead(journal, barriers);
            barriers.set(0);
            final var parents =
                    knowledge.provenance(Set.of(documentId("old") + "@2", documentId("last")), Set.of("source"));
            assertEquals(expected, parents);
            assertEquals(
                    purgedRead, barriers.get(), "No per-publication recovery, including the final live publication");
            assertThrows(UnsupportedOperationException.class, parents::clear);
            final var restarted = new BestieKnowledgeService(writer);
            assertEquals(
                    parents, restarted.provenance(Set.of(documentId("old"), documentId("last")), Set.of("source")));
            assertTrue(knowledge.provenance(Set.of(), Set.of()).isEmpty());
            // A read result is not a lease: publication must still reject a stale expected revision.
            final var revision = records.revision();
            knowledge.provenance(Set.of(documentId("last")), Set.of());
            writer.commit("external", revision, "unknown-kind", "external", Map.of("opaque", "data"));
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> records.commitDependent(
                                            "stale",
                                            revision,
                                            "canonical-publication",
                                            "stale",
                                            publication("stale"),
                                            parents))
                            .code());
        }
    }

    @Test
    void everyCallRejectsCorruptOrUnsafeUnselectedKind() throws Exception {
        try (final var support = new ArtifactTestSupport(temporary)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var sources = new LearningSources(records, support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            records.commit("source", 0, "learning-source", "source", registration("source", "1"));
            final var other =
                    records.commit("other", records.revision(), "unknown-kind", "other", Map.of("value", "original"));
            assertEquals(1, sources.all().size());
            assertTrue(knowledge.provenance(Set.of(), Set.of()).isEmpty());
            final var blob =
                    temporary.resolve("journal/blobs").resolve(other.digests().getFirst());
            Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-r-----"));
            assertReadFailures(sources, knowledge, "not-ready");
            Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
            assertNotNull(sources.get("source"));
            assertTrue(knowledge.provenance(Set.of(), Set.of()).isEmpty());
            Files.writeString(blob, "corrupt");
            assertReadFailures(sources, knowledge, "reconciliation-required");
        }
    }

    @Test
    void originSelectionPreservesDecodingAndExcludedWitnessFailure() throws Exception {
        try (final var support = new ArtifactTestSupport(temporary)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var value = publication("item");
            final var origin = records.commit(
                    "origin", records.revision(), "canonical-origin", documentId("item"), records.fingerprint(value));
            KnowledgePublicationTestSupport.manifest(
                    records, "publication", records.fingerprint(value), List.of(documentId("item")));
            final var publication =
                    records.commit("publication", records.revision(), "canonical-publication", "item", value);
            support.journal()
                    .commit(
                            "unselected-origin",
                            records.revision(),
                            "canonical-origin",
                            "unselected",
                            "not-json".getBytes(UTF_8));
            assertEquals(Set.copyOf(publication.digests()), knowledge.provenance(Set.of(documentId("item")), Set.of()));
            assertThrows(RuntimeException.class, () -> knowledge.provenance(Set.of("unselected"), Set.of()));
            support.journal().purge("purge-origin", records.revision(), Set.copyOf(origin.digests()));
            assertEquals(
                    "revoked",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> knowledge.provenance(Set.of(documentId("item")), Set.of()))
                            .code());
            assertTrue(knowledge.provenance(Set.of(), Set.of()).isEmpty());
        }
    }

    @Test
    void provenanceRejectsPreWitnessLateAndInterruptedOriginsAcrossPurgeAndRestart() {
        try (final var support = new ArtifactTestSupport(temporary)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var oldId = KnowledgeCatalog.claimDigest("pre-witness-document");
            final var preWitness = records.commit(
                    "pre-witness", records.revision(), "canonical-publication", "old", publication(oldId));
            final var late =
                    records.commit("late", records.revision(), "canonical-publication", "late", publication("late"));
            records.commit(
                    "late-origin",
                    records.revision(),
                    "canonical-origin",
                    documentId("late"),
                    late.digests().getFirst());
            // A second identical PUT must not retroactively legitimize a late origin.
            records.commit("late-retry", records.revision(), "canonical-publication", "late", publication("late"));
            final var interrupted = publication("interrupted");
            records.commit(
                    "interrupted-origin",
                    records.revision(),
                    "canonical-origin",
                    documentId("interrupted"),
                    records.fingerprint(interrupted));
            // Matching bytes under another kind are not a canonical publication commit.
            records.commit("other-kind", records.revision(), "unknown-kind", "interrupted", interrupted);
            final var valid = witnessedPublication(records, "valid");
            final var selected =
                    Set.of(oldId, documentId("late"), documentId("interrupted"), documentId("valid") + "@1");
            assertThrows(IllegalArgumentException.class, () -> knowledge.provenance(selected, Set.of()));
            assertEquals(
                    Set.copyOf(valid.digests()), knowledge.provenance(Set.of(documentId("valid") + "@1"), Set.of()));
            final var purged = new HashSet<>(preWitness.digests());
            purged.addAll(late.digests());
            purged.addAll(valid.digests());
            records.purge("purge", records.revision(), purged);
            support.journal().checkpoint();
            final var restarted = new BestieKnowledgeService(
                    new KnowledgeRecords(new BestieJournal(temporary.resolve("journal")), support.mapper()));
            assertThrows(IllegalArgumentException.class, () -> restarted.provenance(selected, Set.of()));
            assertEquals(Set.copyOf(valid.digests()), restarted.provenance(Set.of(documentId("valid")), Set.of()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> restarted.provenance(Set.of(documentId("late"), documentId("interrupted")), Set.of()));
            assertThrows(IllegalArgumentException.class, () -> restarted.provenance(Set.of(oldId), Set.of()));
        }
    }

    private BestieJournal.Entry witnessedPublication(final KnowledgeRecords records, final String id) {
        final var value = publication(id);
        return KnowledgePublicationTestSupport.publish(records, id, id, value, Set.of());
    }

    private void assertReadFailures(
            final LearningSources sources, final BestieKnowledgeService knowledge, final String code) {
        assertEquals(
                code,
                assertThrows(BestieJournal.JournalException.class, sources::all).code());
        assertEquals(
                code,
                assertThrows(BestieJournal.JournalException.class, () -> sources.get("source"))
                        .code());
        assertEquals(
                code,
                assertThrows(BestieJournal.JournalException.class, () -> knowledge.provenance(Set.of(), Set.of()))
                        .code());
    }

    private BestieJournal countedJournal(final AtomicInteger barriers) throws Exception {
        return new BestieJournal(temporary.toRealPath().resolve("journal"), path -> {
            barriers.incrementAndGet();
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
    }

    private int oneRead(final BestieJournal journal, final AtomicInteger barriers) {
        barriers.set(0);
        journal.snapshot();
        final var count = barriers.get();
        assertTrue(count > 0);
        return count;
    }

    private KnowledgePolicy policy() {
        return new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("policy", "1", List.of(), true, true, Long.MAX_VALUE)));
    }

    private LearningSources.Registration registration(final String id, final String revision) {
        return new LearningSources.Registration(
                id,
                "root",
                temporary.toString(),
                id,
                "project",
                LearningSources.Purpose.FOREGROUND,
                revision,
                policy(),
                true,
                false,
                new LearningSources.Exposure(List.of(), List.of(), id, "turn", true),
                Map.of());
    }

    private BestieKnowledgeService.Publication publication(final String id) {
        return new BestieKnowledgeService.Publication(
                id,
                List.of(new BestieKnowledgeService.Document(
                        documentId(id),
                        BestieKnowledgeService.Kind.MEMORY,
                        "body " + id,
                        "scope",
                        "applicability",
                        policy(),
                        BestieKnowledgeService.Qualification.EXPLICIT,
                        false,
                        BestieKnowledgeService.State.ACTIVE,
                        List.of(),
                        Map.of(),
                        "test")));
    }

    private String documentId(final String id) {
        return id.length() == 64 ? id : KnowledgeCatalog.claimDigest(id);
    }
}
