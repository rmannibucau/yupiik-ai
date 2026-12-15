/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.schedule;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.identifier;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.require;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.text;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.time.Instant;
import java.util.Map;

/** Shared definition validation/normalization only; never admits, activates or dispatches an action. */
public class AutomationValidationService {
    private final ScheduleCalculator schedules;
    private final TaskValidationService tasks;

    public AutomationValidationService(final ScheduleCalculator schedules, final TaskValidationService tasks) {
        this.schedules = schedules;
        this.tasks = tasks;
    }

    public ValidatedAutomation validate(
            final String id, final AutomationDefinition definition, final Instant creationTime, final Context context) {
        identifier(id, "automationId");
        require(definition != null && definition.action() != null && context != null, "automation");
        schedules.validate(definition.trigger(), creationTime);
        if (definition.delivery() != null) {
            require("agent-inbox".equals(definition.delivery().type()), "delivery.type");
        }
        final var action = definition.action();
        require(action.type() != null, "action.type");
        final var inline = hasInline(action);
        final TaskValidationService.ValidatedTask resolved;
        switch (action.type()) {
            case "learn" -> {
                require(
                        action.task() == null && action.inputs() == null && action.text() == null && !inline,
                        "learn fields");
                resolved = null;
            }
            case "reminder" -> {
                require(action.task() == null && action.inputs() == null && !inline, "reminder fields");
                text(action.text(), TaskValidationService.MAX_TEXT_BYTES, "reminder.text");
                resolved = null;
            }
            case "agent-task" -> {
                require(action.text() == null, "agent-task.text");
                final var inputs = action.inputs() == null ? Map.<String, TaskDefinition.Value>of() : action.inputs();
                if (action.task() != null) {
                    identifier(action.task(), "action.task");
                    require(!inline, "mixed task reference/inline");
                    final var task = context.tasks().get(action.task());
                    require(task != null, "action.task missing");
                    resolved = tasks.validate(action.task(), task, inputs, context.bindings());
                } else {
                    require(inline, "missing agent-task specification");
                    final var task = new TaskDefinition(
                            id,
                            action.agent() == null ? context.inlineAgent() : action.agent(),
                            action.skills(),
                            action.instructions(),
                            action.project(),
                            action.workspace(),
                            action.prompt(),
                            action.executionPolicy(),
                            action.mode(),
                            Map.of(),
                            action.restrictions(),
                            action.modelRef(),
                            action.fallbackModelRefs(),
                            action.knowledge(),
                            action.limits() == null ? context.inlineLimits() : action.limits(),
                            action.continuation(),
                            action.reports(),
                            action.conflicts(),
                            action.delivery(),
                            null,
                            action.compactionModelRef());
                    resolved = tasks.validate(id, task, inputs, context.bindings());
                }
            }
            default -> throw new TaskValidationService.ValidationException("invalid-definition", "action.type");
        }
        return new ValidatedAutomation(definition, resolved);
    }

    private boolean hasInline(final AutomationDefinition.Action action) {
        return action.project() != null
                || action.prompt() != null
                || action.executionPolicy() != null
                || action.mode() != null
                || action.agent() != null
                || action.skills() != null
                || action.instructions() != null
                || action.workspace() != null
                || action.restrictions() != null
                || action.modelRef() != null
                || action.compactionModelRef() != null
                || action.fallbackModelRefs() != null
                || action.knowledge() != null
                || action.limits() != null
                || action.continuation() != null
                || action.reports() != null
                || action.conflicts() != null
                || action.delivery() != null;
    }

    /** Inline defaults must be explicitly resolved from trusted setup by the parent; none are invented here. */
    public record Context(
            Map<String, TaskDefinition> tasks,
            TaskValidationService.Bindings bindings,
            String inlineAgent,
            TaskDefinition.Limits inlineLimits) {
        public Context {
            tasks = Map.copyOf(tasks);
        }
    }

    @JsonModel
    public record ValidatedAutomation(
            AutomationDefinition definition, TaskValidationService.ValidatedTask resolvedTask) {}
}
