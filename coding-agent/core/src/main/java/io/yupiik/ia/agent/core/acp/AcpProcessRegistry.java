/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import io.yupiik.ai.acp.protocol.McpServer;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** Owns lazy stdio process generations and their conversation bindings for one application. */
@ApplicationScoped
public class AcpProcessRegistry implements AutoCloseable {
    private final Lock lock = new ReentrantLock();
    private final Map<String, Generation> generations = new HashMap<>();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("acp-maintenance").factory());
    private final AcpClients catalog;
    private final JsonMapper json;
    private final Path launchDirectory;
    private final Deadlines deadlines;
    private boolean closed;

    /** Display-safe configuration, not a claim that the peer connected to the server. */
    public List<McpTarget> mcpTargets(final String id) {
        try {
            return catalog.forwardedMcpServers(id).stream()
                    .map(server -> new McpTarget(server.name(), server.url() == null ? "stdio" : "http"))
                    .toList();
        } catch (final AcpClient.Failure invalidConfiguration) {
            return List.of(); // Session setup reports the configuration error.
        }
    }

    public record McpTarget(String name, String transport) {}

    public AcpProcessRegistry(final AcpClients catalog, final JsonMapper json) {
        this(catalog, json, Path.of(System.getProperty("user.home")), new Deadlines(30_000, 5_000, 60_000));
    }

    AcpProcessRegistry(
            final AcpClients catalog, final JsonMapper json, final Path launchDirectory, final Deadlines deadlines) {
        this.catalog = catalog;
        this.json = json;
        this.launchDirectory = launchDirectory;
        this.deadlines = deadlines;
        timer.setRemoveOnCancelPolicy(true);
        final var interval = Math.min(100, deadlines.idleMillis());
        timer.scheduleWithFixedDelay(this::sweep, interval, interval, TimeUnit.MILLISECONDS);
    }

    public enum Status {
        NOT_STARTED,
        STARTING,
        STARTED
    }

    /** Snapshot of the current generation, without initiating or waiting for ACP initialization. */
    public Status status(final String clientId) {
        lock.lock();
        try {
            final var generation = generations.get(clientId);
            if (generation == null || generation.closing) {
                return Status.NOT_STARTED;
            }
            final var client = generation.client;
            if (client == null) {
                return Status.STARTING;
            }
            if (!client.isConnected() || !client.isProcessAlive()) {
                return Status.NOT_STARTED;
            }
            return generation.started.isDone() ? Status.STARTED : Status.STARTING;
        } finally {
            lock.unlock();
        }
    }

    /** Get the live binding or create a private remote session. Call only in the explicit-send path. */
    public AcpClient.Binding acquire(final String conversationId, final String clientId, final Path cwd) {
        return acquire(conversationId, clientId, cwd, List.of());
    }

    public AcpClient.Binding acquire(
            final String conversationId,
            final String clientId,
            final Path cwd,
            final List<Map<String, Object>> initialSettings) {
        return acquire(conversationId, clientId, cwd, null, initialSettings);
    }

    /**
     * Get the matching live binding or restore the exact remote ID, preferring resume over load.
     * The caller validates checkpoint identity/lineage before calling. This never falls back to session/new;
     * RestoreUnsupported and RemoteSessionMissing allow the caller to offer explicit recovery.
     */
    public AcpClient.Binding restore(
            final String conversationId, final String clientId, final Path cwd, final String remoteSessionId) {
        return restore(conversationId, clientId, cwd, remoteSessionId, List.of());
    }

    public AcpClient.Binding restore(
            final String conversationId,
            final String clientId,
            final Path cwd,
            final String remoteSessionId,
            final List<Map<String, Object>> initialSettings) {
        if (remoteSessionId == null || remoteSessionId.isBlank()) {
            throw AcpClient.failure("ACP restore requires a remote session ID");
        }
        return acquire(conversationId, clientId, cwd, remoteSessionId, initialSettings);
    }

    private AcpClient.Binding acquire(
            final String conversationId,
            final String clientId,
            final Path cwd,
            final String remoteId,
            final List<Map<String, Object>> initialSettings) {
        Objects.requireNonNull(conversationId, "conversationId");
        final var realCwd = AcpClient.realDirectory(cwd);
        while (true) {
            final CompletableFuture<Void> stopped;
            final Slot slot;
            lock.lock();
            try {
                if (closed) {
                    throw AcpClient.failure("ACP registry is closed");
                }
                final var generation = generation(clientId);
                final var existing = generation.slots.get(conversationId);
                if (!generation.closing
                        && existing != null
                        && (existing.binding == null || existing.binding.isActive())) {
                    if (!existing.cwd.equals(realCwd)
                            || remoteId != null
                                    && !remoteId.equals(
                                            existing.binding == null
                                                    ? existing.remoteId
                                                    : existing.binding.remoteSessionId())) {
                        throw AcpClient.failure(
                                "ACP conversation already has a binding for a different directory or remote session");
                    }
                    slot = existing;
                    stopped = null;
                } else if (generation.closing || generation.client != null && !generation.client.acceptsBindings()) {
                    if (!generation.closing && generation.client.isConnected() && generation.client.hasBindings()) {
                        throw AcpClient.failure(
                                "ACP peer cannot safely open another session while its other sessions are active");
                    }
                    stopped = generation.stopped;
                    slot = null;
                    if (generation.pending == 0) {
                        retire(generation);
                    }
                } else {
                    stopped = null;
                    slot = new Slot(realCwd, remoteId);
                    generation.slots.put(conversationId, slot);
                    generation.pending++;
                    generation.idleSince = 0;
                    open(generation, conversationId, slot, initialSettings);
                }
            } finally {
                lock.unlock();
            }
            if (stopped != null) {
                stopped.join();
            } else {
                try {
                    return slot.ready.join();
                } catch (final RuntimeException failure) {
                    throw AcpClient.propagate(failure);
                }
            }
        }
    }

    private void start(final Generation generation, final AcpClientConfiguration configured) {
        Thread.ofVirtual().name("acp-startup").start(() -> {
            try {
                final AcpClient client;
                lock.lock();
                try {
                    if (generation.closing) {
                        throw AcpClient.failure("ACP process startup was closed");
                    }
                    client = new AcpClient(configured, launchDirectory, json, timer, deadlines, this::requestSweep);
                    generation.client = client;
                } finally {
                    lock.unlock();
                }
                client.initialize();
                generation.started.complete(client);
            } catch (final RuntimeException error) {
                lock.lock();
                try {
                    retire(generation);
                } finally {
                    lock.unlock();
                }
                generation.started.completeExceptionally(AcpClient.propagate(error));
            }
        });
    }

    /** Read-only discovery for a caller-owned background task; never reserves a conversation slot. */
    public AcpControls previewOptions(final String clientId, final Path cwd, final BooleanSupplier current) {
        final Generation generation;
        lock.lock();
        try {
            if (closed || !current.getAsBoolean()) {
                return AcpControls.empty();
            }
            generation = generation(clientId);
            if (generation.closing) {
                return AcpControls.empty();
            }
            generation.previews++;
            generation.idleSince = 0;
        } finally {
            lock.unlock();
        }
        try {
            final var client = generation.started.join();
            return current.getAsBoolean() ? client.previewOptions(cwd) : AcpControls.empty();
        } finally {
            lock.lock();
            try {
                generation.previews--;
            } finally {
                lock.unlock();
            }
            requestSweep();
        }
    }

    private Generation generation(final String clientId) {
        return generations.computeIfAbsent(clientId, id -> {
            final var configured =
                    catalog.find(id).orElseThrow(() -> AcpClient.failure("ACP client is not configured or available"));
            final var generation = new Generation(id, catalog.forwardedMcpServers(id));
            start(generation, configured);
            return generation;
        });
    }

    private void open(
            final Generation generation,
            final String conversationId,
            final Slot slot,
            final List<Map<String, Object>> initialSettings) {
        Thread.ofVirtual().name("acp-session-setup").start(() -> {
            AcpClient.Binding binding = null;
            try {
                binding =
                        generation.started.join().bind(slot.cwd, slot.remoteId, generation.mcpServers, initialSettings);
                lock.lock();
                try {
                    if (generation.closing || generation.slots.get(conversationId) != slot) {
                        throw AcpClient.failure("ACP conversation was released during setup");
                    }
                    slot.binding = binding;
                } finally {
                    lock.unlock();
                }
                slot.ready.complete(binding);
            } catch (final RuntimeException error) {
                if (binding != null) {
                    binding.close();
                }
                lock.lock();
                try {
                    generation.slots.remove(conversationId, slot);
                } finally {
                    lock.unlock();
                }
                slot.ready.completeExceptionally(AcpClient.propagate(error));
            } finally {
                lock.lock();
                try {
                    generation.pending--;
                } finally {
                    lock.unlock();
                }
                requestSweep();
            }
        });
    }

    /** Release every binding (including pending setup) for this local conversation. */
    public void release(final String conversationId) {
        release(conversationId, null);
    }

    /** Release a single client route without affecting the conversation's other parked bindings. */
    // Fusion's application-scoped proxy only forwards public methods to the owning registry.
    public void release(final String conversationId, final String clientId) {
        final var released = new ArrayList<Slot>();
        lock.lock();
        try {
            for (final var generation : generations.values()) {
                if (clientId != null && !clientId.equals(generation.id)) {
                    continue;
                }
                final var slot = generation.slots.remove(conversationId);
                if (slot != null) {
                    released.add(slot);
                }
            }
        } finally {
            lock.unlock();
        }
        for (final var slot : released) {
            if (slot.binding != null) {
                slot.binding.close();
            }
            slot.ready.completeExceptionally(AcpClient.failure("ACP conversation was released"));
        }
    }

    private void requestSweep() {
        try {
            timer.execute(this::sweep);
        } catch (final RejectedExecutionException ignored) {
            // Application is closing.
        }
    }

    private void sweep() {
        lock.lock();
        try {
            final var now = System.nanoTime();
            for (final var generation : generations.values()) {
                final var client = generation.client;
                if (generation.closing || client == null) {
                    continue;
                }
                client.trackDescendants();
                generation.slots.values().removeIf(slot -> slot.binding != null && !slot.binding.isActive());
                if (generation.pending != 0 || client.hasBindings()) {
                    generation.idleSince = 0;
                } else if (!client.acceptsBindings()
                        || generation.previews == 0
                                && generation.idleSince != 0
                                && now - generation.idleSince
                                        >= TimeUnit.MILLISECONDS.toNanos(deadlines.idleMillis())) {
                    retire(generation);
                } else if (generation.previews == 0 && generation.idleSince == 0) {
                    generation.idleSince = now;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    // Mark under the same lock as acquisition, and retain the entry until the old child has been stopped.
    private void retire(final Generation generation) {
        if (generation.closing) {
            return;
        }
        generation.closing = true;
        Thread.ofVirtual().name("acp-cleanup").start(() -> {
            try {
                if (generation.client != null) {
                    generation.client.close();
                }
            } finally {
                lock.lock();
                try {
                    generations.remove(generation.id, generation);
                } finally {
                    lock.unlock();
                }
                generation.stopped.complete(null);
            }
        });
    }

    @Destroy
    @Override
    public void close() {
        final List<Generation> snapshot;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            snapshot = List.copyOf(generations.values());
            snapshot.forEach(this::retire);
        } finally {
            lock.unlock();
        }
        snapshot.forEach(generation -> generation.stopped.join());
        timer.shutdownNow();
    }

    record Deadlines(long startupMillis, long cancelMillis, long idleMillis) {
        Deadlines {
            if (startupMillis <= 0 || cancelMillis <= 0 || idleMillis <= 0) {
                throw new IllegalArgumentException("ACP deadlines must be positive");
            }
        }
    }

    private static final class Generation {
        private final String id;
        private final List<McpServer> mcpServers;
        private final CompletableFuture<AcpClient> started = new CompletableFuture<>();
        private final CompletableFuture<Void> stopped = new CompletableFuture<>();
        private final Map<String, Slot> slots = new HashMap<>();
        private AcpClient client;
        private boolean closing;
        private int pending;
        private int previews;
        private long idleSince;

        private Generation(final String id, final List<McpServer> mcpServers) {
            this.id = id;
            this.mcpServers = mcpServers;
        }
    }

    private static final class Slot {
        private final Path cwd;
        private final String remoteId;
        private final CompletableFuture<AcpClient.Binding> ready = new CompletableFuture<>();
        private AcpClient.Binding binding;

        private Slot(final Path cwd, final String remoteId) {
            this.cwd = cwd;
            this.remoteId = remoteId;
        }
    }
}
