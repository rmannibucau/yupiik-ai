/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.schedule;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AutomationValidationServiceTest {
    private final AutomationValidationService validator =
            new AutomationValidationService(new ScheduleCalculator(), new TaskValidationService());
    private final TaskDefinition.Limits limits =
            new TaskDefinition.Limits("PT1H", null, null, 10L, 1000L, 1000L, 10L, 65536L, 65536L);
    private final AutomationDefinition.Trigger trigger =
            new AutomationDefinition.Trigger("daily", null, null, null, "08:30", "Europe/Paris", null, null);
    private final TaskValidationService.Bindings bindings = new TaskValidationService.Bindings(
            Set.of("agent"),
            Set.of("project"),
            Set.of("policy"),
            Set.of("$local/small"),
            Set.of(),
            Set.of(),
            Map.of(),
            Map.of(),
            "definition");

    @Test
    void referenceAndLegacyInlineNormalizeThroughTheSameTaskValidatorWithoutActivation() {
        final var task = new TaskDefinition(
                "Task", "agent", null, null, "project", null, "Review", "policy", "PLAN", Map.of(), null, null, null,
                null, limits, null, null, null, null);
        final var context = new AutomationValidationService.Context(Map.of("task", task), bindings, "agent", limits);
        final var reference = action("agent-task", "task", null, null);
        final var resolved = validator.validate(
                "automation", new AutomationDefinition(false, trigger, reference, null), null, context);
        assertEquals(task.withDefaultLimits(), resolved.resolvedTask().definition());
        assertFalse(resolved.definition().enabled());
        final var inline = action("agent-task", null, "project", "Review");
        final var normalized =
                validator.validate("automation", new AutomationDefinition(false, trigger, inline, null), null, context);
        assertEquals("project", normalized.resolvedTask().definition().project());
        assertEquals(
                resolved.resolvedTask().definition().limits(),
                normalized.resolvedTask().definition().limits());
        assertEquals("agent", normalized.resolvedTask().definition().agent());
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validate(
                        "automation",
                        new AutomationDefinition(
                                false, trigger, action("agent-task", "task", "project", "Review"), null),
                        null,
                        context));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validate(
                        "automation",
                        new AutomationDefinition(false, trigger, action("agent-task", "missing", null, null), null),
                        null,
                        context));
        final var unconfigured = new AutomationValidationService.Context(Map.of(), bindings, null, null);
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validate(
                        "automation", new AutomationDefinition(false, trigger, inline, null), null, unconfigured));
    }

    @Test
    void inlineCompactionIsValidatedAndCannotBeMixedWithAReference() {
        final var context = new AutomationValidationService.Context(Map.of(), bindings, "agent", limits);
        for (final var ref : List.of("", "$local/small")) {
            final var inline = action("agent-task", null, "project", "Review", ref);
            final var result =
                    validator.validate("audit", new AutomationDefinition(false, trigger, inline, null), null, context);
            assertEquals(ref, result.resolvedTask().definition().compactionModelRef());
        }
        final var unknown = action("agent-task", null, "project", "Review", "$local/unknown");
        assertEquals(
                "compactionModelRef",
                assertThrows(
                                TaskValidationService.ValidationException.class,
                                () -> validator.validate(
                                        "audit",
                                        new AutomationDefinition(false, trigger, unknown, null),
                                        null,
                                        context))
                        .field());
        final var mixed = action("agent-task", "task", null, null, "");
        assertEquals(
                "mixed task reference/inline",
                assertThrows(
                                TaskValidationService.ValidationException.class,
                                () -> validator.validate(
                                        "audit", new AutomationDefinition(false, trigger, mixed, null), null, context))
                        .field());
    }

    @Test
    void typedActionsRejectMixedFieldsAndUnknownDispatchTypes() {
        final var context = new AutomationValidationService.Context(Map.of(), bindings, null, null);
        final var reminder = new AutomationDefinition.Action(
                "reminder",
                null,
                null,
                "Remember",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        assertNull(validator
                .validate("a", new AutomationDefinition(null, trigger, reminder, null), null, context)
                .resolvedTask());
        final var learn = action("learn", null, null, null);
        assertNull(validator
                .validate("a", new AutomationDefinition(null, trigger, learn, null), null, context)
                .resolvedTask());
        for (final var action : List.of(
                action("shell", null, null, null),
                action("learn", "task", null, null),
                action("reminder", null, null, null),
                action("agent-task", null, null, null),
                action("learn", null, "project", "Review"))) {
            assertThrows(
                    TaskValidationService.ValidationException.class,
                    () -> validator.validate(
                            "a", new AutomationDefinition(false, trigger, action, null), null, context));
        }
    }

    @Test
    void triggerActionAndContextAreDeeplyImmutable() {
        final var weekdays = new ArrayList<>(List.of("MON"));
        final var scheduled =
                new AutomationDefinition.Trigger("daily", null, null, null, "08:30", "UTC", weekdays, null);
        weekdays.clear();
        assertEquals(List.of("MON"), scheduled.weekdays());
        assertThrows(
                UnsupportedOperationException.class, () -> scheduled.weekdays().clear());
        final var inputs = new HashMap<>(Map.of("flag", new TaskDefinition.Value("boolean", null, null, true)));
        final var action = new AutomationDefinition.Action(
                "agent-task",
                "task",
                inputs,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        inputs.clear();
        assertEquals(1, action.inputs().size());
        assertThrows(UnsupportedOperationException.class, () -> action.inputs().clear());
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> validator.validate(
                        "a",
                        new AutomationDefinition(
                                false,
                                new AutomationDefinition.Trigger(
                                        "once", "2000-01-01T00:00:00Z", null, null, null, null, null, null),
                                action("learn", null, null, null),
                                null),
                        Instant.parse("2026-11-26T00:00:00Z"),
                        new AutomationValidationService.Context(Map.of(), bindings, null, null)));
    }

    private AutomationDefinition.Action action(
            final String type, final String task, final String project, final String prompt) {
        return action(type, task, project, prompt, null);
    }

    private AutomationDefinition.Action action(
            final String type, final String task, final String project, final String prompt, final String compaction) {
        return new AutomationDefinition.Action(
                type,
                task,
                null,
                null,
                project,
                prompt,
                project == null ? null : "policy",
                project == null ? null : "PLAN",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                compaction);
    }
}
