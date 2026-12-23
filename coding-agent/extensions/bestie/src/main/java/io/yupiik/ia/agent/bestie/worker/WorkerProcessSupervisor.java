/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

/** Owns child exit joins and signals. None of these operations attest to task cleanup. */
final class WorkerProcessSupervisor {
    private static final long FORCE_EXIT_GRACE_MILLIS = 500;
    private final ConcurrentHashMap<Process, CompletableFuture<Void>> children = new ConcurrentHashMap<>();
    private final ScheduledExecutorService deadlines;
    private final Executor io;

    WorkerProcessSupervisor(final ScheduledExecutorService deadlines, final Executor io) {
        this.deadlines = deadlines;
        this.io = io;
    }

    static Process start(final List<String> command) throws IOException {
        final var builder = new ProcessBuilder(command);
        builder.environment().clear();
        return builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    void observe(final Process process, final IntConsumer exited) {
        final var settled = new CompletableFuture<Void>();
        children.put(process, settled);
        process.onExit()
                .thenAcceptAsync(child -> exited.accept(child.exitValue()), io)
                .whenComplete((ignored, failure) -> {
                    if (failure == null) {
                        settled.complete(null);
                    } else {
                        settled.completeExceptionally(failure);
                    }
                    children.remove(process, settled);
                });
    }

    void cancel(final Process process, final long grace, final Runnable graceful, final Runnable force) {
        final Set<ProcessHandle> seen = ConcurrentHashMap.newKeySet();
        deadlines.schedule(
                () -> {
                    // Keep handles observed before TERM, even if the worker exits and they are reparented.
                    deadlines.schedule(
                            () -> io.execute(() -> {
                                try {
                                    collect(process, seen);
                                    seen.forEach(ProcessHandle::destroyForcibly);
                                } finally {
                                    try {
                                        force.run();
                                    } finally {
                                        forceExit(process);
                                    }
                                }
                            }),
                            FORCE_EXIT_GRACE_MILLIS,
                            TimeUnit.MILLISECONDS);
                    io.execute(() -> {
                        collect(process, seen);
                        graceful.run();
                    });
                },
                grace,
                TimeUnit.MILLISECONDS);
    }

    static void signal(final Process process, final boolean force) {
        try {
            process.descendants().forEach(child -> {
                if (force) {
                    child.destroyForcibly();
                } else {
                    child.destroy();
                }
            });
        } catch (final UnsupportedOperationException | SecurityException unavailable) {
            // Some backend supervisors expose no Java process tree.
        } finally {
            if (force) {
                forceExit(process);
            } else if (process.isAlive()) {
                process.destroy();
            }
        }
    }

    private static void collect(final Process process, final Set<ProcessHandle> seen) {
        try {
            process.descendants().forEach(seen::add);
        } catch (final UnsupportedOperationException | SecurityException unavailable) {
            // Fallback signaling is best effort, never a proof source.
        }
    }

    private static void forceExit(final Process process) {
        if (process.isAlive()) {
            process.destroyForcibly();
        }
    }

    CompletableFuture<Void> onExit() {
        return CompletableFuture.allOf(children.values().toArray(CompletableFuture[]::new));
    }

    boolean empty() {
        return children.isEmpty();
    }

    boolean hasCapacity() {
        return children.size() < 128;
    }

    void stopNow() {
        children.keySet().forEach(process -> signal(process, true));
    }
}
