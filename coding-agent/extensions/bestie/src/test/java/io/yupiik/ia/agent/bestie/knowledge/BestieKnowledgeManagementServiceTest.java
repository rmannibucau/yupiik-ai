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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieKnowledgeManagementServiceTest {
    @TempDir
    Path temporary;

    private ArtifactTestSupport support;
    private JsonMapper mapper;
    private KnowledgeRecords records;
    private BestieKnowledgeService knowledge;
    private LearningSources sources;
    private BestieKnowledgeManagementService management;
    private final Instant now = Instant.ofEpochMilli(100);
    private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("provider", "account");
    private final KnowledgePolicy policy = new KnowledgePolicy(
            List.of(new KnowledgePolicy.Binding("source-policy", "1", List.of(destination), true, true, 100000)));

    @BeforeEach
    void setup() throws Exception {
        support = new ArtifactTestSupport(temporary.resolve("codec-runtime"));
        mapper = support.mapper();
        restart();
    }

    private void restart() {
        records = new KnowledgeRecords(new BestieJournal(temporary.resolve("journal")), mapper);
        knowledge = new BestieKnowledgeService(records);
        sources = new LearningSources(records, mapper);
        management = new BestieKnowledgeManagementService(
                records,
                knowledge,
                sources,
                () -> {},
                new BestieOwnedSessionPurge(
                        records,
                        new ServiceAdmissionGate(
                                temporary.resolve("journal"),
                                new BestieJournal(temporary.resolve("journal")),
                                mapper)));
    }

    @AfterEach
    void close() {
        support.close();
    }

    @Test
    void markdownImportHasStableReceiptAcrossRestartAndRejectsStaleOrChangedRequests() {
        final var selected = selected("Prefer focused tests.");
        final var owner = owner("import");
        final var receipt = management.importMarkdown(owner, records.revision(), selected, policy, destination, now);
        final var revision = records.revision();
        restart();
        assertEquals(receipt, management.importMarkdown(owner, 0, selected, policy, destination, now.plusSeconds(1)));
        assertEquals(revision, records.revision());
        assertEquals(
                BestieKnowledgeService.Qualification.UNVERIFIED,
                knowledge.current().get(receipt.targetId()).qualification());
        assertThrows(
                IllegalArgumentException.class,
                () -> management.importMarkdown(
                        owner, revision, selected("Prefer another test."), policy, destination, now));
        assertThrows(
                BestieJournal.JournalException.class,
                () -> management.importMarkdown(
                        owner("stale"), 0, selected("Prefer another test."), policy, destination, now));
        assertEquals(1, knowledge.current().size());
    }

    @Test
    void missingOwnerAndHistoricalUncertaintyFailWithoutReadingOrChangingSources() throws Exception {
        final var root = Files.createDirectory(temporary.resolve("sources"));
        final var source = root.resolve("session.jsonl");
        Files.writeString(source, "ordinary YCA data left untouched\n");
        final var original = Files.readAllBytes(source);
        assertThrows(
                NullPointerException.class,
                () -> management.importMarkdown(null, 0, selected("Prefer focused tests."), policy, destination, now));
        assertThrows(
                IllegalArgumentException.class,
                () -> management.importHistorical(
                        owner("history"),
                        0,
                        new LearningSources.Setup("root", "1", policy, true, false),
                        root,
                        "session",
                        "project"));
        assertEquals(0, records.revision());
        final var receipt = management.importHistorical(
                owner("history"),
                0,
                new LearningSources.Setup("root", "1", policy, true, true),
                root,
                "session",
                "project");
        restart();
        assertTrue(sources.get(receipt.targetId()).historical());
        assertArrayEquals(original, Files.readAllBytes(source));
        assertEquals(0, records.entries("learner-response").size());
    }

    @Test
    void reviewIsReplayableAndCannotGrantDisclosureOrVerification() {
        final var item = propose("Prefer focused tests.", List.of("source-record"), Map.of());
        final var other = new KnowledgePolicy.Destination("provider", "other-account");
        assertThrows(
                IllegalArgumentException.class,
                () -> management.review(owner("denied"), records.revision(), item, true, other, now));
        assertEquals(
                BestieKnowledgeService.State.PROPOSED,
                knowledge.current().get(item).state());
        final var receipt = management.review(owner("accept"), records.revision(), item, true, destination, now);
        restart();
        assertEquals(receipt, management.review(owner("accept"), 0, item, true, destination, now.plusSeconds(1)));
        assertEquals(
                BestieKnowledgeService.Qualification.UNVERIFIED,
                knowledge.current().get(item).qualification());
        assertFalse(knowledge.permits(policy, other, KnowledgePolicy.Use.REUSE, now));
    }

    @Test
    void lostAcknowledgmentAfterMutationCompletesWithoutReplayingReview() {
        final var item = propose("Prefer focused tests.", List.of("source-record"), Map.of());
        final var owner = owner("lost");
        final var id = KnowledgeCatalog.claimDigest(owner.requestId());
        records.commit(
                KnowledgeCatalog.claimDigest("intent:" + id),
                records.revision(),
                "knowledge-management-intent",
                id,
                new BestieKnowledgeManagementService.Intent(
                        "review",
                        item,
                        records.fingerprint(List.of(item, true, destination)),
                        KnowledgeCatalog.claimDigest(owner.authenticatedAction())));
        knowledge.review(
                KnowledgeCatalog.claimDigest("manage:" + owner.requestId()),
                records.revision(),
                item,
                true,
                destination,
                now);
        restart();
        final var receipt = management.review(owner, 0, item, true, destination, now);
        assertEquals(item, receipt.targetId());
        assertEquals(
                BestieKnowledgeService.State.ACTIVE,
                knowledge.current().get(item).state());
        assertEquals(2, records.entries("canonical-publication").size());
    }

    @Test
    void sourceRevocationSurvivesEligibilityEditsAndBlocksPinsReviewAndPublication() throws Exception {
        final var source = registerSource();
        final var sourcePolicy = sources.get(source).policy();
        final var item = propose("Prefer focused tests.", List.of("source-record"), Map.of(source + "/0", "digest"));
        knowledge.review("accept", records.revision(), item, true, destination, now);
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var receipt = management.revokeSource(owner("revoke"), records.revision(), source, false);
        restart();
        assertEquals(receipt, management.revokeSource(owner("revoke"), 0, source, false));
        sources.eligibility("reenable", records.revision(), source, true, "2", policy);
        assertFalse(sources.get(source).eligible());
        assertThrows(IllegalArgumentException.class, () -> sources.currentSnapshot(source, now, Duration.ZERO));
        assertTrue(sources.discover(now, Duration.ZERO).snapshots().isEmpty());
        assertTrue(knowledge.usable(pin, destination, now).isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> propose("Prefer other tests.", List.of("record2"), Map.of(), sourcePolicy));
        assertEquals(0, records.entries("learner-response").size());
    }

    @Test
    void explicitPurgeDeletesTransitiveCopiesAndPinsButNotNonContentReceiptsOrSourceFiles() throws Exception {
        final var source = registerSource();
        final var sourcePolicy = sources.get(source).policy();
        final var original = Files.readAllBytes(temporary.resolve("sources/session.jsonl"));
        final var item = propose("Prefer focused tests.", List.of("record"), Map.of(source + "/0", "digest"));
        knowledge.review("accept", records.revision(), item, true, destination, now);
        final var child = propose("Prefer neighboring tests.", List.of(item + "@1"), Map.of(item, "version"));
        final var pin = knowledge.pin("pin", "pin", "project", "", destination, Set.of(), 24000, now);
        final var completionReceipts =
                records.entries("knowledge-management-receipt").size();
        assertThrows(
                BestieOwnedSessionPurge.Pending.class,
                () -> management.revokeSource(owner("purge"), records.revision(), source, true));
        restart();
        assertFalse(knowledge.current().containsKey(item));
        assertFalse(knowledge.current().containsKey(child));
        assertThrows(RuntimeException.class, () -> knowledge.usable(pin, destination, now));
        assertFalse(knowledge.permits(sourcePolicy, destination, KnowledgePolicy.Use.REUSE, now));
        assertTrue(knowledge.permits(policy, destination, KnowledgePolicy.Use.REUSE, now));
        final var pendingRevision = records.revision();
        assertThrows(IllegalArgumentException.class, () -> management.revokeSource(owner("purge"), 0, source, true));
        assertEquals(pendingRevision, records.revision());
        assertThrows(
                BestieOwnedSessionPurge.Pending.class,
                () -> management.revokeSource(owner("purge"), pendingRevision, source, true));
        assertEquals(pendingRevision, records.revision());
        assertEquals(
                completionReceipts,
                records.entries("knowledge-management-receipt").size());
        assertArrayEquals(original, Files.readAllBytes(temporary.resolve("sources/session.jsonl")));
    }

    @Test
    void forgetHasBodyFreeTombstonesAndFencesDerivedContentAcrossRestart() {
        final var item = propose("Prefer focused tests.", List.of("record"), Map.of());
        knowledge.review("accept", records.revision(), item, true, destination, now);
        final var child = propose("Prefer neighboring tests.", List.of(item + "@1"), Map.of(item, "version"));
        final var receipt = management.forget(owner("forget"), records.revision(), item);
        restart();
        assertEquals(receipt, management.forget(owner("forget"), 0, item));
        assertEquals(
                BestieKnowledgeService.State.FORGOTTEN,
                knowledge.current().get(item).state());
        assertEquals("", knowledge.current().get(item).body());
        assertEquals("", knowledge.current().get(child).body());
        final var retry = propose("Prefer a different phrasing.", List.of("record"), Map.of());
        assertFalse(knowledge.current().containsKey(retry));
    }

    private String registerSource() throws Exception {
        final var root = Files.createDirectory(temporary.resolve("sources"));
        Files.writeString(root.resolve("session.jsonl"), "original source data\n");
        return management
                .importHistorical(
                        owner("register"),
                        records.revision(),
                        new LearningSources.Setup("root", "1", policy, true, true),
                        root,
                        "session",
                        "project")
                .targetId();
    }

    @Test
    void sourcePurgeDoesNotEraseAnIndependentDirectiveOrAnotherSourceSharingItsNamedPolicy() throws Exception {
        final var sourceA = registerSource();
        final var rootB = Files.createDirectory(temporary.resolve("source-b"));
        final var sourceB = sources.registerRealSession(
                "source-b",
                records.revision(),
                new LearningSources.Setup("root-b", "1", policy, true, false),
                rootB,
                "session-b",
                "project",
                LearningSources.Purpose.FOREGROUND,
                new LearningSources.Exposure(List.of(), List.of(), "session-b", "turn", false));
        final var policyA = sources.get(sourceA).policy();
        final var policyB = sources.get(sourceB).policy();
        final var directive = knowledge.remember(
                "independent",
                records.revision(),
                new BestieKnowledgeService.HumanInstruction("owner", "Prefer isolated tests.", "project"),
                policy,
                destination,
                now);
        final var importedB = knowledge.importMarkdown(
                "import-b", records.revision(), selected("Use separate fixtures."), policyB, destination, now);
        final var pinB = knowledge.pin(
                "pin-b",
                "pin-b",
                "project",
                "",
                destination,
                Set.of(importedB.itemId(), directive.itemId()),
                24000,
                now);
        final var importedA = knowledge.importMarkdown(
                "import-a", records.revision(), selected("Read neighboring tests."), policyA, destination, now);
        final var pinA =
                knowledge.pin("pin-a", "pin-a", "project", "", destination, Set.of(importedA.itemId()), 24000, now);
        assertThrows(
                BestieOwnedSessionPurge.Pending.class,
                () -> management.revokeSource(owner("revoke-a"), records.revision(), sourceA, true));
        restart();
        assertFalse(knowledge.current().containsKey(importedA.itemId()));
        assertTrue(knowledge.current().containsKey(importedB.itemId()));
        assertTrue(knowledge.current().get(directive.itemId()).humanProtected());
        assertTrue(knowledge.usable(pinB, destination, now).stream().anyMatch(d -> d.id().equals(importedB.itemId())));
        assertThrows(RuntimeException.class, () -> knowledge.usable(pinA, destination, now));
        assertFalse(knowledge.permits(policyA, destination, KnowledgePolicy.Use.REUSE, now));
        assertTrue(knowledge.permits(policyB, destination, KnowledgePolicy.Use.REUSE, now));
        assertTrue(knowledge.permits(policy, destination, KnowledgePolicy.Use.REUSE, now));
        assertTrue(sources.get(sourceB).eligible());
        assertEquals("original source data\n", Files.readString(temporary.resolve("sources/session.jsonl")));
    }

    private String propose(final String body, final List<String> roots, final Map<String, String> dependencies) {
        return propose(body, roots, dependencies, policy);
    }

    private String propose(
            final String body,
            final List<String> roots,
            final Map<String, String> dependencies,
            final KnowledgePolicy policy) {
        final var evidence = new EvidenceRubric.Evidence(
                "observation-" + body,
                KnowledgeCatalog.claimDigest(body),
                "project",
                roots,
                EvidenceRubric.Kind.USER_STATEMENT,
                EvidenceRubric.Polarity.SUPPORTS,
                0,
                policy);
        knowledge.publish(
                KnowledgeRecords.transaction(),
                records.revision(),
                "assessment-" + body,
                List.of(new BestieKnowledgeService.Candidate(
                        BestieKnowledgeService.Kind.MEMORY,
                        body,
                        "project",
                        "Tests",
                        policy,
                        List.of(evidence),
                        dependencies,
                        EvidenceRubric.Risk.LOW,
                        false)),
                BestieKnowledgeService.Mode.REVIEW,
                destination,
                now);
        return BestieKnowledgeService.identity(BestieKnowledgeService.Kind.MEMORY, "project", body);
    }

    private BestieKnowledgeService.TrustedImport selected(final String body) {
        return new BestieKnowledgeService.TrustedImport(
                "owner-action", "selected-reference", BestieKnowledgeService.Kind.MEMORY, "project", body, "Tests");
    }

    private BestieKnowledgeManagementService.OwnerIntent owner(final String id) {
        return new BestieKnowledgeManagementService.OwnerIntent(id, "owner-action");
    }
}
