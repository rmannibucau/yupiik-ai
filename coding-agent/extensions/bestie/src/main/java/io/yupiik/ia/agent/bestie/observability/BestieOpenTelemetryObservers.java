/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.observability;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.ia.agent.bestie.worker.WorkerObservations;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.events.SessionEndedEvent;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.opentelemetry.OpenTelemetryObservers;
import io.yupiik.ia.agent.core.session.SessionCreated;
import io.yupiik.ia.agent.core.wiring.SessionAwareLogRecord;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Owner-only bridge. Core owns export lifecycle and has no dependency on Bestie domain types. */
@ApplicationScoped
public class BestieOpenTelemetryObservers {
    private final OpenTelemetryObservers telemetry;

    public BestieOpenTelemetryObservers(final OpenTelemetryObservers telemetry) {
        this.telemetry = telemetry;
    }

    public void run(@OnEvent final BestieObservation.RunChanged event) {
        telemetry.observe(
                "bestie.run",
                Map.of(
                        "bestie.run.id", event.runId(),
                        "bestie.task.id", event.taskId(),
                        "bestie.worker.id", event.workerId(),
                        "bestie.worker.generation", event.generation(),
                        "bestie.run.invocation", event.invocation(),
                        "bestie.run.previous",
                                event.previous() == null
                                        ? "NONE"
                                        : event.previous().name(),
                        "bestie.run.status", event.status().name(),
                        "bestie.run.cancellation_requested", event.cancellationRequested()));
    }

    public void budget(@OnEvent final BestieObservation.BudgetChanged event) {
        telemetry.observe(
                "bestie.budget",
                Map.of(
                        "bestie.run.id", event.runId(),
                        "bestie.operation.id", event.operationId(),
                        "bestie.journal.revision", event.revision(),
                        "bestie.budget.stage", event.stage().name(),
                        "bestie.budget.input_tokens", event.inputTokens(),
                        "bestie.budget.output_tokens", event.outputTokens()));
    }

    public void delivery(@OnEvent final BestieObservation.DeliveryObserved event) {
        telemetry.observe(
                "bestie.delivery",
                Map.of(
                        "bestie.run.id", event.runId(),
                        "bestie.delivery.status", event.status().name()));
    }

    public void session(@OnEvent final BestieObservation.WorkerSessionClosed event) {
        telemetry.observe(
                "bestie.worker.session",
                Map.of(
                        "bestie.run.id", event.runId(),
                        "bestie.worker.id", event.workerId(),
                        "bestie.worker.generation", event.generation(),
                        "session.id", event.sessionId(),
                        "bestie.worker.state", "SCOPE_CLOSED"));
    }

    /** Only owner-reconstructed safe facts reach this adapter; never replay YcaEvent hooks. */
    public void worker(@OnEvent final WorkerObservations.Received event) {
        if (event.observation() instanceof SessionCreated
                || event.observation() instanceof WorkerObservations.Session) {
            final var phase = event.observation() instanceof WorkerObservations.Session session
                    ? session.phase().name()
                    : "CREATED";
            telemetry.observe(
                    "bestie.worker.session",
                    Map.of(
                            "bestie.run.id", event.correlation().runId(),
                            "bestie.worker.id", event.correlation().workerId(),
                            "bestie.worker.generation", event.correlation().generation(),
                            "session.id", event.sessionId(),
                            "bestie.worker.state", phase));
        }
        if (event.observation() instanceof WorkerObservations.Session session) {
            if (session.phase() == WorkerObservations.Kind.OPENED) {
                telemetry.onSessionStarted(new SessionStartedEvent(null, session.sessionId(), null));
            } else if (session.phase() == WorkerObservations.Kind.CLOSED) {
                telemetry.onSessionEnded(new SessionEndedEvent(null, session.sessionId(), null));
            }
        } else if (event.observation() instanceof AgentEvent.LlmRequestCompleted completed) {
            telemetry.onAgent(completed);
        } else if (event.observation() instanceof WorkerObservations.Log log) {
            final var logger = Logger.getLogger("io.yupiik.ia.agent.bestie.worker.observation");
            final var level =
                    switch (log.severity()) {
                        case DEBUG -> Level.FINE;
                        case INFO -> Level.INFO;
                        case WARNING -> Level.WARNING;
                        case ERROR -> Level.SEVERE;
                    };
            logger.log(
                    SessionAwareLogRecord.of(logger, log.sessionId(), level, "Worker log metadata (content omitted)"));
        }
    }
}
