/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.main.Awaiter;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieDefinitionsTest {
    @TempDir
    Path home;

    @Test
    void sharedDiscoveryIsBoundedSortedFreshAndDoesNotExposeExecutionInputs() throws Exception {
        configuration();
        try (final var container = container("tasks", "list");
                final var definitions = container.lookup(BestieDefinitions.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            final var first = definitions.instance().snapshot();
            assertTrue(first.definitionsOnly());
            assertEquals(
                    List.of("alpha", "zulu"),
                    first.tasks().stream().map(BestieDefinitions.Task::id).toList());
            assertEquals(2, first.totalTasks());
            assertFalse(first.automations().getFirst().enabled());
            final var json = mapper.instance().toString(first);
            for (final var secret :
                    List.of("provider-secret", "private-prompt", "/private/workspace", "input-secret")) {
                assertFalse(json.contains(secret), secret);
            }
            assertThrows(
                    UnsupportedOperationException.class, () -> first.tasks().clear());
            final var base = home.resolve("configuration.json");
            Files.writeString(base, Files.readString(base).replace("Alpha", "Updated"));
            final var updated = definitions.instance().snapshot();
            assertNotEquals(first.revision(), updated.revision());
            assertEquals("Updated", updated.tasks().getFirst().name());
            assertEquals("Alpha", first.tasks().getFirst().name());
            noWork();
        }
    }

    @Test
    void disabledPreviewUsesPureCalendarArithmeticAndLeavesConfigurationAndStateUntouched() throws Exception {
        final var original = configuration();
        try (final var container = container("tasks", "list");
                final var catalog = container.lookup(ConfigurationCatalog.class)) {
            final var after = Instant.parse("2026-11-26T12:00:00Z");
            final var definitions = new BestieDefinitions(catalog.instance(), Clock.fixed(after, ZoneOffset.UTC));
            final var preview = definitions.preview("nightly", null, 5);
            assertFalse(preview.enabled());
            assertTrue(preview.hypothetical());
            assertEquals(5, preview.occurrences().size());
            assertEquals(
                    "2026-11-27T09:00:00Z", preview.occurrences().getFirst().instant());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> preview.occurrences().clear());
            assertThrows(IllegalArgumentException.class, () -> definitions.preview("missing", after, 5));
            assertThrows(IllegalArgumentException.class, () -> definitions.preview("nightly", after, 101));
            assertThrows(IllegalArgumentException.class, () -> definitions.preview("nightly", after, 0));
            assertEquals(original, Files.readString(home.resolve("configuration.json")));
            noWork();
        }
    }

    @Test
    void actualFusionCommandDiscoveryRunsBothReadOnlyCommands() throws Exception {
        configuration();
        try (final var container = container("tasks", "list");
                final var awaiters = container.lookups(
                        Awaiter.class,
                        instances -> instances.stream().map(Instance::instance).toList())) {
            assertEquals(1, awaiters.instance().size(), "The Fusion Launcher must discover the CLI awaiter");
        }
        final var tasks = cli("tasks", "list");
        assertEquals(Boolean.TRUE, tasks.get("definitionsOnly"));
        assertEquals(2, ((List<?>) tasks.get("tasks")).size());
        noWork();
        final var preview = previewCli("--id", "nightly", "--after", "2026-11-26T12:00:00Z");
        assertEquals(Boolean.TRUE, preview.get("hypothetical"));
        assertEquals(5, ((List<?>) preview.get("occurrences")).size());
        noWork();
        final var prefixed = previewCli(
                "--bestie-automation-preview-id", "nightly",
                "--bestie-automation-preview-after", "2026-11-26T12:00:00Z",
                "--bestie-automation-preview-count", "1");
        assertEquals(Boolean.TRUE, prefixed.get("hypothetical"));
        assertEquals(1, ((List<?>) prefixed.get("occurrences")).size());
        assertEquals(
                ((List<?>) preview.get("occurrences")).getFirst(), ((List<?>) prefixed.get("occurrences")).getFirst());
        noWork();
    }

    private RuntimeContainer container(final String... arguments) {
        return commandContainer(arguments).start();
    }

    private ConfiguringContainer commandContainer(final String... arguments) {
        final var args = arguments(arguments);
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)));
    }

    private Map<String, Object> previewCli(final String... options) {
        final var arguments = new ArrayList<>(List.of("automation", "preview"));
        arguments.addAll(List.of(options));
        final var output = new ByteArrayOutputStream();
        try (final var out = new PrintStream(output, true, StandardCharsets.UTF_8);
                final var container = commandContainer(arguments.toArray(String[]::new))
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Stdout.class, () -> new Stdout(out)))
                        .start();
                final var awaiter = container.lookup(Awaiter.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            awaiter.instance().await();
            return BestieConfigurationDocument.parse(mapper.instance(), output.toString(StandardCharsets.UTF_8));
        }
    }

    private List<String> arguments(final String... arguments) {
        final var args = new ArrayList<>(List.of("bestie"));
        args.addAll(List.of(arguments));
        args.addAll(List.of(
                "--storageHome",
                home.toString(),
                "--bestie-execution-tempRoot",
                home.resolve("scratch").toString()));
        return args;
    }

    private String configuration() throws Exception {
        final var json = """
            {"provider":{"apiKey":"provider-secret"},"bestie":{
              "tasks":{
                "zulu":{"name":"Zulu","prompt":"private-prompt","workspace":{"path":"/private/workspace"}},
                "alpha":{"name":"Alpha","prompt":"input-secret"}},
              "automations":{"nightly":{"enabled":false,
                "trigger":{"type":"cron","expression":"0 9 * * *","timezone":"UTC"},
                "action":{"type":"reminder","text":"private-prompt"}}}}}
            """;
        Files.writeString(home.resolve("configuration.json"), json);
        return json;
    }

    private void noWork() {
        assertFalse(Files.exists(home.resolve("bestie/state/journal")));
        assertFalse(Files.exists(home.resolve("bestie/sessions")));
        assertFalse(Files.exists(home.resolve("bestie/configuration.json")));
    }

    private Map<String, Object> cli(final String... arguments) throws Exception {
        final var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1",
                "-XX:ActiveProcessorCount=2",
                "-cp",
                System.getProperty("java.class.path"),
                "io.yupiik.fusion.framework.api.main.CliLauncher"));
        command.addAll(arguments(arguments));
        final var output = home.resolve("command-output.json");
        final var error = home.resolve("command-error.txt");
        final var process = new ProcessBuilder(command)
                .redirectOutput(output.toFile())
                .redirectError(error.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Model-free CLI did not terminate");
            assertEquals(0, process.exitValue(), Files.readString(error));
            try (final var support = new ArtifactTestSupport(home.resolve("mapper"))) {
                return BestieConfigurationDocument.parse(support.mapper(), Files.readString(output));
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "CLI process termination not confirmed");
            }
        }
    }
}
