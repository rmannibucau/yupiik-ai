/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.observability;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.core.event.EventSender;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

/** Projection of committed domain facts. No whole domain object ever crosses the event boundary. */
public final class BestieEvents {
    private BestieEvents() {}

    public static String id(final String value) {
        if (value == null) {
            return "";
        }
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static void emit(final EventSender emitter, final BestieObservation event) {
        try {
            emitter.emit(event);
        } catch (final RuntimeException unavailable) {
            // Telemetry must not change a committed result, retry accounting, or expose error content.
        }
    }

    /** Reads only the already-retained RunSpec, never configuration, a worker or a provider. */
    public static void workerOwner(
            final EventSender emitter,
            final JsonMapper mapper,
            final Run run,
            final Instant observedAt,
            final Instant heartbeatAt) {
        try {
            WorkerSessionPin pin = null;
            final var encoded = run.spec().pins().get(WorkerSessionPin.KEY);
            if (heartbeatAt == null && encoded != null) {
                try {
                    pin = mapper.fromString(WorkerSessionPin.class, encoded);
                } catch (final RuntimeException unavailable) {
                    // Legacy/unavailable pins stay unknown. Never reconstruct a route from task prose.
                }
            }
            emit(
                    emitter,
                    new BestieObservation.WorkerOwnerObserved(
                            id(run.id()),
                            id(run.attempt()),
                            run.generation(),
                            run.invocation(),
                            observedAt,
                            heartbeatAt,
                            run.status(),
                            run.cancelRequested(),
                            pin == null ? null : pin.providerId(),
                            pin == null ? null : pin.model(),
                            pin == null ? null : positiveInt(pin.inputUpperBound()),
                            pin == null ? null : positiveInt(pin.outputUpperBound()),
                            heartbeatAt != null
                                            || run.spec().task() == null
                                            || run.spec().task().limits() == null
                                    ? null
                                    : positiveInt(run.spec().task().limits().maxModelRoundsPerInvocation())));
        } catch (final RuntimeException unavailable) {
            // Projection failures cannot affect committed transitions or authenticated permissions.
        }
    }

    private static Integer positiveInt(final long value) {
        return value > 0 && value <= Integer.MAX_VALUE ? (int) value : null;
    }

    public static void committed(final EventSender emitter, final State previous, final State next) {
        next.runs().forEach((key, run) -> {
            final var old = previous.runs().get(key);
            if (old == null
                    || old.status() != run.status()
                    || old.generation() != run.generation()
                    || old.cancelRequested() != run.cancelRequested()) {
                emit(
                        emitter,
                        new BestieObservation.RunChanged(
                                id(run.id()),
                                id(run.spec().taskId()),
                                id(run.attempt()),
                                run.generation(),
                                run.invocation(),
                                old == null ? null : old.status(),
                                run.status(),
                                run.cancelRequested()));
            }
        });
    }

    public static void budget(
            final EventSender emitter,
            final RunBudgetLedger.State previous,
            final RunBudgetLedger.State next,
            final long revision) {
        next.requests().forEach((operation, value) -> {
            final var old = previous == null ? null : previous.requests().get(operation);
            if (!Objects.equals(old, value)) {
                emit(
                        emitter,
                        new BestieObservation.BudgetChanged(
                                id(next.runId()),
                                id(operation),
                                revision,
                                value.settled()
                                        ? BestieObservation.BudgetStage.SETTLED
                                        : BestieObservation.BudgetStage.RESERVED,
                                value.inputTokens(),
                                value.outputTokens()));
            }
        });
    }

    public static void uncertain(
            final EventSender emitter, final Run run, final RunBudgetLedger.State budget, final long revision) {
        if (run.status() != RunStatus.RECONCILIATION_REQUIRED || budget == null) {
            return;
        }
        budget.requests().forEach((operation, value) -> {
            if (!value.settled()) {
                emit(
                        emitter,
                        new BestieObservation.BudgetChanged(
                                id(run.id()),
                                id(operation),
                                revision,
                                BestieObservation.BudgetStage.UNCERTAIN,
                                value.inputTokens(),
                                value.outputTokens()));
            }
        });
    }
}
