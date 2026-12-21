/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieTasksExecutionPolicyCommandTest {
    @TempDir
    Path home;

    private static final String CONFIGURATION = """
        {"provider":{"apiKey":"private-provider-key"},"bestie":{
          "tasks":{
            "audit":{"name":"Audit","prompt":"private-audit-prompt","independentRuns":true},
            "bound":{"name":"Bound","prompt":"private-bound-prompt","workspace":{"path":"/private/workspace"}},
            "default":{"name":"Default","prompt":"private-default-prompt"}}}}
        """;

    @BeforeEach
    void configuration() throws Exception {
        Files.writeString(home.resolve("configuration.json"), CONFIGURATION);
    }

    @Test
    void listShowsPolicyWithoutDisclosingTaskInputsOrStartingWork() {
        final var result = cli("list");
        assertEquals(true, result.get("definitionsOnly"));
        final var tasks = ((List<?>) result.get("tasks"))
                .stream().map(BestieConfigurationDocument::object).toList();
        assertEquals(
                List.of("audit", "bound", "default"),
                tasks.stream().map(task -> task.get("id")).toList());
        assertEquals(true, tasks.getFirst().get("independentRuns"));
        assertEquals(true, tasks.getFirst().get("permitsIndependentRuns"));
        assertEquals(List.of(), tasks.getFirst().get("independentRunsIneligibilityReasons"));
        assertEquals(false, tasks.get(1).get("permitsIndependentRuns"));
        assertEquals(List.of("workspace"), tasks.get(1).get("independentRunsIneligibilityReasons"));
        assertEquals(false, tasks.getLast().get("permitsIndependentRuns"));
        assertEquals(List.of(), tasks.getLast().get("independentRunsIneligibilityReasons"));
        assertRedacted(result);
        assertFalse(Files.exists(home.resolve("bestie/configuration.json")));
        assertFalse(Files.exists(home.resolve("bestie/state/journal")));
        assertFalse(Files.exists(home.resolve("bestie/sessions")));
    }

    @Test
    void inspectAndUpdateGoThroughFusionAndOnlyAffectFutureAdmissions() throws Exception {
        final var inspected = cli("execution-policy", "--bestie-tasks-execution-policy-task", "default");
        assertEquals("default", inspected.get("taskId"));
        assertEquals(false, inspected.get("permitsIndependentRuns"));
        assertEquals(List.of(), inspected.get("independentRunsIneligibilityReasons"));
        assertRedacted(inspected);
        assertFalse(Files.exists(home.resolve("bestie/state/journal")));

        final var revision = inspected.get("revision").toString();
        final var update = new ArrayList<>(List.of(
                "execution-policy",
                "--task",
                "default",
                "--independent-runs",
                "true",
                "--expected-revision",
                revision,
                "--request-id",
                "enable-default-task",
                "--apply",
                "false"));
        assertThrows(IllegalArgumentException.class, () -> cli(update.toArray(String[]::new)));
        final var preview = cli(
                "execution-policy", "--task", "default", "--independent-runs", "true", "--expected-revision", revision);
        assertEquals("preview", preview.get("status"));
        assertEquals(true, preview.get("canApply"));
        assertEquals(List.of(), preview.get("heldRuns"));
        assertFalse(Files.exists(home.resolve("bestie/configuration.json")));
        assertFalse(Files.exists(home.resolve("bestie/state/journal")));

        update.set(update.size() - 1, "true");
        final var saved = cli(update.toArray(String[]::new));
        assertEquals("future-admissions-only", saved.get("scope"));
        assertNotEquals(revision, saved.get("revision"));
        assertRedacted(saved);
        assertEquals(saved, cli(update.toArray(String[]::new)), "Retry the exact mutation without a second write");

        final var current = cli("execution-policy", "--task", "default");
        assertEquals(saved.get("revision"), current.get("revision"));
        assertEquals(true, current.get("independentRuns"));
        assertEquals(true, current.get("permitsIndependentRuns"));
        assertNotEquals(inspected.get("taskRevision"), current.get("taskRevision"));
        assertEquals(CONFIGURATION, Files.readString(home.resolve("configuration.json")));
        assertTrue(Files.readString(home.resolve("bestie/configuration.json")).contains("private-default-prompt"));
        assertFalse(Files.exists(home.resolve("bestie/sessions")));

        final var list = cli("list");
        assertEquals(saved.get("revision"), list.get("revision"));
        final var tasks = (List<?>) list.get("tasks");
        assertEquals("Default", object(tasks.getLast()).get("name"));
        assertEquals(true, object(tasks.getLast()).get("permitsIndependentRuns"));
        assertEquals(true, object(tasks.getFirst()).get("permitsIndependentRuns"));
        assertEquals(false, object(tasks.get(1)).get("permitsIndependentRuns"));

        cli(
                "execution-policy",
                "--task",
                "default",
                "--independent-runs",
                "false",
                "--expected-revision",
                saved.get("revision").toString(),
                "--request-id",
                "disable-default-task",
                "--apply",
                "true");
        final var disabled = cli("execution-policy", "--task", "default");
        assertEquals(false, disabled.get("independentRuns"));
        assertEquals(false, disabled.get("permitsIndependentRuns"));
    }

    @Test
    void rejectsMalformedStaleAndIneligibleChangesWithoutPublishingAnOverlay() {
        final var revision = cli("list").get("revision").toString();
        assertThrows(
                IllegalArgumentException.class,
                () -> cli("execution-policy", "--task", "audit", "--independent-runs", "flase"));
        assertThrows(
                IllegalStateException.class,
                () -> cli(
                        "execution-policy",
                        "--task",
                        "audit",
                        "--independent-runs",
                        "false",
                        "--expected-revision",
                        "stale",
                        "--request-id",
                        "stale-policy-edit",
                        "--apply",
                        "true"));
        assertThrows(
                IllegalArgumentException.class,
                () -> cli(
                        "execution-policy",
                        "--task",
                        "bound",
                        "--independent-runs",
                        "true",
                        "--expected-revision",
                        revision,
                        "--request-id",
                        "ineligible-policy-edit",
                        "--apply",
                        "true"));
        assertFalse(Files.exists(home.resolve("bestie/configuration.json")));
    }

    private static void assertRedacted(final Map<String, Object> output) {
        final var rendered = output.toString();
        assertFalse(rendered.contains("private-"));
        assertFalse(rendered.contains("/private/workspace"));
    }

    private Map<String, Object> cli(final String... command) {
        final var args = new ArrayList<>(List.of("bestie", "tasks"));
        args.addAll(List.of(command));
        args.addAll(List.of(
                "--storageHome", home.toString(),
                "--bestie-execution-tempRoot", home.resolve("scratch").toString()));
        final var output = new ByteArrayOutputStream();
        try (final var out = new PrintStream(output, false, StandardCharsets.UTF_8);
                final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Stdout.class, () -> new Stdout(out)))
                        .start();
                final var awaiter = container.lookup(CliAwaiter.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            awaiter.instance().await();
            return BestieConfigurationDocument.parse(mapper.instance(), output.toString(StandardCharsets.UTF_8));
        }
    }
}
