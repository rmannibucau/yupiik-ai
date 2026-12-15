/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Private generation-scoped cancellation endpoint for a foreground owner in any local JVM.
 * A returned callback is NOT termination evidence: only the owner's existing resource verifier
 * and durable generation closure receipt can establish that fact.
 */
public final class ServiceOwnerControl implements AutoCloseable {
    private final ServiceAdmissionGate gate;
    private final String owner;
    private final Runnable cancel;
    private final Path socket;
    private final Path credential;
    private final byte[] key = new byte[32];
    private final Object directoryIdentity;
    private final Object keyIdentity;
    private final Object socketIdentity;
    private final ServerSocketChannel server;
    private volatile boolean closed;

    /** Caller holds the home gate and has already registered the foreground generation. */
    public ServiceOwnerControl(final ServiceAdmissionGate gate, final String owner, final Runnable cancel)
            throws IOException {
        this.gate = Objects.requireNonNull(gate);
        this.owner = Objects.requireNonNull(owner);
        this.cancel = Objects.requireNonNull(cancel);
        gate.requireOpen();
        socket = socket(gate, owner);
        credential = socket.resolveSibling(socket.getFileName() + ".k");
        directoryIdentity =
                ServiceAdmissionGate.privatePath(socket.getParent(), true).fileKey();
        new SecureRandom().nextBytes(key);
        // No replacement: a second registration cannot steal a live generation's channel.
        Files.createFile(
                credential, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(credential, key, StandardOpenOption.WRITE);
        keyIdentity = ServiceAdmissionGate.privatePath(credential, false).fileKey();
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            server.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
            socketIdentity = ServiceAdmissionGate.privatePath(socket, false).fileKey();
            Thread.ofVirtual().name("bestie-owner-control").start(this::listen);
        } catch (final IOException | RuntimeException failure) {
            server.close();
            // Partial names remain untrusted. Registration failure must not invent owner closure.
            throw failure;
        }
    }

    private void verify() throws IOException {
        if (closed
                || !gate.foregroundOwnerCurrent(owner)
                || !directoryIdentity.equals(ServiceAdmissionGate.privatePath(socket.getParent(), true)
                        .fileKey())
                || !keyIdentity.equals(
                        ServiceAdmissionGate.privatePath(credential, false).fileKey())
                || !socketIdentity.equals(
                        ServiceAdmissionGate.privatePath(socket, false).fileKey())
                || !MessageDigest.isEqual(key, ServiceControlChannel.key(credential))) {
            throw new IOException("Revoked foreground control source");
        }
    }

    private void listen() {
        try {
            while (!closed) {
                try (final var channel = server.accept()) {
                    serve(channel);
                } catch (final IOException | RuntimeException unknown) {
                    // Malformed, stale or forged requests cannot retire an owner or clear its debt.
                }
            }
        } finally {
            close();
        }
    }

    private void serve(final SocketChannel channel) throws IOException {
        final var wire = new ServiceControlChannel(channel);
        verify();
        final var challenge = ServiceControlChannel.nonce();
        wire.write(key, challenge + ":" + owner);
        final var request = wire.read(key).split(":", -1);
        if (request.length != 6 || !challenge.equals(request[0]) || !owner.equals(request[1])) {
            return;
        }
        // Capture and verify under exclusion, but never hold it while joining runtime resources.
        final ServiceAdmissionGate.State fence;
        try (final var exclusion = gate.tryExclusive()) {
            exclusion.verify();
            verify();
            fence = gate.state();
            if (!fence.fenced()
                    || fence.closed()
                    || fence.request().isEmpty()
                    || !fence.generation().equals(request[2])
                    || !Long.toString(fence.revision()).equals(request[3])
                    || !fence.request().equals(request[4])
                    || !"drain".equals(request[5])) {
                return;
            }
        }
        try {
            wire.awaitOwnerDrain();
            cancel.run();
            // releaseOwner may close this listener during the callback. That is not a failure,
            // nor is it resource proof. The caller independently checks the journal closure.
            if (!fence.equals(gate.state())) {
                return;
            }
            wire.write(key, challenge + ":" + owner + ":" + fence.request() + ":returned");
        } finally {
            // One valid drain retires this endpoint even if the runtime remains uncertain.
            gate.releaseOwner(owner);
            close();
        }
    }

    /** Best effort only. Missing/unreachable peers leave their persisted ownership unresolved. */
    public static void requestDrain(
            final ServiceAdmissionGate gate, final String owner, final ServiceAdmissionGate.State fence)
            throws IOException {
        final var socket = socket(gate, owner);
        final var credential = socket.resolveSibling(socket.getFileName() + ".k");
        ServiceAdmissionGate.privatePath(socket.getParent(), true);
        final var socketIdentity =
                ServiceAdmissionGate.privatePath(socket, false).fileKey();
        final var keyIdentity =
                ServiceAdmissionGate.privatePath(credential, false).fileKey();
        final var key = ServiceControlChannel.key(credential);
        try (final var channel = ServiceControlChannel.connect(socket)) {
            final var wire = new ServiceControlChannel(channel);
            final var hello = wire.read(key).split(":", -1);
            if (hello.length != 2
                    || !hello[0].matches("[a-f0-9]{64}")
                    || !owner.equals(hello[1])
                    || !fence.fenced()
                    || fence.closed()
                    || !fence.equals(gate.state())) {
                throw new IOException("Stale foreground drain request");
            }
            wire.write(
                    key,
                    String.join(
                            ":",
                            hello[0],
                            owner,
                            fence.generation(),
                            Long.toString(fence.revision()),
                            fence.request(),
                            "drain"));
            wire.awaitOwnerDrain();
            final var reply = wire.read(key);
            if (!reply.equals(hello[0] + ":" + owner + ":" + fence.request() + ":returned")
                    || !socketIdentity.equals(
                            ServiceAdmissionGate.privatePath(socket, false).fileKey())
                    || !keyIdentity.equals(
                            ServiceAdmissionGate.privatePath(credential, false).fileKey())
                    || !MessageDigest.isEqual(key, ServiceControlChannel.key(credential))) {
                throw new IOException("Revoked foreground drain response");
            }
        }
    }

    private static Path socket(final ServiceAdmissionGate gate, final String owner) {
        try {
            final var digest = MessageDigest.getInstance("SHA-256").digest(owner.getBytes(StandardCharsets.US_ASCII));
            // Bounded Unix socket name. A collision fails registration rather than replacing a peer.
            return gate.home().resolve("state/service/o" + HexFormat.of().formatHex(digest, 0, 8));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
        // Names remain private locators, not authority or resource-termination evidence.
    }
}
