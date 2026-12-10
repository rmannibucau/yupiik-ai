/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.BestieObservation;
import io.yupiik.ia.agent.bestie.service.ServiceLifecycle;
import io.yupiik.ia.agent.bestie.worker.WorkerObservations;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Bounded passive owner projection. No journal, process probes, timers or execution authority. */
@ApplicationScoped
public class BestieActivityOwners {
    public static final int LIMIT = 256;
    private static final Duration FRESHNESS = Duration.ofSeconds(30);
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Map<String, Object>> recorded = new LinkedHashMap<>();
    private volatile Supplier<List<Map<String, Object>>> foreground = List::of;
    private volatile SubagentRegistry children;
    private volatile boolean foregroundRegistered;
    private Map<String, Object> service = serviceUnknown();
    private long revision;
    private long evicted;

    public BestieActivityOwners(final Clock clock) {
        // Fusion's delegating application-scope subclass invokes super(null); the real bean receives Clock.
        this.clock = clock;
    }

    /** Register an already-created local owner; never resolve or activate it during a status read. */
    public void foreground(final Supplier<List<Map<String, Object>>> source) {
        foreground = Objects.requireNonNull(source);
        foregroundRegistered = true;
    }

    /** Bind an existing registry. Discovery uses invocation events and exact O(1) identity lookups, never listAll. */
    public void children(final SubagentRegistry registry) {
        children = Objects.requireNonNull(registry);
    }

    public void child(@OnEvent final AgentEvent.SubagentInvocationChanged event) {
        final var registry = children;
        if (registry == null || event.subagentId() == null) {
            return;
        }
        final var state = registry.get(event.subagentId()).orElse(null);
        if (state == null) {
            lock.lock();
            try {
                final var previous = recorded.get("child:" + event.subagentId());
                if (previous != null) {
                    final var row = new LinkedHashMap<>(previous);
                    row.put("stage", event.state());
                    row.put("invocation", event.invocation());
                    row.put("cancelRequested", "cancelled".equals(event.state()) ? true : null);
                    row.put("observedAt", clock.instant().toString());
                    record("child:" + event.subagentId(), row);
                }
            } finally {
                lock.unlock();
            }
            return;
        }
        final var parent = state.parentSessionId();
        boolean owned =
                foreground.get().stream().limit(LIMIT).anyMatch(row -> Objects.equals(parent, row.get("sessionId")));
        if (!owned) {
            lock.lock();
            try {
                owned = recorded.values().stream()
                        .anyMatch(
                                row -> "child".equals(row.get("kind")) && Objects.equals(parent, row.get("sessionId")));
            } finally {
                lock.unlock();
            }
        }
        if (owned) {
            record("child:" + state.id(), childRow(state));
        }
    }

    private Map<String, Object> childRow(final SubagentRegistry.SubagentState child) {
        final var row = base("child", child.id(), clock.instant());
        row.put("quality", "local-owner-snapshot");
        row.put("parentSessionId", child.parentSessionId());
        row.put("sessionId", child.childSessionId());
        row.put("invocation", child.invocation());
        row.put("cancelRequested", child.isCancelled());
        row.put(
                "status",
                child.isCancelled()
                        ? "cancellation-requested"
                        : child.isDone() ? "invocation-completed" : "invocation-running");
        row.put(
                "stage",
                child.isCancelled()
                        ? "cancel-requested"
                        : !child.isDone()
                                ? "running"
                                : child.result() != null && child.result().budgetExhausted()
                                        ? "budget-exhausted"
                                        : "completed");
        row.put("provider", child.providerId());
        row.put(
                "model",
                child.admittedModel() == null
                        ? null
                        : child.admittedModel().settings().model());
        row.put("maxTurns", child.maxTurns());
        row.put(
                "tools",
                child.allowedTools() == null
                        ? null
                        : child.allowedTools().stream().sorted().limit(64).toList());
        row.put("startedAt", Instant.ofEpochMilli(child.startedAt()).toString());
        row.put("termination", "unknown; completion-or-cancellation-is-not-resource-drainage");
        return row;
    }

