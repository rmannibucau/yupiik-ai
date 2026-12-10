/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieServicePagesTest {
    @AutoClose
    private final BestieConfigurationTestSupport configurationSupport = new BestieConfigurationTestSupport();

    @Test
    void configurationWritesUseRealRevisionCheckedIdempotentServiceAndPreserveBase(@TempDir final Path home)
            throws Exception {
        final var base =
                "{\"provider\":{\"apiKey\":\"owner-secret\"},\"bestie\":{\"tasks\":{\"inherited\":{\"enabled\":false}}}}";
        Files.writeString(home.resolve("configuration.json"), base);
        final var config = configurationSupport.service(new BestieProductProfile(
                home,
                home.resolve("configuration.json"),
                home.resolve("bestie"),
                home.resolve("bestie/configuration.json")));
        try (final var services = new UiTestSupport(home)) {
            final var pages = new BestieServicePages(services.mapper(), services.journal());
            final var tasks = pages.configuration(config, "tasks");
            final var settings = pages.configuration(config, "settings");
            final var owner = new BestieManagement.Owner("owner");
            final var first = tasks.read(owner, "").toCompletableFuture().join();
            assertFalse(settings.read(owner, "")
                    .toCompletableFuture()
                    .join()
                    .json()
                    .toString()
                    .contains("owner-secret"));
            assertEquals(List.of(BestieManagement.Action.SAVE), first.actions());
            assertFalse(
                    first.rows().getFirst().actions().contains(BestieManagement.Action.RUN),
                    "Unwired coordinator must not claim admission");
            final var save = new BestieManagement.Command(
                    "tasks",
                    BestieManagement.Action.SAVE,
                    "new-task",
                    first.revision(),
                    first.revision(),
                    "save-task",
                    true,
                    Map.of("definition", Map.of("enabled", false)));
            tasks.mutate(owner, save).toCompletableFuture().join();
            tasks.mutate(owner, save).toCompletableFuture().join(); // exact receipt retry, not a second write
            assertEquals(base, Files.readString(home.resolve("configuration.json")));
            assertEquals(
                    false,
                    object(object(object(config.resolve().effective().get("bestie"))
                                            .get("tasks"))
                                    .get("new-task"))
                            .get("enabled"));
            final var current = tasks.read(owner, "").toCompletableFuture().join();
            assertNotEquals(first.revision(), current.revision());
            assertThrows(
                    IllegalStateException.class,
                    () -> tasks.mutate(
                            owner,
                            new BestieManagement.Command(
                                    "tasks",
                                    BestieManagement.Action.SAVE,
                                    "another",
                                    first.revision(),
                                    first.revision(),
                                    "stale",
                                    true,
                                    Map.of("definition", Map.of()))));
            tasks.mutate(
                    owner,
                    new BestieManagement.Command(
                            "tasks",
                            BestieManagement.Action.DELETE,
                            "inherited",
                            current.revision(),
                            current.revision(),
                            "delete-inherited",
                            true,
                            Map.of()));
            assertFalse(
                    object(object(config.resolve().effective().get("bestie")).get("tasks"))
                            .containsKey("inherited"));
            final var afterDelete = tasks.read(owner, "").toCompletableFuture().join();
            tasks.mutate(
                    owner,
                    new BestieManagement.Command(
                            "tasks",
                            BestieManagement.Action.RESET,
                            "inherited",
                            afterDelete.revision(),
                            afterDelete.revision(),
                            "reset-inherited",
                            true,
                            Map.of()));
            assertTrue(object(object(config.resolve().effective().get("bestie")).get("tasks"))
                    .containsKey("inherited"));
            final var revision = config.resolve().snapshot().revision();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> settings.mutate(
                            owner,
                            new BestieManagement.Command(
                                    "settings",
                                    BestieManagement.Action.SAVE,
                                    "",
                                    revision,
                                    revision,
                                    "redacted",
                                    true,
                                    Map.of("overlay", Map.of("provider", Map.of("apiKey", "<redacted>"))))));
        }
    }

    @Test
    void activityPreservesUnknownAndDiagnosticsUseSelectedRunAndRealPrivacyPurge(@TempDir final Path home) {
        try (final var support = new UiTestSupport(home)) {
            final var pages = new BestieServicePages(support.mapper(), support.journal());
            final var owner = new BestieManagement.Owner("owner");
            final var activity =
                    pages.activity(new BestieActivity(home, support.clock(), BestieActivity.Work::unavailable));
            final var sample = activity.read(owner, "").toCompletableFuture().join();
            assertTrue(sample.message().contains("unknown"));
            final var work = object(sample.rows().getFirst().fields().get("work"));
            assertTrue(work.get("active") == null, "Unknown is not zero");
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(7),
                    10000,
                    100000);
            diagnostics.append(
                    "diag1", 0, "event", "run", "def1", "sandbox", "denied", "blocked", "owner-secret", null);
            final var port = pages.diagnostics(diagnostics);
            assertTrue(port.read(owner, "").toCompletableFuture().join().rows().isEmpty());
            final var events = port.read(owner, "run").toCompletableFuture().join();
            assertEquals(1, events.rows().size());
            assertFalse(events.json().toString().contains("owner-secret"));
            port.mutate(
                    owner,
                    new BestieManagement.Command(
                            "diagnostics",
                            BestieManagement.Action.PURGE,
                            "event",
                            events.revision(),
                            events.rows().getFirst().revision(),
                            "purge-event",
                            true,
                            Map.of()));
            assertTrue(
                    port.read(owner, "run").toCompletableFuture().join().rows().isEmpty());
        }
    }
}
