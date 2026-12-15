/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/** Invocation-owned byte-preserving Unix relay to ONE embedded listener, not a forwarding proxy. */
public final class PrivateGitRelay implements AutoCloseable {
    private final Path directory;
    private final Path socket;
    private final Object identity;
    private final Object directoryIdentity;
    private final ServerSocketChannel listener;
    private final InetSocketAddress destination;
    private final Semaphore capacity = new Semaphore(8);
    private final Set<SocketChannel> channels = ConcurrentHashMap.newKeySet();
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean cleanupFailed = new AtomicBoolean();
    private volatile boolean endpointRemoved;

    public PrivateGitRelay(final Path privateHome, final int embeddedPort) throws IOException {
        if (!privateHome.isAbsolute()
                || !privateHome.toRealPath().equals(privateHome)
                || !Files.getPosixFilePermissions(privateHome).equals(PosixFilePermissions.fromString("rwx------"))
                || embeddedPort < 1024
                || embeddedPort > 65535
                || embeddedPort == 3128) {
            throw new SecurityException("Private Git relay unavailable");
        }
        destination = new InetSocketAddress("127.0.0.1", embeddedPort);
        directory = Files.createTempDirectory(
                privateHome,
                "git-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        socket = directory.resolve("bridge");
        ServerSocketChannel allocated = null;
        try {
            directoryIdentity = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .fileKey();
            if (directoryIdentity == null) {
                throw new IOException("Relay directory identity unavailable");
            }
            allocated = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            allocated.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
            identity = Files.readAttributes(socket, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .fileKey();
            if (identity == null) {
                throw new IOException("Relay endpoint identity unavailable");
            }
            listener = allocated;
            io.submit(this::accept);
        } catch (final IOException | RuntimeException failure) {
            if (allocated != null) {
                allocated.close();
            }
            Files.deleteIfExists(socket);
            Files.deleteIfExists(directory);
            io.shutdownNow();
            throw failure;
        }
    }

    public Path socket() {
        return socket;
    }

    /**
     * Positive local resource-release evidence, not a Git exchange or effect receipt.
     * Closing only requests cancellation; callers can observe this without waiting for relay tasks.
     * A cleanup failure permanently withholds proof, even if a later close succeeds.
     */
    public boolean resourcesDrained() {
        return closed.get()
                && !listener.isOpen()
                && io.isTerminated()
                && channels.stream().noneMatch(SocketChannel::isOpen)
                && endpointRemoved
                && !cleanupFailed.get();
    }

    private void accept() {
        try {
            while (!closed.get()) {
                final var incoming = listener.accept();
                if (!capacity.tryAcquire()) {
                    closeChannel(incoming);
                    continue;
                }
                channels.add(incoming);
                try {
                    io.submit(() -> relay(incoming));
                } catch (final RuntimeException rejected) {
                    // The accept task owns the handle and permit until submission succeeds.
                    // Executor termination cannot precede resolution of this registration race.
                    closeChannel(incoming);
                    capacity.release();
                    throw rejected;
                }
            }
        } catch (final IOException | RuntimeException stopped) {
            close();
        }
    }

    private void relay(final SocketChannel incoming) {
        SocketChannel outgoing = null;
        try {
            outgoing = SocketChannel.open();
            channels.add(outgoing);
            if (closed.get()) {
                return;
            }
            outgoing.connect(destination);
            final var connected = outgoing;
            final var returning = io.submit(() -> copy(connected, incoming));
            copy(incoming, outgoing);
            returning.get();
        } catch (final Exception stopped) {
            // Revocation/probe/disconnect is not a Git exchange receipt.
        } finally {
            if (outgoing != null) {
                closeChannel(outgoing);
            }
            closeChannel(incoming);
            capacity.release();
        }
    }

    private void copy(final SocketChannel source, final SocketChannel target) {
        final var buffer = ByteBuffer.allocate(16384);
        try {
            while (!closed.get() && source.read(buffer) >= 0) {
                buffer.flip();
                while (buffer.hasRemaining()) {
                    target.write(buffer);
                }
                buffer.clear();
            }
            target.shutdownOutput();
        } catch (final IOException stopped) {
            // Read/write/disconnect failures are not themselves cleanup failures.
            closeChannel(source);
            closeChannel(target);
        }
    }

    private void closeChannel(final SocketChannel channel) {
        try {
            channel.close();
        } catch (final IOException | RuntimeException failure) {
            cleanupFailed.set(true);
        } finally {
            if (!channel.isOpen()) {
                channels.remove(channel);
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            listener.close();
        } catch (final IOException | RuntimeException failure) {
            cleanupFailed.set(true);
        }
        channels.forEach(this::closeChannel);
        try {
            io.shutdownNow();
        } catch (final RuntimeException failure) {
            cleanupFailed.set(true);
        }
        try {
            if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                    && directory.toRealPath().equals(directory)
                    && directoryIdentity.equals(
                            Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                                    .fileKey())
                    && identity.equals(
                            Files.readAttributes(socket, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                                    .fileKey())) {
                Files.delete(socket);
                Files.delete(directory);
                endpointRemoved = true;
            } else {
                cleanupFailed.set(true);
            }
        } catch (final IOException | RuntimeException failure) {
            cleanupFailed.set(true);
            // Do not remove a replaced endpoint or claim secure erasure.
        }
    }
}
