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
    void protectedTaskEditPrefillsSafeFieldsAndPreservesPrivateValues(@TempDir final Path home) throws Exception {
        final var base = """
                {"bestie":{"tasks":{"review":{"enabled":false,"mode":"BUILD","name":"private-label",
                "prompt":"private-instructions","workspace":{"path":"/private/workspace"},
                "restrictions":{"credentials":["private-credential"],"environment":{"PRIVATE_ENV":"private-ref"}},
                "reports":{"enabled":true,"stylesheets":{"https://cdn.example.com/Report.css":{"css":"p{color:red}"}}},
                "limits":{"maxRequests":12,"maxInputTokens":9223372036854775807}}}}}
                """;
        Files.writeString(home.resolve("configuration.json"), base);
        final var config = configurationSupport.service(new BestieProductProfile(
                home,
                home.resolve("configuration.json"),
                home.resolve("bestie"),
                home.resolve("bestie/configuration.json")));
        try (final var services = new UiTestSupport(home)) {
            final var tasks =
                    new BestieServicePages(services.mapper(), services.journal()).configuration(config, "tasks");
            final var owner = new BestieManagement.Owner("owner");
            final var before = tasks.read(owner, "review").toCompletableFuture().join();
            assertEquals(
                    before.rows(),
                    tasks.read(owner, "").toCompletableFuture().join().rows());
            final var row = before.rows().getFirst();
            assertEquals("BUILD", row.fields().get("mode"));
            final var limits = object(row.fields().get("limits"));
            assertEquals(12, ((Number) limits.get("maxRequests")).intValue());
            assertEquals("<redacted>", limits.get("maxInputTokens"));
            final var url = "https://cdn.example.com/Report.css";
            assertEquals(
                    Map.of(url, Map.of("css", "p{color:red}")),
                    object(row.fields().get("reports")).get("stylesheets"));
            final var serialized = before.json().toString();
            for (final var value : List.of(
                    "private-label",
                    "private-instructions",
                    "/private/workspace",
                    "private-credential",
                    "PRIVATE_ENV",
                    "private-ref",
                    "9223372036854775807")) {
                assertFalse(serialized.contains(value));
            }
            final var approvals = Map.of(url, Map.of("css", "p{color:blue}", "auto", true));
            final var reports = Map.of("enabled", true, "stylesheets", approvals);
            final var draft =
                    Map.of("enabled", false, "mode", "PLAN", "limits", Map.of("maxRequests", 16), "reports", reports);
            final var edit = new BestieManagement.Command(
                    "tasks",
                    BestieManagement.Action.SAVE,
                    "review",
                    before.revision(),
                    row.revision(),
                    "protected-edit",
                    true,
                    Map.of("definition", draft, "preserveHidden", true));
            assertEquals(
                    "applied",
                    tasks.mutate(owner, edit).toCompletableFuture().join().status());
            assertEquals(
                    "applied",
                    tasks.mutate(owner, edit).toCompletableFuture().join().status());
            final var resolved = config.resolve();
            final var task =
                    object(object(object(resolved.effective().get("bestie")).get("tasks"))
                            .get("review"));
            assertEquals("private-label", task.get("name"));
            assertEquals("private-instructions", task.get("prompt"));
            assertEquals(Map.of("path", "/private/workspace"), task.get("workspace"));
            assertEquals(
                    Map.of(
                            "credentials",
                            List.of("private-credential"),
                            "environment",
                            Map.of("PRIVATE_ENV", "private-ref")),
                    task.get("restrictions"));
            assertEquals(Long.MAX_VALUE, ((Number) object(task.get("limits")).get("maxInputTokens")).longValue());
            assertEquals(16, ((Number) object(task.get("limits")).get("maxRequests")).intValue());
            assertEquals("PLAN", task.get("mode"));
            assertEquals(reports, task.get("reports"));
            final var after = tasks.read(owner, "review").toCompletableFuture().join();
            final var updatedRow = after.rows().getFirst();
            assertNotEquals(before.revision(), after.revision());
            assertNotEquals(row.revision(), updatedRow.revision());
            assertEquals(reports, updatedRow.fields().get("reports"));
            assertEquals(base, Files.readString(home.resolve("configuration.json")));

            final var stale = new BestieManagement.Command(
                    "tasks",
                    BestieManagement.Action.SAVE,
                    "review",
                    before.revision(),
                    row.revision(),
                    "stale-edit",
                    true,
                    edit.input());
            assertThrows(IllegalStateException.class, () -> tasks.mutate(owner, stale));
            final var denied = new BestieManagement.Command(
                    "tasks",
                    BestieManagement.Action.SAVE,
                    "review",
                    resolved.snapshot().revision(),
                    row.revision(),
                    "replace-opaque",
                    true,
                    Map.of("definition", Map.of("restrictions", Map.of()), "preserveHidden", true));
            assertThrows(IllegalArgumentException.class, () -> tasks.mutate(owner, denied));

            final var unsafe = new BestieManagement.Command(
                    "tasks",
                    BestieManagement.Action.SAVE,
                    "review",
                    resolved.snapshot().revision(),
                    updatedRow.revision(),
                    "unsafe-css",
                    true,
                    Map.of(
                            "definition",
                            Map.of(
                                    "reports",
                                    Map.of("stylesheets", Map.of(url, Map.of("css", "p{color:red;position:fixed}")))),
                            "preserveHidden",
                            true));
            final var failure = assertThrows(IllegalArgumentException.class, () -> tasks.mutate(owner, unsafe));
            assertTrue(failure.getMessage().contains("reports.stylesheets.css"));
            assertEquals(
                    resolved.snapshot().revision(), config.resolve().snapshot().revision());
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
