/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgePrivacyLineageTest {
    @Test
    void currentForgetWritesIndependentWitnessedTombstonesAcrossRepeatedForgetAndRestart(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var now = Instant.ofEpochMilli(100);
            final var destination = new KnowledgePolicy.Destination("fixture", "account");
            final var policy = new KnowledgePolicy(
                    List.of(new KnowledgePolicy.Binding("private", "1", List.of(destination), true, true, 100000)));
            final var first = knowledge.remember(
                    "first",
                    records.revision(),
                    new BestieKnowledgeService.HumanInstruction("first", "Prefer bounded checks.", "owner-global"),
                    policy,
                    destination,
                    now);
            final var original = records.entries("canonical-publication").getLast();
            final var second = knowledge.remember(
                    "second",
                    records.revision(),
                    new BestieKnowledgeService.HumanInstruction("second", "Prefer focused tests.", "owner-global"),
                    policy,
                    destination,
                    now);
            knowledge.forget("forget-first", records.revision(), first.itemId());
            final var firstTombstone = records.entries("canonical-publication").getLast();
            assertFalse(records.available(original));
            assertTrue(records.available(firstTombstone), "Tombstones must not inherit purged content parents");
            assertEquals(Set.copyOf(firstTombstone.digests()), knowledge.provenance(Set.of(first.itemId()), Set.of()));
            knowledge.forget("forget-second", records.revision(), second.itemId());
            final var combinedTombstone =
                    records.entries("canonical-publication").getLast();
            final var tombstones = records.read(combinedTombstone, BestieKnowledgeService.Publication.class);
            assertEquals(
                    Set.of(first.itemId(), second.itemId()),
                    tombstones.documents().stream()
                            .map(BestieKnowledgeService.Document::id)
                            .collect(toSet()));
            assertTrue(tombstones.documents().stream()
                    .allMatch(d -> d.state() == BestieKnowledgeService.State.FORGOTTEN
                            && d.body().isEmpty()
                            && d.dependencies().isEmpty()));
            for (final var document : tombstones.documents()) {
                final var origin = records.entries("canonical-origin").stream()
                        .filter(e -> e.entityId().equals(document.id()))
                        .filter(e -> records.read(e, String.class)
                                .equals(combinedTombstone.digests().getFirst()))
                        .findFirst()
                        .orElseThrow();
                assertTrue(origin.sequence() < combinedTombstone.sequence());
            }
            final var expected = knowledge.provenance(Set.of(first.itemId()), Set.of());
            assertEquals(Set.copyOf(combinedTombstone.digests()), expected);
            assertFalse(
                    expected.containsAll(original.digests()), "Purged content must not taint independent tombstones");
            assertFalse(
                    expected.containsAll(firstTombstone.digests()), "Current lineage selects the latest publication");
            support.journal().checkpoint();
            final var restored = new KnowledgeRecords(new BestieJournal(home.resolve("journal")), support.mapper());
            final var restarted = new BestieKnowledgeService(restored);
            assertEquals(expected, restarted.provenance(Set.of(first.itemId() + "@1"), Set.of()));
            assertEquals(knowledge.current(), restarted.current());
            restarted.forget("forget-first", restored.revision(), first.itemId());
            assertTrue(restored.available(firstTombstone));
            assertTrue(restored.available(combinedTombstone));
            assertEquals(expected, restarted.provenance(Set.of(first.itemId()), Set.of()));
            assertEquals(
                    "revoked",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> restored.commitDependent(
                                            "stale-copy",
                                            restored.revision(),
                                            "derived-test",
                                            "copy",
                                            "opaque",
                                            Set.copyOf(original.digests())))
                            .code());
        }
    }

    @Test
    void emptyAssessmentAndPinsRemainDependentAndPurgedIdentityCannotBeReintroduced(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var journal = support.journal();
            final var records = new KnowledgeRecords(journal, support.mapper());
            final var knowledge = new BestieKnowledgeService(records);
            final var now = Instant.ofEpochMilli(100);
            final var destination = new KnowledgePolicy.Destination("fixture", "account");
            final var policy = new KnowledgePolicy(
                    List.of(new KnowledgePolicy.Binding("private", "1", List.of(destination), true, true, 100000)));
            final var item = knowledge
                    .remember(
                            "remember",
                            records.revision(),
                            new BestieKnowledgeService.HumanInstruction(
                                    "human", "Prefer bounded checks.", "owner-global"),
                            policy,
                            destination,
                            now)
                    .itemId();
            final var source = records.entries("canonical-publication").getFirst();
            final var parents = Set.copyOf(source.digests());
            knowledge.pin("pin", "retained", "project", "", destination, Set.of(item), 24000, now);
            knowledge.publish(
                    "empty",
                    records.revision(),
                    "no-change",
                    List.of(),
                    BestieKnowledgeService.Mode.REVIEW,
                    destination,
                    now,
                    parents);
            final var dependent = records.entries("canonical-publication").getLast();
            final var pin = records.entries("knowledge-pin").getFirst();
            journal.purge("forget", records.revision(), parents);
            final var restored = new BestieJournal(home.resolve("journal"));
            assertTrue(restored.snapshot().exclusions().containsAll(dependent.digests()));
            assertTrue(restored.snapshot().exclusions().containsAll(pin.digests()));
            final var restarted = new BestieKnowledgeService(new KnowledgeRecords(restored, support.mapper()));
            assertEquals(
                    parents,
                    restarted.provenance(Set.of(item), Set.of()),
                    "Opaque identity still fences stale work after its content is gone");
            final var revision = restored.snapshot().revision();
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> restored.commitDependent(
                            "stale-copy",
                            revision,
                            "derived-test",
                            "copy",
                            new byte[] {1},
                            restarted.provenance(Set.of(item), Set.of())));
            assertThrows(BestieJournal.JournalException.class, () -> restarted.loadPin("retained"));
            assertEquals(revision, restored.snapshot().revision());
            assertFalse(records.entries("canonical-origin").isEmpty());
        }
    }
}