    public Map<String, Object> snapshot() {
        final var result = new LinkedHashMap<String, Object>();
        final var rows = new ArrayList<Map<String, Object>>();
        lock.lock();
        try {
            result.put("revision", revision);
            result.put("evicted", evicted);
            final var serviceCopy = new LinkedHashMap<>(service);
            if (serviceCopy.get("observedAt") instanceof String at && stale(Instant.parse(at))) {
                serviceCopy.put("quality", "stale");
            }
            result.put("service", serviceCopy);
            for (final var row : recorded.values()) {
                final var copy = new LinkedHashMap<>(row);
                final var at = Instant.parse((String) row.get("observedAt"));
                copy.put("quality", stale(at) ? "stale" : "last-recorded");
                copy.put(
                        "heartbeatStatus",
                        row.get("heartbeatAt") instanceof String heartbeat
                                ? stale(Instant.parse(heartbeat)) ? "stale" : "last-recorded"
                                : "unknown");
                rows.add(copy);
            }
        } finally {
            lock.unlock();
        }
        List<Map<String, Object>> foregroundRows = List.of();
        try {
            foregroundRows = foreground.get().stream().limit(LIMIT).toList();
            result.put("foreground", foregroundRows);
            result.put(
                    "foregroundStatus", foregroundRegistered ? "local-owner-snapshot" : "unknown-owner-not-attached");
        } catch (final RuntimeException unavailable) {
            result.put("foreground", List.of());
            result.put("foregroundStatus", "unavailable");
        }
        try {
            final var registry = children;
            result.put(
                    "children",
                    rows.stream()
                            .filter(row -> "child".equals(row.get("kind")))
                            .map(row -> registry == null
                                    ? row
                                    : registry.get((String) row.get("id"))
                                            .map(this::childRow)
                                            .orElse(row))
                            .toList());
            result.put(
                    "childrenStatus",
                    registry == null ? "unknown-owner-not-attached" : "event-discovered-exact-owner-lookups");
        } catch (final RuntimeException unavailable) {
            result.put("children", List.of());
            result.put("childrenStatus", "unavailable");
        }
        result.put("records", rows);
        result.put("limit", LIMIT);
        result.put("freshnessMillis", FRESHNESS.toMillis());
        result.put("remoteOwners", "unknown-unless-observed; absence-is-not-idle-or-termination");
        return result;
    }

    /** Existing authenticated owner events; a stage observation is NOT a readiness/heartbeat assertion. */
    public void run(@OnEvent final BestieObservation.RunChanged event) {
        final var row = base("worker", event.runId(), clock.instant());
        row.put("idEncoding", "sha256");
        row.put("runId", event.runId());
        row.put("workerId", event.workerId());
        row.put("generation", event.generation());
        row.put("invocation", event.invocation());
        row.put("stage", lower(event.status()));
        row.put("cancelRequested", event.cancellationRequested());
        record("worker:" + event.runId(), row);
    }

    /** Narrow owner handoff: values must come from the admitted plan/current heartbeat receipt, not worker text. */
    public record WorkerOwner(
            String runId,
            String workerId,
            long generation,
            int invocation,
            Instant observedAt,
            Instant heartbeatAt,
            RunStatus stage,
            boolean cancelRequested,
            String provider,
            String model,
            Integer contextTokenLimit,
            Integer outputTokenLimit,
            Integer maxTurns,
            String tool) {
        public WorkerOwner {
            Objects.requireNonNull(runId);
            Objects.requireNonNull(workerId);
            Objects.requireNonNull(observedAt);
            Objects.requireNonNull(stage);
            if (generation < 0 || invocation < 0) {
                throw new IllegalArgumentException("Invalid owner generation/invocation");
            }
            for (final var limit : new Integer[] {contextTokenLimit, outputTokenLimit, maxTurns}) {
                if (limit != null && limit <= 0) {
                    throw new IllegalArgumentException("Invalid owner limit");
                }
            }
        }
    }

    public void workerOwner(final WorkerOwner owner) {
        workerOwner(
                new BestieObservation.WorkerOwnerObserved(
                        BestieEvents.id(owner.runId()),
                        BestieEvents.id(owner.workerId()),
                        owner.generation(),
                        owner.invocation(),
                        owner.observedAt(),
                        owner.heartbeatAt(),
                        owner.stage(),
                        owner.cancelRequested(),
                        owner.provider(),
                        owner.model(),
                        owner.contextTokenLimit(),
                        owner.outputTokenLimit(),
                        owner.maxTurns()),
                owner.tool());
    }

    public void workerOwner(@OnEvent final BestieObservation.WorkerOwnerObserved owner) {
        workerOwner(owner, null);
    }

