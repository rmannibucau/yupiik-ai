/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.framework.api.event.Emitter;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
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
    private final Function<WorkerObservations.Auth, WorkerObservations.Correlation> authorize;
    private final ServerSocketChannel server;
    private final Set<SocketChannel> connections = ConcurrentHashMap.newKeySet();
    private final Semaphore capacity = new Semaphore(128);
    private final ObservationQueue<WorkerObservations.Received> queue = new ObservationQueue<>();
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
        this.emitter = emitter;
        this.authorize = authorize;
        Files.deleteIfExists(socket);
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            server.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        } catch (final IOException | RuntimeException failure) {
            server.close();
            io.shutdownNow();
            deadlines.shutdownNow();
            throw failure;
        }
        dispatch = Thread.ofVirtual().name("bestie-observation-delivery").start(this::deliver);
        io.submit(this::accept);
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
        }
    }

    private void receive(final SocketChannel channel) {
        try (channel;
                final var input = new DataInputStream(Channels.newInputStream(channel))) {
            final WorkerObservations.Auth auth;
            try (final var frame = new DataInputStream(new ByteArrayInputStream(read(channel, input, false)))) {
                if (frame.readUnsignedByte() != 1) {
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
                    return;
                }
            }
            final var correlation = authorize.apply(auth);
            if (correlation == null) {
                return;
            }
            final var receiver = new WorkerObservationReceiver(correlation, queue::offer);
            while (!closing) {
                final var item = WorkerObservations.decode(read(channel, input, true));
                // A rate violation closes this observation connection. A lineage drop is harmless.
                if (!receiver.accept(item, System.nanoTime()) && receiver.rateExceeded()) {
                    return;
                }
            }
        } catch (final IOException | RuntimeException ignored) {
            // No raw packet, exception, protocol secret or path may enter diagnostics.
        } finally {
            connections.remove(channel);
            capacity.release();
        }
    }

    private byte[] read(final SocketChannel channel, final DataInputStream input, final boolean authenticated)
            throws IOException {
        // Authenticated idle connections consume only one of the fixed 128 slots. Do not lose a
        // provider completion just because the actual request takes longer than an idle timeout.
        final var firstByte = authenticated ? input.read() : -1;
        if (authenticated && firstByte < 0) {
            throw new EOFException("Observation channel closed");
        }
        final var timeout = deadlines.schedule(() -> closeChannel(channel), authenticated ? 1 : 5, TimeUnit.SECONDS);
        try {
            return authenticated ? WorkerObservations.readFrame(input, firstByte) : WorkerObservations.readFrame(input);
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
                    WorkerObservationReceiver.emit(emitter, item);
                }
            }
            final var until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            WorkerObservations.Received item;
            while (System.nanoTime() < until && (item = queue.poll()) != null) {
                WorkerObservationReceiver.emit(emitter, item);
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            queue.clear();
        }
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
