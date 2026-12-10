/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.worker.AgentWorkerRuntime;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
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
                        .run(
                                scope.prompt(previous),
                                spec.task().agent(),
                                scope.sessionId(),
                                null,
                                control::cancelled,
                                null,
                                null,
                                turn);
                requireActive(control);
                completion = BestieTaskCompletion.decode(
                        mapper, answer, spec.task().limits().maxResultBytes(), scope.checkpoints());
            }
        } finally {
            control.resourcesClosed(scope);
        }
        requireActive(control);
        return new WorkerProtocol.Completion(
                completion.outcome(), completion.checkpoints(), scope.terminationQualified(), scope.effectsResolved());
    }

    private static void requireActive(final WorkerControl control) {
        if (control.cancelled()) {
            throw new IllegalStateException("Worker authority revoked");
        }
    }
}