    private void workerOwner(final BestieObservation.WorkerOwnerObserved owner, final String tool) {
        final var correlation = owner.runId();
        final var row = base("worker", correlation, owner.observedAt());
        row.put("idEncoding", "sha256");
        row.put("runId", correlation);
        row.put("workerId", owner.workerId());
        row.put("generation", owner.generation());
        row.put("invocation", owner.invocation());
        row.put(
                "heartbeatAt",
                owner.heartbeatAt() == null ? null : owner.heartbeatAt().toString());
        row.put("stage", lower(owner.stage()));
        row.put("cancelRequested", owner.cancellationRequested());
        row.put("provider", owner.provider());
        row.put(
                "routeObservedAt",
                owner.provider() == null && owner.model() == null
                        ? null
                        : owner.observedAt().toString());
        row.put("model", owner.model());
        row.put("contextTokenLimit", owner.contextTokenLimit());
        row.put("outputTokenLimit", owner.outputTokenLimit());
        row.put("maxTurns", owner.maxTurns());
        row.put("tool", tool == null ? null : safeTool(tool));
        record("worker:" + correlation, row);
    }

    public void worker(@OnEvent final WorkerObservations.Received event) {
        final var row = base("worker-session", event.sessionId(), clock.instant());
        row.put("runId", event.correlation().runId());
        row.put("idEncoding", "sha256");
        row.put("workerId", event.correlation().workerId());
        row.put("generation", event.correlation().generation());
        if (event.observation() instanceof TurnObservation turn) {
            row.put("turnId", turn.turnId());
            row.put("stage", turn.phase() == TurnObservation.Phase.STARTED ? "turn" : "turn-completed");
            row.put("outcome", lower(turn.outcome()));
        } else if (event.observation() instanceof ProviderRequestObservation provider) {
            row.put(
                    "stage",
                    provider.phase() == ProviderRequestObservation.Phase.STARTED ? "provider" : "provider-completed");
            row.put("outcome", lower(provider.outcome()));
        } else if (event.observation() instanceof WorkerObservations.Session session) {
            row.put("stage", lower(session.phase()));
        } else {
            return; // Logs/usage are not liveness or stage signals.
        }
        record("worker-session:" + event.sessionId(), row);
    }

    /** Retain metadata only. Arbitrary task/tool arguments, output and exception messages never enter this store. */
    public void turn(@OnEvent final TurnObservation event) {
        if (event.subagentId() != null
                || foreground.get().stream()
                        .noneMatch(row -> Objects.equals(row.get("sessionId"), event.sessionId()))) {
            return; // Foreground comes from its exact resources, ordinary YCA sessions are not Bestie owners.
        }
        final var row = base("foreground-turn", event.sessionId(), clock.instant());
        row.put("sessionId", event.sessionId());
        row.put("turnId", event.turnId());
        row.put("stage", event.phase() == TurnObservation.Phase.STARTED ? "turn" : "turn-completed");
        row.put("outcome", lower(event.outcome()));
        record("foreground-turn:" + event.sessionId(), row);
    }

    public void tool(@OnEvent final AgentEvent event) {
        if (!(event instanceof AgentEvent.ToolStarted) && !(event instanceof AgentEvent.ToolFinished)) {
            return; // Do not enumerate owners on token/stream/output events.
        }
        if (event.subagentId() != null
                || foreground.get().stream()
                        .noneMatch(row -> Objects.equals(row.get("sessionId"), event.sessionId()))) {
            return;
        }
        final var row = base("foreground-tool", event.sessionId(), clock.instant());
        row.put("sessionId", event.sessionId());
        if (event instanceof AgentEvent.ToolStarted started) {
            row.put("stage", "tool");
            row.put("tool", safeTool(started.name()));
        } else if (event instanceof AgentEvent.ToolFinished finished) {
            row.put("stage", "tool-returned");
            row.put("tool", safeTool(finished.name()));
            row.put("success", finished.success());
        }
        record("foreground-tool:" + event.sessionId(), row);
    }

    private static String safeTool(final String name) {
        return name != null
                        && List.of(
                                        "read",
                                        "glob",
                                        "grep",
                                        "write_file",
                                        "edit_file",
                                        "apply_patch",
                                        "bestie_tasks",
                                        "spawn_subagent",
                                        "check_subagents",
                                        "list_subagent_options")
                                .contains(name)
                ? name
                : "unknown";
    }

