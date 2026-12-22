/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition.Trigger;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService.ValidationException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Read-only discovery shared by frontends. No coordinator construction, activation or provider access. */
@ApplicationScoped
public class BestieDefinitions {
    private static final int MAX_ROWS = 1000;
    private final ConfigurationCatalog catalog;
    private final Clock clock;
    private final ScheduleCalculator schedules = new ScheduleCalculator();

    public BestieDefinitions(final ConfigurationCatalog catalog, final Clock clock) {
        this.catalog = catalog;
        this.clock = clock;
    }

    /** Deliberately excludes prompts, workspace paths, inputs and credential/integration bindings. */
    public Snapshot snapshot() {
        final var current = catalog.get();
        final var tasks = current.tasks().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .limit(MAX_ROWS)
                .map(entry -> {
                    final var task = entry.getValue().definition();
                    return new Task(
                            entry.getKey(),
                            entry.getValue().revision(),
                            task.name(),
                            task.agent(),
                            task.project(),
                            task.executionPolicy(),
                            task.mode(),
                            task.modelRef(),
                            task.limits(),
                            Boolean.TRUE.equals(task.independentRuns()),
                            current.permitsIndependentRuns(entry.getKey(), task),
                            task.independentRunsIneligibilityReasons(current.privateProject(entry.getKey(), task)));
                })
                .toList();
        final var automations = current.automations().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .limit(MAX_ROWS)
                .map(entry -> {
                    final var automation = entry.getValue().definition();
                    return new Automation(
                            entry.getKey(),
                            entry.getValue().revision(),
                            Boolean.TRUE.equals(automation.enabled()),
                            automation.trigger() == null
                                    ? null
                                    : automation.trigger().type(),
                            automation.action() == null
                                    ? null
                                    : automation.action().type(),
                            automation.action() == null
                                    ? null
                                    : automation.action().task(),
                            validatedTrigger(automation.trigger(), schedules));
                })
                .toList();
        return new Snapshot(
                current.revision(),
                true,
                current.tasks().size(),
                current.automations().size(),
                tasks,
                automations);
    }

    /** A hypothetical calendar preview, including disabled definitions; never sets an activation anchor. */
    public Preview preview(final String id, final Instant after, final int count) {
        if (id == null || id.isBlank() || count < 1 || count > 100) {
            throw new IllegalArgumentException("Preview requires an automation id and count in [1, 100]");
        }
        final var current = catalog.get();
        final var automation = current.automations().get(id);
        if (automation == null) {
            throw new IllegalArgumentException("Unknown automation: " + id);
        }
        final var boundary = after == null ? clock.instant() : after;
        return new Preview(
                current.revision(),
                id,
                automation.revision(),
                Boolean.TRUE.equals(automation.definition().enabled()),
                true,
                boundary.toString(),
                schedules.preview(
                        id, automation.revision(), automation.definition().trigger(), boundary, boundary, count));
    }

    @JsonModel
    public record Snapshot(
            String revision,
            boolean definitionsOnly,
            int totalTasks,
            int totalAutomations,
            List<Task> tasks,
            List<Automation> automations) {
        public Snapshot {
            tasks = List.copyOf(tasks);
            automations = List.copyOf(automations);
        }
    }

    @JsonModel
    public record Task(
            String id,
            String revision,
            String name,
            String agent,
            String project,
            String executionPolicy,
            String mode,
            String modelRef,
            TaskDefinition.Limits limits,
            boolean independentRuns,
            boolean permitsIndependentRuns,
            List<String> independentRunsIneligibilityReasons) {}

    @JsonModel
    public record Automation(
            String id,
            String revision,
            boolean enabled,
            String trigger,
            String action,
            String task,
            Trigger triggerDetails) {}

    /** Legacy definitions may be inspectable even when their schedule fields fail current validation. */
    public static Trigger validatedTrigger(final Trigger trigger, final ScheduleCalculator calculator) {
        try {
            calculator.validate(trigger, null);
            return trigger;
        } catch (final ValidationException invalid) {
            return null;
        }
    }

    @JsonModel
    public record Preview(
            String revision,
            String automationId,
            String definitionRevision,
            boolean enabled,
            boolean hypothetical,
            String after,
            List<ScheduleCalculator.Occurrence> occurrences) {
        public Preview {
            occurrences = List.copyOf(occurrences);
        }
    }
}
