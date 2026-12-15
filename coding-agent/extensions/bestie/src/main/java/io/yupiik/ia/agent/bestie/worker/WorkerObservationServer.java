/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static io.yupiik.ia.agent.bestie.worker.WorkerObservationJournal.Transport.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.service.DiagnosticService.WorkerFailure;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Separate bounded observation transport: no control request, acknowledgment, revision or lease. */
public final class WorkerObservationServer implements AutoCloseable {
    private final Emitter emitter;
    private final Function<WorkerObservations.Auth, Authorized> authorize;
    private final DiagnosticService diagnostics;
    private final ServerSocketChannel server;
    private final Set<SocketChannel> connections = ConcurrentHashMap.newKeySet();
    private final Semaphore capacity = new Semaphore(128);
    private final ObservationQueue<WorkerObservations.Received> queue = new ObservationQueue<>();
    private final WorkerObservationJournal journal = new WorkerObservationJournal();
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService deadlines =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private final Thread dispatch;
    private volatile boolean closing;

    /** Caller already owns the private canonical control directory and lifetime lock. */
    public WorkerObservationServer(
            final Path socket,
            final Emitter emitter,
            final Function<WorkerObservations.Auth, WorkerObservations.Correlation> authorize)
            throws IOException {
        this(
                socket,
                emitter,
                auth -> {
                    final var correlation = authorize.apply(auth);
                    return correlation == null ? null : new Authorized(correlation, null, null, null);
                },
                null);
    }

    WorkerObservationServer(
            final Path socket,
            final Emitter emitter,
            final Function<WorkerObservations.Auth, Authorized> authorize,
            final DiagnosticService diagnostics)
            throws IOException {
        this.emitter = emitter;
        this.authorize = authorize;
        this.diagnostics = diagnostics;
        try {
            server = bind(socket);
        } catch (final IOException | RuntimeException failure) {
            io.shutdownNow();
            deadlines.shutdownNow();
            journal.transport(LISTENER_UNAVAILABLE);
            throw failure;
        }
        dispatch = Thread.ofVirtual().name("bestie-observation-delivery").start(this::deliver);
        io.submit(this::accept);
    }

    /** Controller-owned values from the authenticated ticket, never from an observation frame. */
    record Authorized(WorkerObservations.Correlation correlation, String runId, String attempt, String taskRevision) {}

