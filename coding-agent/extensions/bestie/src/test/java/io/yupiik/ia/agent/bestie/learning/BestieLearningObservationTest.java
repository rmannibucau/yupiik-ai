/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieLearningObservationTest {
    @Test
    void boundedSelectionAndActualProgressAreRecordedBeforeProviderAndSurviveRestart(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory)) {
            fixture.source("one");
            fixture.source("two");
            fixture.source("three");
            final var calls = new AtomicInteger();
            final var learner = fixture.learner((request, dispatch) -> {
                final var staged = fixture.last();
                assertEquals("staged", staged.phase());
                assertEquals(1, staged.selectedChunks());
                assertEquals(1, staged.selectionLimit());
                assertEquals(1, staged.stagedChunks());
                assertEquals(0, staged.newlyAssessedChunks());
                assertEquals(0, staged.dispatchedRequests());
                calls.incrementAndGet();
                dispatch.run();
                return new BestieLearningService.ProviderResponse(
                        "{\"candidates\":[],\"reason\":\"no-candidate\"}", 10, 5);
            });
            assertEquals(1, learner.tick().calls());
            assertEquals(1, calls.get());
            final var observation = fixture.last();
            assertEquals("execution-ended", observation.phase());
            assertEquals(3, observation.discoveredSources());
            assertEquals(3, observation.boundedChunks());
            assertEquals(1, observation.inspectedChunks());
            assertEquals(0, observation.assessedChunks());
            assertEquals(1, observation.confirmedUnassessedChunks());
            assertEquals(2, observation.uninspectedChunks(), "Not a global pending count");
            assertEquals("selection-limit-uninspected", observation.capacityReason());
            assertEquals(1, observation.stagedChunks(), "Cumulative, despite end-of-tick cleanup");
            assertEquals(1, observation.newlyAssessedChunks());
            assertEquals(1, observation.dispatchedRequests());
            assertTrue(learner.stagingDebt().isEmpty());
            final var restarted =
                    new KnowledgeRecords(new BestieJournal(directory.resolve("journal")), fixture.support.mapper());
            assertEquals(
                    observation,
                    restarted
                            .latest(
                                    BestieLearningObservation.KIND,
                                    BestieLearningObservation.ENTITY_ID,
                                    BestieLearningObservation.class)
                            .orElseThrow());
            assertTrue(observation.sampledRevision() < observation.recordedRevision());
            assertFalse(observation.stale(fixture.now.toEpochMilli(), observation.recordedRevision(), "auth"));
            assertTrue(
                    observation.stale(fixture.now.toEpochMilli(), fixture.records.revision(), "auth"),
                    "Cleanup journal writes conservatively stale the last recorded revision");
            assertTrue(observation.stale(
                    fixture.now.minusMillis(1).toEpochMilli(), observation.recordedRevision(), "auth"));
            assertTrue(observation.stale(observation.staleAfterEpochMilli(), observation.recordedRevision(), "auth"));
            assertTrue(observation.stale(fixture.now.toEpochMilli(), observation.recordedRevision(), "other"));
            final var json = fixture.support.mapper().toString(observation);
            assertFalse(json.contains("private-source-text"));
            assertFalse(json.contains(directory.toString()));
            assertFalse(json.contains("owner-policy"));
        }
    }

    @Test
    void unchangedTickPreservesRevisionAndLastRecordedProgressAndPreviewDoesNotOverwriteSample(
            @TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory)) {
            fixture.source("one");
            final var calls = new AtomicInteger();
            final var learner = fixture.learner((request, dispatch) -> {
                calls.incrementAndGet();
                dispatch.run();
                return new BestieLearningService.ProviderResponse(
                        "{\"candidates\":[],\"reason\":\"no-candidate\"}", 10, 5);
            });
            learner.tick();
            final var observation = fixture.last();
            assertEquals(1, observation.inspectedChunks());
            assertEquals(0, observation.assessedChunks());
            assertEquals(1, observation.confirmedUnassessedChunks());
            assertEquals(1, observation.selectedChunks());
            assertEquals(1, observation.stagedChunks());
            assertEquals(1, observation.newlyAssessedChunks());
            assertEquals(1, observation.dispatchedRequests());
            assertEquals(
                    fixture.now.plusSeconds(600).toEpochMilli(),
                    observation.staleAfterEpochMilli(),
                    "Observation horizon remains clamped to original consent expiry");
            assertEquals("bounded-selection-complete-global-capacity-unknown", observation.capacityReason());
            final var revision = fixture.records.revision();
            final var observationEntries =
                    fixture.records.entries(BestieLearningObservation.KIND).size();
            fixture.support.clock().set(fixture.now.plusSeconds(1).toEpochMilli());
            for (var index = 0; index < 3; index++) {
                final var unchanged = fixture.learner((request, dispatch) -> {
                            throw new AssertionError("Unchanged work must not dispatch, including after restart");
                        })
                        .tick();
                assertEquals(0, unchanged.calls());
                assertEquals(1, unchanged.reused());
                assertEquals(revision, fixture.records.revision(), "Reused-only ticks must not journal observations");
                assertEquals(
                        observationEntries,
                        fixture.records.entries(BestieLearningObservation.KIND).size());
                assertEquals(observation, fixture.last());
            }
            assertEquals(1, calls.get());
            assertTrue(
                    observation.stale(fixture.support.clock().millis(), revision, "auth"),
                    "No-op ticks must not refresh the honestly stale last-recorded sample");
            learner.preview(fixture.authorization);
            assertEquals(revision, fixture.records.revision());
            assertEquals(observation, fixture.last());
            Files.delete(fixture.root.resolve("one.jsonl"));
            assertEquals(observation, fixture.last(), "Reading metadata never rediscovers missing source bytes");
            assertEquals(revision, fixture.records.revision());
        }
    }

    @Test
    void failedDispatchRetainsAccountingAndNextSelectionRecordsReconciliation(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory)) {
            fixture.source("one");
            final var calls = new AtomicInteger();
            final var learner = fixture.learner((request, dispatch) -> {
                calls.incrementAndGet();
                dispatch.run();
                return new BestieLearningService.ProviderResponse("malformed", -1, -1);
            });
            learner.tick();
            assertEquals(1, fixture.last().dispatchedRequests());
            assertEquals(0, fixture.last().newlyAssessedChunks());
            final var attempt = learner.attempts().values().iterator().next();
            assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
            learner.tick();
            assertEquals(1, calls.get(), "Observation must not introduce retries");
            assertEquals(attempt, learner.attempts().get(attempt.id()));
            assertEquals(1, fixture.last().confirmedUnassessedChunks());
            assertEquals(1, fixture.last().reconciliationRequiredChunks());
            assertEquals(0, fixture.last().selectedChunks());
            assertTrue(learner.stagingDebt().isEmpty());
            final var reconciliation = fixture.last();
            final var revision = fixture.records.revision();
            learner.tick();
            assertEquals(revision, fixture.records.revision(), "Unchanged reconciliation state must not churn");
            assertEquals(reconciliation, fixture.last());
        }
    }

    @Test
    void uninspectedWorkCanAlreadyBeAssessed(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory)) {
            fixture.source("one");
            fixture.source("two");
            fixture.source("three");
            final var calls = new AtomicInteger();
            final var learner = fixture.learner((request, dispatch) -> {
                calls.incrementAndGet();
                dispatch.run();
                return new BestieLearningService.ProviderResponse(
                        "{\"candidates\":[],\"reason\":\"no-candidate\"}", 10, 5);
            });
            learner.tick();
            learner.tick();
            learner.tick();
            assertEquals(3, calls.get());
            final var path = fixture.root.resolve("one.jsonl");
            Files.writeString(
                    path,
                    fixture.support
                                    .mapper()
                                    .toString(SessionEntry.of(0, "user", "changed-private-source-text", null, null))
                            + "\n");
            Files.setLastModifiedTime(path, FileTime.from(fixture.now.minus(Duration.ofHours(1))));
            learner.tick();
            final var limited = fixture.last();
            assertEquals(1, limited.inspectedChunks());
            assertEquals(1, limited.confirmedUnassessedChunks());
            assertEquals(2, limited.uninspectedChunks());
            assertEquals(1, limited.newlyAssessedChunks());
            final var revision = fixture.records.revision();
            learner.tick();
            assertEquals(4, calls.get(), "Uninspected chunks did not actually need new requests");
            assertEquals(revision, fixture.records.revision());
            assertEquals(limited, fixture.last(), "A broader reuse scan must not overwrite actual recorded progress");
        }
    }

    @Test
    void unavailableDiscoveryAndPurgedObservationAreNotZeroBacklogProof(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory)) {
            assertTrue(fixture.records.entries(BestieLearningObservation.KIND).isEmpty());
            fixture.source("missing");
            final var path = fixture.root.resolve("missing.jsonl");
            Files.writeString(path, "malformed\n");
            Files.setLastModifiedTime(path, FileTime.from(fixture.now.minus(Duration.ofHours(1))));
            final var learner = fixture.learner((request, dispatch) -> {
                throw new AssertionError("No source may dispatch");
            });
            learner.tick();
            final var observation = fixture.last();
            assertEquals(0, observation.discoveredSources());
            assertEquals(1, observation.discoveryIssues());
            assertEquals(0, observation.inspectedChunks());
            assertEquals("discovery-incomplete-global-capacity-unknown", observation.capacityReason());
            final var revision = fixture.records.revision();
            learner.tick();
            assertEquals(revision, fixture.records.revision(), "Unchanged discovery failure must not churn");
            assertEquals(observation, fixture.last());
            fixture.source("also-missing");
            final var otherPath = fixture.root.resolve("also-missing.jsonl");
            Files.writeString(otherPath, "malformed\n");
            Files.setLastModifiedTime(otherPath, FileTime.from(fixture.now.minus(Duration.ofHours(1))));
            final var changedRevision = fixture.records.revision();
            learner.tick();
            assertTrue(fixture.records.revision() > changedRevision, "Changed discovery state must still be recorded");
            assertEquals(2, fixture.last().discoveryIssues());
            final var changed = fixture.last();
            final var recordedRevision = fixture.records.revision();
            learner.tick();
            assertEquals(recordedRevision, fixture.records.revision());
            assertEquals(changed, fixture.last());
            final var entry =
                    fixture.records.entries(BestieLearningObservation.KIND).getLast();
            fixture.records.purge(
                    KnowledgeRecords.transaction(), fixture.records.revision(), Set.copyOf(entry.digests()));
            final var view = fixture.records.readView(Set.of(BestieLearningObservation.KIND));
            final var latest = view.entries(BestieLearningObservation.KIND).getLast();
            assertFalse(view.available(latest));
            assertThrows(
                    BestieJournal.JournalException.class, () -> view.read(latest, BestieLearningObservation.class));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Instant now = Instant.parse("2026-11-26T12:00:00Z");
        private final ArtifactTestSupport support;
        private final KnowledgeRecords records;
        private final LearningSources sources;
        private final Path root;
        private final Path lock;
        private final KnowledgePolicy policy;
        private final BestieLearningService.Authorization authorization;

        private Fixture(final Path directory) throws Exception {
            support = new ArtifactTestSupport(directory);
            support.clock().set(now.toEpochMilli());
            records = new KnowledgeRecords(support.journal(), support.mapper());
            sources = new LearningSources(records, support.mapper());
            root = Files.createDirectory(directory.resolve("sessions")).toRealPath();
            lock = directory.toRealPath().resolve("learner.lock");
            final var destination = new KnowledgePolicy.Destination("provider", "account/endpoint");
            policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner-policy",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    now.plus(Duration.ofDays(7)).toEpochMilli())));
            authorization = new BestieLearningService.Authorization(
                    "auth",
                    true,
                    BestieKnowledgeService.Mode.AUTOMATIC,
                    destination,
                    32,
                    1000000,
                    1000000,
                    1,
                    1,
                    1024,
                    null,
                    now.plusSeconds(600).toEpochMilli());
        }

        private void source(final String session) throws Exception {
            sources.registerRealSession(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    new LearningSources.Setup("root", "a1", policy, true, false),
                    root,
                    session,
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), session, "turn", false));
            final var path = root.resolve(session + ".jsonl");
            Files.writeString(
                    path,
                    support.mapper().toString(SessionEntry.of(0, "user", "private-source-text", null, null)) + "\n");
            Files.setLastModifiedTime(path, FileTime.from(now.minus(Duration.ofHours(1))));
        }

        private BestieLearningService learner(final BestieLearningService.Provider provider) {
            return new BestieLearningService(
                    records,
                    sources,
                    new BestieKnowledgeService(records),
                    support.mapper(),
                    support.clock(),
                    lock,
                    () -> authorization,
                    provider);
        }

        private BestieLearningObservation last() {
            final var view = records.readView(Set.of(BestieLearningObservation.KIND));
            return view.read(view.entries(BestieLearningObservation.KIND).getLast(), BestieLearningObservation.class);
        }

        @Override
        public void close() {
            support.close();
        }
    }
}
