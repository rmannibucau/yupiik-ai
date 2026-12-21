/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskFailure;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Persisted records. Times use UTC ISO-8601; content is stored in purgeable journal blobs. */
public final class CoordinatorModels {
    private CoordinatorModels() {}

    /** All transitive content must be resolved before admission, not reloaded by a continuation. */
    @JsonModel
    public record RunSpec(
            String taskId,
            String taskRevision,
            String configurationRevision,
            TaskDefinition task,
            Map<String, TaskDefinition.Value> inputs,
            Map<String, String> pins,
            List<String> claims,
            String admittedAt,
            RunBudgetLedger.Limits budget,
            String action,
            String text) {
        public RunSpec {
            inputs = Map.copyOf(inputs);
            pins = Map.copyOf(pins);
            claims = claims.stream().distinct().sorted().toList();
        }
    }

    @JsonModel
    public record Run(
            String id,
            RunSpec spec,
            String source,
            String intent,
            RunStatus status,
            long generation,
            int invocation,
            boolean claimsHeld,
            boolean cancelRequested,
            String attempt,
            String boot,
            long pid,
            String processStart,
            String leaseUntil,
            String invocationDeadline,
            String nextEligible,
            TaskOutcome outcome,
            Map<String, String> checkpoints,
            String reason) {
        public Run {
            Objects.requireNonNull(status, "Run status is required");
            checkpoints = checkpoints == null ? Map.of() : Map.copyOf(checkpoints);
        }
    }

    @JsonModel
    public record Schedule(
            String id,
            String revision,
            String activatedAt,
            String evaluatedThrough,
            String pendingOccurrence,
            String pendingInstant,
            String expiredOccurrence,
            boolean coalesced) {}

    @JsonModel
    public record Receipt(String binding, String runId, EffectsAcknowledgment effectsAcknowledgment) {
        public Receipt(final String binding, final String runId) {
            this(binding, runId, null);
        }
    }

    /** Owner decision, not an acceptance receipt or evidence of effects. Stored with the release. */
    @JsonModel
    public record EffectsAcknowledgment(
            String owner,
            long generation,
            String attempt,
            String acknowledgedAt,
            String priorReason,
            List<String> unknownEffects) {}

    @JsonModel
    public record ClaimHolder(String runId, long generation, RunStatus status, String reason) {}

    @JsonModel
    public record State(Map<String, Run> runs, Map<String, Schedule> schedules, Map<String, Receipt> receipts) {
        public State {
            runs = Map.copyOf(runs);
            schedules = Map.copyOf(schedules);
            receipts = Map.copyOf(receipts);
        }
    }

    /** First committed terminal transition, not a worker assertion or a termination proof. */
    @JsonModel
    public record TerminalTransition(long generation, String terminalAt) {}

    /** Flat envelope remains readable as State; missing terminal metadata in legacy commits stays unknown. */
    @JsonModel
    public record Commit(
            Map<String, Run> runs,
            Map<String, Schedule> schedules,
            Map<String, Receipt> receipts,
            Map<String, TerminalTransition> terminals) {
        public Commit {
            runs = Map.copyOf(runs);
            schedules = Map.copyOf(schedules);
            receipts = Map.copyOf(receipts);
            terminals = terminals == null ? Map.of() : Map.copyOf(terminals);
        }
    }

    /** Retained task outcome, not the coordinator disposition, termination proof or delivery evidence. */
    @JsonModel
    public record WorkerOutcome(TaskOutcome.Status status, String summary, String reason) {}

    @JsonModel
    public record BudgetDenial(String code, String detail, Long used, Long cap) {}

    /** Read projection excludes prompts, authority grants, credentials and worker tokens. */
    @JsonModel
    public record RunView(
            String id,
            String taskId,
            String taskRevision,
            String source,
            RunStatus status,
            long generation,
            int invocation,
            boolean claimsHeld,
            boolean cancelRequested,
            String admittedAt,
            String expiresAt,
            String nextEligible,
            String reason,
            TaskFailure failure,
            List<String> failureExcerpt,
            WorkerOutcome workerOutcome,
            String reportPublicationStatus,
            BudgetDenial budgetDenial,
            List<io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory.Receipt> budgetDenials,
            List<ClaimHolder> blockedBy,
            boolean independentRuns,
            String settlement) {
        public RunView(
                final String id,
                final String taskId,
                final String taskRevision,
                final String source,
                final RunStatus status,
                final long generation,
                final int invocation,
                final boolean claimsHeld,
                final boolean cancelRequested,
                final String admittedAt,
                final String expiresAt,
                final String nextEligible,
                final String reason) {
            this(
                    id,
                    taskId,
                    taskRevision,
                    source,
                    status,
                    generation,
                    invocation,
                    claimsHeld,
                    cancelRequested,
                    admittedAt,
                    expiresAt,
                    nextEligible,
                    reason,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    false,
                    null);
        }

        public RunView {
            Objects.requireNonNull(status, "Run status is required");
            blockedBy = blockedBy == null ? List.of() : List.copyOf(blockedBy);
        }
    }

    static String settlement(final Run run) {
        if (run.status() == RunStatus.RECONCILIATION_REQUIRED) {
            return "held";
        }
        if (run.status() == RunStatus.FINISHING) {
            return "checking-closure";
        }
        if (!run.status().terminal() || run.claimsHeld()) {
            return null;
        }
        return switch (Objects.toString(run.reason(), "")) {
            case "effects-unconfirmed" -> "released-effects-unconfirmed";
            case "unknown-effects-acknowledged" -> "released-effects-acknowledged";
            default -> "closed";
        };
    }

    @JsonModel
    public record Snapshot(long revision, List<RunView> runs, List<Schedule> schedules, boolean closed) {
        public Snapshot {
            runs = List.copyOf(runs);
            schedules = List.copyOf(schedules);
        }
    }

    /** Last committed observation only; does not establish controller liveness or worker termination. */
    @JsonModel
    public record Observation(long revision, boolean recorded, List<RunView> runs, List<Schedule> schedules) {
        public Observation {
            runs = List.copyOf(runs);
            schedules = List.copyOf(schedules);
        }
    }

    public record Task(String revision, TaskDefinition definition) {}

    public record Automation(String revision, String activatedAt, AutomationDefinition definition) {}

    public record Catalog(String revision, Map<String, Task> tasks, Map<String, Automation> automations) {
        public Catalog {
            tasks = Map.copyOf(tasks);
            automations = Map.copyOf(automations);
        }
    }
}
