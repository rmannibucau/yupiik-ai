/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@DefaultScoped
@Command(
        name = {"bestie", "tasks", "execution-policy"},
        description = "Inspect, preview or apply the independent-runs policy of one task for future admissions only.")
public class BestieTasksExecutionPolicyCommand implements Runnable {
    private final Conf options;
    private final ConfigurationCatalog catalog;
    private final BestieConfigurationService configuration;
    private final JsonMapper mapper;
    private final Stdout stdout;
    private final BestieRuns runs;

    public BestieTasksExecutionPolicyCommand(
            final Conf options,
            final ConfigurationCatalog catalog,
            final BestieConfigurationService configuration,
            final JsonMapper mapper,
            final Stdout stdout,
            final BestieRuns runs) {
        this.options = options;
        this.catalog = catalog;
        this.configuration = configuration;
        this.mapper = mapper;
        this.stdout = stdout;
        this.runs = runs;
    }

    @Override
    public void run() {
        if (options.task() == null || options.task().isBlank()) {
            throw new IllegalArgumentException("Execution policy requires an exact --task ID.");
        }
        final var value = options.independentRuns();
        if (value != null && !("true".equals(value) || "false".equals(value))) {
            throw new IllegalArgumentException("Expected --independent-runs true or false.");
        }
        if (options.apply()) {
            if (value == null
                    || options.expectedRevision() == null
                    || options.expectedRevision().isBlank()) {
                throw new IllegalArgumentException("Apply requires --independent-runs and --expected-revision.");
            }
            configuration.setTaskIndependentRuns(
                    options.requestId() == null ? UUID.randomUUID().toString() : options.requestId(),
                    options.expectedRevision(),
                    options.task(),
                    Boolean.parseBoolean(value));
            print(null, null, "applied");
        } else {
            if (options.requestId() != null) {
                throw new IllegalArgumentException("--request-id requires --apply true.");
            }
            print(
                    options.expectedRevision(),
                    value == null ? null : Boolean.valueOf(value),
                    value == null ? "inspection" : "preview");
        }
    }

    private void print(final String expected, final Boolean proposed, final String status) {
        final var current = catalog.get();
        if (expected != null && !expected.equals(current.revision())) {
            throw new IllegalStateException("Configuration changed; inspect the current revision again.");
        }
        final var selected = current.tasks().get(options.task());
        if (selected == null) {
            throw new IllegalArgumentException("Unknown task ID.");
        }
        final var task = selected.definition();
        final var privateProject = current.privateProject(options.task(), task);
        final var reasons = task.independentRunsIneligibilityReasons(privateProject);
        final var output = new LinkedHashMap<String, Object>();
        output.put("taskId", options.task());
        output.put("revision", current.revision());
        output.put("taskRevision", selected.revision());
        output.put("status", status);
        output.put("independentRuns", Boolean.TRUE.equals(task.independentRuns()));
        output.put("permitsIndependentRuns", task.permitsIndependentRuns(privateProject));
        output.put("independentRunsIneligibilityReasons", reasons);
        output.put("scope", "future-admissions-only");
        output.put("activation", "unchanged");
        if (proposed != null) {
            output.put("proposedIndependentRuns", proposed);
            output.put("canApply", !proposed || reasons.isEmpty());
        }
        try {
            final var observed = runs.inspectRuns();
            final var held = observed.runs().stream()
                    .filter(run -> options.task().equals(run.taskId())
                            && run.claimsHeld()
                            && ("held".equals(run.settlement()) || "checking-closure".equals(run.settlement())))
                    .map(run -> Map.of(
                            "id",
                            run.id(),
                            "generation",
                            run.generation(),
                            "independentRuns",
                            run.independentRuns(),
                            "settlement",
                            run.settlement()))
                    .toList();
            output.put("heldRuns", held);
            output.put("heldRunsStatus", observed.recorded() ? "last-recorded" : "unavailable");
        } catch (final BestieJournal.JournalException unavailable) {
            output.put("heldRuns", List.of());
            output.put("heldRunsStatus", "unavailable");
        }
        output.put(
                "warning",
                "A new run can duplicate unknown external effects. Existing runs retain their pinned policy and claims.");
        stdout.stream().println(mapper.toString(output));
    }

    @RootConfiguration("bestie.tasks.execution-policy")
    public record Conf(
            @Property(required = true, documentation = "Exact existing task ID.")
            String task,

            @Property(value = "independent-runs", documentation = "Set true or false; omit to inspect only.")
            String independentRuns,

            @Property(value = "expected-revision", documentation = "Effective configuration revision from inspection.")
            String expectedRevision,

            @Property(
                    value = "request-id",
                    documentation = "Optional stable apply request ID; reuse only for the same update.")
            String requestId,

            @Property(
                    defaultValue = "false",
                    documentation = "Apply the revision-bound change; default is preview only.")
            boolean apply) {}
}
