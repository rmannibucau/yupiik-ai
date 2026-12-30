/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.ia.agent.core.llm.Message;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** Container-owned, invocation-fenced outcomes for the immediate parent, shared by every frontend. */
@ApplicationScoped
public class SubagentDeliveryBus implements AutoCloseable {
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final Map<String, Channel> pending = new LinkedHashMap<>();
    private final SubagentRegistry registry;
    private boolean closed;

    public SubagentDeliveryBus(final SubagentRegistry registry) {
        this.registry = registry;
    }

    public SubagentDeliveryBus() {
        this.registry = null;
    }

    private static final class Channel {
        private final boolean active;
        private final ArrayDeque<Delivery> deliveries = new ArrayDeque<>();
        private final Map<String, Long> seen = new LinkedHashMap<>();

        private Channel(final boolean active) {
            this.active = active;
        }
    }

    public void open(final String sessionId) {
        lifecycle.lock();
        try {
            if (!closed) {
                pending.computeIfAbsent(sessionId, _ -> new Channel(true));
            }
        } finally {
            lifecycle.unlock();
        }
    }

    public void close(final String sessionId) {
        lifecycle.lock();
        try {
            pending.remove(sessionId);
        } finally {
            lifecycle.unlock();
        }
    }

    /** One immutable invocation outcome. Capabilities never enter model text or persisted history. */
    public record Delivery(
            String subagentId,
            String name,
            SubagentRegistry.SubagentResult result,
            BooleanSupplier resume,
            BooleanSupplier running,
            Message.Identity identity) {
        public Delivery(
                final String subagentId,
                final String name,
                final SubagentRegistry.SubagentResult result,
                final BooleanSupplier resume,
                final BooleanSupplier running) {
            this(subagentId, name, result, resume, running, null);
        }

        public Delivery(
                final String id,
                final String name,
                final String summary,
                final boolean success,
                final boolean cancelled) {
            this(
                    id,
                    name,
                    success
                            ? SubagentRegistry.SubagentResult.success(summary, "", List.of())
                            : cancelled
                                    ? SubagentRegistry.SubagentResult.cancelled(summary, "")
                                    : SubagentRegistry.SubagentResult.error(summary, ""),
                    null,
                    null);
        }

        public long invocation() {
            return result.invocation();
        }

        public String summary() {
            return result.summary() == null ? result.error() : result.summary();
        }

        public boolean success() {
            return result.success();
        }

        public boolean cancelled() {
            return result.cancelled();
        }

        public String message() {
            final var state = result.budgetExhausted()
                    ? "budget_exhausted"
                    : cancelled() ? "cancelled" : success() ? "completed" : "failed";
            final var text = summary() == null || summary().isBlank() ? "[no summary]" : summary();
            final var artifacts =
                    result.artifacts().isEmpty() ? "" : "\nArtifacts: " + String.join(", ", result.artifacts());
            return "<subagent sessionID=\"" + escape(subagentId) + "\" invocation=\"" + invocation()
                    + "\" state=\"" + state + "\" resumable=\"" + result.resumable() + "\" description=\""
                    + escape(name) + "\">\n" + text + artifacts + "\n</subagent>";
        }

        private static String escape(final String text) {
            return text == null
                    ? ""
                    : text.replace("&", "&amp;")
                            .replace("\"", "&quot;")
                            .replace("<", "&lt;")
                            .replace(">", "&gt;");
        }
    }

    /** Re-admission is fenced by the invocation, including races with an explicit collect/resume. */
    public boolean resume(final String parentSessionId, final Delivery delivery) {
        if (!delivery.result().budgetExhausted()) {
            return false;
        }
        if (registry != null) {
            final var current =
                    registry.get(parentSessionId, delivery.subagentId()).orElse(null);
            if (current != null && current.invocation() > delivery.invocation()) {
                return true;
            }
            return registry.resume(parentSessionId, delivery.subagentId(), delivery.invocation())
                    .admitted();
        }
        return delivery.resume() != null && delivery.resume().getAsBoolean()
                || delivery.running() != null && delivery.running().getAsBoolean();
    }

