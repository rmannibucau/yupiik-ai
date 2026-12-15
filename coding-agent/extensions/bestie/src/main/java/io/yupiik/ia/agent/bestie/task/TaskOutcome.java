/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt;
import java.util.List;
import java.util.Objects;

/** Untrusted completion-boundary payload. It contains no authority or usage counters. */
@JsonModel
public record TaskOutcome(
        Status status,
        String summary,
        List<String> artifacts,
        List<Evidence> evidence,
        String checkpoint,
        String reason,
        String nextEvaluation,
        TaskFailure failure,
        List<String> failureExcerpt) {
    public TaskOutcome(
            final Status status,
            final String summary,
            final List<String> artifacts,
            final List<Evidence> evidence,
            final String checkpoint,
            final String reason,
            final String nextEvaluation,
            final TaskFailure failure) {
        this(status, summary, artifacts, evidence, checkpoint, reason, nextEvaluation, failure, null);
    }

    public TaskOutcome(
            final Status status,
            final String summary,
            final List<String> artifacts,
            final List<Evidence> evidence,
            final String checkpoint,
            final String reason,
            final String nextEvaluation) {
        this(status, summary, artifacts, evidence, checkpoint, reason, nextEvaluation, null);
    }

    public TaskOutcome {
        Objects.requireNonNull(status, "status");
        if (failure != null && status != Status.FAILED) {
            throw new IllegalArgumentException("A failure classification requires a failed outcome");
        }
        failureExcerpt = failure == TaskFailure.TURN_INTERNAL ? TurnFailureExcerpt.validated(failureExcerpt) : null;
        artifacts = artifacts == null ? null : List.copyOf(artifacts);
        evidence = evidence == null ? null : List.copyOf(evidence);
    }

    @JsonModel
    public enum Status {
        COMPLETED("completed"),
        WAITING("waiting"),
        BLOCKED("blocked"),
        FAILED("failed");

        private final String wireName;

        Status(final String wireName) {
            this.wireName = wireName;
        }

        public String toJsonString() {
            return wireName;
        }
    }

    @JsonModel
    public record Evidence(String reference, String qualification) {}
}
