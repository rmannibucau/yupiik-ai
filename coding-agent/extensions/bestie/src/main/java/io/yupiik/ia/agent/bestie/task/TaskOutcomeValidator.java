/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.identifier;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.require;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.text;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** Validates intent only. A valid waiting intent is not proof of persisted checkpoint or worker termination. */
public class TaskOutcomeValidator {
    public ValidatedOutcome validate(final TaskOutcome outcome, final Context context) {
        require(outcome != null && context != null, "outcome/context");
        identifier(context.runId(), "runId");
        require(context.encodedBytes() > 0 && context.encodedBytes() <= context.maxResultBytes(), "outcome bytes");
        text(outcome.summary(), 16384, "outcome.summary");
        require(outcome.artifacts() != null && outcome.artifacts().size() <= 256, "outcome.artifacts");
        require(Set.copyOf(outcome.artifacts()).size() == outcome.artifacts().size(), "outcome.artifacts duplicate");
        for (final var artifact : outcome.artifacts()) {
            owned(artifact, "artifact", context);
        }
        require(outcome.evidence() != null && outcome.evidence().size() <= 256, "outcome.evidence");
        for (final var evidence : outcome.evidence()) {
            require(evidence != null, "outcome.evidence");
            // Qualification is explicitly data, not a promotion to a trusted runtime receipt.
            text(evidence.qualification(), 1024, "evidence.qualification");
            owned(evidence.reference(), "artifact", context);
        }
        if (outcome.checkpoint() != null) {
            final var checkpoint = owned(outcome.checkpoint(), "checkpoint", context);
            require(
                    checkpoint.bytes() > 0
                            && checkpoint.bytes() <= 65536
                            && checkpoint.summaryBytes() >= 0
                            && checkpoint.summaryBytes() <= 16384
                            && checkpoint.artifactCount() >= 0
                            && checkpoint.artifactCount() <= 256,
                    "checkpoint bounds");
        }
        if (outcome.reason() != null) {
            text(outcome.reason(), 16384, "outcome.reason");
        }
        if (outcome.status() != TaskOutcome.Status.WAITING) {
            require(outcome.nextEvaluation() == null, "nextEvaluation only for waiting");
            if (outcome.status() == TaskOutcome.Status.BLOCKED) {
                text(outcome.reason(), 16384, "blocked.reason");
                remaining(context);
            }
            return new ValidatedOutcome(outcome, null);
        }
        require(context.rootInvocation(), "continuation root only");
        require(context.continuation() != null, "continuation disabled");
        require(outcome.checkpoint() != null, "waiting.checkpoint");
        text(outcome.reason(), 16384, "waiting.reason");
        remaining(context);
        final Instant requested;
        try {
            require(outcome.nextEvaluation() != null && outcome.nextEvaluation().endsWith("Z"), "nextEvaluation UTC");
            requested = Instant.parse(outcome.nextEvaluation());
        } catch (final DateTimeException ex) {
            throw new TaskValidationService.ValidationException("invalid-definition", "nextEvaluation");
        }
        require(requested.isAfter(context.now()), "nextEvaluation future");
        if (!requested.isBefore(context.expiry())) {
            throw new BudgetDenied(ControllerBudgetDenial.NEXT_EVALUATION_EXPIRED, "nextEvaluation");
        }
        final Instant minimum;
        try {
            minimum = context.now()
                    .plus(TaskValidationService.duration(context.continuation().minDelay(), "minDelay"));
        } catch (final DateTimeException | ArithmeticException ex) {
            throw new BudgetDenied(ControllerBudgetDenial.MINIMUM_DELAY_EXPIRED, "minDelay");
        }
        final var eligible = requested.isAfter(minimum) ? requested : minimum;
        if (!eligible.isBefore(context.expiry())) {
            throw new BudgetDenied(ControllerBudgetDenial.MINIMUM_DELAY_EXPIRED, "nextEvaluation");
        }
        return new ValidatedOutcome(outcome, eligible.toString());
    }

    private void remaining(final Context context) {
        if (!context.now().isBefore(context.expiry())) {
            throw new BudgetDenied(ControllerBudgetDenial.LIFETIME_EXPIRED, "lifetime");
        }
        if (context.continuation() == null) {
            throw new BudgetDenied(ControllerBudgetDenial.CONTINUATION_DISABLED, "continuation");
        }
        if (context.budgetDenial() != null) {
            throw new BudgetDenied(context.budgetDenial(), "continuation");
        }
        if (context.invocationsReserved() < 1 || context.continuation().maxInvocations() == null) {
            throw new BudgetDenied(ControllerBudgetDenial.CONTINUATION_UNAVAILABLE, "continuation");
        }
        if (context.invocationsReserved() >= context.continuation().maxInvocations()) {
            throw new BudgetDenied(ControllerBudgetDenial.INVOCATION_LIMIT, "continuation");
        }
    }

    private Blob owned(final String id, final String kind, final Context context) {
        identifier(id, "blob reference");
        final var blob = context.blobs().get(id);
        require(
                blob != null && context.runId().equals(blob.runId()) && kind.equals(blob.kind()) && blob.bytes() >= 0,
                "blob ownership/kind");
        return blob;
    }

    /** Metadata from the trusted artifact store, not from task output. */
    @JsonModel
    public record Blob(String runId, String kind, long bytes, long summaryBytes, long artifactCount) {}

    /** Runtime-owned limits and actual bounded decoder byte count, never accepted from the worker payload. */
    public record Context(
            String runId,
            boolean rootInvocation,
            Instant now,
            Instant expiry,
            TaskDefinition.Continuation continuation,
            long invocationsReserved,
            ControllerBudgetDenial budgetDenial,
            long encodedBytes,
            long maxResultBytes,
            Map<String, Blob> blobs) {
        public Context {
            blobs = Map.copyOf(blobs);
        }

        public Context(
                final String runId,
                final boolean rootInvocation,
                final Instant now,
                final Instant expiry,
                final TaskDefinition.Continuation continuation,
                final long invocationsReserved,
                final boolean budgetRemaining,
                final long encodedBytes,
                final long maxResultBytes,
                final Map<String, Blob> blobs) {
            this(
                    runId,
                    rootInvocation,
                    now,
                    expiry,
                    continuation,
                    invocationsReserved,
                    budgetRemaining ? null : ControllerBudgetDenial.BUDGET_EXHAUSTED,
                    encodedBytes,
                    maxResultBytes,
                    blobs);
        }

        public boolean budgetRemaining() {
            return budgetDenial == null;
        }
    }

    public static final class BudgetDenied extends TaskValidationService.ValidationException {
        private final ControllerBudgetDenial denial;

        private BudgetDenied(final ControllerBudgetDenial denial, final String field) {
            super(denial.legacyCode(), field);
            this.denial = denial;
        }

        public ControllerBudgetDenial denial() {
            return denial;
        }
    }

    @JsonModel
    public record ValidatedOutcome(TaskOutcome outcome, String nextEligible) {}
}