    /** Wrap the existing learner provider, not a telemetry-only simulated lifecycle or another dispatch. */
    public BestieLearningService.Provider learner(final BestieLearningService.Provider delegate) {
        Objects.requireNonNull(delegate);
        return (request, dispatch) -> {
            final var started = base("learner", "learner", clock.instant());
            started.put("stage", "preparing");
            started.put("route", request.destination().identity());
            started.put("outputTokenLimit", request.maxOutputTokens());
            record("learner", started);
            try {
                final var response = delegate.extract(request, () -> {
                    dispatch.run();
                    final var sending = new LinkedHashMap<>(started);
                    sending.put("stage", "provider-admitted");
                    sending.put("observedAt", clock.instant().toString());
                    record("learner", sending);
                });
                final var completed = new LinkedHashMap<>(started);
                completed.put("stage", "response-returned");
                completed.put("observedAt", clock.instant().toString());
                record("learner", completed);
                return response;
            } catch (final IOException | RuntimeException | Error failure) {
                final var uncertain = new LinkedHashMap<>(started);
                uncertain.put("stage", "failed-or-uncertain");
                uncertain.put("observedAt", clock.instant().toString());
                record("learner", uncertain);
                throw failure;
            }
        };
    }

    /** Inspection is supplied by the existing owner, never service.status() (which probes systemd). */
    public static Map<String, Object> service(final ServiceLifecycle.Inspection inspection) {
        final var result = new LinkedHashMap<>(serviceUnknown());
        result.put("installed", inspection.installed());
        result.put("enabled", inspection.enabled());
        result.put("active", inspection.active());
        Boolean ready = null;
        if (inspection.coordinator().ready()) {
            ready = true;
        } else if (!inspection.coordinator().degraded()) {
            ready = false;
        }
        result.put("ready", ready);
        result.put("quality", "last-recorded");
        return result;
    }

    /** Explicit lifecycle operation result; status reads never invoke inspect/status or a remote endpoint. */
    public void observedService(final ServiceLifecycle.Inspection inspection) {
        lock.lock();
        try {
            service = service(inspection);
            service.put("observedAt", clock.instant().toString());
            revision++;
        } finally {
            lock.unlock();
        }
    }

    private static Map<String, Object> serviceUnknown() {
        final var result = new LinkedHashMap<String, Object>();
        result.put("installed", null);
        result.put("enabled", "unknown");
        result.put("active", "unknown");
        result.put("ready", null);
        result.put("quality", "unknown");
        return result;
    }

    private Map<String, Object> base(final String kind, final String id, final Instant at) {
        final var row = new LinkedHashMap<String, Object>();
        row.put("kind", kind);
        row.put("id", id);
        row.put("observedAt", at.toString());
        row.put("heartbeatAt", null);
        row.put("quality", "last-recorded");
        row.put("status", "unknown");
        row.put("cancelRequested", null);
        row.put("route", null);
        row.put("limits", null);
        return row;
    }

    private void record(final String key, final Map<String, Object> row) {
        lock.lock();
        try {
            final var previous = recorded.get(key);
            if (previous != null) {
                if (previous.get("generation") instanceof Number oldGeneration
                        && row.get("generation") instanceof Number newGeneration
                        && newGeneration.longValue() < oldGeneration.longValue()) {
                    return;
                }
                if (Objects.equals(previous.get("generation"), row.get("generation"))) {
                    if (previous.get("invocation") instanceof Number oldInvocation
                            && row.get("invocation") instanceof Number newInvocation
                            && newInvocation.longValue() < oldInvocation.longValue()) {
                        return;
                    }
                    for (final var field : List.of(
                            "provider",
                            "model",
                            "routeObservedAt",
                            "contextTokenLimit",
                            "outputTokenLimit",
                            "maxTurns",
                            "heartbeatAt")) {
                        if (row.get(field) == null && previous.get(field) != null) {
                            row.put(field, previous.get(field));
                        }
                    }
                }
            }
            recorded.remove(key);
            recorded.put(key, Collections.unmodifiableMap(new LinkedHashMap<>(row)));
            if (recorded.size() > LIMIT) {
                recorded.remove(recorded.keySet().iterator().next());
                evicted++;
            }
            revision++;
        } finally {
            lock.unlock();
        }
    }

    private static String lower(final Enum<?> value) {
        return value == null ? null : value.name().toLowerCase(Locale.ROOT);
    }

    private boolean stale(final Instant at) {
        final var now = clock.instant();
        return now.isBefore(at) || !now.isBefore(at.plus(FRESHNESS));
    }
}