    public boolean hasActive(final String parentSessionId) {
        return registry != null && !registry.listActive(parentSessionId).isEmpty();
    }

    protected long completionVersion() {
        return registry == null ? 0 : registry.completionVersion();
    }

    protected void awaitCompletion(final long version) throws InterruptedException {
        if (registry != null) {
            registry.awaitCompletion(version, true);
        }
    }

    public void cancelAndAwait(final String parentSessionId) {
        if (registry == null) {
            return;
        }
        var interrupted = Thread.interrupted();
        try {
            registry.cancelByParentSession(parentSessionId);
            while (true) {
                final var version = completionVersion();
                if (!hasActive(parentSessionId)) {
                    break;
                }
                try {
                    registry.awaitCompletion(version, false);
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    @Destroy
    public void close() {
        lifecycle.lock();
        try {
            closed = true;
            pending.clear();
        } finally {
            lifecycle.unlock();
        }
    }

    public void deliver(final String parentSessionId, final Delivery delivery) {
        deliver(parentSessionId, delivery, false);
    }

    public void deliver(final String parentSessionId, final Delivery delivery, final boolean requireActive) {
        if (parentSessionId == null || parentSessionId.isBlank() || delivery == null) {
            return;
        }
        lifecycle.lock();
        try {
            if (closed) {
                return;
            }
            final var channel = pending.get(parentSessionId);
            if (requireActive && (channel == null || !channel.active)) {
                return;
            }
            final var target = channel == null ? new Channel(false) : channel;
            enqueue(target, delivery);
            pending.put(parentSessionId, target);
            trim();
        } finally {
            lifecycle.unlock();
        }
    }

    private void enqueue(final Channel channel, final Delivery delivery) {
        if (channel.seen.getOrDefault(delivery.subagentId(), -1L) >= delivery.invocation()
                || channel.deliveries.stream()
                        .anyMatch(previous -> previous.subagentId().equals(delivery.subagentId())
                                && previous.invocation() >= delivery.invocation())) {
            return;
        }
        channel.deliveries.removeIf(previous -> previous.subagentId().equals(delivery.subagentId()));
        channel.deliveries.addLast(delivery);
        while (channel.deliveries.size() > 256) {
            channel.deliveries.removeFirst();
        }
    }

    private void trim() {
        if (pending.size() > 1024) {
            final var idle = pending.entrySet().iterator();
            while (pending.size() > 1024 && idle.hasNext()) {
                if (!idle.next().getValue().active) {
                    idle.remove();
                }
            }
        }
    }

    /** Registry snapshots close the completion-before-push race and survive collection of partial work. */
    public List<Delivery> drain(final String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return List.of();
        }
        final var completed = registry == null
                ? List.<SubagentRegistry.SubagentState>of()
                : registry.listAll(parentSessionId).stream()
                        .filter(SubagentRegistry.SubagentState::isDone)
                        .toList();
        lifecycle.lock();
        try {
            if (closed) {
                return List.of();
            }
            var channel = pending.get(parentSessionId);
            if (channel == null && completed.isEmpty()) {
                return List.of();
            }
            if (channel == null) {
                channel = new Channel(false);
                pending.put(parentSessionId, channel);
            }
            for (final var state : completed) {
                final var result = state.result();
                if (result != null) {
                    final var identity = registry.identityOf(state.id())
                            .map(it -> new Message.Identity(it.provider(), it.model(), state.profile()))
                            .orElse(null);
                    enqueue(channel, new Delivery(state.id(), state.name(), result, null, null, identity));
                }
            }
            final var drained = channel.deliveries.stream()
                    .filter(delivery -> registry == null
                            || registry.claimResultDelivery(
                                    parentSessionId, delivery.subagentId(), delivery.invocation()))
                    .toList();
            for (final var delivery : channel.deliveries) {
                channel.seen.put(delivery.subagentId(), delivery.invocation());
            }
            channel.deliveries.clear();
            while (channel.seen.size() > 256) {
                channel.seen.remove(channel.seen.keySet().iterator().next());
            }
            trim();
            return drained;
        } finally {
            lifecycle.unlock();
        }
    }
}
