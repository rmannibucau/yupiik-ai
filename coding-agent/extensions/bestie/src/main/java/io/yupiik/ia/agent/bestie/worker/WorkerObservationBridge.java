/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.events.SessionEndedEvent;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.session.SessionCreated;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Workers collect a closed projection independently of exporter enablement. No client or configuration. */
@ApplicationScoped
public class WorkerObservationBridge {
    private final AtomicReference<Sender> sender = new AtomicReference<>();

    /** Installed after registration, before any session allocation; detached by the task-worker scope. */
    public Scope attach(final WorkerProtocol.Launch launch) {
        final var created = new Sender(launch);
        if (!sender.compareAndSet(null, created)) {
            throw new IllegalStateException("Observation scope already attached");
        }
        try {
            created.start();
        } catch (final RuntimeException unavailable) {
            sender.compareAndSet(created, null);
            created.close();
            return () -> {};
        }
        return () -> {
            sender.compareAndSet(created, null);
            created.close();
        };
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public void created(@OnEvent final SessionCreated event) {
        offer(() -> WorkerObservations.session(WorkerObservations.Kind.CREATED, event.sessionId()));
    }

    public void opened(@OnEvent final SessionStartedEvent event) {
        offer(() -> WorkerObservations.session(WorkerObservations.Kind.OPENED, event.sessionId()));
    }

    public void closed(@OnEvent final SessionEndedEvent event) {
        offer(() -> WorkerObservations.session(WorkerObservations.Kind.CLOSED, event.sessionId()));
    }

    public void turn(@OnEvent final TurnObservation event) {
        if (event.subagentId() != null) {
            return; // Child admission/lineage is not yet an approved Bestie capability.
        }
        offer(() -> new WorkerObservations.Item(
                WorkerObservations.Kind.TURN,
                event.sessionId(),
                event.turnId(),
                null,
                false,
                event.phase() == TurnObservation.Phase.COMPLETED,
                event.resumed(),
                event.outcome() == null ? 0 : event.outcome().ordinal() + 1,
                event.durationNanos(),
                0,
                0,
                0,
                null,
                null,
                event.occurredAt() == null ? 0 : event.occurredAt().toEpochMilli(),
                -1,
                -1));
    }

    public void provider(@OnEvent final ProviderRequestObservation event) {
        if (event.subagentId() != null) {
            return;
        }
        offer(() -> new WorkerObservations.Item(
                WorkerObservations.Kind.PROVIDER,
                event.sessionId(),
                event.turnId(),
                event.requestId(),
                event.kind() == ProviderRequestObservation.Kind.AUXILIARY,
                event.phase() == ProviderRequestObservation.Phase.COMPLETED,
                false,
                event.outcome() == null ? 0 : event.outcome().ordinal() + 1,
                event.durationNanos(),
                event.attempts(),
                event.waits(),
                event.requestedWaitMillis(),
                event.usage(),
                null,
                event.occurredAt() == null ? 0 : event.occurredAt().toEpochMilli(),
                event.measuredWaitNanos(),
                event.firstOutputNanos(),
                event.failure()));
    }

    public void usage(@OnEvent final AgentEvent event) {
        if (event instanceof AgentEvent.LlmRequestCompleted completed && event.subagentId() == null) {
            offer(() -> new WorkerObservations.Item(
                    WorkerObservations.Kind.USAGE,
                    event.sessionId(),
                    null,
                    null,
                    false,
                    false,
                    false,
                    0,
                    0,
                    0,
                    0,
                    0,
                    completed.usage(),
                    null,
                    0,
                    -1,
                    -1));
        }
    }

    public void failedTurn(final TurnObservation.Result result) {
        if (result.outcome() == TurnObservation.Outcome.FAILED) {
            failure(() -> new WorkerFailureFrame(
                    WorkerFailureFrame.Stage.TURN,
                    result.failure() == null ? TurnObservation.Failure.UNKNOWN : result.failure(),
                    TurnFailureExcerpt.validated(result.failureExcerpt())));
        }
    }

    public void executionFailed(final RuntimeException error) {
        failure(() ->
                new WorkerFailureFrame(WorkerFailureFrame.Stage.EXECUTION, null, TurnFailureExcerpt.capture(error)));
    }

    public void completionFailed(final RuntimeException error) {
        failure(() ->
                new WorkerFailureFrame(WorkerFailureFrame.Stage.COMPLETION, null, TurnFailureExcerpt.capture(error)));
    }

    private void failure(final Supplier<WorkerFailureFrame> projection) {
        final var current = sender.get();
        if (current != null && current.invocationThread == Thread.currentThread()) {
            try {
                current.failures.offer(projection.get());
            } catch (final RuntimeException ignored) {
                // A failed projection must not replace the original exception.
            }
        }
    }

    private void offer(final Supplier<WorkerObservations.Item> projection) {
        final var current = sender.get();
        if (current != null) {
            try {
                current.offer(projection.get());
            } catch (final RuntimeException ignored) {
                // Invalid lineage/usage is a telemetry drop, never a lifecycle failure.
            }
        }
    }

    private static final class Sender implements AutoCloseable {
        private final WorkerProtocol.Launch launch;
        private final Thread invocationThread = Thread.currentThread();
        private final ObservationQueue<WorkerObservations.Item> queue = new ObservationQueue<>();
        private final ArrayBlockingQueue<WorkerFailureFrame> failures = new ArrayBlockingQueue<>(2);
        private volatile boolean closing;
        private volatile boolean stopped;
        private volatile SocketChannel channel;
        private volatile long ioDeadline;
        private final ScheduledExecutorService watchdog =
                Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
        private volatile String session;
        private Thread thread;
        private final Handler logs = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                // Root handlers see the whole JVM. Only the attaching invocation is attributable;
                // background threads (including our transport) have no approved session lineage.
                // Use the publishing thread, not mutable LogRecord metadata or raw log content.
                if (Thread.currentThread() != invocationThread) {
                    return;
                }
                final var id = session;
                if (id != null && record != null && !closing && !stopped) {
                    try {
                        // Do not even access raw text, parameters, logger, source or throwable.
                        final var level = record.getLevel().intValue();
                        final var severity = level >= Level.SEVERE.intValue()
                                ? WorkerObservations.Severity.ERROR
                                : level >= Level.WARNING.intValue()
                                        ? WorkerObservations.Severity.WARNING
                                        : level >= Level.INFO.intValue()
                                                ? WorkerObservations.Severity.INFO
                                                : WorkerObservations.Severity.DEBUG;
                        offer(new WorkerObservations.Item(
                                WorkerObservations.Kind.LOG,
                                id,
                                null,
                                null,
                                false,
                                false,
                                false,
                                0,
                                0,
                                0,
                                0,
                                0,
                                null,
                                severity,
                                0,
                                -1,
                                -1));
                    } catch (final RuntimeException ignored) {
                        // A malformed logging record cannot veto the operation that logged it.
                    }
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        private Sender(final WorkerProtocol.Launch launch) {
            this.launch = launch;
        }

        private void start() {
            Logger.getLogger("").addHandler(logs);
            watchdog.scheduleAtFixedRate(
                    () -> {
                        final var deadline = ioDeadline;
                        if (deadline != 0 && System.nanoTime() - deadline >= 0) {
                            closeChannel();
                        }
                    },
                    100,
                    100,
                    TimeUnit.MILLISECONDS);
            thread = Thread.ofVirtual().name("bestie-observation-send").start(this::send);
        }

        private void offer(final WorkerObservations.Item item) {
            if (!closing && !stopped) {
                if (queue.offer(item) && item.kind() == WorkerObservations.Kind.OPENED) {
                    session = item.session();
                }
            }
        }

        private void send() {
            try (final var socket = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel = socket;
                // Scope close permits a bounded drain even if the sender has not yet started.
                if (stopped) {
                    return;
                }
                ioDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                socket.connect(
                        UnixDomainSocketAddress.of(Path.of(launch.socket()).resolveSibling("obs.sock")));
                try (final var output = new DataOutputStream(Channels.newOutputStream(socket))) {
                    final var auth = new ByteArrayOutputStream();
                    try (final var out = new DataOutputStream(auth)) {
                        out.writeByte(1);
                        out.writeUTF(launch.attempt());
                        out.writeUTF(launch.boot());
                        out.writeLong(launch.generation());
                        out.writeUTF(launch.credential());
                        final var process = ProcessHandle.current();
                        out.writeLong(process.pid());
                        out.writeUTF(process.info()
                                .startInstant()
                                .map(Object::toString)
                                .orElse(""));
                    }
                    WorkerObservations.writeFrame(output, auth.toByteArray());
                    ioDeadline = 0;
                    while (!stopped) {
                        final var draining = closing;
                        final var failure = failures.poll();
                        final var item = failure == null ? queue.poll() : null;
                        if (failure != null || item != null) {
                            ioDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                            WorkerObservations.writeFrame(
                                    output, failure == null ? WorkerObservations.encode(item) : failure.encode());
                            ioDeadline = 0;
                            // Strict pacing, at most 32 items/second (including drain). No control lock or thread.
                            Thread.sleep(32);
                        } else if (draining) {
                            return;
                        } else {
                            Thread.sleep(10);
                        }
                    }
                }
            } catch (final IOException | RuntimeException ignored) {
                // Fail-drop only. Never revoke, reserve, settle or reconnect.
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                stopped = true;
                watchdog.shutdownNow();
                queue.clear();
            }
        }

        @Override
        public void close() {
            closing = true;
            Logger.getLogger("").removeHandler(logs);
            try {
                if (thread != null) {
                    thread.join(250);
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                stopped = true;
                closeChannel();
                watchdog.shutdownNow();
                if (thread != null) {
                    thread.interrupt();
                }
                queue.clear();
            }
        }

        private void closeChannel() {
            final var socket = channel;
            if (socket != null) {
                try {
                    socket.close();
                } catch (final IOException ignored) {
                    // Finite I/O/drain deadline expired; never affect control authority.
                }
            }
        }
    }
}
