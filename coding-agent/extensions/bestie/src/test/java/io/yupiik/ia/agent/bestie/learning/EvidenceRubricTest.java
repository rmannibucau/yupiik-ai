/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvidenceRubricTest {
    private final EvidenceRubric rubric = new EvidenceRubric();
    private final KnowledgePolicy policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
            "p", "1", List.of(new KnowledgePolicy.Destination("provider", "account/endpoint")), true, true, 1000)));
    private final Instant now = Instant.ofEpochMilli(100);

    @Test
    void repeatedReceiptsAndTransitiveProvenanceOverlapAreOneObservationGroup() {
        final var a = evidence(
                "a", List.of("root-a"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS);
        final var b = evidence(
                "b", List.of("root-b"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS);
        final var bridge = evidence(
                "bridge",
                List.of("root-a", "root-b"),
                EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                EvidenceRubric.Polarity.SUPPORTS);
        for (final var ordered : List.of(List.of(a, b, bridge), List.of(bridge, a, b), List.of(a, bridge, b))) {
            final var result = rubric.assess(EvidenceRubric.Risk.LOW, ordered, now);
            assertEquals(1, result.independentSupport());
            assertEquals(EvidenceRubric.Decision.SUPPORTED, result.decision());
        }
    }

    @Test
    void sourceCountsAreNotAVoteThresholdAndElevatedRiskAlwaysNeedsReview() {
        final var events = List.of(
                evidence("a", List.of("a"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS),
                evidence("b", List.of("b"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS),
                evidence(
                        "c", List.of("c"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS));
        assertEquals(
                EvidenceRubric.Decision.SUPPORTED,
                rubric.assess(EvidenceRubric.Risk.LOW, events.subList(0, 1), now)
                        .decision());
        assertEquals(
                EvidenceRubric.Decision.REVIEW,
                rubric.assess(EvidenceRubric.Risk.ELEVATED, events.subList(0, 2), now)
                        .decision());
        assertEquals(
                EvidenceRubric.Decision.REVIEW,
                rubric.assess(EvidenceRubric.Risk.ELEVATED, events, now).decision());
        assertEquals(
                EvidenceRubric.Decision.REVIEW,
                rubric.assess(EvidenceRubric.Risk.SENSITIVE, events, now).decision());
    }

    @Test
    void modelVotesAndUserAssertionsDoNotBecomeVerifiedSupport() {
        final var events = new ArrayList<EvidenceRubric.Evidence>();
        for (int i = 0; i < 100; i++) {
            events.add(evidence(
                    "m" + i, List.of("m" + i), EvidenceRubric.Kind.MODEL_CLAIM, EvidenceRubric.Polarity.SUPPORTS));
        }
        assertEquals(
                EvidenceRubric.Decision.INSUFFICIENT,
                rubric.assess(EvidenceRubric.Risk.LOW, events, now).decision());
        events.add(
                evidence("user", List.of("u"), EvidenceRubric.Kind.USER_STATEMENT, EvidenceRubric.Polarity.SUPPORTS));
        assertEquals(0, rubric.assess(EvidenceRubric.Risk.LOW, events, now).independentSupport());
        assertEquals(
                EvidenceRubric.Decision.UNVERIFIED,
                rubric.assess(EvidenceRubric.Risk.LOW, events, now).decision());
    }

    @Test
    void trustedContradictionsForceReviewRegardlessOfPositiveVoteCount() {
        final var events = List.of(
                evidence("a", List.of("a"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS),
                evidence("b", List.of("b"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS),
                evidence(
                        "denial",
                        List.of("d"),
                        EvidenceRubric.Kind.USER_STATEMENT,
                        EvidenceRubric.Polarity.CONTRADICTS));
        final var result = rubric.assess(EvidenceRubric.Risk.LOW, events, now);
        assertTrue(result.contradiction());
        assertEquals(EvidenceRubric.Decision.REVIEW, result.decision());
    }

    @Test
    void futureExpiredAndExceptionOnlyEvidenceCannotContribute() {
        final var expired = new EvidenceRubric.Evidence(
                "expired",
                "a".repeat(64),
                "scope",
                List.of("e"),
                EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                EvidenceRubric.Polarity.SUPPORTS,
                1,
                new KnowledgePolicy(List.of(new KnowledgePolicy.Binding("p", "1", List.of(), true, true, 100))));
        final var future = new EvidenceRubric.Evidence(
                "future",
                "a".repeat(64),
                "scope",
                List.of("f"),
                EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                EvidenceRubric.Polarity.SUPPORTS,
                101,
                policy);
        final var exception = new EvidenceRubric.Evidence(
                "exception",
                "a".repeat(64),
                "scope",
                List.of("x"),
                EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                EvidenceRubric.Polarity.SUPPORTS,
                1,
                new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                        "p", "1", policy.bindings().getFirst().destinations(), true, false, 1000))));
        assertEquals(
                0,
                rubric.assess(EvidenceRubric.Risk.LOW, List.of(expired, future, exception), now)
                        .independentSupport());
    }

    @Test
    void duplicateIdentityAndMixedClaimOrScopeCannotInflateEvidence() {
        final var a = evidence(
                "a", List.of("root"), EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS);
        assertThrows(IllegalArgumentException.class, () -> rubric.assess(EvidenceRubric.Risk.LOW, List.of(a, a), now));
        for (final var mixed : List.of(
                new EvidenceRubric.Evidence(
                        "other", "b".repeat(64), "scope", List.of("other"), a.kind(), a.polarity(), 1, policy),
                new EvidenceRubric.Evidence(
                        "other",
                        a.claimDigest(),
                        "other-scope",
                        List.of("other"),
                        a.kind(),
                        a.polarity(),
                        1,
                        policy))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> rubric.assess(EvidenceRubric.Risk.LOW, List.of(a, mixed), now));
        }
    }

    @Test
    void evidenceOwnsCanonicalBoundedProvenance() {
        final var roots = new ArrayList<>(List.of("b", "a", "a"));
        final var evidence =
                evidence("event", roots, EvidenceRubric.Kind.VERIFIED_OBSERVATION, EvidenceRubric.Polarity.SUPPORTS);
        roots.clear();
        assertEquals(List.of("a", "b"), evidence.independenceRoots());
        assertThrows(
                UnsupportedOperationException.class,
                () -> evidence.independenceRoots().clear());
        assertThrows(
                IllegalArgumentException.class,
                () -> evidence(
                        "empty",
                        List.of(),
                        EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                        EvidenceRubric.Polarity.SUPPORTS));
        assertThrows(
                IllegalArgumentException.class,
                () -> rubric.assess(EvidenceRubric.Risk.LOW, Collections.nCopies(257, evidence), now));
    }

    private EvidenceRubric.Evidence evidence(
            final String id,
            final List<String> roots,
            final EvidenceRubric.Kind kind,
            final EvidenceRubric.Polarity polarity) {
        return new EvidenceRubric.Evidence(id, "a".repeat(64), "scope", roots, kind, polarity, 1, policy);
    }
}
