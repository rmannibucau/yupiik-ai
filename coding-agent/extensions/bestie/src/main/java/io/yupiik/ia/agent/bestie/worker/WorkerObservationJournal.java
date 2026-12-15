/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.service.DiagnosticService.WorkerFailure;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Controller JUL projection, independent of telemetry exporters. Never format a wire or event object. */
final class WorkerObservationJournal {
    private static final Logger LOGGER = Logger.getLogger(WorkerObservationJournal.class.getName());
    private static final Pattern OWNER_HASH = Pattern.compile("[0-9a-f]{64}");
    private static final long TRANSPORT_INTERVAL = TimeUnit.SECONDS.toNanos(30);

    enum Transport {
        LISTENER_UNAVAILABLE("observation listener unavailable; check the private controller runtime directory"),
        LISTENER_STOPPED("observation listener stopped unexpectedly; worker control is separate"),
        AUTH_REJECTED("observation authentication rejected; check worker/controller compatibility and registration"),
        FRAME_REJECTED("observation frame invalid or interrupted; check worker/controller compatibility"),
        RATE_EXCEEDED("observation rate exceeded; observation connection closed"),
        QUEUE_DROPPED("observation delivery queue dropped data; check controller logging and telemetry load");

        private final String message;

        Transport(final String message) {
            this.message = message;
        }
    }

    private final AtomicLongArray lastTransport = new AtomicLongArray(Transport.values().length);

    void transport(final Transport reason) {
        // Even unauthenticated peers can cause these diagnostics. Limit each reason across connections.
        final var now = System.nanoTime();
        final var index = reason.ordinal();
        final var previous = lastTransport.get(index);
        if ((previous == 0 || now - previous >= TRANSPORT_INTERVAL)
                && lastTransport.compareAndSet(index, previous, now)) {
            log(Level.WARNING, reason.name() + ": " + reason.message);
        }
    }

    void noSession(final WorkerObservations.Correlation correlation) {
        log(
                Level.WARNING,
                "SESSION_NOT_OBSERVED" + owner(correlation)
                        + "; observation stream ended before session open; check worker initialization or early"
                        + " cancellation");
    }

    /** One connection per ticket. Keep storage off repeated failures and all successful observations. */
    Consumer<WorkerObservations.Received> runFailures(
            final DiagnosticService diagnostics, final String run, final String attempt, final String taskRevision) {
        final var seen = new EnumMap<ProviderRequestObservation.Kind, EnumSet<ProviderRequestObservation.Failure>>(
                ProviderRequestObservation.Kind.class);
        final var workerSeen = EnumSet.noneOf(WorkerFailure.class);
        return received -> {
            if (received.observation() instanceof WorkerObservations.Log metadata
                    && metadata.severity() == WorkerObservations.Severity.ERROR
                    && workerSeen.add(WorkerFailure.WORKER_ERROR)) {
                workerFailure(diagnostics, run, attempt, taskRevision, WorkerFailure.WORKER_ERROR);
            } else if (received.observation() instanceof ProviderRequestObservation provider
                    && provider.phase() == ProviderRequestObservation.Phase.COMPLETED
                    && provider.outcome() == ProviderRequestObservation.Outcome.FAILED
                    && provider.failure() != null
                    && seen.computeIfAbsent(
                                    provider.kind(), kind -> EnumSet.noneOf(ProviderRequestObservation.Failure.class))
                            .add(provider.failure())) {
                try {
                    diagnostics.providerFailure(run, attempt, taskRevision, provider.kind(), provider.failure());
                } catch (final RuntimeException unavailable) {
                    log(Level.WARNING, "PROVIDER_DIAGNOSTIC_UNAVAILABLE; check controller diagnostic storage");
                }
            }
        };
    }

    void workerFailure(
            final DiagnosticService diagnostics,
            final String run,
            final String attempt,
            final String taskRevision,
            final WorkerFailure failure) {
        try {
            diagnostics.workerFailure(run, attempt, taskRevision, failure);
        } catch (final RuntimeException unavailable) {
            log(Level.WARNING, "WORKER_DIAGNOSTIC_UNAVAILABLE; check controller diagnostic storage");
        }
    }

    void received(final WorkerObservations.Received received) {
        final var observation = received.observation();
        if (observation instanceof WorkerObservations.Session session) {
            if (session.phase() == WorkerObservations.Kind.OPENED) {
                log(Level.INFO, "SESSION_OPENED" + owner(received.correlation()));
            } else if (session.phase() == WorkerObservations.Kind.CLOSED) {
                log(Level.INFO, "SESSION_CLOSED" + owner(received.correlation()));
            }
        } else if (observation instanceof TurnObservation turn && turn.phase() == TurnObservation.Phase.COMPLETED) {
            log(
                    turn.outcome() == TurnObservation.Outcome.FAILED ? Level.WARNING : Level.INFO,
                    "TURN_COMPLETED" + owner(received.correlation()) + " outcome="
                            + turn.outcome().name() + " durationMs="
                            + TimeUnit.NANOSECONDS.toMillis(turn.durationNanos()));
        } else if (observation instanceof ProviderRequestObservation provider
                && provider.phase() == ProviderRequestObservation.Phase.COMPLETED) {
            final var failed = provider.outcome() == ProviderRequestObservation.Outcome.FAILED;
            final var level =
                    failed ? Level.WARNING : provider.attempts() > 1 || provider.waits() > 0 ? Level.INFO : Level.FINE;
            final var failure = failed && provider.failure() != null
                    ? " failure=" + provider.failure().name()
                    : "";
            log(
                    level,
                    "PROVIDER_COMPLETED" + owner(received.correlation()) + " kind="
                            + provider.kind().name()
                            + " outcome=" + provider.outcome().name() + " attempts=" + provider.attempts() + " waits="
                            + provider.waits() + " requestedWaitMs=" + provider.requestedWaitMillis() + " durationMs="
                            + TimeUnit.NANOSECONDS.toMillis(provider.durationNanos()) + failure);
        } else if (observation instanceof WorkerObservations.Log metadata) {
            switch (metadata.severity()) {
                case WARNING ->
                    log(Level.WARNING, "WORKER_WARNING" + owner(received.correlation()) + " (metadata only)");
                case ERROR -> log(Level.SEVERE, "WORKER_ERROR" + owner(received.correlation()) + " (metadata only)");
                default -> { // Arbitrary informational/debug JUL calls have no actionable owner fact.
                }
            }
        }
    }

    private static String owner(final WorkerObservations.Correlation correlation) {
        return " run=" + hash(correlation.runId()) + " worker=" + hash(correlation.workerId()) + " generation="
                + correlation.generation();
    }

    private static String hash(final String value) {
        // Only controller-generated BestieEvents.id values are expected here, never worker IDs.
        return value != null && OWNER_HASH.matcher(value).matches() ? value : "unavailable";
    }

    private static void log(final Level level, final String message) {
        try {
            LOGGER.log(level, "Bestie worker " + message);
        } catch (final RuntimeException ignored) {
            // A logging handler cannot veto observation delivery or control.
        }
    }
}
