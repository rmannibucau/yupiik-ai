/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BestieProposalContextFreshnessTest {
    @TempDir
    Path temporary;

    private ArtifactTestSupport support;
    private JsonMapper mapper;
    private KnowledgeRecords records;
    private BestieKnowledgeService knowledge;
    private LearningSources sources;
    private final Instant now = Instant.ofEpochMilli(10000);
    private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("provider", "account");
    private final KnowledgePolicy policy = new KnowledgePolicy(
            List.of(new KnowledgePolicy.Binding("disclosure", "1", List.of(destination), true, true, 100000)));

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

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void observedSourceEditFencesPendingApprovalAndNewPins(final boolean removed, final boolean restartBeforeReview)
            throws Exception {
        final var source = register("session");
        write("session", "Prefer focused checks.");
        final var original = dependencies(source);
        final var proposal = propose("Prefer focused regression checks.", original);
        final var active = propose("Read neighboring regression checks.", original);
        review(active, true);
        assertEquals(
                BestieKnowledgeService.State.PROPOSED,
                knowledge.current().get(proposal).state());
        final var admitted = knowledge.pin("before", "before", "project", "", destination, Set.of(active), 24000, now);

        write("session", removed ? null : "Prefer broader checks instead.");
        final var observed = dependencies(source);
        assertNotEquals(original, observed);
        knowledge.invalidateContext(source, observed);
        if (restartBeforeReview) {
            restart();
        }
        assertStaleAndUnavailable(proposal, active, "after-observation");
        // Existing admitted snapshots are intentionally not rewritten by context invalidation.
        assertEquals(
                List.of(active),
                knowledge.usable(knowledge.loadPin(admitted.id()), destination, now).stream()
                        .map(BestieKnowledgeService.Document::id)
                        .toList());
        restart();
        assertStaleAndUnavailable(proposal, active, "after-restart");
    }

    private void assertStaleAndUnavailable(final String proposal, final String active, final String pinId) {
        for (final var id : List.of(proposal, active)) {
            assertEquals(
                    BestieKnowledgeService.State.CONTEXT_STALE,
                    knowledge.current().get(id).state());
            assertEquals("context-stale", knowledge.current().get(id).reason());
        }
        final var revision = records.revision();
        final var denied = assertThrows(IllegalArgumentException.class, () -> review(proposal, true));
        assertEquals("Not a pending proposal", denied.getMessage());
        assertEquals(revision, records.revision());
        assertTrue(knowledge
                .pin(pinId, pinId, "project", "", destination, Set.of(), 24000, now)
                .documents()
                .isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> knowledge.pin(
                        pinId + "-required",
                        pinId + "-required",
                        "project",
                        "",
                        destination,
                        Set.of(proposal),
                        24000,
                        now));
    }

    @Test
    void exactAndUnrelatedDependenciesRemainReviewableWithoutTouchingTombstonesOrHumanDirectives() throws Exception {
        final var source = register("session");
        final var unrelatedSource = register("other-session");
        write("session", "Prefer focused checks.");
        write("other-session", "Read local fixtures.");
        final var exact = dependencies(source);
        final var unchanged = propose("Prefer exact context checks.", exact);
        final var unrelated = propose("Read unrelated fixtures.", dependencies(unrelatedSource));
        final var rejected = propose("Compare rejected checks.", exact);
        final var forgotten = propose("Inspect forgotten checks.", exact);
        final var human = knowledge
                .remember(
                        "remember",
                        records.revision(),
                        new BestieKnowledgeService.HumanInstruction("owner", "Prefer concise summaries.", "project"),
                        policy,
                        destination,
                        now)
                .itemId();
        review(rejected, false);
        knowledge.forget("forget", records.revision(), forgotten);
        final var before = knowledge.current();
        knowledge.invalidateContext(source, exact);
        // Matching the source prefix without the '/' boundary must not invalidate anything.
        knowledge.invalidateContext(source.substring(0, source.length() - 1), Map.of());
        assertEquals(before, knowledge.current());

        write("session", "Prefer edited checks.");
        knowledge.invalidateContext(source, dependencies(source));
        restart();
        for (final var id : List.of(unrelated, rejected, forgotten, human)) {
            assertEquals(before.get(id), knowledge.current().get(id));
        }
        assertEquals(
                BestieKnowledgeService.State.CONTEXT_STALE,
                knowledge.current().get(unchanged).state());
        review(unrelated, true);
        assertEquals(
                BestieKnowledgeService.State.ACTIVE,
                knowledge.current().get(unrelated).state());
        final var pin =
                knowledge.pin("control", "control", "project", "", destination, Set.of(unrelated, human), 24000, now);
        assertEquals(
                Set.of(unrelated, human),
                pin.documents().stream()
                        .map(BestieKnowledgeService.Document::id)
                        .collect(toSet()));
    }

    @Test
    void unchangedExactContextProposalCanStillBeAcceptedAfterRestart() throws Exception {
        final var source = register("session");
        write("session", "Prefer focused checks.");
        final var exact = dependencies(source);
        final var proposal = propose("Prefer focused regression checks.", exact);
        final var before = knowledge.current().get(proposal);
        final var revision = records.revision();
        knowledge.invalidateContext(source, dependencies(source));
        assertEquals(revision, records.revision());
        restart();
        assertEquals(before, knowledge.current().get(proposal));
        review(proposal, true);
        assertEquals(
                List.of(proposal),
                knowledge
                        .pin("exact", "exact", "project", "", destination, Set.of(proposal), 24000, now)
                        .documents()
                        .stream()
                        .map(BestieKnowledgeService.Document::id)
                        .toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"destination", "retention", "revocation", "eligibility"})
    void unchangedContextDoesNotBypassDisclosureGates(final String gate) throws Exception {
        final var source = register("session");
        write("session", "Prefer focused checks.");
        final var proposal = propose("Prefer focused regression checks.", dependencies(source));
        knowledge.invalidateContext(source, dependencies(source));
        if ("revocation".equals(gate)) {
            sources.revoke("revoke", records.revision(), source);
        } else if ("eligibility".equals(gate)) {
            sources.eligibility("ineligible", records.revision(), source, false, "2", policy);
        }
        restart();
        final var reviewDestination =
                "destination".equals(gate) ? new KnowledgePolicy.Destination("provider", "other-account") : destination;
        final var reviewTime = "retention".equals(gate) ? Instant.ofEpochMilli(100001) : now;
        final var revision = records.revision();
        final var denied = assertThrows(
                IllegalArgumentException.class,
                () -> knowledge.review(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        proposal,
                        true,
                        reviewDestination,
                        reviewTime));
        assertEquals("Review destination denied", denied.getMessage());
        assertEquals(revision, records.revision());
        assertEquals(
                BestieKnowledgeService.State.PROPOSED,
                knowledge.current().get(proposal).state());
        assertTrue(knowledge
                .pin("denied", "denied", "project", "", reviewDestination, Set.of(), 24000, reviewTime)
                .documents()
                .isEmpty());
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

    private void write(final String session, final String text) throws Exception {
        final var path = temporary.resolve(session + ".jsonl");
        Files.writeString(
                path, text == null ? "" : mapper.toString(SessionEntry.of(0, "user", text, null, null)) + "\n");
        Files.setLastModifiedTime(path, FileTime.from(now.minusSeconds(1)));
    }

    private Map<String, String> dependencies(final String source) {
        final var snapshot = sources.currentSnapshot(source, now, Duration.ZERO);
        return snapshot.records().stream()
                .collect(toMap(record -> source + "/" + record.order(), LearningSources.Record::digest));
    }

    private String propose(final String body, final Map<String, String> dependencies) {
        final var evidence = new EvidenceRubric.Evidence(
                "observation-" + body,
                KnowledgeCatalog.claimDigest(body),
                "project",
                List.of("root-" + body),
                EvidenceRubric.Kind.USER_STATEMENT,
                EvidenceRubric.Polarity.SUPPORTS,
                0,
                policy);
        final var publication = knowledge.publish(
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
        return publication.documents().getFirst().id();
    }

    private void review(final String id, final boolean accept) {
        knowledge.review(KnowledgeRecords.transaction(), records.revision(), id, accept, destination, now);
    }
}
