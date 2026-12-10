/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieLearningProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationMerger;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningScheduleConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieSettingsValidation;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieLearningScheduleTest {
    @TempDir
    Path home;

    @Test
    void producerIsLazyAndReadsLiveTypedDefinitionsWithoutCreatingStorage() throws Exception {
        try (final var support = new BestieConfigurationTestSupport()) {
            final var file = home.resolve("configuration.json");
            Files.writeString(file, "not-json");
            final var profile = new BestieProductProfile(
                    home, file, home.resolve("bestie"), home.resolve("bestie/configuration.json"));
            final var adapter = new BestieLearningProducer().schedule(support.service(profile));
            assertThrows(RuntimeException.class, adapter::current);
            Files.writeString(file, """
                {"bestie":{"learning":{"enabled":true,"schedule":{"enabled":true,"trigger":{
                  "type":"interval","anchor":"2026-01-01T00:00:00Z","interval":"PT1H"}}}}}
                """);
            assertEquals(hourly(), adapter.current().trigger());
            Files.writeString(file, "{\"bestie\":{\"learning\":{\"enabled\":false}}}");
            assertNull(adapter.current());
            assertFalse(
                    Files.exists(profile.home()), "Definition lookup must not initialize a home, learner or journal");
        }
    }

    @Test
    void absenceAndEitherDisabledFlagCannotActivateLearningOrConsent() {
        assertNull(BestieLearningSchedule.configured("r1", null));
        assertNull(BestieLearningSchedule.configured("r1", learning(null, null)));
        assertNull(BestieLearningSchedule.configured("r1", learning(true, null)));
        for (final var enabled : new Boolean[] {null, false}) {
            assertNull(BestieLearningSchedule.configured("r1", learning(enabled, schedule(true, hourly()))));
            assertNull(BestieLearningSchedule.configured("r1", learning(true, schedule(enabled, hourly()))));
        }
        final var live = new AtomicReference<>(learning(true, schedule(true, hourly())));
        final var adapter = new BestieLearningSchedule(() -> BestieLearningSchedule.configured("r1", live.get()));
        assertNotNull(adapter.current());
        live.set(learning(false, schedule(true, hourly())));
        assertNull(adapter.current(), "Do not cache activation");
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var authority = new BestieLearningAuthority(records, support.clock(), () -> null);
            BestieLearningSchedule.configured("r1", learning(true, schedule(true, hourly())));
            assertNull(authority.get());
            assertEquals(0, records.revision());
        }
    }

    @Test
    void typedCodecRoundTripAndShapeValidationPreserveScheduleWithoutDefaults() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var json = """
                {"schemaVersion":1,"learning":{"enabled":true,"idleGrace":"PT7M",
                  "schedule":{"enabled":true,"trigger":{"type":"daily","time":"02:30","timezone":"Europe/Paris"}}}}
                """;
            final var settings = support.mapper().fromString(BestieConfiguration.class, json);
            new BestieSettingsValidation().validate(settings);
            assertEquals("PT7M", settings.learning().idleGrace(), "Source stability is unrelated to scheduling");
            assertEquals("daily", settings.learning().schedule().trigger().type());
            assertEquals(
                    settings,
                    support.mapper()
                            .fromString(
                                    BestieConfiguration.class, support.mapper().toString(settings)));
            final var absent = support.mapper().fromString(BestieLearningConfiguration.class, "{}");
            assertNull(absent.schedule());
            final var partial = support.mapper().fromString(BestieLearningConfiguration.class, "{\"schedule\":{}}");
            assertNull(partial.schedule().enabled());
            assertNull(partial.schedule().trigger());
            assertNull(BestieLearningSchedule.configured("r1", partial));
            final var merger = new BestieConfigurationMerger();
            merger.merge(
                    Map.of(),
                    Map.of(
                            "bestie",
                            Map.of(
                                    "learning",
                                    Map.of(
                                            "schedule",
                                            Map.of(
                                                    "enabled",
                                                    true,
                                                    "trigger",
                                                    Map.of(
                                                            "type",
                                                            "daily",
                                                            "time",
                                                            "02:30",
                                                            "timezone",
                                                            "Europe/Paris"))))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> merger.merge(
                            Map.of(),
                            Map.of("bestie", Map.of("learning", Map.of("schedule", Map.of("intervalSeconds", 3600))))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> merger.merge(
                            Map.of(),
                            Map.of(
                                    "bestie",
                                    Map.of(
                                            "learning",
                                            Map.of("schedule", Map.of("trigger", Map.of("typo", "daily")))))));
        }
    }

    @Test
    void onlyBoundedHourlyOrCalendarDailyDefinitionsAreAcceptedEvenWhenDisabled() {
        for (final var trigger : List.of(
                new AutomationDefinition.Trigger(
                        "interval", null, "2026-01-01T00:00:00Z", "PT1M", null, null, null, null),
                new AutomationDefinition.Trigger(
                        "interval", null, "2026-01-01T00:00:00Z", "PT24H", null, null, null, null),
                new AutomationDefinition.Trigger("interval", null, null, "PT1H", null, null, null, null),
                new AutomationDefinition.Trigger("daily", null, null, null, "02:30", null, null, null),
                new AutomationDefinition.Trigger("daily", null, null, null, "02:30", "not-a-zone", null, null),
                new AutomationDefinition.Trigger("daily", null, null, null, "25:30", "UTC", null, null),
                new AutomationDefinition.Trigger("daily", null, null, null, "02:30", "UTC", List.of("MON"), null),
                new AutomationDefinition.Trigger("daily", null, null, "PT1H", "02:30", "UTC", null, null),
                new AutomationDefinition.Trigger("cron", null, null, null, null, "UTC", null, "* * * * *"),
                new AutomationDefinition.Trigger("once", "2026-01-01T00:00:00Z", null, null, null, null, null, null))) {
            assertThrows(
                    IllegalArgumentException.class, () -> BestieLearningSchedule.validate(schedule(true, trigger)));
            assertThrows(
                    IllegalArgumentException.class, () -> BestieLearningSchedule.validate(schedule(false, trigger)));
        }
        assertThrows(IllegalArgumentException.class, () -> BestieLearningSchedule.validate(schedule(true, null)));
        assertDoesNotThrow(() -> BestieLearningSchedule.validate(schedule(false, null)));
        assertDoesNotThrow(() -> BestieLearningSchedule.validate(schedule(true, hourly())));
        assertDoesNotThrow(() -> BestieLearningSchedule.validate(schedule(true, daily())));
    }

    @Test
    void hourlyPreviewAndDueUseExistingEvaluatorAndAreReadOnly() {
        final var evaluator = new ScheduleCalculator();
        final var activation = Instant.parse("2026-01-01T00:10:00Z");
        final var definition = BestieLearningSchedule.configured("r1", learning(true, schedule(true, hourly())));
        final var preview = definition.preview(evaluator, activation, activation, 5);
        assertEquals(evaluator.preview("learning", "r1", hourly(), activation, activation, 5), preview);
        assertEquals("2026-01-01T01:00:00Z", preview.getFirst().instant());
        assertNull(definition
                .evaluate(evaluator, activation, null, Instant.parse("2026-01-01T00:59:59Z"))
                .due());
        final var due = definition.evaluate(evaluator, activation, null, Instant.parse("2026-01-01T01:00:00Z"));
        assertEquals(preview.getFirst(), due.due());
        assertThrows(IllegalArgumentException.class, () -> definition.preview(evaluator, activation, activation, 101));
    }

    @Test
    void calendarDailyRetainsExistingDstGapOverlapAndNon24HourSemantics() {
        final var evaluator = new ScheduleCalculator();
        final var definition = BestieLearningSchedule.configured("r1", learning(true, schedule(true, daily())));
        final var spring = Instant.parse("2026-03-28T00:00:00Z");
        final var preview = definition.preview(evaluator, spring, spring, 3);
        assertEquals(evaluator.preview("learning", "r1", daily(), spring, spring, 3), preview);
        assertEquals(
                List.of("2026-03-28T01:30:00Z", "2026-03-29T01:00:00Z", "2026-03-30T00:30:00Z"),
                preview.stream().map(ScheduleCalculator.Occurrence::instant).toList());
        assertEquals(
                Duration.ofHours(23).plusMinutes(30),
                Duration.between(
                        Instant.parse(preview.get(1).instant()),
                        Instant.parse(preview.get(2).instant())));
        assertEquals("gap-forward", preview.get(1).adjustment());
        final var fall = Instant.parse("2026-10-24T00:00:00Z");
        final var overlap = definition.preview(evaluator, fall, fall, 3);
        assertEquals(
                List.of("2026-10-24T00:30:00Z", "2026-10-25T00:30:00Z", "2026-10-26T01:30:00Z"),
                overlap.stream().map(ScheduleCalculator.Occurrence::instant).toList());
        assertEquals(
                Duration.ofHours(25),
                Duration.between(
                        Instant.parse(overlap.get(1).instant()),
                        Instant.parse(overlap.get(2).instant())));
    }

    @Test
    void coordinatorHighWaterMarkSurvivesJournalRestartWithoutRecreatingDueOccurrence() {
        final var activation = Instant.parse("2026-01-01T00:10:00Z");
        final var now = Instant.parse("2026-01-01T05:10:00Z");
        final var definition = BestieLearningSchedule.configured("r1", learning(true, schedule(true, hourly())));
        final String occurrence;
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var evaluated = definition.evaluate(new ScheduleCalculator(), activation, null, now);
            assertTrue(evaluated.coalesced());
            occurrence = evaluated.due().key();
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    "test-schedule",
                    "learning",
                    new CoordinatorModels.Schedule(
                            "learning",
                            "r1",
                            activation.toString(),
                            evaluated.evaluatedThrough(),
                            occurrence,
                            evaluated.due().instant(),
                            null,
                            evaluated.coalesced()));
        }
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var view = records.readView(Set.of("test-schedule"));
            final var state = view.read(view.entries("test-schedule").getLast(), CoordinatorModels.Schedule.class);
            assertEquals(occurrence, state.pendingOccurrence(), "Pending receipt remains coordinator-owned");
            final var through = Instant.parse(state.evaluatedThrough());
            final var restarted = new BestieLearningSchedule(() -> definition).current();
            assertNull(restarted
                    .evaluate(new ScheduleCalculator(), activation, through, now)
                    .due());
            final var rollback =
                    restarted.evaluate(new ScheduleCalculator(), activation, through, now.minusSeconds(3600));
            assertNull(rollback.due());
            assertEquals(through.toString(), rollback.evaluatedThrough());
            assertEquals(1, records.revision(), "Evaluation and preview never write receipts or reservations");
        }
    }

    private BestieLearningConfiguration learning(
            final Boolean enabled, final BestieLearningScheduleConfiguration schedule) {
        return new BestieLearningConfiguration(
                Map.of(), null, null, List.of(), enabled, null, "PT7M", null, null, schedule);
    }

    private BestieLearningScheduleConfiguration schedule(
            final Boolean enabled, final AutomationDefinition.Trigger trigger) {
        return new BestieLearningScheduleConfiguration(enabled, trigger);
    }

    private AutomationDefinition.Trigger hourly() {
        return new AutomationDefinition.Trigger(
                "interval", null, "2026-01-01T00:00:00Z", "PT1H", null, null, null, null);
    }

    private AutomationDefinition.Trigger daily() {
        return new AutomationDefinition.Trigger("daily", null, null, null, "02:30", "Europe/Paris", null, null);
    }
}
