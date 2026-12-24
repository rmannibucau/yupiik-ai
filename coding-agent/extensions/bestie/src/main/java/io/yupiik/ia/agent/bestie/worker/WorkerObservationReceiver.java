/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.session.SessionCreated;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Per authenticated connection lineage/rate validation. It never calls a budget or lifecycle authority. */
public final class WorkerObservationReceiver {
    private final WorkerObservations.Correlation correlation;
    private final Consumer<WorkerObservations.Received> sink;
    private final Map<String, WorkerObservations.Item> turns = new HashMap<>();
    private final Map<String, WorkerObservations.Item> requests = new HashMap<>();
    private final Set<String> seen = new HashSet<>();
    private String session;
    private String ownerSession;
    private boolean created;
    private boolean opened;
    private boolean closed;
    private long window;
    private int count;
    private int usageIndex;

    public boolean rateExceeded() {
        return count > WorkerObservations.PER_SECOND;
    }

    public WorkerObservationReceiver(
            final WorkerObservations.Correlation correlation, final Consumer<WorkerObservations.Received> sink) {
        this.correlation = correlation;
        this.sink = sink;
    }

    /** False means drop; malformed or excess packets never affect execution authority. */
    public boolean accept(final WorkerObservations.Item item, final long nowNanos) {
        if (nowNanos - window >= 1_000_000_000L || window == 0) {
            window = nowNanos;
            count = 0;
        }
        if (++count > WorkerObservations.PER_SECOND
                || closed
                || (item.occurredAtMillis() != 0
                        && (item.occurredAtMillis() > System.currentTimeMillis() + 300_000L
                                || item.occurredAtMillis() < System.currentTimeMillis() - 86_400_000L))) {
            return false;
        }
        if (session == null) {
            if (item.kind() != WorkerObservations.Kind.CREATED && item.kind() != WorkerObservations.Kind.OPENED) {
                return false;
            }
            session = item.session();
            ownerSession = WorkerObservations.sessionId(correlation, session);
        }
        if (!session.equals(item.session())) {
            return false;
        }
        final Object observation;
        switch (item.kind()) {
            case CREATED -> {
                if (created || opened) {
                    return false;
                }
                created = true;
                observation = new SessionCreated(ownerSession);
            }
            case OPENED -> {
                if (opened) {
                    return false;
                }
                opened = true;
                observation = new WorkerObservations.Session(ownerSession, WorkerObservations.Kind.OPENED);
            }
            case CLOSED -> {
                if (!opened) {
                    return false;
                }
                closed = true;
                turns.clear();
                requests.clear();
                observation = new WorkerObservations.Session(ownerSession, WorkerObservations.Kind.CLOSED);
            }
            case TURN -> {
                if (!opened || !boundary(turns, "t:" + item.turn(), item)) {
                    return false;
                }
                observation = new TurnObservation(
                        ownerSession,
                        null,
                        id(item.turn()),
                        item.resumed(),
                        item.completed() ? TurnObservation.Phase.COMPLETED : TurnObservation.Phase.STARTED,
                        item.completed() ? TurnObservation.Outcome.values()[item.outcome() - 1] : null,
                        item.duration(),
                        Instant.ofEpochMilli(item.occurredAtMillis()));
            }
            case PROVIDER -> {
                if (!opened
                        || (item.turn() != null && !turns.containsKey("t:" + item.turn()))
                        || !boundary(requests, "p:" + item.request(), item)) {
                    return false;
                }
                // Labels are deliberately owner constants, not arbitrary worker-controlled aliases.
                observation = new ProviderRequestObservation(
                        id(item.request()),
                        id(item.turn()),
                        ownerSession,
                        null,
                        "worker",
                        "worker",
                        item.auxiliary()
                                ? ProviderRequestObservation.Kind.AUXILIARY
                                : ProviderRequestObservation.Kind.MAIN,
                        item.completed()
                                ? ProviderRequestObservation.Phase.COMPLETED
                                : ProviderRequestObservation.Phase.STARTED,
                        item.completed() ? ProviderRequestObservation.Outcome.values()[item.outcome() - 1] : null,
                        item.duration(),
                        item.attempts(),
                        item.waits(),
                        item.waitMillis(),
                        item.usage(),
                        Instant.ofEpochMilli(item.occurredAtMillis()),
                        item.measuredWaitNanos(),
                        item.firstOutputNanos(),
                        item.failure());
            }
            case USAGE -> {
                if (!opened || turns.isEmpty() || usageIndex >= 4096) {
                    return false;
                }
                usageIndex++;
                // Core's immutable usage fact requires a workdir. This fixed synthetic root is NOT
                // the task workdir and never came from the worker. No filesystem observer is invoked here.
                observation = new AgentEvent.LlmRequestCompleted(
                        item.usage(), "worker", usageIndex, ownerSession, Path.of("/"));
            }
            case LOG -> {
                if (!opened) {
                    return false;
                }
                observation = new WorkerObservations.Log(ownerSession, item.severity());
            }
            default -> throw new IllegalArgumentException("Unsupported observation");
        }
        sink.accept(new WorkerObservations.Received(correlation, ownerSession, observation));
        return true;
    }

    private boolean boundary(
            final Map<String, WorkerObservations.Item> active, final String key, final WorkerObservations.Item item) {
        if (!item.completed()) {
            if (active.size() >= 256 || seen.size() >= 4096 || !seen.add(key)) {
                return false;
            }
            active.put(key, item);
            return true;
        }
        final var start = active.get(key);
        if (start == null
                || start.auxiliary() != item.auxiliary()
                || start.resumed() != item.resumed()
                || !Objects.equals(start.turn(), item.turn())) {
            return false;
        }
        active.remove(key);
        return true;
    }

    private String id(final String id) {
        return id == null
                ? null
                : UUID.nameUUIDFromBytes((correlation.workerId() + ":" + correlation.generation() + ":" + id)
                                .getBytes(StandardCharsets.US_ASCII))
                        .toString();
    }

    /** Dispatch only reconstructed facts; do not replay worker YcaEvent hooks in the owner. */
    public static void emit(final EventSender emitter, final WorkerObservations.Received received) {
        try {
            emitter.emit(received);
        } catch (final RuntimeException ignored) {
            // A correlation observer cannot suppress the independent core fact.
        }
        if (received.observation() instanceof SessionCreated
                || received.observation() instanceof TurnObservation
                || received.observation() instanceof ProviderRequestObservation) {
            try {
                emitter.emit(received.observation());
            } catch (final RuntimeException ignored) {
                // Observers never veto worker control or other packets.
            }
        }
        // LlmRequestCompleted is consumed through Received by the telemetry adapter only: it has a
        // synthetic workdir and must not trigger arbitrary owner AgentEvent business listeners.
    }
}
