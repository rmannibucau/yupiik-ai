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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieLearningSourceObservationTest {
    private static final String CANARY = "sk-SyntheticSecretCanaryNeverPersist123456";

    @Test
    void busyThenStableQueuedFrozenActualDispatchAndDurableEmptyAssessment(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var id = fixture.source("private-session-name", "private-source-body");
            Files.setLastModifiedTime(fixture.path("private-session-name"), FileTime.from(fixture.now()));
            final var calls = new AtomicInteger();
            final var learner = fixture.learner((request, dispatch) -> {
                assertEquals("staged", fixture.item(id).state());
                assertEquals(
                        "private-request-frozen-not-retained", fixture.item(id).reason());
                assertTrue(fixture.history().stream()
                        .flatMap(o -> o.items().stream())
                        .anyMatch(i -> i.sourceId().equals(id) && i.state().equals("queued")));
                assertEquals(0, calls.get());
                fixture.advance(Duration.ofSeconds(1));
                dispatch.run();
                final var assessing = fixture.last();
                assertEquals("assessing", fixture.item(id).state());
                assertEquals("dispatch-accounted", fixture.item(id).reason());
                assertEquals(fixture.now().toEpochMilli(), assessing.recordedAtEpochMilli());
                assertEquals(fixture.now().toEpochMilli(), fixture.item(id).lastObservedProgressAtEpochMilli());
                assertTrue(fixture.knowledge.current().isEmpty());
                calls.incrementAndGet();
                return empty();
            });
            assertEquals(0, learner.tick().calls());
            final var waiting = fixture.item(id);
            assertEquals("waiting-for-stable-source", waiting.state());
            assertNull(waiting.contentRevision());
            assertNull(waiting.assessmentKey());
            assertEquals("stable-read-unavailable", waiting.revisionUnknownReason());
            final var busyRevision = fixture.records.revision();
            learner.tick();
            assertEquals(busyRevision, fixture.records.revision(), "Unchanged busy evidence must not churn");
            fixture.advance(Duration.ofMinutes(15));
            assertEquals(1, learner.tick().calls());
            assertEquals(1, calls.get());
            final var assessed = fixture.item(id);
            assertEquals("assessed-no-change", assessed.state());
            assertEquals("durable-empty-assessment", assessed.reason());
            assertNotNull(assessed.contentRevision());
            assertNotNull(assessed.assessmentKey());
            assertNull(assessed.revisionUnknownReason());
            assertTrue(fixture.knowledge.current().isEmpty(), "Assessment does not invent retained knowledge");
            final var last = fixture.last();
            final var revision = fixture.records.revision();
            fixture.advance(Duration.ofSeconds(1));
            assertEquals(
                    0,
                    fixture.learner((request, dispatch) -> {
                                throw new AssertionError("No provider on unchanged tick");
                            })
                            .tick()
                            .calls());
            assertEquals(revision, fixture.records.revision());
            assertEquals(last, fixture.last());
            assertTrue(last.stale(fixture.now().toEpochMilli(), fixture.records.revision(), "auth"));
            assertTrue(last.stale(last.staleAfterEpochMilli(), last.recordedRevision(), "auth"));
            assertTrue(last.stale(last.sampledAtEpochMilli() - 1, last.recordedRevision(), "auth"));
            assertTrue(last.stale(last.sampledAtEpochMilli(), last.recordedRevision(), "different"));
            assertFalse(last.stale(last.sampledAtEpochMilli(), last.recordedRevision(), "auth"));
            final var restarted =
                    new KnowledgeRecords(new BestieJournal(directory.resolve("journal")), fixture.support.mapper());
            assertEquals(
                    last,
                    restarted
                            .latest(
                                    BestieLearningSourceObservation.KIND,
                                    BestieLearningSourceObservation.ENTITY_ID,
                                    BestieLearningSourceObservation.class)
                            .orElseThrow());
            fixture.assertSafe();
        }
    }

    @Test
    void exhaustedDailyAllowanceRecordsUnknownNotRetentionOrActualDispatch(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory, 1)) {
            fixture.source("one", "first-private-body");
            final var actualDispatches = new AtomicInteger();
            final var learner = fixture.learner((request, dispatch) -> {
                dispatch.run();
                actualDispatches.incrementAndGet();
                return empty();
            });
            assertEquals(1, learner.tick().calls());
            final var second = fixture.source("two", "second-private-body");
            assertEquals(0, learner.tick().calls());
            assertEquals(1, actualDispatches.get());
            assertEquals(1, learner.attempts().size());
            assertEquals("unknown", fixture.item(second).state());
            assertEquals("daily-allowance-exhausted", fixture.item(second).reason());
            assertTrue(fixture.history().stream()
                    .flatMap(o -> o.items().stream())
                    .filter(i -> i.sourceId().equals(second))
                    .noneMatch(i -> Set.of("assessing", "assessed-no-change", "published-for-next-snapshot")
                            .contains(i.state())));
            assertTrue(fixture.knowledge.current().isEmpty());
            assertTrue(learner.stagingDebt().isEmpty());
            fixture.assertSafe();
        }
    }

    @Test
    void sourceIdentityRevisionAndProgressStayAssociated(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var one = fixture.source("one", "private-first");
            final var two = fixture.source("two", "private-second");
            final var learner = fixture.learner((request, dispatch) -> {
                dispatch.run();
                return empty();
            });
            learner.tick();
            assertEquals("assessed-no-change", fixture.item(one).state());
            assertEquals("unknown", fixture.item(two).state());
            assertEquals("not-selected-or-uninspected", fixture.item(two).reason());
            final var old = fixture.item(one);
            final var other = fixture.item(two);
            assertNotEquals(old.contentRevision(), other.contentRevision());
            fixture.advance(Duration.ofSeconds(1));
            learner.tick();
            final var otherDone = fixture.item(two);
            assertEquals("assessed-no-change", otherDone.state());
            fixture.write("one", "changed-private-body");
            fixture.advance(Duration.ofSeconds(1));
            learner.tick();
            assertNotEquals(old.contentRevision(), fixture.item(one).contentRevision());
            assertNotEquals(old.assessmentKey(), fixture.item(one).assessmentKey());
            assertTrue(
                    old.lastObservedProgressAtEpochMilli() < fixture.item(one).lastObservedProgressAtEpochMilli());
            assertEquals(otherDone, fixture.item(two));
            final var revision = fixture.records.revision();
            learner.tick();
            assertEquals(revision, fixture.records.revision());
            fixture.assertSafe();
        }
    }

    @Test
    void boundedBusyItemsAndOtherDiscoveryFailureNeverAssumesBusy(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var ids = new ArrayList<String>();
            for (var i = 0; i < 35; i++) {
                ids.add(fixture.source("session-" + i, "private-body-" + i));
                Files.setLastModifiedTime(fixture.path("session-" + i), FileTime.from(fixture.now()));
            }
            final var learner = fixture.learner((request, dispatch) -> {
                throw new AssertionError("Busy discovery cannot dispatch");
            });
            learner.tick();
            final var observation = fixture.last();
            assertEquals(32, observation.items().size());
            assertEquals(3, observation.omittedItems());
            assertTrue(observation.items().stream().allMatch(i -> i.state().equals("waiting-for-stable-source")));
            assertEquals(
                    32,
                    observation.items().stream()
                            .map(BestieLearningSourceObservation.Item::sourceId)
                            .distinct()
                            .count());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> observation.items().clear());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningSourceObservation(
                            0,
                            0,
                            0,
                            0,
                            1,
                            "auth",
                            Collections.nCopies(33, observation.items().getFirst()),
                            0));
            final var firstId = observation.items().getFirst().sourceId();
            final var index = ids.indexOf(firstId);
            Files.writeString(fixture.path("session-" + index), "malformed\n");
            Files.setLastModifiedTime(
                    fixture.path("session-" + index),
                    FileTime.from(fixture.now().minus(Duration.ofHours(1))));
            learner.tick();
            assertEquals("unknown", fixture.item(firstId).state());
            assertEquals("discovery-incomplete", fixture.item(firstId).reason());
            assertNull(fixture.item(firstId).contentRevision());
            final var stable = fixture.source("stable", "private-stable-body");
            final var activeLearner = fixture.learner((request, dispatch) -> {
                assertEquals("staged", fixture.item(stable).state());
                dispatch.run();
                assertEquals("assessing", fixture.item(stable).state(), "Busy entries cannot hide ongoing work");
                assertEquals(32, fixture.last().items().size());
                assertEquals(4, fixture.last().omittedItems());
                return empty();
            });
            assertEquals(1, activeLearner.tick().calls());
            assertEquals("assessed-no-change", fixture.item(stable).state());
            final var revision = fixture.records.revision();
            activeLearner.tick();
            assertEquals(revision, fixture.records.revision(), "Bounded selection must not rotate on a no-op tick");
            fixture.assertSafe();
        }
    }

    @Test
    void latestExcludedIsUnknownNotFallbackAndNextTickDoesNotResurrectOldSample(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var id = fixture.source("one", "private-body");
            final var learner = fixture.learner((request, dispatch) -> {
                dispatch.run();
                return empty();
            });
            learner.tick();
            assertTrue(fixture.history().size() >= 4);
            final var latest = fixture.records
                    .entries(BestieLearningSourceObservation.KIND)
                    .getLast();
            fixture.records.purge(
                    KnowledgeRecords.transaction(), fixture.records.revision(), Set.copyOf(latest.digests()));
            final var view = fixture.records.readView(Set.of(BestieLearningSourceObservation.KIND));
            assertEquals(
                    latest, view.entries(BestieLearningSourceObservation.KIND).getLast());
            assertFalse(view.available(latest));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> view.read(latest, BestieLearningSourceObservation.class));
            learner.tick();
            assertEquals("unknown", fixture.item(id).state(), "No rewriting old assessments into new progress");
            assertEquals("not-selected-or-uninspected", fixture.item(id).reason());
            assertTrue(
                    fixture.history().stream()
                            .anyMatch(o ->
                                    o.items().stream().anyMatch(i -> i.state().equals("queued"))),
                    "Older entry exists but is not current evidence");
        }
    }

    @Test
    void corruptNewestDtoIsUnknownNotOlderProgress(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var id = fixture.source("one", "private-body");
            final var learner = fixture.learner((request, dispatch) -> {
                dispatch.run();
                return empty();
            });
            learner.tick();
            fixture.records.commit(
                    KnowledgeRecords.transaction(),
                    fixture.records.revision(),
                    BestieLearningSourceObservation.KIND,
                    BestieLearningSourceObservation.ENTITY_ID,
                    Map.of("items", List.of(), "omittedItems", -1));
            assertThrows(IllegalArgumentException.class, fixture::last);
            assertEquals(0, learner.tick().calls());
            assertEquals("unknown", fixture.item(id).state());
            assertEquals("not-selected-or-uninspected", fixture.item(id).reason());
        }
    }

    @Test
    void actualCanonicalPublicationIsQualifiedForFuturePinOnly(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var id = fixture.source("one", "private-body");
            final var learner = fixture.learner((request, dispatch) -> {
                dispatch.run();
                final var chunk =
                        fixture.support.mapper().fromString(BestieLearningService.Chunk.class, request.evidence());
                return new BestieLearningService.ProviderResponse(
                        fixture.support
                                .mapper()
                                .toString(new BestieLearningService.Output(
                                        List.of(new BestieLearningService.Draft(
                                                BestieKnowledgeService.Kind.MEMORY,
                                                "Prefer concise explanations.",
                                                "Writing explanations",
                                                List.of(chunk.evidence()
                                                        .getFirst()
                                                        .id()),
                                                "unknown",
                                                false)),
                                        "candidate")),
                        10,
                        5);
            });
            assertEquals(1, learner.tick().calls());
            assertFalse(fixture.knowledge.current().isEmpty());
            assertTrue(fixture.knowledge.current().values().stream()
                    .anyMatch(d -> d.state() == BestieKnowledgeService.State.ACTIVE));
            assertEquals("published-for-next-snapshot", fixture.item(id).state());
            assertEquals("fresh-compatible-future-pin-only", fixture.item(id).reason());
            fixture.assertSafe();
        }
    }

    @Test
    void malformedResponseIsNotSuccessfulAssessment(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var id = fixture.source("one", "private-body");
            final var calls = new AtomicInteger();
            final var reserved = new AtomicReference<Map<String, BestieLearningService.Attempt>>();
            final var learner = fixture.learner((request, dispatch) -> {
                calls.incrementAndGet();
                dispatch.run();
                reserved.set(fixture.attempts());
                return new BestieLearningService.ProviderResponse(CANARY, -1, -1);
            });
            assertFailedWithoutImplicitRetry(fixture, learner, id, "response-validation-failed", calls, reserved);
            final var revision = fixture.records.revision();
            learner.tick();
            assertEquals(revision, fixture.records.revision());
            fixture.assertSafe();
        }
    }

    @Test
    void dtoUsesOnlySafeReferencesAndUnknownOmissionRoundTrips(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var item = new BestieLearningSourceObservation.Item(
                    "a".repeat(64), null, "stable-read-unavailable", null, "unknown", "discovery-incomplete", 1000);
            final var dto = new BestieLearningSourceObservation(1000, 1, 1000, 2, 2000, "auth", List.of(item), null);
            final var json = fixture.support.mapper().toString(dto);
            assertEquals(dto, fixture.support.mapper().fromString(BestieLearningSourceObservation.class, json));
            assertNull(fixture.support
                    .mapper()
                    .fromString(BestieLearningSourceObservation.class, json)
                    .omittedItems());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningSourceObservation.Item(
                            "raw-custom-source-name",
                            null,
                            "stable-read-unavailable",
                            null,
                            "unknown",
                            "discovery-incomplete",
                            0));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningSourceObservation.Item(
                            "a".repeat(64), "raw-content", null, null, "unknown", "discovery-incomplete", 0));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningSourceObservation.Item(
                            "a".repeat(64), null, "raw-diagnostic", null, "unknown", "discovery-incomplete", 0));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieLearningSourceObservation.Item(
                            "a".repeat(64), null, "stable-read-unavailable", null, "unknown", "raw-diagnostic", 0));
        }
    }

    @Test
    void accountedExtractionFailureIsDurableRedactedAndNeverImplicitlyRetried(@TempDir final Path directory)
            throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var id = fixture.source("one", "private-body");
            final var calls = new AtomicInteger();
            final var reserved = new AtomicReference<Map<String, BestieLearningService.Attempt>>();
            final var learner = fixture.learner((request, dispatch) -> {
                calls.incrementAndGet();
                dispatch.run();
                reserved.set(fixture.attempts());
                assertEquals("assessing", fixture.item(id).state());
                assertEquals("dispatch-accounted", fixture.item(id).reason());
                throw new IOException(CANARY);
            });
            assertFailedWithoutImplicitRetry(fixture, learner, id, "extraction-failed", calls, reserved);
        }
    }

    @Test
    void expiredStagingAfterResponseIsPostResponseFailure(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var id = fixture.source("one", "private-body");
            final var calls = new AtomicInteger();
            final var reserved = new AtomicReference<Map<String, BestieLearningService.Attempt>>();
            final var learner = fixture.learner((request, dispatch) -> {
                calls.incrementAndGet();
                dispatch.run();
                reserved.set(fixture.attempts());
                // Existing mutable clock crosses the production fifteen-minute staged-input deadline.
                fixture.advance(Duration.ofMinutes(16));
                return empty();
            });
            assertFailedWithoutImplicitRetry(fixture, learner, id, "post-response-check-failed", calls, reserved);
        }
    }

    @Test
    void legacyGenericFailureObservationCodecRoundTrip(@TempDir final Path directory) throws Exception {
        try (final var fixture = new Fixture(directory, 32)) {
            final var item = new BestieLearningSourceObservation.Item(
                    "a".repeat(64),
                    "b".repeat(64),
                    null,
                    "c".repeat(64),
                    "unknown",
                    "execution-blocked-or-failed",
                    1000);
            final var legacy = new BestieLearningSourceObservation(1000, 1, 1000, 2, 2000, "auth", List.of(item), null);
            final var json = fixture.support.mapper().toString(legacy);
            final var decoded = fixture.support.mapper().fromString(BestieLearningSourceObservation.class, json);
            assertEquals(legacy, decoded);
            assertEquals(
                    "execution-blocked-or-failed", decoded.items().getFirst().reason());
            assertNull(decoded.omittedItems());
        }
    }

    private static void assertFailedWithoutImplicitRetry(
            final Fixture fixture,
            final BestieLearningService learner,
            final String sourceId,
            final String expectedReason,
            final AtomicInteger calls,
            final AtomicReference<Map<String, BestieLearningService.Attempt>> reserved)
            throws IOException {
        final var tick = learner.tick();
        assertEquals(1, calls.get(), "Exactly one synthetic extraction");
        assertEquals(1, tick.calls(), "Exactly one actual accounting callback");
        assertEquals(List.of(sourceId + ":blocked-or-failed"), tick.reasons());
        assertEquals("unknown", fixture.item(sourceId).state());
        assertEquals(expectedReason, fixture.item(sourceId).reason());
        assertEquals(1, reserved.get().size());
        final var attempt = reserved.get().values().iterator().next();
        assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
        assertTrue(attempt.chargedTokens() > 0);
        assertTrue(attempt.chargedMicros() > 0);
        assertTrue(attempt.dispatchedAtEpochMilli() > 0);
        assertNull(attempt.usageReceipt());
        assertEquals(reserved.get(), learner.attempts(), "Failure must not refund or settle the reservation");
        assertTrue(fixture.records.entries("learner-response").isEmpty());
        assertTrue(fixture.records.entries("learner-assessed").isEmpty());
        assertTrue(fixture.knowledge.current().isEmpty());
        assertTrue(fixture.records.entries("learner-retry").isEmpty());
        assertFalse(fixture.support.mapper().toString(fixture.history()).contains(CANARY));
        assertFalse(fixture.support.mapper().toString(tick).contains(CANARY));
        final var observation = fixture.last();
        final var restarted =
                new KnowledgeRecords(new BestieJournal(fixture.directory.resolve("journal")), fixture.support.mapper());
        assertEquals(
                observation,
                restarted
                        .latest(
                                BestieLearningSourceObservation.KIND,
                                BestieLearningSourceObservation.ENTITY_ID,
                                BestieLearningSourceObservation.class)
                        .orElseThrow());
        assertEquals(
                attempt,
                restarted
                        .latest("learner-attempt", attempt.id(), BestieLearningService.Attempt.class)
                        .orElseThrow());
        final var subsequent = learner.tick();
        assertEquals(0, subsequent.calls());
        assertEquals(1, calls.get(), "No second extraction without explicit retry grant");
        assertEquals("reconciliation-required", fixture.item(sourceId).reason());
        assertEquals(reserved.get(), learner.attempts());
        assertTrue(fixture.records.entries("learner-response").isEmpty());
        assertTrue(fixture.records.entries("learner-assessed").isEmpty());
        assertTrue(fixture.knowledge.current().isEmpty());
        assertFalse(fixture.support.mapper().toString(fixture.history()).contains(CANARY));
        assertFalse(fixture.support.mapper().toString(subsequent).contains(CANARY));
        fixture.assertSafe();
    }

    private static BestieLearningService.ProviderResponse empty() {
        return new BestieLearningService.ProviderResponse("{\"candidates\":[],\"reason\":\"no-candidate\"}", 10, 5);
    }

    private static final class Fixture implements AutoCloseable {
        private final Path directory;
        private final ArtifactTestSupport support;
        private final KnowledgeRecords records;
        private final LearningSources sources;
        private final BestieKnowledgeService knowledge;
        private final Path root;
        private final Path lock;
        private final KnowledgePolicy policy;
        private final BestieLearningService.Authorization authorization;

        private Fixture(final Path directory, final int dailyRequests) throws Exception {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            this.directory = directory;
            support = new ArtifactTestSupport(directory);
            support.clock().set(Instant.parse("2026-11-26T12:00:00Z").toEpochMilli());
            records = new KnowledgeRecords(support.journal(), support.mapper());
            sources = new LearningSources(records, support.mapper());
            knowledge = new BestieKnowledgeService(records);
            root = Files.createDirectory(directory.resolve("sessions")).toRealPath();
            lock = directory.toRealPath().resolve("learner.lock");
            final var destination = new KnowledgePolicy.Destination("provider", "account/endpoint");
            policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "private-owner-policy",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    now().plus(Duration.ofDays(7)).toEpochMilli())));
            authorization = new BestieLearningService.Authorization(
                    "auth",
                    true,
                    BestieKnowledgeService.Mode.AUTOMATIC,
                    destination,
                    dailyRequests,
                    1000000,
                    1000000,
                    1,
                    1,
                    1024,
                    null,
                    now().plus(Duration.ofDays(1)).toEpochMilli());
        }

        private Instant now() {
            return support.clock().instant();
        }

        private void advance(final Duration duration) {
            support.clock().set(now().plus(duration).toEpochMilli());
        }

        private Path path(final String session) {
            return root.resolve(session + ".jsonl");
        }

        private String source(final String session, final String body) throws Exception {
            sources.registerRealSession(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    new LearningSources.Setup("root", "a1", policy, true, false),
                    root,
                    session,
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), session, "turn", false));
            write(session, body);
            return sources.all().stream()
                    .filter(r -> r.session().equals(session))
                    .findFirst()
                    .orElseThrow()
                    .id();
        }

        private void write(final String session, final String body) throws Exception {
            Files.writeString(
                    path(session), support.mapper().toString(SessionEntry.of(0, "user", body, null, null)) + "\n");
            Files.setLastModifiedTime(path(session), FileTime.from(now().minus(Duration.ofHours(1))));
        }

        private BestieLearningService learner(final BestieLearningService.Provider provider) {
            return new BestieLearningService(
                    records,
                    sources,
                    knowledge,
                    support.mapper(),
                    support.clock(),
                    lock,
                    () -> authorization,
                    provider);
        }

        private Map<String, BestieLearningService.Attempt> attempts() {
            final var result = new LinkedHashMap<String, BestieLearningService.Attempt>();
            records.entries("learner-attempt")
                    .forEach(e -> result.put(e.entityId(), records.read(e, BestieLearningService.Attempt.class)));
            return Map.copyOf(result);
        }

        private BestieLearningSourceObservation last() {
            final var view = records.readView(Set.of(BestieLearningSourceObservation.KIND));
            return view.read(
                    view.entries(BestieLearningSourceObservation.KIND).getLast(),
                    BestieLearningSourceObservation.class);
        }

        private BestieLearningSourceObservation.Item item(final String sourceId) {
            return last().items().stream()
                    .filter(i -> i.sourceId().equals(sourceId))
                    .findFirst()
                    .orElseThrow();
        }

        private List<BestieLearningSourceObservation> history() {
            final var view = records.readView(Set.of(BestieLearningSourceObservation.KIND));
            return view.entries(BestieLearningSourceObservation.KIND).stream()
                    .filter(view::available)
                    .map(e -> view.read(e, BestieLearningSourceObservation.class))
                    .toList();
        }

        private void assertSafe() {
            final var json = support.mapper().toString(history());
            assertFalse(json.contains("private-source-body"));
            assertFalse(json.contains("private-body"));
            assertFalse(json.contains("private-provider-diagnostics"));
            assertFalse(json.contains("private-session-name"));
            assertFalse(json.contains("private-owner-policy"));
            assertFalse(json.contains(root.toString()));
            assertFalse(json.contains("account/endpoint"));
            assertFalse(json.contains("Prefer concise explanations"));
        }

        @Override
        public void close() {
            support.close();
        }
    }
}
