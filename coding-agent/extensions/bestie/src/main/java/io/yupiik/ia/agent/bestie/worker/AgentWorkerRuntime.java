/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/** Executes exactly one invocation using the existing AgentLoop, not a Bestie-specific agent loop. */
public final class AgentWorkerRuntime implements WorkerRuntime {
    private final QualifiedSessionFactory sessions;
    private final JsonMapper mapper;

    public AgentWorkerRuntime(final QualifiedSessionFactory sessions, final JsonMapper mapper) {
        this.sessions = Objects.requireNonNull(sessions);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @Override
    public WorkerProtocol.Completion execute(
            final RunSpec spec, final Map<String, String> checkpoints, final WorkerControl control) {
        if (control.cancelled()) {
            throw new IllegalStateException("Worker authority revoked");
        }
        final var scope = Objects.requireNonNull(sessions.open(spec, control));
        TaskOutcome outcome;
        try {
            try (scope) {
                control.onCancellation(scope::cancel);
                if (control.cancelled()) {
                    throw new IllegalStateException("Worker authority revoked");
                }
                final var runtime = scope.runtime();
                runtime.permissions().setGate(request -> ApprovalGate.Result.DENY);
                runtime.feedback().setGate(questions -> {
                    throw new IllegalStateException("interaction-required");
                });
                final var rounds = spec.task().limits().maxModelRoundsPerInvocation();
                if (rounds != null) {
                    runtime.loop().maxIterationsCap(Math.toIntExact(rounds));
                }
                // The factory has installed exact route/tool/sandbox/dispatch ceilings before exposing runtime.
                final var answer = runtime.loop()
                        .run(
                                scope.prompt(checkpoints),
                                spec.task().agent(),
                                scope.sessionId(),
                                null,
                                control::cancelled);
                if (control.cancelled()) {
                    throw new IllegalStateException("Worker authority revoked");
                }
                if (answer == null
                        || answer.getBytes(StandardCharsets.UTF_8).length
                                > spec.task().limits().maxResultBytes()) {
                    throw new IllegalStateException("Task outcome exceeds admitted bound");
                }
                outcome = mapper.fromString(TaskOutcome.class, answer);
            }
        } finally {
            control.resourcesClosed(scope);
        }
        if (control.cancelled()) {
            throw new IllegalStateException("Worker authority revoked");
        }
        return new WorkerProtocol.Completion(
                outcome, scope.checkpoints(), scope.terminationQualified(), scope.effectsResolved());
    }

    /**
     * Product wiring must install control.reserveRequest/settleRequest at EACH actual transport attempt
     * and control.reserveTool before every tool dispatch, including auxiliary calls and subagents.
     * An unqualified route/backend must be rejected here and by AdmissionAuthority before admission.
     * There is deliberately no unsafe fallback to the ordinary unconstrained SessionRuntimeFactory.
     */
    public interface QualifiedSessionFactory {
        Scope open(RunSpec spec, WorkerControl control);
    }

    public interface Scope extends AutoCloseable {
        SessionRuntime runtime();

        String sessionId();

        String prompt(Map<String, String> previousCheckpoints);

        Map<String, String> checkpoints();

        void cancel();

        boolean terminationQualified();
        /** Trusted effect receipts, not an agent assertion that publication probably succeeded. */
        boolean effectsResolved();

        @Override
        void close();
    }
}
