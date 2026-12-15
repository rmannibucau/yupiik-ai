/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.schedule;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import java.util.List;
import java.util.Map;

@JsonModel
public record AutomationDefinition(
        @Property(documentation = "Whether the automation is enabled for scheduled execution.")
        Boolean enabled,

        @Property(documentation = "Schedule that determines when the automation is due.")
        Trigger trigger,

        @Property(documentation = "Action to perform when the automation runs.")
        Action action,

        @Property(documentation = "Destination for automation notifications.")
        TaskDefinition.Delivery delivery) {
    /** Strict discriminated data; mutually exclusive fields are checked by ScheduleCalculator. */
    @JsonModel
    public record Trigger(
            @Property(
                    documentation = "Schedule type: once, interval, daily, or cron. Supply only fields for that type.")
            String type,

            @Property(documentation = "UTC timestamp for a once trigger, in ISO-8601 format.")
            String instant,

            @Property(documentation = "UTC timestamp from which an interval schedule is measured, in ISO-8601 format.")
            String anchor,

            @Property(documentation = "Time between interval occurrences, as an ISO-8601 duration.")
            String interval,

            @Property(documentation = "Local time of day for a daily trigger.")
            String time,

            @Property(documentation = "Time zone ID used to interpret daily and cron schedules.")
            String timezone,

            @Property(
                    documentation = "Optional days for a daily trigger, using MON through SUN; omit to run every day.")
            List<String> weekdays,

            @Property(
                    documentation =
                            "Numeric five-field cron expression: minute, hour, day of month, month, day of week.")
            String expression) {
        public Trigger {
            weekdays = weekdays == null ? null : List.copyOf(weekdays);
        }
    }

    /** Preserves the original flat inline agent-task form; references and inline fields are mutually exclusive. */
    @JsonModel
    public record Action(
            @Property(documentation = "Action type: learn, reminder, or agent-task.")
            String type,

            @Property(documentation = "ID of a reusable task to run. Do not combine with inline agent-task fields.")
            String task,

            @Property(documentation = "Literal values for the referenced task's declared inputs, keyed by input name.")
            Map<String, TaskDefinition.Value> inputs,

            @Property(documentation = "Notification text for a reminder action.")
            String text,

            @Property(documentation = "Trusted project ID for an inline agent-task.")
            String project,

            @Property(documentation = "Instructions given to the agent for an inline agent-task.")
            String prompt,

            @Property(documentation = "Owner-defined execution policy ID for an inline agent-task.")
            String executionPolicy,

            @Property(documentation = "Agent operating mode for an inline agent-task: PLAN or BUILD.")
            String mode,

            @Property(documentation = "Configured agent ID for an inline agent-task.")
            String agent,

            @Property(documentation = "Skill IDs to include as required knowledge references for an inline agent-task.")
            List<String> skills,

            @Property(
                    documentation =
                            "Instruction IDs to include as required knowledge references for an inline agent-task.")
            List<String> instructions,

            @Property(documentation = "Optional existing project workspace for an inline agent-task.")
            TaskDefinition.Workspace workspace,

            @Property(
                    documentation =
                            "Access restrictions and selections for an inline agent-task, within the owner policy.")
            TaskDefinition.Restrictions restrictions,

            @Property(documentation = "Model reference in $providerId/model form for an inline agent-task.")
            String modelRef,

            @Property(
                    documentation =
                            "Fallback model references for an inline agent-task. Worker execution currently requires this list to be empty or omitted.")
            List<String> fallbackModelRefs,

            @Property(documentation = "Knowledge scopes, references, and provider exceptions for an inline agent-task.")
            TaskDefinition.Knowledge knowledge,

            @Property(
                    documentation =
                            "Time, usage, and output ceilings for an inline agent-task. Omitted limits use finite defaults.")
            TaskDefinition.Limits limits,

            @Property(documentation = "Optional continuation policy for an inline agent-task.")
            TaskDefinition.Continuation continuation,

            @Property(documentation = "Report generation, size, and retention settings for an inline agent-task.")
            TaskDefinition.Reports reports,

            @Property(
                    documentation =
                            "Conflict keys that prevent overlapping runs of an inline agent-task with other runs sharing a key.")
            List<String> conflicts,

            @Property(documentation = "Destination for result notifications from an inline agent-task.")
            TaskDefinition.Delivery delivery,

            @Property(
                    documentation =
                            "Exact $providerId/model reference for inline task compaction. Omitted or blank uses the task model.")
            String compactionModelRef) {
        public Action(
                final String type,
                final String task,
                final Map<String, TaskDefinition.Value> inputs,
                final String text,
                final String project,
                final String prompt,
                final String executionPolicy,
                final String mode,
                final String agent,
                final List<String> skills,
                final List<String> instructions,
                final TaskDefinition.Workspace workspace,
                final TaskDefinition.Restrictions restrictions,
                final String modelRef,
                final List<String> fallbackModelRefs,
                final TaskDefinition.Knowledge knowledge,
                final TaskDefinition.Limits limits,
                final TaskDefinition.Continuation continuation,
                final TaskDefinition.Reports reports,
                final List<String> conflicts,
                final TaskDefinition.Delivery delivery) {
            this(
                    type,
                    task,
                    inputs,
                    text,
                    project,
                    prompt,
                    executionPolicy,
                    mode,
                    agent,
                    skills,
                    instructions,
                    workspace,
                    restrictions,
                    modelRef,
                    fallbackModelRefs,
                    knowledge,
                    limits,
                    continuation,
                    reports,
                    conflicts,
                    delivery,
                    null);
        }

        public Action {
            inputs = inputs == null ? null : Map.copyOf(inputs);
            skills = skills == null ? null : List.copyOf(skills);
            instructions = instructions == null ? null : List.copyOf(instructions);
            fallbackModelRefs = fallbackModelRefs == null ? null : List.copyOf(fallbackModelRefs);
            conflicts = conflicts == null ? null : List.copyOf(conflicts);
        }
    }
}
