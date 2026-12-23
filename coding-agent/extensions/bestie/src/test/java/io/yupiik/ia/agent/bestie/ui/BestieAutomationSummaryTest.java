/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Schedule;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.management.BestieDefinitions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieAutomationSummaryTest {
    @Test
    void onlyAssignedTasksAndInlineActionsCountTowardProjectSharing(@TempDir final Path home) throws Exception {
        final var base = home.resolve("configuration.json");
        Files.writeString(base, """
                {"bestie":{"projects":{"main":{"path":"."}},"tasks":{"owner":{"project":"main"},"draft":{}},"automations":{
                  "inline":{"action":{"type":"agent-task","project":"main"}},
                  "reference":{"action":{"type":"agent-task","task":"owner"}},
                  "draft":{"action":{"type":"agent-task"}}
                }}}
                """);
        try (final var configuration = new BestieConfigurationTestSupport();
                final var support = new UiTestSupport(home)) {
            final var config = configuration.service(new BestieProductProfile(
                    home, base, home.resolve("bestie"), home.resolve("bestie/configuration.json")));
            final var catalog = new ConfigurationCatalog(config, support.mapper()).get();
            assertEquals(
                    Map.of("owner", "main", "automation:inline", "main"),
                    ConfigurationCatalog.projectAssignments(catalog.tasks(), catalog.automations()));
        }
    }

    @Test
    void managedAndReadOnlyViewsRequireMatchingCommittedSchedules(@TempDir final Path home) throws Exception {
        final var base = home.resolve("configuration.json");
        Files.writeString(base, """
                {"bestie":{"automations":{
                  "daily":{"enabled":true,"trigger":{"type":"daily","time":"09:00","timezone":"UTC","weekdays":["MON","WED"]},%1$s},
                  "interval":{"enabled":true,"trigger":{"type":"interval","anchor":"2099-01-01T00:00:00Z","interval":"PT1H"},%1$s},
                  "once":{"enabled":true,"trigger":{"type":"once","instant":"2099-01-05T10:00:00Z"},%1$s},
                  "cron":{"enabled":true,"trigger":{"type":"cron","expression":"30 8 * * *","timezone":"UTC"},%1$s},
                  "disabled":{"enabled":false,"trigger":{"type":"daily","time":"09:00","timezone":"UTC"},%1$s}
                }}}
                """.formatted("\"action\":{\"type\":\"reminder\",\"text\":\"private-reminder\"}"));
        try (final var configuration = new BestieConfigurationTestSupport();
                final var support = new UiTestSupport(home)) {
            final var config = configuration.service(new BestieProductProfile(
                    home, base, home.resolve("bestie"), home.resolve("bestie/configuration.json")));
            final var catalog = new ConfigurationCatalog(config, support.mapper());
            final var automations = catalog.get().automations();
            final var clock = Clock.fixed(Instant.parse("2099-01-05T10:30:00Z"), ZoneOffset.UTC);
            final var pages = new BestieServicePages(support.mapper(), support.journal(), clock);
            final var activation = "2099-01-01T00:00:00Z";
            final var highWater = "2099-01-05T11:00:00Z";
            final var schedules = Map.of(
                    "interval",
                            new Schedule(
                                    "interval",
                                    automations.get("interval").revision(),
                                    activation,
                                    highWater,
                                    "pending-id",
                                    "2099-01-05T09:00:00Z",
                                    null,
                                    false),
                    "once",
                            new Schedule(
                                    "once",
                                    automations.get("once").revision(),
                                    activation,
                                    activation,
                                    null,
                                    null,
                                    null,
                                    false),
                    "cron", new Schedule("cron", "stale", activation, highWater, null, null, null, false));
            support.journal()
                    .commit(
                            "seed",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(new State(Map.of(), schedules, Map.of())));
            final var before = support.journal().snapshot();
            final var owner = new BestieManagement.Owner("owner");
            for (final var port : List.of(
                    pages.configuration(config, "automations"),
                    pages.definitions(new BestieDefinitions(catalog, clock), "automations"))) {
                final var view = port.read(owner, "").toCompletableFuture().join();
                final var interval = fields(view, "interval");
                assertEquals(
                        "pending-id",
                        object(interval.get("scheduleObservation")).get("pendingOccurrence"));
                assertEquals(
                        Map.of("status", "calculated", "nextInstant", "2099-01-05T12:00:00Z"),
                        interval.get("scheduleForecast"));
                assertEquals("PT1H", object(interval.get("triggerDetails")).get("interval"));
                assertEquals(
                        List.of("MON", "WED"),
                        object(fields(view, "daily").get("triggerDetails")).get("weekdays"));
                assertEquals(
                        "2099-01-05T10:00:00Z",
                        object(fields(view, "once").get("triggerDetails")).get("instant"));
                assertEquals(
                        "30 8 * * *",
                        object(fields(view, "cron").get("triggerDetails")).get("expression"));
                assertEquals(
                        Map.of("status", "no-upcoming"), fields(view, "once").get("scheduleForecast"));
                assertEquals(
                        Map.of("status", "revision-mismatch"),
                        fields(view, "cron").get("scheduleObservation"));
                for (final var id : List.of("daily", "cron")) {
                    assertEquals(
                            Map.of("status", "unavailable"), fields(view, id).get("scheduleForecast"));
                }
                assertEquals(
                        Map.of("status", "disabled"), fields(view, "disabled").get("scheduleForecast"));
                assertEquals(
                        interval,
                        fields(
                                port.read(owner, "interval")
                                        .toCompletableFuture()
                                        .join(),
                                "interval"));
                assertFalse(view.json().toString().contains("private-reminder"));
            }
            assertEquals(before, support.journal().snapshot());
        }
    }

    private Map<String, Object> fields(final BestieManagement.View view, final String id) {
        return view.rows().stream()
                .filter(row -> row.id().equals(id))
                .findFirst()
                .orElseThrow()
                .fields();
    }
}
