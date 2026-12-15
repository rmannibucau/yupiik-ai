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
import io.yupiik.ia.agent.bestie.configuration.BestieLearningScheduleConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieActivityScheduleForecastTest {
    @Test
    void forecastsHourlyFromExactRevisionAndKeepsPendingSeparateWithoutWrites(@TempDir final Path home)
            throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(Instant.parse("2026-12-02T10:15:00Z").toEpochMilli());
            commit(support, Map.of("@learning", schedule("config", "2026-12-02T10:00:00Z")));
            final var before = files(home.resolve("journal"));
            final var summary = summary(support, configured(true, true, hourly()));
            final var result = object(summary.get().get("schedules"));
            assertEquals("2026-12-02T11:00:00Z", result.get("nextLearningOccurrence"));
            assertEquals("calculated-not-dispatch-authority", result.get("nextLearningStatus"));
            assertEquals("2026-12-02T10:15:00Z", result.get("sampledAt"));
            final var row = object(((List<?>) result.get("records")).getFirst());
            assertEquals("pending-key", row.get("pendingOccurrence"));
            assertEquals("2026-12-02T10:00:00Z", row.get("pendingInstant"));
            assertEquals(true, row.get("coalesced"));
            assertEquals("2026-12-02T11:00:00Z", row.get("nextOccurrence"));
            assertEquals(result, object(summary.get().get("schedules")));
            assertEquals(before, files(home.resolve("journal")));
        }
    }

    @Test
    void respectsHighWaterDuringRollbackAndDoesNotEnumerateMissedHours(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(Instant.parse("2026-12-02T09:00:00Z").toEpochMilli());
            commit(support, Map.of("@learning", schedule("config", "2026-12-02T12:00:00Z")));
            final var summary = summary(support, configured(true, true, hourly()));
            assertEquals(
                    "2026-12-02T13:00:00Z",
                    object(summary.get().get("schedules")).get("nextLearningOccurrence"));
            support.clock().set(Instant.parse("2036-12-02T09:15:00Z").toEpochMilli());
            assertEquals(
                    "2036-12-02T10:00:00Z",
                    object(summary.get().get("schedules")).get("nextLearningOccurrence"));
        }
    }

    @Test
    void usesExistingCalendarDstResolution(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(Instant.parse("2026-03-29T00:00:00Z").toEpochMilli());
            commit(support, Map.of("@learning", schedule("config", "2026-03-29T00:00:00Z")));
            final var trigger =
                    new AutomationDefinition.Trigger("daily", null, null, null, "02:30", "Europe/Paris", null, null);
            final var result = object(
                    summary(support, configured(true, true, trigger)).get().get("schedules"));
            assertEquals("2026-03-29T01:00:00Z", result.get("nextLearningOccurrence"));
        }
    }

    @Test
    void disabledAbsentEditedAndUnavailableConfigurationRemainUnknown(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            commit(support, Map.of("@learning", schedule("config", "2026-12-02T10:00:00Z")));
            for (final var config : List.of(
                    configured(false, true, hourly()),
                    configured(true, false, hourly()),
                    configured(true, true, null))) {
                assertUnknown(object(summary(support, config).get().get("schedules")));
            }
            final var unavailable = new BestieActivityBudgetSummary(
                            support.journal(),
                            support.mapper(),
                            support.clock(),
                            () -> {
                                throw new IllegalStateException("private-configuration-error");
                            },
                            () -> new CoordinatorModels.Catalog("config", Map.of(), Map.of()),
                            1)
                    .get();
            assertUnknown(object(unavailable.get("schedules")));
            assertFalse(unavailable.toString().contains("private-configuration-error"));
            commit(support, Map.of("@learning", schedule("oldConfig", "2026-12-02T10:00:00Z")));
            final var edited = object(
                    summary(support, configured(true, true, hourly())).get().get("schedules"));
            assertUnknown(edited);
            assertEquals(List.of("configured-learning-revision-not-committed"), edited.get("nextLearningReasons"));
        }
    }

    @Test
    void absentInvalidAndOversizedCommittedStateNeverInventsForecasts(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var summary = summary(support, configured(true, true, hourly()));
            assertNull(object(summary.get().get("schedules")).get("nextLearningOccurrence"));
            assertFalse(Files.exists(home.resolve("journal")));
            commit(support, Map.of());
            assertUnknown(object(summary.get().get("schedules")));
            commit(support, Map.of("@learning", schedule("config", null)));
            assertUnknown(object(summary.get().get("schedules")));
            commit(
                    support,
                    Map.of(
                            "@learning",
                            new CoordinatorModels.Schedule(
                                    "@learning", "config", null, "2026-12-02T10:00:00Z", null, null, null, false)));
            assertUnknown(object(summary.get().get("schedules")));
            commit(support, Map.of("@learning", schedule("config", "invalid")));
            assertEquals("unknown", object(summary.get().get("schedules")).get("status"));
            final var oversized = new LinkedHashMap<String, CoordinatorModels.Schedule>();
            for (int i = 0; i < 129; i++) {
                final var id = "schedule" + i;
                oversized.put(
                        id,
                        new CoordinatorModels.Schedule(
                                id, "config", "2026-01-01T00:00:00Z", "2026-12-02T10:00:00Z", null, null, null, false));
            }
            commit(support, oversized);
            final var bounded = object(summary.get().get("schedules"));
            assertEquals("unknown", bounded.get("status"));
            assertNull(bounded.get("nextLearningOccurrence"));
            assertFalse(bounded.containsKey("records"));
        }
    }

    @Test
    void unreadableAndInterruptedJournalRemainUnrepaired(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            final var entry = commit(support, Map.of("@learning", schedule("config", "2026-12-02T10:00:00Z")));
            final var summary = summary(support, configured(true, true, hourly()));
            Files.delete(home.resolve("journal/blobs").resolve(entry.digests().getFirst()));
            final var unreadable = files(home.resolve("journal"));
            assertEquals("unknown", object(summary.get().get("schedules")).get("status"));
            assertEquals(unreadable, files(home.resolve("journal")));
            Files.write(home.resolve("journal/journal.bin"), new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
            final var interrupted = files(home.resolve("journal"));
            assertEquals("unknown", object(summary.get().get("schedules")).get("status"));
            assertEquals(interrupted, files(home.resolve("journal")));
        }
    }

    @Test
    void taskForecastDoesNotDecodeUntypedConfigurationOrHidePending(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            commit(
                    support,
                    Map.of(
                            "task",
                            new CoordinatorModels.Schedule(
                                    "task",
                                    "taskRevision",
                                    "2026-01-01T00:00:00Z",
                                    "2026-12-02T10:00:00Z",
                                    "pending-task",
                                    "2026-12-02T10:00:00Z",
                                    null,
                                    false)));
            final var config = configured(true, true, hourly());
            final var raw = new BestieConfigurationService.Resolved(
                    Map.of("bestie", Map.of("automations", "not-a-typed-catalog")),
                    Map.of(),
                    config.snapshot(),
                    null,
                    config.settings());
            final var schedules = object(summary(support, raw).get().get("schedules"));
            assertNull(schedules.get("nextTaskOccurrence"));
            assertEquals("unknown", schedules.get("nextTaskStatus"));
            final var row = object(((List<?>) schedules.get("records")).getFirst());
            assertEquals("pending-task", row.get("pendingOccurrence"));
            assertEquals("unknown", row.get("nextOccurrenceStatus"));
            assertNull(row.get("nextOccurrence"));
        }
    }

    @Test
    void taskForecastUsesTypedCatalogAndCommittedActivationWithoutWrites(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(Instant.parse("2026-12-02T10:15:00Z").toEpochMilli());
            commit(support, Map.of("task", taskSchedule("taskRevision", "2026-12-02T10:00:00Z")));
            final var before = files(home.resolve("journal"));
            final var result = taskSummary(support, Map.of("task", automation("taskRevision", true)));
            assertEquals("2026-12-02T11:00:00Z", result.get("nextTaskOccurrence"));
            assertEquals("calculated-not-dispatch-authority", result.get("nextTaskStatus"));
            final var row = object(((List<?>) result.get("records")).getFirst());
            assertEquals("pending-task", row.get("pendingOccurrence"));
            assertEquals("2026-12-02T10:00:00Z", row.get("pendingInstant"));
            assertEquals("2026-12-02T11:00:00Z", row.get("nextOccurrence"));
            assertEquals(before, files(home.resolve("journal")));
        }
    }

    @Test
    void taskForecastRequiresExactRevisionEnabledAndCommittedWatermarks(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            commit(support, Map.of("task", taskSchedule("taskRevision", "2026-12-02T10:00:00Z")));
            for (final var automations : List.of(
                    Map.of("task", automation("edited", true)),
                    Map.of("task", automation("taskRevision", false)),
                    Map.<String, CoordinatorModels.Automation>of())) {
                final var result = taskSummary(support, automations);
                assertNull(result.get("nextTaskOccurrence"));
                assertEquals("unknown", result.get("nextTaskStatus"));
                assertEquals(
                        "pending-task",
                        object(((List<?>) result.get("records")).getFirst()).get("pendingOccurrence"));
            }
            for (final var state : List.of(
                    taskSchedule("taskRevision", null),
                    taskSchedule("taskRevision", "2025-01-01T00:00:00Z"),
                    new CoordinatorModels.Schedule(
                            "task", "taskRevision", null, "2026-12-02T10:00:00Z", null, null, null, false))) {
                commit(support, Map.of("task", state));
                final var result = taskSummary(support, Map.of("task", automation("taskRevision", true)));
                assertNull(result.get("nextTaskOccurrence"));
                assertEquals("unknown", result.get("nextTaskStatus"));
            }
        }
    }

    @Test
    void taskRollbackUsesHighWaterAndLargeClockJumpSkipsMissedOccurrences(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            commit(support, Map.of("task", taskSchedule("taskRevision", "2026-12-02T12:00:00Z")));
            support.clock().set(Instant.parse("2026-12-02T09:00:00Z").toEpochMilli());
            final var automations = Map.of("task", automation("taskRevision", true));
            assertEquals(
                    "2026-12-02T13:00:00Z", taskSummary(support, automations).get("nextTaskOccurrence"));
            support.clock().set(Instant.parse("2036-12-02T09:15:00Z").toEpochMilli());
            assertEquals(
                    "2036-12-02T10:00:00Z", taskSummary(support, automations).get("nextTaskOccurrence"));
        }
    }

    @Test
    void taskCatalogBoundRejectsWholeCatalogAndPreservesLearning(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(Instant.parse("2026-12-02T10:15:00Z").toEpochMilli());
            commit(
                    support,
                    Map.of(
                            "task", taskSchedule("taskRevision", "2026-12-02T10:00:00Z"),
                            "@learning", schedule("config", "2026-12-02T10:00:00Z")));
            final var automations = new LinkedHashMap<String, CoordinatorModels.Automation>();
            automations.put("task", automation("taskRevision", true));
            for (int i = 1; i < 256; i++) {
                automations.put("task" + i, automation("taskRevision", true));
            }
            assertEquals(
                    "2026-12-02T11:00:00Z", taskSummary(support, automations).get("nextTaskOccurrence"));
            automations.put("overflow", automation("taskRevision", true));
            final var bounded = taskSummary(support, automations);
            assertNull(bounded.get("nextTaskOccurrence"));
            assertEquals("unknown", bounded.get("nextTaskStatus"));
            assertEquals("2026-12-02T11:00:00Z", bounded.get("nextLearningOccurrence"));
        }
    }

    private CoordinatorModels.Automation automation(final String revision, final boolean enabled) {
        // Catalog activation is not runtime acknowledgement and must not replace the committed anchor.
        return new CoordinatorModels.Automation(
                revision, "2040-01-01T00:00:00Z", new AutomationDefinition(enabled, hourly(), null, null));
    }

    private CoordinatorModels.Schedule taskSchedule(final String revision, final String highWater) {
        return new CoordinatorModels.Schedule(
                "task",
                revision,
                "2026-01-01T00:00:00Z",
                highWater,
                "pending-task",
                "2026-12-02T10:00:00Z",
                null,
                false);
    }

    private Map<String, Object> taskSummary(
            final ArtifactTestSupport support, final Map<String, CoordinatorModels.Automation> automations) {
        return object(new BestieActivityBudgetSummary(
                        support.journal(),
                        support.mapper(),
                        support.clock(),
                        () -> configured(true, true, hourly()),
                        () -> new CoordinatorModels.Catalog("config", Map.of(), automations),
                        1)
                .get()
                .get("schedules"));
    }

    private void assertUnknown(final Map<String, Object> schedules) {
        assertNull(schedules.get("nextLearningOccurrence"));
        assertEquals("unknown", schedules.get("nextLearningStatus"));
    }

    private BestieActivityBudgetSummary summary(
            final ArtifactTestSupport support, final BestieConfigurationService.Resolved configuration) {
        return new BestieActivityBudgetSummary(
                support.journal(),
                support.mapper(),
                support.clock(),
                () -> configuration,
                () -> new CoordinatorModels.Catalog("config", Map.of(), Map.of()),
                1);
    }

    private BestieConfigurationService.Resolved configured(
            final boolean learningEnabled, final boolean scheduleEnabled, final AutomationDefinition.Trigger trigger) {
        return new BestieConfigurationService.Resolved(
                Map.of(),
                Map.of(),
                new BestieConfigurationService.Snapshot("base", "overlay", "config", Map.of(), Map.of(), Map.of()),
                null,
                new BestieConfiguration(
                        1,
                        null,
                        null,
                        null,
                        null,
                        null,
                        new BestieLearningConfiguration(
                                Map.of(),
                                null,
                                null,
                                List.of(),
                                learningEnabled,
                                null,
                                null,
                                "UTC",
                                null,
                                trigger == null
                                        ? null
                                        : new BestieLearningScheduleConfiguration(scheduleEnabled, trigger)),
                        Map.of()));
    }

    private AutomationDefinition.Trigger hourly() {
        return new AutomationDefinition.Trigger(
                "interval", null, "2026-01-01T00:00:00Z", "PT1H", null, null, null, null);
    }

    private CoordinatorModels.Schedule schedule(final String revision, final String highWater) {
        return new CoordinatorModels.Schedule(
                "@learning",
                revision,
                "2026-01-01T00:00:00Z",
                highWater,
                "pending-key",
                "2026-12-02T10:00:00Z",
                null,
                true);
    }

    private BestieJournal.Entry commit(
            final ArtifactTestSupport support, final Map<String, CoordinatorModels.Schedule> schedules) {
        final var revision = support.journal().snapshot().revision();
        return support.journal()
                .commit(
                        "entry-" + revision,
                        revision,
                        "coordinator",
                        "current",
                        support.mapper()
                                .toBytes(new CoordinatorRecords.SeparatedCommit(
                                        Map.of(), schedules, Map.of(), Map.of(), Map.of(), Set.of(), 2)));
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
}
