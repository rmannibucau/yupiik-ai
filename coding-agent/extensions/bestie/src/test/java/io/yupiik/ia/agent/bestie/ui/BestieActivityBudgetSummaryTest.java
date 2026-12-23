/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningLimitsConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningRequestPolicy;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.learning.BestieLearningCadence;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieActivityBudgetSummaryTest {
    @Test
    void joinsActualLedgersAndCommittedSchedulesWithoutActivatingClientsOrMutating(@TempDir final Path home)
            throws IOException {
        // This fixture admits only serialization beans, not provider clients or application services.
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            ledger.pinMonetaryLimits(
                    "price",
                    "run",
                    new RunBudgetLedger.MonetaryLimits("USD", 5000, 10000, 2, "1970-01-03T00:00:00Z", "reviewed"));
            ledger.open("open", "run", new RunBudgetLedger.Limits("1970-01-03T00:00:00Z", 3, 10, 1000, 500, 20));
            ledger.beginInvocation("invocation", "run");
            ledger.reserveRequest("reserve-old", "run", "old", 100, 50);
            support.clock().set(86400000);
            ledger.reserveRequest("reserve-today", "run", "today", 100, 50);
            ledger.settleRequest("settle", "run", "today", 40, 20);
            put(support, "learner-attempt", "old", attempt("old", "1970-01-01", true, 80, 200, "HARD_QUALIFIED"));
            put(support, "learner-attempt", "today", attempt("today", "1970-01-02", true, 100, 300, "HARD_QUALIFIED"));
            put(support, "learner-attempt", "today", attempt("today", "1970-01-02", false, 50, 100, "HARD_QUALIFIED"));
            put(
                    support,
                    "learner-attempt",
                    "settled-old",
                    attempt("settled-old", "1970-01-01", false, 900, 900, "HARD_QUALIFIED"));
            put(
                    support,
                    "learner-assessed",
                    "assessment",
                    Map.of(
                            "status",
                            "assessed-no-change",
                            "atEpochMilli",
                            1234,
                            "chunk",
                            Map.of("evidence", List.of(Map.of("text", "private-transcript")))));
            put(support, "learning-cadence", "current", new BestieLearningCadence.State(1, 1000, 61000));
            put(
                    support,
                    "coordinator",
                    "current",
                    new CoordinatorRecords.SeparatedCommit(
                            Map.of("wait", run("wait", RunStatus.WAITING), "work", run("work", RunStatus.RUNNING)),
                            Map.of(
                                    "task",
                                    new CoordinatorModels.Schedule(
                                            "task",
                                            "r1",
                                            "1970-01-01T00:00:00Z",
                                            "1970-01-02T00:00:00Z",
                                            "occurrence-task",
                                            "1970-01-01T23:59:00Z",
                                            null,
                                            true),
                                    "@learning",
                                    new CoordinatorModels.Schedule(
                                            "@learning",
                                            "r2",
                                            "1970-01-01T00:00:00Z",
                                            "1970-01-02T00:00:00Z",
                                            "occurrence-learning",
                                            "1970-01-02T00:00:00Z",
                                            null,
                                            false)),
                            Map.of(),
                            Map.of(),
                            Map.of(),
                            Set.of("wait", "work"),
                            2));
            // Deliberately unreadable unrelated blobs: refresh must not scan sources, transcripts or responses.
            final var source = put(support, "learner-response", "unrelated", Map.of("text", "private-transcript"));
            final var directory = home.resolve("journal");
            Files.delete(directory.resolve("blobs").resolve(source.digests().getFirst()));
            final var before = files(directory);
            final var summary = summary(support);
            final var first = summary.get();
            final var learning = object(first.get("learning"));
            assertEquals(2L, metric(learning, "requests", "charged"));
            assertEquals(80L, metric(learning, "tokens", "reserved"));
            assertEquals(50L, metric(learning, "tokens", "consumed"));
            assertEquals(370L, metric(learning, "tokens", "remaining"));
            assertEquals(200L, metric(learning, "micros", "uncertain"));
            assertEquals(700L, metric(learning, "micros", "remaining"));
            assertEquals("unknown", object(learning.get("assessment")).get("status"));
            final var assessment = object(learning.get("assessmentReceipts"));
            assertEquals(1, assessment.get("recordedReceipts"));
            assertEquals("1970-01-01T00:00:01.234Z", assessment.get("asOf"));
            assertNull(assessment.get("backlog"));
            assertNull(assessment.get("capacityBlocked"));
            assertEquals("unknown-current-context-not-revalidated", assessment.get("freshness"));
            final var tasks = object(first.get("tasks"));
            assertEquals(100L, metric(tasks, "inputTokens", "reserved"));
            assertEquals(40L, metric(tasks, "inputTokens", "consumed"));
            assertEquals(860L, metric(tasks, "inputTokens", "remaining"));
            assertEquals(300L, metric(tasks, "moneyEnvelopeMicros", "reserved"));
            assertEquals(120L, metric(tasks, "moneyEnvelopeMicros", "consumed"));
            assertEquals(9580L, metric(tasks, "moneyEnvelopeMicros", "remaining"));
            final var schedules = object(first.get("schedules"));
            assertEquals(1L, schedules.get("activeWorkerSlots"));
            assertNull(schedules.get("nextTaskOccurrence"));
            assertNull(schedules.get("nextLearningOccurrence"));
            assertEquals(2, ((List<?>) schedules.get("records")).size());
            assertTrue(schedules.toString().contains("occurrence-learning"));
            assertEquals(
                    "1970-01-01T00:01:01Z",
                    object(schedules.get("learningCadence")).get("nextEligible"));
            assertEquals(first, summary.get());
            assertFalse(first.toString().contains("private-"));
            assertEquals(before, files(directory));

            // All clients receive the same Activity fields; the run join must preserve this DTO unchanged.
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            final var observation = new BestieActivityObservations(
                            () -> support.journal().inspect(BestieJournal.Inspection::snapshot),
                            inbox,
                            support.clock(),
                            BestieActivity.Work::unavailable,
                            BestieActivityObservations.Inventory::unknown,
                            () -> new BestieActivityObservations.Retention("config", "P7D", "PT2S"))
                    .observeBudgets(summary)
                    .observeOwners(() -> Map.of("storageRetention", Map.of("status", "preserved")));
            final var port = new BestieActivityPage(
                    new BestieServicePages(support.mapper(), support.journal()).activity(observation), noRuns());
            final var owner = new BestieManagement.Owner("owner");
            final var management = new BestieManagement(Map.of("activity", port));
            final var shared =
                    management.read(owner, "activity", "").toCompletableFuture().join();
            assertEquals(first, shared.rows().getFirst().fields().get("budgets"));
            assertEquals(
                    "preserved",
                    object(object(shared.rows().getFirst().fields().get("owners"))
                                    .get("storageRetention"))
                            .get("status"));
            assertThrows(NullPointerException.class, () -> management.read(null, "activity", ""));
            assertThrows(BestieManagement.UnavailableException.class, () -> port.mutate(owner, null));
            assertEquals(before, files(directory));
            support.clock().set(0);
            final var rollback = object(summary.get().get("tasks"));
            assertEquals(true, rollback.get("clockRollback"));
            assertEquals("1970-01-02", rollback.get("day"));
            assertEquals(140L, metric(rollback, "inputTokens", "charged"));
            assertEquals(before, files(directory));
        }
    }

    @Test
    void configuredFreeModeIsUnqualifiedEvenBeforeFirstAttemptAndZeroMoneyIsNotABlockingReason(
            @TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            support.journal().snapshot(); // Initialize the real empty committed journal, outside observation.
            final var learning = object(summary(support, true).get().get("learning"));
            assertEquals("UNQUALIFIED", learning.get("tokenQualification"));
            assertNull(object(learning.get("tokens")).get("remaining"));
            assertEquals(0L, metric(learning, "requests", "charged"));
            assertEquals(List.of(), learning.get("capacityReasons"));
        }
    }

    @Test
    void projectsPerRunBoundsWithoutInventingUnpinnedDailyCapacityAndShowsPinnedMoneyBeforeDispatch(
            @TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.open("open", "run", new RunBudgetLedger.Limits("1970-01-03T00:00:00Z", 3, 10, 1000, 500, 20));
            ledger.beginInvocation("invocation", "run");
            ledger.reserveRequest("reserve", "run", "request", 100, 50);
            var tasks = object(summary(support).get().get("tasks"));
            assertEquals("unknown", tasks.get("status"));
            assertNull(tasks.get("requests"));
            final var run = object(((List<?>) tasks.get("runs")).getFirst());
            assertEquals(2L, run.get("remainingInvocations"));
            assertEquals(9L, run.get("remainingRequests"));
            assertEquals(900L, metric(run, "inputTokens", "remaining"));
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            ledger.pinMonetaryLimits(
                    "price",
                    "notDispatched",
                    new RunBudgetLedger.MonetaryLimits("USD", 5000, 10000, 2, "1970-01-03T00:00:00Z", "reviewed"));
            tasks = object(summary(support).get().get("tasks"));
            assertEquals(100L, metric(tasks, "inputTokens", "charged")); // Undated usage is retained.
            assertEquals(
                    "unknown", object(tasks.get("moneyEnvelopeMicros")).get("status")); // No price for historical run.
        }
        try (final var support = new ArtifactTestSupport(home.resolve("fresh"))) {
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            ledger.pinMonetaryLimits(
                    "price",
                    "notDispatched",
                    new RunBudgetLedger.MonetaryLimits("USD", 5000, 10000, 2, "1970-01-03T00:00:00Z", "reviewed"));
            final var tasks = object(summary(support).get().get("tasks"));
            assertEquals(10000L, metric(tasks, "moneyEnvelopeMicros", "ceiling"));
            assertEquals(10000L, metric(tasks, "moneyEnvelopeMicros", "remaining"));
        }
    }

    @Test
    void mixesLegacyHardAccountingWithObservedModeWithoutChargingObservedTokens(@TempDir final Path home)
            throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            ledger.pinMonetaryLimits(
                    "price",
                    "legacy",
                    new RunBudgetLedger.MonetaryLimits("USD", 5000, 10000, 2, "1970-01-03T00:00:00Z", "reviewed"));
            ledger.open(
                    "open", "observed", new RunBudgetLedger.Limits("1970-01-03T00:00:00Z", 3, 10, 100, 50, 20, true));
            ledger.beginInvocation("invocation", "observed");
            ledger.reserveRequest("reserve-open", "observed", "open-request", 0, 0);
            support.clock().set(Duration.ofDays(1).toMillis());
            ledger.reserveRequest("reserve-observed", "observed", "observed-request", 0, 0);
            ledger.settleRequest("settle", "observed", "observed-request", 120, 60);
            support.journal()
                    .commit(
                            "legacy-budget",
                            support.journal().snapshot().revision(),
                            "run-budget",
                            "legacy",
                            legacyBudget());

            final var directory = home.resolve("journal");
            final var before = files(directory);
            final var tasks = object(summary(support).get().get("tasks"));
            assertEquals("last-recorded", tasks.get("status"));
            assertEquals(2L, metric(tasks, "requests", "consumed"));
            assertEquals(1L, metric(tasks, "requests", "reserved")); // Prior-day observed request still takes a slot.
            assertEquals(7L, metric(tasks, "requests", "remaining"));
            assertEquals(40L, metric(tasks, "inputTokens", "charged"));
            assertEquals(20L, metric(tasks, "outputTokens", "charged"));
            assertEquals(120L, metric(tasks, "moneyEnvelopeMicros", "charged"));
            assertEquals(9880L, metric(tasks, "moneyEnvelopeMicros", "remaining"));

            final var observed = taskRun(tasks, "observed");
            assertEquals(true, observed.get("costBudgetDisabled"));
            assertEquals(2, observed.get("requests"));
            assertEquals(8L, observed.get("remainingRequests"));
            assertEquals(120L, metric(observed, "inputTokens", "observed"));
            assertEquals(60L, metric(observed, "outputTokens", "observed"));
            assertEquals(100L, metric(observed, "inputTokens", "target"));
            assertNull(metric(observed, "inputTokens", "reserved"));
            assertNull(metric(observed, "inputTokens", "ceiling"));
            assertNull(metric(observed, "inputTokens", "remaining"));
            assertEquals("unknown", metric(observed, "moneyEnvelopeMicros", "status"));
            assertNull(metric(observed, "moneyEnvelopeMicros", "charged"));

            final var legacy = taskRun(tasks, "legacy");
            assertEquals(false, legacy.get("costBudgetDisabled"));
            assertEquals(2L, legacy.get("remainingInvocations"));
            assertEquals(19L, legacy.get("remainingToolCalls"));
            assertEquals(960L, metric(legacy, "inputTokens", "remaining"));
            assertEquals(4880L, metric(legacy, "moneyEnvelopeMicros", "remaining"));
            assertEquals(before, files(directory));
        }
    }

    @Test
    void estimatedUsageShowsTargetsAndUnknownRequestsWithoutHardHeadroom(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, Long.MAX_VALUE, Long.MAX_VALUE));
            ledger.open(
                    "open",
                    "estimated",
                    new RunBudgetLedger.Limits("1970-01-03T00:00:00Z", 3, 10, 100, 50, 20, false, true));
            ledger.beginInvocation("invocation", "estimated");
            ledger.reserveRequest("unknown", "estimated", "unknown", 0, 0);
            ledger.reserveRequest("observed", "estimated", "observed", 0, 0);
            ledger.settleRequest("receipt", "estimated", "observed", 120, 60);
            final var tasks = object(summary(support).get().get("tasks"));
            final var run = taskRun(tasks, "estimated");
            assertEquals("estimated-token-targets-not-hard-ceilings", run.get("status"));
            assertEquals(1L, run.get("requestsWithoutObservedUsage"));
            assertEquals(120L, metric(run, "inputTokens", "observed"));
            assertEquals(100L, metric(run, "inputTokens", "target"));
            assertNull(metric(run, "inputTokens", "ceiling"));
            assertNull(metric(run, "inputTokens", "reserved"));
            assertNull(metric(run, "moneyEnvelopeMicros", "charged"));
        }
    }

    @Test
    void historicalUnpricedHardDispatchIsNotReconciledByDayRollover(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            ledger.open("open", "unpriced", new RunBudgetLedger.Limits("1970-01-03T00:00:00Z", 3, 10, 1000, 500, 20));
            ledger.beginInvocation("invocation", "unpriced");
            ledger.reserveRequest("reserve", "unpriced", "request", 100, 50);
            ledger.settleRequest("settle", "unpriced", "request", 40, 20);
            support.clock().set(Duration.ofDays(1).toMillis());
            ledger.pinMonetaryLimits(
                    "price",
                    "future",
                    new RunBudgetLedger.MonetaryLimits("USD", 5000, 10000, 2, "1970-01-03T00:00:00Z", "reviewed"));

            final var tasks = object(summary(support).get().get("tasks"));
            assertEquals("last-recorded", tasks.get("status"));
            assertEquals(0L, metric(tasks, "requests", "charged"));
            assertEquals(1000L, metric(tasks, "inputTokens", "remaining"));
            assertEquals("unknown", metric(tasks, "moneyEnvelopeMicros", "status"));
            assertNull(metric(tasks, "moneyEnvelopeMicros", "remaining"));
        }
    }

    @Test
    void freeAndPaidRequestAccountingNeverTurnsZeroTokenLedgerIntoKnownUsage(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            put(support, "learner-attempt", "free", attempt("free", "1970-01-01", false, 0, 0, "UNQUALIFIED"));
            put(support, "learner-attempt", "paid", attempt("paid", "1970-01-01", true, 0, 400, "UNQUALIFIED"));
            final var result = summary(support).get();
            final var learning = object(result.get("learning"));
            assertEquals("UNQUALIFIED", learning.get("tokenQualification"));
            assertEquals("unknown", object(learning.get("tokens")).get("status"));
            assertNull(object(learning.get("tokens")).get("consumed"));
            assertNull(object(learning.get("tokens")).get("remaining"));
            assertEquals(2L, metric(learning, "requests", "charged"));
            assertEquals(400L, metric(learning, "micros", "reserved"));
            assertEquals(600L, metric(learning, "micros", "remaining"));
            assertEquals("unknown", object(result.get("tasks")).get("status"));
            assertNull(object(result.get("schedules")).get("activeWorkerSlots"));
        }
    }

    @Test
    void missingUnsafeAndInterruptedJournalsStayUnknownAndUnrepaired(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            final var summary = summary(support);
            assertEquals("unknown", object(summary.get().get("learning")).get("status"));
            assertFalse(Files.exists(home.resolve("journal")));
            final var entry = put(
                    support,
                    "learner-attempt",
                    "attempt",
                    attempt("attempt", "1970-01-01", true, 100, 200, "HARD_QUALIFIED"));
            final var directory = home.resolve("journal");
            final var blob = directory.resolve("blobs").resolve(entry.digests().getFirst());
            Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-r--r--"));
            assertEquals("unknown", object(summary.get().get("learning")).get("status"));
            assertEquals(PosixFilePermissions.fromString("rw-r--r--"), Files.getPosixFilePermissions(blob));
            Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
            final var journalFile = directory.resolve("journal.bin");
            Files.write(journalFile, new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
            final var before = files(directory);
            assertEquals("unknown", object(summary.get().get("learning")).get("status"));
            assertEquals(before, files(directory));
        }
    }

    @Test
    void largeJournalUsesLatestRelevantStateRatherThanAnEntryPrefix(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            put(
                    support,
                    "learner-attempt",
                    "attempt",
                    attempt("attempt", "1970-01-01", true, 80, 200, "HARD_QUALIFIED"));
            new RunBudgetLedger(support.journal(), support.clock())
                    .pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            var revision = support.journal().snapshot().revision();
            final var unrelated = support.mapper().toBytes(Map.of("text", "not accounting metadata"));
            final var superseded = new byte[] {0}; // Malformed historical versions must not be decoded.
            for (int i = 0; i < 512; i++) {
                final var entry = i % 2 == 0
                        ? support.journal()
                                .commit("churn-" + i, revision, "learner-response", "unrelated-" + i, unrelated)
                        : support.journal().commit("churn-" + i, revision, "learner-attempt", "attempt", superseded);
                revision = entry.sequence();
            }
            final var settled = put(
                    support,
                    "learner-attempt",
                    "attempt",
                    attempt("attempt", "1970-01-01", false, 50, 100, "HARD_QUALIFIED"));
            final var result = summary(support).get();
            assertEquals(settled.sequence(), result.get("revision"));
            final var learning = object(result.get("learning"));
            assertEquals(1L, metric(learning, "requests", "charged"));
            assertEquals(50L, metric(learning, "tokens", "consumed"));
            assertEquals(0L, metric(learning, "tokens", "reserved"));
            assertEquals(10L, metric(object(result.get("tasks")), "requests", "remaining"));
        }
    }

    @Test
    void absentPrimitiveCountersAreUnknownNotDefaultedToZero(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            put(
                    support,
                    "learner-attempt",
                    "attempt",
                    Map.of(
                            "id",
                            "attempt",
                            "day",
                            "1970-01-01",
                            "state",
                            "KNOWN",
                            "tokenQualification",
                            "HARD_QUALIFIED"));
            final var learning = object(summary(support).get().get("learning"));
            assertEquals("unknown", learning.get("status"));
            assertFalse(learning.containsKey("requests"));
            assertFalse(learning.containsKey("micros"));
        }
    }

    @Test
    void unsupportedTaskCodecIsUnknownNotPrefixTotals(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            new RunBudgetLedger(support.journal(), support.clock())
                    .pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            support.journal().commit("unsupported", 1, "run-budget", "run", new byte[] {0, 0, 0, 99});
            assertEquals("unknown", object(summary(support).get().get("tasks")).get("status"));
        }
    }

    @Test
    void boundedAttemptsAndUnsupportedSchedulesDoNotHideIndependentMetadata(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            new RunBudgetLedger(support.journal(), support.clock())
                    .pinDailyLimits("daily", new RunBudgetLedger.DailyLimits("UTC", 10, 1000, 500));
            put(support, "learner-assessed", "receipt", Map.of("status", "handled", "atEpochMilli", 1234));
            put(support, "coordinator", "current", Map.of("contentVersion", 99));
            put(support, "learning-cadence", "current", new BestieLearningCadence.State(1, 1000, 61000));
            for (int i = 0; i < 65; i++) {
                final var id = "a" + i;
                put(support, "learner-attempt", id, attempt(id, "1970-01-01", true, 1, 1, "HARD_QUALIFIED"));
            }
            final var result = summary(support).get();
            final var learning = object(result.get("learning"));
            assertEquals("unknown", learning.get("status"));
            assertFalse(learning.containsKey("requests"));
            assertEquals(1, object(learning.get("assessmentReceipts")).get("recordedReceipts"));
            assertEquals(10L, metric(object(result.get("tasks")), "requests", "remaining"));
            final var schedules = object(result.get("schedules"));
            assertEquals("unknown", schedules.get("status"));
            assertEquals(
                    "1970-01-01T00:01:01Z",
                    object(schedules.get("learningCadence")).get("nextEligible"));
        }
    }

    @Test
    void missingAssessmentDoesNotHideAvailableAccountingAndConfigurationFailureDoesNotInventCeilings(
            @TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            put(
                    support,
                    "learner-attempt",
                    "attempt",
                    attempt("attempt", "1970-01-01", true, 100, 1200, "HARD_QUALIFIED"));
            final var receipt =
                    put(support, "learner-assessed", "receipt", Map.of("status", "handled", "atEpochMilli", 1234));
            Files.delete(home.resolve("journal/blobs").resolve(receipt.digests().getFirst()));
            final var learning = object(summary(support).get().get("learning"));
            assertEquals(1200L, metric(learning, "micros", "reserved"));
            assertEquals(0L, metric(learning, "micros", "remaining"));
            assertTrue(((List<?>) learning.get("capacityReasons")).contains("configured-daily-budget-exhausted"));
            assertEquals("unknown", object(learning.get("assessmentReceipts")).get("status"));
            final var withoutConfig = new BestieActivityBudgetSummary(
                            support.journal(),
                            support.mapper(),
                            support.clock(),
                            () -> {
                                throw new SecurityException("private config");
                            },
                            () -> new CoordinatorModels.Catalog("config", Map.of(), Map.of()),
                            1)
                    .get();
            final var accounting = object(withoutConfig.get("learning"));
            assertEquals(1200L, metric(accounting, "micros", "reserved"));
            assertNull(object(accounting.get("micros")).get("remaining"));
            assertFalse(withoutConfig.toString().contains("private config"));
        }
    }

    private BestieActivityBudgetSummary summary(final ArtifactTestSupport support) {
        return summary(support, false);
    }

    private BestieActivityBudgetSummary summary(final ArtifactTestSupport support, final boolean free) {
        return new BestieActivityBudgetSummary(
                support.journal(),
                support.mapper(),
                support.clock(),
                () -> {
                    final var limits = new BestieLearningLimitsConfiguration(
                            4L, 6000L, 1000L, 10L, 500L, 500L, "PT1M", null, null, free ? 0L : 1000L, null);
                    final var policy = free
                            ? new BestieLearningRequestPolicy(
                                    BestieLearningRequestPolicy.Mode.FREE_REQUEST_COUNT,
                                    "provider",
                                    "model",
                                    "https://example.com/v1/chat/completions",
                                    BestieLearningRequestPolicy.Billing.FREE,
                                    false,
                                    32768,
                                    60,
                                    0,
                                    0,
                                    null,
                                    null,
                                    null)
                            : null;
                    return new BestieConfigurationService.Resolved(
                            Map.of(),
                            Map.of(),
                            new BestieConfigurationService.Snapshot(
                                    "base", "overlay", "config", Map.of(), Map.of(), Map.of()),
                            null,
                            new BestieConfiguration(
                                    1,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    new BestieLearningConfiguration(
                                            Map.of(), null, null, List.of(), true, limits, null, "UTC", policy, null),
                                    Map.of()));
                },
                () -> new CoordinatorModels.Catalog("config", Map.of(), Map.of()),
                1);
    }

    private BestieLearningService.Attempt attempt(
            final String id,
            final String day,
            final boolean uncertain,
            final long tokens,
            final long micros,
            final String qualification) {
        return new BestieLearningService.Attempt(
                id,
                "assessment-" + id,
                day,
                uncertain ? BestieLearningService.AttemptState.UNCERTAIN : BestieLearningService.AttemptState.KNOWN,
                tokens,
                micros,
                "private-authorization",
                null,
                null,
                qualification,
                micros,
                0,
                false);
    }

    private BestieJournal.Entry put(
            final ArtifactTestSupport support, final String kind, final String id, final Object value) {
        final var revision = support.journal().snapshot().revision();
        return support.journal()
                .commit(
                        "entry-" + revision,
                        revision,
                        kind,
                        id,
                        support.mapper().toBytes(value));
    }

    private CoordinatorModels.Run run(final String id, final RunStatus status) {
        return new CoordinatorModels.Run(
                id,
                null,
                null,
                null,
                status,
                1,
                1,
                true,
                false,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                "private-reason");
    }

    private Object metric(final Map<String, Object> section, final String metric, final String key) {
        return object(section.get(metric)).get(key);
    }

    private Map<String, Object> taskRun(final Map<String, Object> tasks, final String id) {
        return ((List<?>) tasks.get("runs"))
                .stream()
                        .map(row -> object(row))
                        .filter(row -> id.equals(row.get("runId")))
                        .findFirst()
                        .orElseThrow();
    }

    private byte[] legacyBudget() throws IOException {
        try (final var bytes = new ByteArrayOutputStream();
                final var output = new DataOutputStream(bytes)) {
            output.writeInt(3);
            output.writeUTF("settle|legacy-request|40|20");
            output.writeUTF("legacy");
            output.writeUTF("1970-01-03T00:00:00Z");
            output.writeInt(3); // Max invocations.
            output.writeInt(10); // Max requests.
            output.writeLong(1000); // Max input tokens.
            output.writeLong(500); // Max output tokens.
            output.writeLong(20); // Max tool calls; v3 has no cost-mode flag after this field.
            output.writeInt(1); // Invocations.
            output.writeLong(1); // Tool calls.
            output.writeInt(1); // Request count.
            output.writeUTF("legacy-request");
            output.writeLong(40);
            output.writeLong(20);
            output.writeBoolean(true);
            output.writeUTF("1970-01-02"); // Request date.
            output.writeUTF("1970-01-02"); // Ledger date.
            output.writeUTF("1970-01-02T00:00:00Z");
            return bytes.toByteArray();
        }
    }

    private Map<String, String> files(final Path directory) throws IOException {
        final var result = new LinkedHashMap<String, String>();
        try (final var paths = Files.walk(directory)) {
            for (final var path : paths.filter(Files::isRegularFile).sorted().toList()) {
                result.put(directory.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
            }
        }
        return result;
    }

    private BestieManagement.Port noRuns() {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return CompletableFuture.completedFuture(
                        new BestieManagement.View("runs", "separate", "unavailable", "", List.of(), List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                throw new AssertionError("No runtime action");
            }
        };
    }
}
