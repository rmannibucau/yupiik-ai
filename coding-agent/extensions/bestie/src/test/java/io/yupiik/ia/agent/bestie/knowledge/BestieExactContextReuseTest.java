/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.learning.EvidenceRubric;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieExactContextReuseTest {
    @TempDir
    private Path root;

    private ArtifactTestSupport support;
    private KnowledgeRecords records;
    private BestieKnowledgeService knowledge;
    private LearningSources sources;
    private String source;
    private Map<String, String> dependencies;
    private final Instant now = Instant.ofEpochMilli(10000);
    private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("provider", "account");
    private final KnowledgePolicy policy = new KnowledgePolicy(
            List.of(new KnowledgePolicy.Binding("disclosure", "1", List.of(destination), true, true, 100000)));

    @BeforeEach
    void setup() {
        support = new ArtifactTestSupport(root.resolve("fixture"));
        restart();
        source = sources.registerRealSession(
                "register",
                records.revision(),
                new LearningSources.Setup("root", "1", policy, true, false),
                root.toAbsolutePath().normalize(),
                "session",
                "project",
                LearningSources.Purpose.FOREGROUND,
                new LearningSources.Exposure(List.of(), List.of(), "session", "turn", true));
        dependencies = Map.of(source + "/1", "exact-context");
    }

    private void restart() {
        records = new KnowledgeRecords(new BestieJournal(root.resolve("journal")), support.mapper());
        knowledge = new BestieKnowledgeService(records);
        sources = new LearningSources(records, support.mapper());
    }

    @AfterEach
    void close() {
        support.close();
    }

    @Test
    void restorationIsDurableIdempotentAndRetainsItsPositiveDecisionAsPurgeParent() {
        final var original = publish(BestieKnowledgeService.Mode.AUTOMATIC);
        assertEquals(BestieKnowledgeService.State.ACTIVE, original.state());
        final var originalParents =
                records.entries("canonical-publication").getLast().digests();
        knowledge.invalidateContext(source, Map.of());
        restart();
        reuse(BestieKnowledgeService.Mode.AUTOMATIC, destination, now, dependencies);
        final var restored = knowledge.current().get(original.id());
        assertEquals(original.qualification(), restored.qualification());
        assertEquals(original.body(), restored.body());
        assertEquals(original.policy(), restored.policy());
        assertEquals(original.dependencies(), restored.dependencies());
        assertEquals(BestieKnowledgeService.State.ACTIVE, restored.state());
        assertEquals(List.of(restored), knowledge.publication("reuse-positive").documents());
        final var revision = records.revision();
        restart();
        reuse(BestieKnowledgeService.Mode.AUTOMATIC, destination, now, dependencies);
        assertEquals(revision, records.revision());
        assertEquals(
                List.of(restored),
                knowledge
                        .pin("restored", "restored", "project", "", destination, Set.of(original.id()), 24000, now)
                        .documents());
        records.purge("purge-original", records.revision(), Set.copyOf(originalParents));
        restart();
        assertFalse(knowledge.current().containsKey(original.id()), "Purging original support must fence its reuse");
    }

    @ParameterizedTest
    @ValueSource(strings = {"destination", "retention", "revocation", "eligibility", "off", "dependencies"})
    void currentAuthorityAndExactDependenciesAreMandatory(final String gate) {
        final var original = publish(BestieKnowledgeService.Mode.AUTOMATIC);
        knowledge.invalidateContext(source, Map.of());
        if ("revocation".equals(gate)) {
            sources.revoke("revoke", records.revision(), source);
        } else if ("eligibility".equals(gate)) {
            sources.eligibility("ineligible", records.revision(), source, false, "2", policy);
        }
        restart();
        final var revision = records.revision();
        if ("dependencies".equals(gate)) {
            reuse(BestieKnowledgeService.Mode.AUTOMATIC, destination, now, Map.of(source + "/1", "other-context"));
        } else {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> reuse(
                            "off".equals(gate)
                                    ? BestieKnowledgeService.Mode.OFF
                                    : BestieKnowledgeService.Mode.AUTOMATIC,
                            "destination".equals(gate)
                                    ? new KnowledgePolicy.Destination("provider", "other")
                                    : destination,
                            "retention".equals(gate) ? Instant.ofEpochMilli(100001) : now,
                            dependencies));
        }
        assertEquals(revision, records.revision());
        assertEquals(
                BestieKnowledgeService.State.CONTEXT_STALE,
                knowledge.current().get(original.id()).state());
        assertNull(knowledge.publication("reuse-positive"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"proposal", "review-mode", "rejected", "forgotten", "purged"})
    void reuseCannotPromotePendingOrDiscardExclusions(final String gate) {
        final var original = publish(
                "review-mode".equals(gate)
                        ? BestieKnowledgeService.Mode.AUTOMATIC
                        : BestieKnowledgeService.Mode.REVIEW);
        if ("rejected".equals(gate)) {
            knowledge.review("reject", records.revision(), original.id(), false, destination, now);
        } else if ("forgotten".equals(gate)) {
            knowledge.forget("forget", records.revision(), original.id());
        }
        knowledge.invalidateContext(source, Map.of());
        if ("purged".equals(gate)) {
            final var digests = Set.copyOf(
                    records.entries("canonical-publication").getFirst().digests());
            records.purge("purge", records.revision(), digests);
        }
        restart();
        final var before = knowledge.current();
        reuse(
                "review-mode".equals(gate) ? BestieKnowledgeService.Mode.REVIEW : BestieKnowledgeService.Mode.AUTOMATIC,
                destination,
                now,
                dependencies);
        if ("proposal".equals(gate) || "review-mode".equals(gate)) {
            assertEquals(
                    BestieKnowledgeService.State.PROPOSED,
                    knowledge.current().get(original.id()).state());
        } else {
            assertEquals(before, knowledge.current());
            assertNull(knowledge.publication("reuse-positive"));
        }
    }

    private BestieKnowledgeService.Document publish(final BestieKnowledgeService.Mode mode) {
        final var body = "Prefer focused regression checks.";
        final var evidence = new EvidenceRubric.Evidence(
                "observation",
                KnowledgeCatalog.claimDigest(body),
                "project",
                List.of("independent-source"),
                EvidenceRubric.Kind.USER_STATEMENT,
                EvidenceRubric.Polarity.SUPPORTS,
                0,
                policy);
        return knowledge
                .publish(
                        "positive",
                        records.revision(),
                        "positive",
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
                        mode,
                        destination,
                        now)
                .documents()
                .getFirst();
    }

    private void reuse(
            final BestieKnowledgeService.Mode mode,
            final KnowledgePolicy.Destination target,
            final Instant instant,
            final Map<String, String> context) {
        knowledge.reusePublication(
                KnowledgeRecords.transaction(), records.revision(), "positive", context, mode, target, instant);
    }
}
