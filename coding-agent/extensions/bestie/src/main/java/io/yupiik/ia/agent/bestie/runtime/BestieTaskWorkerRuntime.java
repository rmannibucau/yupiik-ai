/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.task.TaskFailure;
import io.yupiik.ia.agent.bestie.worker.AgentWorkerRuntime;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import java.util.Map;
import java.util.Objects;

/** Runs the existing AgentLoop with the invocation's explicit evidence turn, never a second loop. */
public final class BestieTaskWorkerRuntime implements WorkerRuntime {
    private final AgentWorkerRuntime.QualifiedSessionFactory sessions;
    private final JsonMapper mapper;

    public BestieTaskWorkerRuntime(final AgentWorkerRuntime.QualifiedSessionFactory sessions, final JsonMapper mapper) {
        this.sessions = Objects.requireNonNull(sessions);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @Override
    public WorkerProtocol.Completion execute(
            final RunSpec spec, final Map<String, String> checkpoints, final WorkerControl control) {
        requireActive(control);
        final var previous = BestieTaskCompletion.boundedCheckpoints(checkpoints);
        final var scope = Objects.requireNonNull(sessions.open(spec, control));
        final BestieTaskCompletion completion;
        try {
            try (scope) {
                control.onCancellation(scope::cancel);
                requireActive(control);
                final var runtime = scope.runtime();
                final var authority = runtime.knowledgeSelection();
                if (!authority.canonicalRequired() || !(authority.access() instanceof SessionEvidence)) {
                    throw new IllegalStateException("Task runtime lacks evidence authority");
                }
                final var turn = authority.turn(scope.sessionId(), "invocation");
                final var answer = runtime.loop()
                        .runTask(
                                scope.prompt(previous),
                                spec.task().agent(),
                                scope.sessionId(),
                                control::cancelled,
                                turn);
                // Revocation and scope cleanup can both prevent the completion from reaching the owner.
                control.observeTurn(answer);
                requireActive(control);
                completion = switch (answer.outcome()) {
                    case FAILED -> turnFailure(answer, spec.task().limits().maxResultBytes());
                    case CANCELLED -> BestieTaskCompletion.failure(TaskFailure.TURN_CANCELLED, false);
                    default ->
                        BestieTaskCompletion.decodeOrFailure(
                                mapper, answer.answer(), spec.task().limits().maxResultBytes(), scope.checkpoints());
                };
            }

        } finally {
            control.resourcesClosed(scope);
        }
        requireActive(control);
        return new WorkerProtocol.Completion(
                completion.outcome(), completion.checkpoints(), scope.terminationQualified(), scope.effectsResolved());
    }

    private BestieTaskCompletion turnFailure(final TurnObservation.Result result, final long maxResultBytes) {
        final var classification = turnFailure(result.failure());
        final var completion = BestieTaskCompletion.failure(classification, false, result.failureExcerpt());
        return completion.outcome().failureExcerpt() != null
                        && mapper.toBytes(completion.outcome()).length > maxResultBytes
                ? BestieTaskCompletion.failure(classification, false)
                : completion;
    }

    private static TaskFailure turnFailure(final TurnObservation.Failure failure) {
        if (failure == null) {
            return TaskFailure.TURN_FAILED_UNKNOWN;
        }
        return switch (failure) {
            case IO -> TaskFailure.TURN_IO;
            case INTERRUPTED -> TaskFailure.TURN_INTERRUPTED;
            case BUDGET_DENIED -> TaskFailure.TURN_BUDGET_DENIED;
            case PROVIDER_PROTOCOL -> TaskFailure.TURN_PROVIDER_PROTOCOL;
            case INTERNAL -> TaskFailure.TURN_INTERNAL;
            case NO_PROGRESS -> TaskFailure.TURN_NO_PROGRESS;
            case EXPLORATION_PLATEAU -> TaskFailure.TURN_EXPLORATION_PLATEAU;
            case ITERATION_LIMIT -> TaskFailure.TURN_ITERATION_LIMIT;
            case UNKNOWN -> TaskFailure.TURN_FAILED_UNKNOWN;
        };
    }

    private static void requireActive(final WorkerControl control) {
        if (control.cancelled()) {
            throw new IllegalStateException("Worker authority revoked");
        }
    }
}