    private static ServerSocketChannel bind(final Path socket) throws IOException {
        Files.deleteIfExists(socket);
        final var channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
            return channel;
        } catch (final IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    private void accept() {
        long window = System.nanoTime();
        int accepted = 0;
        try {
            while (!closing) {
                final var elapsed = System.nanoTime() - window;
                if (elapsed >= TimeUnit.SECONDS.toNanos(1)) {
                    window = System.nanoTime();
                    accepted = 0;
                } else if (accepted >= 128) {
                    TimeUnit.NANOSECONDS.sleep(TimeUnit.SECONDS.toNanos(1) - elapsed);
                    continue; // Even failed authentication cannot create an unbounded accept/read loop.
                }
                final var channel = server.accept();
                accepted++;
                if (closing || !capacity.tryAcquire()) {
                    channel.close();
                    continue;
                }
                connections.add(channel);
                try {
                    io.submit(() -> receive(channel));
                } catch (final RejectedExecutionException stopped) {
                    connections.remove(channel);
                    capacity.release();
                    closeChannel(channel);
                }
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (final IOException | RuntimeException ignored) {
            // Failure disables observation only, never the control listener.
            if (!closing) {
                journal.transport(LISTENER_STOPPED);
            }
        }
    }

    private void receive(final SocketChannel channel) {
        boolean authenticated = false;
        try (channel;
                final var input = new DataInputStream(Channels.newInputStream(channel))) {
            final WorkerObservations.Auth auth;
            try (final var frame = new DataInputStream(new ByteArrayInputStream(read(channel, input, -1)))) {
                if (frame.readUnsignedByte() != 1) {
                    journal.transport(AUTH_REJECTED);
                    return;
                }
                auth = new WorkerObservations.Auth(
                        frame.readUTF(),
                        frame.readUTF(),
                        frame.readLong(),
                        frame.readUTF(),
                        frame.readLong(),
                        frame.readUTF());
                if (frame.available() != 0
                        || auth.attempt().length() > 128
                        || auth.boot().length() > 128
                        || auth.credential().length() != 64
                        || auth.processStart().length() > 64) {
                    journal.transport(AUTH_REJECTED);
                    return;
                }
            }
            final var owner = authorize.apply(auth);
            if (owner == null) {
                journal.transport(AUTH_REJECTED);
                return;
            }
            authenticated = true;
            final var correlation = owner.correlation();
            final var projectFailure = diagnostics == null || owner.taskRevision() == null
                    ? null
                    : journal.runFailures(diagnostics, owner.runId(), owner.attempt(), owner.taskRevision());
            boolean opened = false;
            final var receiver = new WorkerObservationReceiver(correlation, item -> {
                if (!queue.offer(item)) {
                    journal.transport(QUEUE_DROPPED);
                }
                if (projectFailure != null) {
                    projectFailure.accept(item);
                }
            });
            while (!closing) {
                // Idle connections only hold one bounded slot. Start the deadline once a frame begins.
                final var firstByte = input.read();
                if (firstByte < 0) {
                    if (!closing && !opened) {
                        journal.noSession(correlation);
                        if (projectFailure != null) {
                            journal.workerFailure(
                                    diagnostics,
                                    owner.runId(),
                                    owner.attempt(),
                                    owner.taskRevision(),
                                    WorkerFailure.SESSION_NOT_OBSERVED);
                        }
                    }
                    return;
                }
                final var item = WorkerObservations.decode(read(channel, input, firstByte));
                // A rate violation closes this observation connection. A lineage drop is harmless.
                if (receiver.accept(item, System.nanoTime())) {
                    opened |= item.kind() == WorkerObservations.Kind.OPENED;
                } else if (receiver.rateExceeded()) {
                    journal.transport(RATE_EXCEEDED);
                    return;
                }
            }
        } catch (final IOException | RuntimeException ignored) {
            // No raw packet, exception, protocol secret or path may enter diagnostics.
            if (!closing) {
                journal.transport(authenticated ? FRAME_REJECTED : AUTH_REJECTED);
            }
        } finally {
            connections.remove(channel);
            capacity.release();
        }
    }

    private byte[] read(final SocketChannel channel, final DataInputStream input, final int firstByte)
            throws IOException {
        final var timeout = deadlines.schedule(() -> closeChannel(channel), firstByte < 0 ? 5 : 1, TimeUnit.SECONDS);
        try {
            return firstByte < 0 ? WorkerObservations.readFrame(input) : WorkerObservations.readFrame(input, firstByte);
        } finally {
            timeout.cancel(false);
        }
    }

    private void deliver() {
        try {
            while (!closing) {
                final var item = queue.poll();
                if (item == null) {
                    Thread.sleep(10);
                } else {
                    deliver(item);
                }
            }
            final var until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            WorkerObservations.Received item;
            while (System.nanoTime() < until && (item = queue.poll()) != null) {
                deliver(item);
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            queue.clear();
        }
    }

    private void deliver(final WorkerObservations.Received item) {
        journal.received(item);
        WorkerObservationReceiver.emit(emitter, item);
    }

    public long dropped() {
        return queue.dropped();
    }

    @Override
    public void close() {
        closing = true;
        try {
            server.close();
        } catch (final IOException ignored) {
            // Observation shutdown cannot block the control lifecycle.
        }
        connections.forEach(WorkerObservationServer::closeChannel);
        io.shutdownNow();
        deadlines.shutdownNow();
        try {
            dispatch.join(250);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            dispatch.interrupt();
            queue.clear();
        }
    }

    private static void closeChannel(final SocketChannel channel) {
        try {
            channel.close();
        } catch (final IOException ignored) {
            // Fail-drop.
        }
    }
}
