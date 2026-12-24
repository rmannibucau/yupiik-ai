/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieControllerProducer;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningCadence;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.learning.BestieLearningStaging;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.service.BestieForegroundSessionRetention;
import io.yupiik.ia.agent.bestie.service.BestieRoutineMaintenance;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.service.BestieRunRetention;
import io.yupiik.ia.agent.bestie.service.BestieTaskSessionRetention;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class BestieCoordinatorLearningScheduleTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir
    Path home;

    @Test
    void daemonLearningSleepsUntilDueWithoutCommittingEmptyWatermarks() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            final Instant[] wake = {Instant.MIN};
            h.at(START.plusSeconds(60));
            assertFalse(h.coordinator.admitLearningOpportunity(
                    hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE, value -> wake[0] = value));
            assertEquals(START.plusSeconds(3600), wake[0]);
            final var revision = h.records.read().revision();
            h.at(START.plusSeconds(120));
            assertFalse(h.coordinator.admitLearningOpportunity(
                    hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE, value -> wake[0] = value));
            assertEquals(revision, h.records.read().revision());
            assertEquals(START.plusSeconds(3600), wake[0]);
            h.at(START.plusSeconds(3600));
            assertFalse(h.coordinator.admitLearningOpportunity(
                    hourly("r1"), () -> BestieLearningLifecycle.Idle.BUSY, value -> wake[0] = value));
            assertEquals(START.plusSeconds(3660), wake[0], "Busy learning retries after a bounded delay");
            assertTrue(h.coordinator.admitLearningOpportunity(
                    hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE, value -> wake[0] = value));
            assertEquals(START.plusSeconds(7200), wake[0]);
            h.restart();
            h.at(START.plusSeconds(300));
            assertFalse(h.coordinator.admitLearningOpportunity(
                    hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE, value -> wake[0] = value));
            assertEquals(START.plusSeconds(7200), wake[0]);
            assertEquals(1, h.records.read().state().receipts().size());
        }
    }

    @Test
    void hourlyOccurrenceIsConsumedBeforeCallbackAndNeverReplayedAfterRestartOrRollback() throws Exception {
        try (final var h = new Harness(home)) {
            h.at(START.plusSeconds(60));
            h.coordinator.acquireServingOwnership();
            assertFalse(
                    h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE),
                    "No pre-activation catch-up");
            assertEquals(START.plusSeconds(60).toString(), h.schedule().activatedAt());
            h.at(START.plusSeconds(3600));
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            final var committed = h.records.read();
            assertNull(h.schedule().pendingOccurrence());
            assertEquals(1, committed.state().receipts().size());
            assertTrue(committed.state().runs().isEmpty(), "Built-in work is not a task/worker");
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertEquals(committed.revision(), h.records.read().revision());
            // Simulate loss/failure of the callback after the commit: no completion receipt is needed.
            h.restart();
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            h.at(START);
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertEquals(START.plusSeconds(3600).toString(), h.schedule().evaluatedThrough());
            h.at(START.plusSeconds(7200));
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertEquals(2, h.records.read().state().receipts().size());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = RunStatus.class,
            names = {"QUEUED", "WAITING", "BLOCKED", "RUNNING", "RECONCILIATION_REQUIRED", "SUCCEEDED"})
    void unfinishedWorkOrHeldClaimsRetainPendingInsteadOfDispatching(final RunStatus status) throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START.plusSeconds(1));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            h.work(status, status == RunStatus.SUCCEEDED);
            h.at(START.plusSeconds(3600));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            final var pending = h.schedule().pendingOccurrence();
            assertNotNull(pending);
            assertTrue(h.records.read().state().receipts().isEmpty());
            h.at(START.plusSeconds(3599));
            h.work(null, false);
            assertFalse(
                    h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE),
                    "Rollback cannot dispatch future pending work");
            h.at(START.plusSeconds(3600));
            h.work(null, false);
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertEquals(
                    pending,
                    h.records
                            .read()
                            .state()
                            .receipts()
                            .values()
                            .iterator()
                            .next()
                            .runId());
        }
    }

    @Test
    void capacityRetainsPendingCoalescesBoundedlyAndPersistsExpiredReceipt() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START.plusSeconds(1));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            final var full = new LinkedHashMap<String, CoordinatorModels.Receipt>();
            for (int i = 0; i < 32; i++) {
                full.put("protected-" + i, new CoordinatorModels.Receipt("protected", "run-" + i));
            }
            h.publish(Map.of(), h.records.read().state().schedules(), full);
            h.at(START.plus(Duration.ofHours(1)));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertNotNull(h.schedule().pendingOccurrence());
            h.restart();
            h.at(START.plus(Duration.ofHours(100)));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertTrue(h.schedule().coalesced());
            assertNotNull(h.schedule().expiredOccurrence());
            assertEquals(
                    START.plus(Duration.ofHours(100)).toString(), h.schedule().pendingInstant());
            assertEquals(full, h.records.read().state().receipts(), "Never evict protected receipts");
            h.publish(Map.of(), h.records.read().state().schedules(), Map.of());
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertEquals(1, h.records.read().state().receipts().size(), "One bounded catch-up, not 100 batches");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = BestieLearningLifecycle.Idle.class,
            names = {"BUSY", "UNKNOWN"})
    void fullIdleDeferralSurvivesRestartCoalescesAndAdmitsBeforeNextDue(final BestieLearningLifecycle.Idle unavailable)
            throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START.plusSeconds(1));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> unavailable));
            h.at(START.plusSeconds(3600));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> unavailable));
            assertNotNull(h.schedule().pendingOccurrence());
            assertEquals(START.plusSeconds(3600).toString(), h.schedule().evaluatedThrough());
            assertTrue(h.records.read().state().receipts().isEmpty());
            h.restart();
            h.at(START.plus(Duration.ofHours(100)));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> unavailable));
            final var pending = h.schedule().pendingOccurrence();
            assertNotNull(pending);
            assertTrue(h.schedule().coalesced());
            assertNotNull(h.schedule().expiredOccurrence());
            assertEquals(
                    START.plus(Duration.ofHours(100)).toString(), h.schedule().evaluatedThrough());
            assertTrue(h.records.read().state().receipts().isEmpty());
            h.restart();
            h.at(START.plus(Duration.ofHours(100)).plusSeconds(60));
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertNull(h.schedule().pendingOccurrence());
            assertEquals(1, h.records.read().state().receipts().size());
            assertEquals(
                    pending,
                    h.records
                            .read()
                            .state()
                            .receipts()
                            .values()
                            .iterator()
                            .next()
                            .runId());
            // A crash before callback execution must not replay even this deferred occurrence.
            h.restart();
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
        }
    }

    @Test
    void missingOrFailingObservationDefersWithoutHidingScheduleProgress() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START.plusSeconds(1));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), null));
            h.at(START.plusSeconds(3600));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), null));
            final var pending = h.schedule().pendingOccurrence();
            assertNotNull(pending);
            h.at(START.plusSeconds(3601));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> null));
            h.at(START.plusSeconds(3602));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> {
                throw new IllegalStateException("observation unavailable");
            }));
            assertEquals(pending, h.schedule().pendingOccurrence());
            assertEquals(START.plusSeconds(3602).toString(), h.schedule().evaluatedThrough());
            assertTrue(h.records.read().state().receipts().isEmpty());
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
        }
    }

    @Test
    void journalContentionRequiresAnotherFreshPositiveObservationBeforeConsume() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START);
            final var observations = new AtomicInteger();
            final var knowledge = new KnowledgeRecords(h.support.journal(), h.support.mapper());
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> {
                if (observations.incrementAndGet() == 1) {
                    knowledge.commit(
                            "contention", knowledge.revision(), "foreground", "session", Map.of("state", "active"));
                    return BestieLearningLifecycle.Idle.IDLE;
                }
                return BestieLearningLifecycle.Idle.BUSY;
            }));
            assertTrue(observations.get() >= 2, "CAS retry must re-read, not reuse the previous idle result");
            assertNotNull(h.schedule().pendingOccurrence());
            assertTrue(h.records.read().state().receipts().isEmpty());
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
        }
    }

    @ParameterizedTest
    @CsvSource({"active", "unknown"})
    void productionObservationDefersWithoutDispatchOrCadenceAndLaterIdleRecovers(final String state) throws Exception {
        try (final var h = new Harness(home)) {
            h.at(START);
            final var calls = new AtomicInteger();
            final var learning = h.learning(true, calls, Duration.ofHours(1));
            final var knowledge = new KnowledgeRecords(h.support.journal(), h.support.mapper());
            knowledge.commit("foreground-busy", knowledge.revision(), "foreground", "session", Map.of("state", state));
            final var live = new AtomicReference<>(hourly("r1"));
            final var authorizationReads = h.authorizationReads.get();
            try (final var controller = h.controller(learning, live)) {
                assertEquals(0, controller.tick().learning().calls());
                assertEquals(0, calls.get());
                assertEquals(authorizationReads, h.authorizationReads.get());
                assertNotNull(h.schedule().pendingOccurrence());
                assertTrue(h.records.read().state().receipts().isEmpty());
                assertTrue(knowledge.entries("learning-cadence").isEmpty());
                h.at(START.plusSeconds(60));
                knowledge.commit(
                        "foreground-idle", knowledge.revision(), "foreground", "session", Map.of("state", "idle"));
                assertEquals(1, controller.tick().learning().calls());
                assertEquals(1, calls.get());
                assertNull(h.schedule().pendingOccurrence());
                assertEquals(1, h.records.read().state().receipts().size());
                assertEquals(1, knowledge.entries("learning-cadence").size());
                assertEquals("not-due", controller.tick().learning().status());
                assertEquals(1, calls.get());
            }
        }
    }

    @Test
    void disabledAndEditedDefinitionsSupersedePendingWithoutResettingCadence() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START.plusSeconds(1));
            final var knowledge = new KnowledgeRecords(h.support.journal(), h.support.mapper());
            new BestieLearningCadence(knowledge, h.support.clock(), Duration.ofDays(1)).reserve(true);
            final var cadence = knowledge.readEntries("learning-cadence", BestieLearningCadence.State.class);
            h.work(RunStatus.BLOCKED, false);
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            h.at(START.plusSeconds(3600));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            final var pending = h.schedule().pendingOccurrence();
            assertFalse(h.coordinator.admitLearningOpportunity(null, () -> {
                throw new AssertionError("Disabled scheduling must not observe or activate learning");
            }));
            assertNull(h.schedule().pendingOccurrence());
            assertEquals(
                    pending,
                    h.records
                            .read()
                            .state()
                            .receipts()
                            .get("builtin-learning|superseded")
                            .runId());
            h.work(null, false);
            h.at(START.plusSeconds(5400));
            assertFalse(
                    h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE),
                    "Re-enable activates now");
            h.at(START.plusSeconds(7200));
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            h.at(START.plusSeconds(9000));
            assertFalse(
                    h.coordinator.admitLearningOpportunity(hourly("r2"), () -> BestieLearningLifecycle.Idle.IDLE),
                    "Edit must not replay old intervals");
            h.restart();
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r2"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertEquals(cadence, knowledge.readEntries("learning-cadence", BestieLearningCadence.State.class));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "2026-03-28T12:00:00Z,2026-03-29T01:00:00Z,2026-03-30T00:30:00Z",
        "2026-10-24T12:00:00Z,2026-10-25T00:30:00Z,2026-10-26T01:30:00Z"
    })
    void dailyTimezoneUsesGapForwardOverlapEarlierOnceAndNon24HourSpacing(
            final Instant activation, final Instant first, final Instant second) throws Exception {
        try (final var h = new Harness(home)) {
            final var daily = new BestieLearningSchedule.Definition(
                    "paris",
                    new AutomationDefinition.Trigger("daily", null, null, null, "02:30", "Europe/Paris", null, null));
            h.coordinator.acquireServingOwnership();
            h.at(activation);
            assertFalse(h.coordinator.admitLearningOpportunity(daily, () -> BestieLearningLifecycle.Idle.IDLE));
            h.at(first.minusSeconds(1));
            assertFalse(h.coordinator.admitLearningOpportunity(daily, () -> BestieLearningLifecycle.Idle.IDLE));
            h.at(first);
            assertTrue(h.coordinator.admitLearningOpportunity(daily, () -> BestieLearningLifecycle.Idle.IDLE));
            h.restart();
            h.at(first.plusSeconds(3600));
            assertFalse(
                    h.coordinator.admitLearningOpportunity(daily, () -> BestieLearningLifecycle.Idle.IDLE),
                    "Overlap is not a second occurrence");
            h.at(second.minusSeconds(1));
            assertFalse(h.coordinator.admitLearningOpportunity(daily, () -> BestieLearningLifecycle.Idle.IDLE));
            h.at(second);
            assertTrue(h.coordinator.admitLearningOpportunity(daily, () -> BestieLearningLifecycle.Idle.IDLE));
            assertNotEquals(Duration.ofHours(24), Duration.between(first, second));
            assertEquals(2, h.records.read().state().receipts().size());
        }
    }

    @Test
    void duplicateConcurrentTicksConsumeExactlyOneOccurrence() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START);
            final var ticks = IntStream.range(0, 8)
                    .mapToObj(index -> CompletableFuture.supplyAsync(() -> h.coordinator.admitLearningOpportunity(
                            hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE)))
                    .toList();
            assertEquals(1, ticks.stream().filter(CompletableFuture::join).count());
            assertEquals(1, h.records.read().state().receipts().size());
        }
    }

    @Test
    void revisionEditSupersedesBlockedOccurrenceAndNeverActivatesBeforeHighWaterMark() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START.plusSeconds(1));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            h.work(RunStatus.BLOCKED, false);
            h.at(START.plusSeconds(3600));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            final var pending = h.schedule().pendingOccurrence();
            h.at(START.plusSeconds(1800));
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r2"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertNull(h.schedule().pendingOccurrence());
            assertEquals(START.plusSeconds(3600).toString(), h.schedule().activatedAt());
            assertEquals(START.plusSeconds(3600).toString(), h.schedule().evaluatedThrough());
            assertEquals(
                    pending,
                    h.records
                            .read()
                            .state()
                            .receipts()
                            .get("builtin-learning|superseded")
                            .runId());
            h.work(null, false);
            h.restart();
            assertFalse(
                    h.coordinator.admitLearningOpportunity(hourly("r3"), () -> BestieLearningLifecycle.Idle.IDLE),
                    "Repeated edits retain the high-water mark");
            assertEquals(START.plusSeconds(3600).toString(), h.schedule().evaluatedThrough());
            h.at(START.plusSeconds(7200));
            assertTrue(h.coordinator.admitLearningOpportunity(hourly("r3"), () -> BestieLearningLifecycle.Idle.IDLE));
        }
    }

    @Test
    void pendingOlderThanCatchupExpiresWithoutDispatchEvenAfterRestart() throws Exception {
        try (final var h = new Harness(home)) {
            h.coordinator.acquireServingOwnership();
            h.at(START);
            final var pending = new CoordinatorModels.Schedule(
                    "@learning",
                    "r1",
                    START.toString(),
                    START.plus(Duration.ofHours(26)).toString(),
                    "old-occurrence",
                    START.toString(),
                    null,
                    false);
            h.publish(Map.of(), Map.of("@learning", pending), Map.of());
            h.at(START.plus(Duration.ofHours(26)));
            h.restart();
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertNull(h.schedule().pendingOccurrence());
            assertEquals("old-occurrence", h.schedule().expiredOccurrence());
            assertTrue(h.records.read().state().receipts().isEmpty());
        }
    }

    @Test
    void unownedFencedAndClosedCoordinatorsCannotConsumeLearning() throws Exception {
        try (final var h = new Harness(home)) {
            h.at(START);
            assertThrows(
                    RuntimeException.class,
                    () -> h.coordinator.admitLearningOpportunity(
                            hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
            assertTrue(h.records.read().state().schedules().isEmpty());
            h.coordinator.acquireServingOwnership();
            try (final var lease = h.coordinator.serviceGate().exclusive()) {
                lease.verify();
                h.coordinator.serviceGate().publish("drain", true, "request", false);
            }
            assertFalse(h.coordinator.admitLearningOpportunity(hourly("r1"), () -> {
                throw new AssertionError("Fenced scheduling must not observe or activate learning");
            }));
            assertTrue(h.records.read().state().schedules().isEmpty());
            h.coordinator.close();
            assertThrows(
                    RuntimeException.class,
                    () -> h.coordinator.admitLearningOpportunity(
                            hourly("r1"), () -> BestieLearningLifecycle.Idle.IDLE));
        }
    }

    @Test
    void productionCallbackRunsOneScriptedBatchAndRestartDoesNotRedispatch() throws Exception {
        try (final var h = new Harness(home)) {
            h.at(START);
            final var calls = new AtomicInteger();
            final var learning = h.learning(true, calls, Duration.ofHours(1));
            final var live = new AtomicReference<>(hourly("r1"));
            try (final var controller = h.controller(learning, live)) {
                assertEquals(1, controller.tick().learning().calls());
                assertEquals(1, calls.get());
                assertEquals("not-due", controller.tick().learning().status());
                assertEquals(
                        1,
                        new KnowledgeRecords(h.support.journal(), h.support.mapper())
                                .entries("learning-cadence")
                                .size());
            }
            h.coordinator = h.newCoordinator();
            try (final var restarted = h.controller(learning, live)) {
                assertEquals("not-due", restarted.tick().learning().status());
                assertEquals(1, calls.get());
                h.append("Prefer focused unit tests.");
                h.at(START.plus(Duration.ofHours(1)));
                assertEquals(1, restarted.tick().learning().calls());
                assertEquals(2, calls.get());
            }
        }
    }

    @Test
    void dueScheduleDoesNotGrantConsentAndDefaultDisabledDoesNotReserveCadence() throws Exception {
        try (final var h = new Harness(home)) {
            h.at(START);
            final var calls = new AtomicInteger();
            final var learning = h.learning(false, calls, Duration.ofHours(1));
            final var live = new AtomicReference<BestieLearningSchedule.Definition>();
            final var knowledge = new KnowledgeRecords(h.support.journal(), h.support.mapper());
            knowledge.commit(
                    "abandoned-stage",
                    knowledge.revision(),
                    "learner-staging-manifest",
                    "abandoned",
                    new BestieLearningStaging.Manifest(
                            "abandoned",
                            "a".repeat(64),
                            100,
                            START.toEpochMilli(),
                            START.plusSeconds(60).toEpochMilli(),
                            false));
            try (final var controller = h.controller(learning, live)) {
                assertEquals("schedule-disabled", controller.tick().learning().status());
                assertTrue(
                        learning.stagingDebt().isEmpty(), "Disabled scheduling still cleans independent staging debt");
                assertEquals(0, h.authorizationReads.get(), "Disabled callback must not resolve spending authority");
                assertTrue(h.records.read().state().schedules().isEmpty());
                live.set(hourly("r1"));
                assertEquals("not-authorized", controller.tick().learning().status());
                assertEquals(0, calls.get());
                assertTrue(new KnowledgeRecords(h.support.journal(), h.support.mapper())
                        .entries("learning-cadence")
                        .isEmpty());
                assertEquals("not-due", controller.tick().learning().status(), "Denied occurrence still consumed");
            }
        }
    }

    @Test
    void dueCalendarCannotBypassDurableCadenceOrFreshForegroundObservation() throws Exception {
        try (final var h = new Harness(home)) {
            h.at(START);
            final var calls = new AtomicInteger();
            final var learning = h.learning(true, calls, Duration.ofDays(1));
            final var live = new AtomicReference<>(hourly("r1"));
            try (final var controller = h.controller(learning, live)) {
                assertEquals(1, controller.tick().learning().calls());
                h.append("Use a focused test.");
                h.at(START.plus(Duration.ofHours(1)));
                assertEquals("not-due", controller.tick().learning().status(), "Cadence, not calendar, denies");
                assertEquals(
                        2, h.records.read().state().receipts().size(), "Due receipt consumed before cadence denial");
                assertEquals(1, calls.get());
                h.at(START.plus(Duration.ofDays(1)));
                final var knowledge = new KnowledgeRecords(h.support.journal(), h.support.mapper());
                knowledge.commit(
                        "foreground-unknown",
                        knowledge.revision(),
                        "foreground",
                        "session",
                        Map.of("state", "unknown"));
                assertEquals("not-due", controller.tick().learning().status());
                assertNotNull(h.schedule().pendingOccurrence());
                assertEquals(2, h.records.read().state().receipts().size());
                assertEquals(1, calls.get());
                assertEquals(1, knowledge.entries("learning-cadence").size());
                knowledge.commit(
                        "foreground-idle", knowledge.revision(), "foreground", "session", Map.of("state", "idle"));
                h.at(START.plus(Duration.ofDays(1)).plusSeconds(60));
                assertEquals(1, controller.tick().learning().calls(), "Deferred occurrence admits before next due");
                assertEquals(2, calls.get());
                assertNull(h.schedule().pendingOccurrence());
                assertEquals(3, h.records.read().state().receipts().size());
                assertEquals("not-due", controller.tick().learning().status());
            }
        }
    }

    private static BestieLearningSchedule.Definition hourly(final String revision) {
        return new BestieLearningSchedule.Definition(
                revision,
                new AutomationDefinition.Trigger("interval", null, START.toString(), "PT1H", null, null, null, null));
    }

    private static final class Harness implements AutoCloseable {
        private final Path home;
        private final ArtifactTestSupport support;
        private final CoordinatorRecords records;
        private final AtomicInteger authorizationReads = new AtomicInteger();
        private BestieCoordinator coordinator;

        private Harness(final Path home) {
            this.home = home;
            support = new ArtifactTestSupport(home);
            records = new CoordinatorRecords(support.journal(), support.mapper());
            coordinator = newCoordinator();
        }

        private BestieCoordinator newCoordinator() {
            return new BestieCoordinator(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    () -> new CoordinatorModels.Catalog("config", Map.of(), Map.of()),
                    new AdmissionAuthority() {
                        @Override
                        public Pin authorize(
                                final CoordinatorModels.Catalog catalog,
                                final String taskId,
                                final TaskDefinition task,
                                final Map<String, TaskDefinition.Value> inputs) {
                            throw new AssertionError("Learning is not task authority");
                        }

                        @Override
                        public void revalidate(final CoordinatorModels.RunSpec spec) {
                            throw new AssertionError("No task dispatch");
                        }
                    },
                    WorkerLauncher.create(
                            home.resolve("control"),
                            support.mapper(),
                            () -> {
                                throw new AssertionError("No executable resolution or worker launch");
                            },
                            TestBestieEmitter.DISCARD),
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    1,
                    4,
                    null,
                    TestBestieEmitter.DISCARD);
        }

        private void at(final Instant instant) {
            support.clock().set(instant.toEpochMilli());
        }

        private void restart() {
            coordinator.close();
            support.journal().checkpoint();
            coordinator = newCoordinator();
            coordinator.acquireServingOwnership();
        }

        private CoordinatorModels.Schedule schedule() {
            return records.read().state().schedules().get("@learning");
        }

        private void publish(
                final Map<String, CoordinatorModels.Run> runs,
                final Map<String, CoordinatorModels.Schedule> schedules,
                final Map<String, CoordinatorModels.Receipt> receipts) {
            final var loaded = records.read();
            records.publish(
                    loaded.revision(), new CoordinatorModels.Commit(runs, schedules, receipts, loaded.terminals()));
        }

        private void work(final RunStatus status, final boolean claims) {
            final var spec = new CoordinatorModels.RunSpec(
                    "task",
                    "r1",
                    "config",
                    null,
                    Map.of(),
                    Map.of(),
                    List.of("project"),
                    START.toString(),
                    new RunBudgetLedger.Limits(START.plus(Duration.ofDays(200)).toString(), 1, 1, 100, 100, 0),
                    "reminder",
                    "fixture");
            final var runs = status == null
                    ? Map.<String, CoordinatorModels.Run>of()
                    : Map.of(
                            "held",
                            new CoordinatorModels.Run(
                                    "held", spec, "test", "test", status, 0, 0, claims, false, null, null, 0, null,
                                    null, null, null, null, Map.of(), null));
            publish(
                    runs,
                    records.read().state().schedules(),
                    records.read().state().receipts());
        }

        private void append(final String text) throws Exception {
            final var path = home.resolve("sources/session.jsonl");
            Files.writeString(
                    path,
                    Files.readString(path) + support.mapper().toString(SessionEntry.of(1, "user", text, null, null))
                            + "\n");
            Files.setLastModifiedTime(path, FileTime.from(START.minus(Duration.ofHours(1))));
        }

        private BestieLearningLifecycle learning(
                final boolean consent, final AtomicInteger calls, final Duration interval) throws Exception {
            final var knowledge = new KnowledgeRecords(support.journal(), support.mapper());
            final var sources = new LearningSources(knowledge, support.mapper());
            final var destination = new KnowledgePolicy.Destination("scripted", "local");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "r1",
                    List.of(destination),
                    true,
                    true,
                    START.plus(Duration.ofDays(7)).toEpochMilli())));
            final var sourceHome = Files.createDirectory(home.resolve("sources"));
            sources.registerRealSession(
                    "register",
                    knowledge.revision(),
                    new LearningSources.Setup("root", "r1", policy, true, false),
                    sourceHome,
                    "session",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), "session", "turn", false));
            final var path = sourceHome.resolve("session.jsonl");
            Files.writeString(
                    path,
                    support.mapper().toString(SessionEntry.of(0, "user", "Prefer short names.", null, null)) + "\n");
            Files.setLastModifiedTime(path, FileTime.from(START.minus(Duration.ofHours(1))));
            final var reviewed = new BestieLearningService.Authorization(
                    "owner",
                    true,
                    BestieKnowledgeService.Mode.AUTOMATIC,
                    destination,
                    10,
                    100000,
                    100000,
                    1,
                    8,
                    1024,
                    null,
                    0);
            final var authority = new BestieLearningAuthority(knowledge, support.clock(), () -> {
                authorizationReads.incrementAndGet();
                return reviewed;
            });
            if (consent) {
                authority.authorize("consent", knowledge.revision(), "owner", reviewed, START.plus(Duration.ofDays(7)));
            }
            return new BestieLearningLifecycle(
                    knowledge,
                    sources,
                    new BestieKnowledgeService(knowledge),
                    support.mapper(),
                    support.clock(),
                    home.resolve("learner.lock"),
                    authority,
                    (request, dispatch) -> {
                        dispatch.run();
                        calls.incrementAndGet();
                        return new BestieLearningService.ProviderResponse(
                                "{\"candidates\":[],\"reason\":\"no-knowledge\"}", 100, 10);
                    },
                    () -> BestieLearningLifecycle.Idle.UNKNOWN,
                    interval);
        }

        private BestieController controller(
                final BestieLearningLifecycle learning, final AtomicReference<BestieLearningSchedule.Definition> live) {
            final var mapper = support.mapper();
            final var journal = support.journal();
            final var clock = support.clock();
            final var knowledge = new KnowledgeRecords(journal, mapper);
            final var sources = new LearningSources(knowledge, mapper);
            final var config = mapper.fromString(
                    CodingAgentConfiguration.class,
                    mapper.toString(Map.of("storageHome", home.toString(), "workingDir", home.toString())));
            final var store = new FileSessionStore(config, mapper, clock);
            final var sessions = new BestieTaskSessionRetention(
                    knowledge,
                    sources,
                    store,
                    coordinator.serviceGate(),
                    mapper,
                    clock,
                    () -> new BestieTaskSessionRetention.Holds(knowledge.revision(), Set.of()));
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    reports,
                    new BestieRunRetention(journal, mapper, clock, 4),
                    sessions,
                    new BestieForegroundSessionRetention(
                            knowledge, sources, store, coordinator.serviceGate(), mapper, clock),
                    clock,
                    RetentionRules::defaults);
            final var inbox = new InboxService(
                    journal, mapper, clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
            return new BestieControllerProducer()
                    .controller(
                            coordinator,
                            new BestieRunDelivery(journal, mapper, inbox, clock, TestBestieEmitter.DISCARD),
                            learning,
                            new BestieLearningSchedule(live::get),
                            journal,
                            mapper,
                            pending -> new BestieController.MaintenanceActions(
                                    maintenance, maintenance::nextDeadline, maintenance::compactOnStartup),
                            new ReportPrivacyService(
                                    journal,
                                    mapper,
                                    reports,
                                    inbox,
                                    BestieOwnedSessionPurge.forFileStore(knowledge, coordinator.serviceGate(), store),
                                    coordinator::reportPrivacyCancellation),
                            new ServiceControlServer(
                                    coordinator.serviceGate(),
                                    coordinator::drainService,
                                    coordinator::serviceWorkersKnownEmpty,
                                    coordinator::verifyServiceOwnership));
        }

        @Override
        public void close() {
            try (support;
                    final var owned = coordinator) {
                assertNotNull(owned, "Harness must own its coordinator until cleanup");
                // No child process is ever launched by these fixtures.
            }
        }
    }
}
