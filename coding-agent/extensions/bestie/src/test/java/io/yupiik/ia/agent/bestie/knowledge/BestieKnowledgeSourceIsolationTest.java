/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieKnowledgeSourceIsolationTest {
    @TempDir
    Path temporary;

    private ArtifactTestSupport support;
    private JsonMapper mapper;
    private KnowledgeRecords records;
    private BestieKnowledgeService knowledge;
    private LearningSources sources;
    private final Instant now = Instant.ofEpochMilli(100);
    private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("provider", "account");
    private final KnowledgePolicy policy = new KnowledgePolicy(List.of(
            new KnowledgePolicy.Binding("shared-disclosure-policy", "1", List.of(destination), true, true, 100000)));

    @BeforeEach
    void setup() {
        support = new ArtifactTestSupport(temporary.resolve("fixture"));
        mapper = support.mapper();
        restart();
    }

    private void restart() {
        records = new KnowledgeRecords(new BestieJournal(temporary.resolve("journal")), mapper);
        knowledge = new BestieKnowledgeService(records);
        sources = new LearningSources(records, mapper);
    }

    @AfterEach
    void close() {
        support.close();
    }

    @Test
    void revocationFencesOnlyActualSourceAndDescendantsAcrossEligibilityEdits() {
        isolate(false);
    }

    @Test
    void purgePreservesOtherSourceAndIndependentDirectiveSharingDisclosurePolicy() {
        isolate(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void forgetSurvivorAndBackupFollowTheirOwnSourceWithoutLosingTombstoneOrUnrelatedKnowledge(
            final boolean sharedPublication) {
        final var a = register("forget-a");
        final var b = register("forget-b");
        final var c = register("forget-c");
        final var aItem = publish("Prefer bounded A checks.", sources.get(a).policy(), Map.of(a + "/0", "a"), "a");
        final var bItem = publish("Prefer neighboring B cases.", sources.get(b).policy(), Map.of(b + "/0", "b"), "b");
        final var cItem = publish("Prefer focused C cases.", sources.get(c).policy(), Map.of(c + "/0", "c"), "c");
        if (sharedPublication) {
            final var documents = List.copyOf(knowledge.current().values());
            KnowledgePublicationTestSupport.publish(
                    records,
                    "shared-publication",
                    "shared",
                    new BestieKnowledgeService.Publication("shared", documents),
                    knowledge.provenance(Set.of(aItem, bItem, cItem), Set.of()));
        }
        knowledge.forget("forget-a", records.revision(), aItem);
        restart();
        assertEquals(
                "Prefer neighboring B cases.", knowledge.current().get(bItem).body());
        assertEquals(
                BestieKnowledgeService.State.FORGOTTEN,
                knowledge.current().get(aItem).state());
        final var directive = knowledge.remember(
                "temporary-directive",
                records.revision(),
                new BestieKnowledgeService.HumanInstruction("owner", "Prefer concise summaries.", "project"),
                policy,
                destination,
                now);
        // Re-copy B and C with the previous forget's excluded shared publication in their history.
        knowledge.forget("forget-directive", records.revision(), directive.itemId());
        final var survivor = records.entries("canonical-publication").reversed().stream()
                .filter(records::available)
                .filter(e -> records.read(e, BestieKnowledgeService.Publication.class).documents().stream()
                        .anyMatch(d -> d.id().equals(bItem)))
                .findFirst()
                .orElseThrow();
        final var journal = new BestieJournal(temporary.resolve("journal"));
        final var backup = journal.createBackup(
                "backup-survivor",
                records.revision(),
                "survivor",
                Set.copyOf(survivor.digests()),
                now,
                RetentionRules.defaults(),
                null);
        assertThrows(
                IllegalStateException.class,
                () -> new BestieKnowledgeManagementService(
                                records,
                                knowledge,
                                sources,
                                () -> {},
                                new BestieOwnedSessionPurge(
                                        records,
                                        new ServiceAdmissionGate(
                                                temporary.resolve("journal"),
                                                new BestieJournal(temporary.resolve("journal")),
                                                mapper)))
                        .revokeSource(
                                new BestieKnowledgeManagementService.OwnerIntent("purge-b", "owner-purge-b"),
                                records.revision(),
                                b,
                                true));
        assertTrue(records.entries("knowledge-management-receipt").isEmpty());
        restart();
        final var restored = new BestieJournal(temporary.resolve("journal"));
        assertTrue(restored.snapshot().exclusions().containsAll(survivor.digests()));
        assertTrue(restored.snapshot().exclusions().containsAll(backup.digests()));
        assertFalse(knowledge.current().containsKey(bItem));
        for (final var entry : List.of(survivor, backup)) {
            for (final var digest : entry.digests()) {
                assertFalse(Files.exists(temporary.resolve("journal/blobs").resolve(digest)));
                assertThrows(BestieJournal.JournalException.class, () -> restored.readBlob(digest));
            }
        }
        assertThrows(
                BestieJournal.JournalException.class,
                () -> restored.restoreBackup(
                        records.revision(), backup.digests().getFirst(), now, RetentionRules.defaults()));
        final var tombstone = knowledge.current().get(aItem);
        assertEquals(BestieKnowledgeService.State.FORGOTTEN, tombstone.state());
        assertEquals("", tombstone.body());
        assertTrue(tombstone.dependencies().isEmpty());
        final var cPublication = records.entries("canonical-publication").reversed().stream()
                .filter(records::available)
                .filter(e -> records.read(e, BestieKnowledgeService.Publication.class).documents().stream()
                        .anyMatch(d -> d.id().equals(cItem)))
                .findFirst()
                .orElseThrow();
        final var cParents = knowledge.provenance(Set.of(cItem), Set.of());
        assertEquals(Set.copyOf(cPublication.digests()), cParents);
        assertTrue(cParents.stream().noneMatch(records.exclusions()::contains));
        final var pin = knowledge.pin("pin-c", "usable-c", "project", "", destination, Set.of(cItem), 24000, now);
        assertEquals(
                Set.of(cItem),
                knowledge.usable(pin, destination, now).stream()
                        .map(BestieKnowledgeService.Document::id)
                        .collect(Collectors.toSet()));
        // A second forget must not bind a survivor to historical, already purged publications.
        knowledge.forget("forget-c", records.revision(), cItem);
        restart();
        assertEquals(
                BestieKnowledgeService.State.FORGOTTEN,
                knowledge.current().get(aItem).state());
    }

    private void isolate(final boolean purge) {
        final var a = register("a");
        final var b = register("b");
        final var bPolicy = sources.get(b).policy();
        final var aPolicy = sources.get(a).policy();
        final var directive = knowledge
                .remember(
                        "remember",
                        records.revision(),
                        new BestieKnowledgeService.HumanInstruction("owner", "Prefer focused tests.", "owner-global"),
                        policy,
                        destination,
                        now)
                .itemId();
        final var bItem = publish("Prefer neighboring cases.", bPolicy, Map.of(b + "/0", "digest"), "b-record");
        final var survivorPin = knowledge.pin(
                "survivor-pin", "survivor", "project", "", destination, Set.of(bItem, directive), 24000, now);
        // Exercise both explicit source dependencies with a legacy bare policy and uncited parent lineage.
        final var aItem = publish("Prefer deterministic cases.", policy, Map.of(a + "/0", "digest"), "a-record");
        final var child = publish("Prefer separate cases.", policy, Map.of(aItem, "version"), aItem + "@1");
        final var aPin = knowledge.pin("a-pin", "a-pin", "project", "", destination, Set.of(aItem, child), 24000, now);
        assertTrue(knowledge.permits(
                knowledge.current().get(child).policy(), destination, KnowledgePolicy.Use.REUSE, now));
        final Runnable revoke = () -> new BestieKnowledgeManagementService(
                        records,
                        knowledge,
                        sources,
                        () -> {},
                        new BestieOwnedSessionPurge(
                                records,
                                new ServiceAdmissionGate(
                                        temporary.resolve("journal"),
                                        new BestieJournal(temporary.resolve("journal")),
                                        mapper)))
                .revokeSource(
                        new BestieKnowledgeManagementService.OwnerIntent("revoke", "owner-revoke"),
                        records.revision(),
                        a,
                        purge);
        if (purge) {
            assertThrows(IllegalStateException.class, revoke::run);
            assertTrue(records.entries("knowledge-management-receipt").isEmpty());
        } else {
            revoke.run();
        }
        restart();
        if (!purge) {
            sources.eligibility("reenable", records.revision(), a, true, "2", policy);
            assertFalse(sources.get(a).eligible());
            assertEquals(
                    Set.of(bItem, directive),
                    knowledge.usable(aPin, destination, now).stream()
                            .map(BestieKnowledgeService.Document::id)
                            .collect(Collectors.toSet()));
        } else {
            assertFalse(knowledge.current().containsKey(aItem));
            assertFalse(knowledge.current().containsKey(child));
            assertThrows(RuntimeException.class, () -> knowledge.usable(aPin, destination, now));
            // Even a fresh registration-shaped record cannot undo the independent permanent fence.
            records.commit(
                    "replacement",
                    records.revision(),
                    "learning-source",
                    a,
                    new LearningSources.Registration(
                            a,
                            "root",
                            temporary.toString(),
                            "a",
                            "project",
                            LearningSources.Purpose.FOREGROUND,
                            "2",
                            aPolicy,
                            true,
                            false,
                            new LearningSources.Exposure(List.of(), List.of(), "a", "turn", true),
                            Map.of()));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> sources.eligibility("reenable", records.revision(), a, true, "3", policy));
            assertFalse(sources.get(a).eligible());
        }
        assertFalse(knowledge.permits(aPolicy, destination, KnowledgePolicy.Use.REUSE, now));
        assertTrue(knowledge.permits(bPolicy, destination, KnowledgePolicy.Use.REUSE, now));
        assertEquals(
                Set.of(bItem, directive),
                knowledge.usable(survivorPin, destination, now).stream()
                        .map(BestieKnowledgeService.Document::id)
                        .collect(Collectors.toSet()));
        assertTrue(knowledge.current().get(directive).humanProtected());
        assertThrows(
                IllegalArgumentException.class,
                () -> publish("Prefer fresh A cases.", aPolicy, Map.of(), "new-a-record"));
        assertEquals(
                BestieKnowledgeService.Outcome.SAVED,
                knowledge
                        .remember(
                                "new-remember",
                                records.revision(),
                                new BestieKnowledgeService.HumanInstruction(
                                        "owner-new", "Prefer concise summaries.", "owner-global"),
                                policy,
                                destination,
                                now)
                        .outcome());
    }

    @Test
    void missingLegacySourceMetadataAndUnknownUniqueBindingsFailClosed() {
        final var a = register("legacy");
        final var legacy = new BestieKnowledgeService.Document(
                KnowledgeCatalog.claimDigest("legacy-item"),
                BestieKnowledgeService.Kind.MEMORY,
                "Prefer legacy cases.",
                "project",
                "Tests",
                policy,
                BestieKnowledgeService.Qualification.UNVERIFIED,
                false,
                BestieKnowledgeService.State.ACTIVE,
                List.of(),
                Map.of(a + "/0", "digest"),
                "legacy");
        KnowledgePublicationTestSupport.publish(
                records,
                "legacy-publication",
                "legacy",
                new BestieKnowledgeService.Publication("legacy", List.of(legacy)),
                Set.of());
        final var pin = new BestieKnowledgeService.Pin(
                "legacy-pin", records.revision(), destination, "project", List.of(legacy));
        records.commit("legacy-pin", records.revision(), "knowledge-pin", pin.id(), pin);
        final var registration = records.entries("learning-source").getFirst();
        records.purge("missing-metadata", records.revision(), Set.copyOf(registration.digests()));
        assertTrue(knowledge.usable(pin, destination, now).isEmpty());
        final var unknown = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                LearningSources.SOURCE_BINDING_PREFIX + "unknown", "1", List.of(destination), true, true, 100000)));
        assertFalse(knowledge.permits(unknown, destination, KnowledgePolicy.Use.REUSE, now));
    }

    private String register(final String session) {
        return sources.registerRealSession(
                "register-" + session,
                records.revision(),
                new LearningSources.Setup("root", "1", policy, true, false),
                temporary.toAbsolutePath().normalize(),
                session,
                "project",
                LearningSources.Purpose.FOREGROUND,
                new LearningSources.Exposure(List.of(), List.of(), session, "turn", true));
    }

    @Test
    void unrelatedUniqueBindingCannotLaunderLegacyParent() {
        final var a = register("legacy-a");
        final var b = register("current-b");
        final var parent = new BestieKnowledgeService.Document(
                KnowledgeCatalog.claimDigest("legacy-parent"),
                BestieKnowledgeService.Kind.MEMORY,
                "Prefer legacy cases.",
                "project",
                "Tests",
                policy,
                BestieKnowledgeService.Qualification.UNVERIFIED,
                false,
                BestieKnowledgeService.State.ACTIVE,
                List.of(),
                Map.of(),
                "legacy-without-lineage");
        KnowledgePublicationTestSupport.publish(
                records,
                "legacy-parent",
                "parent",
                new BestieKnowledgeService.Publication("parent", List.of(parent)),
                Set.of());
        final var child = publish(
                "Prefer combined cases.", sources.get(b).policy(), Map.of(parent.id(), "version"), "child-record");
        final var pin =
                knowledge.pin("combined-pin", "combined-pin", "project", "", destination, Set.of(child), 24000, now);
        sources.revoke("revoke-legacy-a", records.revision(), a);
        assertTrue(
                knowledge.usable(pin, destination, now).isEmpty(),
                "A B binding cannot identify an unknown legacy parent");
        // Simulate preexisting content lacking journal dependency edges as well as source identity.
        final var retained = knowledge.current().get(child);
        KnowledgePublicationTestSupport.publish(
                records,
                "legacy-child-copy",
                "legacy-child-copy",
                new BestieKnowledgeService.Publication("legacy-child-copy", List.of(retained)),
                Set.of());
        final var legacyPin = new BestieKnowledgeService.Pin(
                "legacy-unlinked", records.revision(), destination, "project", List.of(retained));
        records.commit("legacy-pin-copy", records.revision(), "knowledge-pin", legacyPin.id(), legacyPin);
        final var parentEntry = records.entries("canonical-publication").getFirst();
        records.purge("purge-legacy-parent", records.revision(), Set.copyOf(parentEntry.digests()));
        assertThrows(RuntimeException.class, () -> knowledge.usable(pin, destination, now));
        assertTrue(
                knowledge.usable(legacyPin, destination, now).isEmpty(),
                "Missing parent metadata cannot widen disclosure");
    }

    private String publish(
            final String body,
            final KnowledgePolicy inputPolicy,
            final Map<String, String> dependencies,
            final String root) {
        final var evidence = new EvidenceRubric.Evidence(
                "observation-" + body,
                KnowledgeCatalog.claimDigest(body),
                "project",
                List.of(root),
                EvidenceRubric.Kind.USER_STATEMENT,
                EvidenceRubric.Polarity.SUPPORTS,
                0,
                inputPolicy);
        final var publication = knowledge.publish(
                KnowledgeRecords.transaction(),
                records.revision(),
                "assessment-" + body,
                List.of(new BestieKnowledgeService.Candidate(
                        BestieKnowledgeService.Kind.MEMORY,
                        body,
                        "project",
                        "Tests",
                        inputPolicy,
                        List.of(evidence),
                        dependencies,
                        EvidenceRubric.Risk.LOW,
                        false)),
                BestieKnowledgeService.Mode.REVIEW,
                destination,
                now);
        final var id = publication.documents().getFirst().id();
        knowledge.review(KnowledgeRecords.transaction(), records.revision(), id, true, destination, now);
        return id;
    }
}
