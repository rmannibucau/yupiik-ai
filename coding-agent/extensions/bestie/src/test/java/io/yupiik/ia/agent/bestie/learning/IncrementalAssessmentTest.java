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

class IncrementalAssessmentTest {
    private final IncrementalAssessment service = new IncrementalAssessment();
    private final KnowledgePolicy.Destination destination =
            new KnowledgePolicy.Destination("provider", "account/endpoint");
    private final KnowledgePolicy policy = new KnowledgePolicy(
            List.of(new KnowledgePolicy.Binding("source-policy", "1", List.of(destination), true, true, 1000)));
    private final IncrementalAssessment.Source source =
            new IncrementalAssessment.Source("session-1", "v1", "a".repeat(64));
    private final IncrementalAssessment.Context context =
            new IncrementalAssessment.Context("personal", "knowledge-1", "rubric-1", "auth-1", policy, destination);

    @Test
    void completePositiveAndNegativeAssessmentsAreReusableButNewSourcesAreIncremental() {
        for (final var outcome : IncrementalAssessment.Outcome.values()) {
            final var receipt =
                    new IncrementalAssessment.Receipt(new IncrementalAssessment.Key(source, context), outcome, 10, 500);
            final var extra = new IncrementalAssessment.Source("session-2", "v1", "b".repeat(64));
            final var plan = service.plan(
                    List.of(source, extra),
                    context,
                    new IncrementalAssessment.Manifest(List.of(receipt)),
                    Instant.ofEpochMilli(100));
            assertEquals(List.of(new IncrementalAssessment.Key(source, context)), plan.reuse());
            assertEquals(List.of(new IncrementalAssessment.Key(extra, context)), plan.assess());
            assertTrue(plan.ineligible().isEmpty());
        }
    }

    @Test
    void everyRelevantContextChangeInvalidatesIncludingNegativeAssessment() {
        final var old = manifest();
        final var changedPolicy = new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding("source-policy", "2", List.of(destination), true, true, 1000)));
        final var otherDestination = new KnowledgePolicy.Destination("provider", "other-account/endpoint");
        final var bothDestinations = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "source-policy", "1", List.of(destination, otherDestination), true, true, 1000)));
        final var variants = List.of(
                new IncrementalAssessment.Context(
                        "other-scope", "knowledge-1", "rubric-1", "auth-1", policy, destination),
                new IncrementalAssessment.Context("personal", "knowledge-2", "rubric-1", "auth-1", policy, destination),
                new IncrementalAssessment.Context("personal", "knowledge-1", "rubric-2", "auth-1", policy, destination),
                new IncrementalAssessment.Context("personal", "knowledge-1", "rubric-1", "auth-2", policy, destination),
                new IncrementalAssessment.Context(
                        "personal", "knowledge-1", "rubric-1", "auth-1", changedPolicy, destination),
                new IncrementalAssessment.Context(
                        "personal", "knowledge-1", "rubric-1", "auth-1", bothDestinations, otherDestination));
        for (final var variant : variants) {
            final var plan = service.plan(List.of(source), variant, old, Instant.ofEpochMilli(100));
            assertTrue(plan.reuse().isEmpty(), variant.toString());
            assertEquals(1, plan.assess().size(), variant.toString());
        }
    }

    @Test
    void changedSourceVersionOrContentCannotReuseEvenWithSameSourceIdentity() {
        for (final var variant : List.of(
                new IncrementalAssessment.Source(source.id(), "v2", source.contentDigest()),
                new IncrementalAssessment.Source(source.id(), source.version(), "b".repeat(64)))) {
            assertEquals(
                    1,
                    service.plan(List.of(variant), context, manifest(), Instant.ofEpochMilli(100))
                            .assess()
                            .size());
        }
    }

    @Test
    void expiryAndClockRollbackDoNotReuseFutureOrExpiredReceipts() {
        assertEquals(
                1,
                service.plan(List.of(source), context, manifest(), Instant.ofEpochMilli(9))
                        .assess()
                        .size());
        assertEquals(
                1,
                service.plan(List.of(source), context, manifest(), Instant.ofEpochMilli(500))
                        .assess()
                        .size());
        final var denied = service.plan(List.of(source), context, manifest(), Instant.ofEpochMilli(1000));
        assertEquals(1, denied.ineligible().size());
        assertTrue(denied.assess().isEmpty());
        assertTrue(denied.reuse().isEmpty());
    }

    @Test
    void taskOnlyAndDestinationDeniedSourcesAreNotScheduledForAssessment() {
        for (final var restricted : List.of(
                new KnowledgePolicy(
                        List.of(new KnowledgePolicy.Binding("p", "1", List.of(destination), true, false, 1000))),
                new KnowledgePolicy(List.of(new KnowledgePolicy.Binding("p", "1", List.of(), true, true, 1000))),
                new KnowledgePolicy(
                        List.of(new KnowledgePolicy.Binding("p", "1", List.of(destination), false, true, 1000))))) {
            final var deniedContext =
                    new IncrementalAssessment.Context("personal", "k", "r", "a", restricted, destination);
            final var plan = service.plan(
                    List.of(source),
                    deniedContext,
                    new IncrementalAssessment.Manifest(List.of()),
                    Instant.ofEpochMilli(100));
            assertEquals(1, plan.ineligible().size());
            assertTrue(plan.assess().isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new IncrementalAssessment.Receipt(
                            new IncrementalAssessment.Key(source, deniedContext),
                            IncrementalAssessment.Outcome.CANDIDATE,
                            10,
                            500));
        }
    }

    @Test
    void manifestsAndPlansAreBoundedImmutableAndRejectDuplicateOrOverlongValidity() {
        final var receipts = new ArrayList<>(manifest().receipts());
        final var manifest = new IncrementalAssessment.Manifest(receipts);
        receipts.clear();
        assertEquals(1, manifest.receipts().size());
        assertThrows(
                UnsupportedOperationException.class, () -> manifest.receipts().clear());
        assertThrows(
                IllegalArgumentException.class,
                () -> new IncrementalAssessment.Manifest(List.of(
                        manifest.receipts().getFirst(), manifest.receipts().getFirst())));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.plan(List.of(source, source), context, manifest, Instant.ofEpochMilli(100)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new IncrementalAssessment.Receipt(
                        new IncrementalAssessment.Key(source, context),
                        IncrementalAssessment.Outcome.NO_KNOWLEDGE,
                        10,
                        1001));
        assertThrows(IllegalArgumentException.class, () -> new IncrementalAssessment.Source("s", "v", "not-a-digest"));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.plan(Collections.nCopies(513, source), context, manifest, Instant.ofEpochMilli(100)));
        final var plan = service.plan(List.of(source), context, manifest, Instant.ofEpochMilli(100));
        assertThrows(UnsupportedOperationException.class, () -> plan.reuse().clear());
    }

    private IncrementalAssessment.Manifest manifest() {
        return new IncrementalAssessment.Manifest(List.of(new IncrementalAssessment.Receipt(
                new IncrementalAssessment.Key(source, context), IncrementalAssessment.Outcome.NO_KNOWLEDGE, 10, 500)));
    }
}
