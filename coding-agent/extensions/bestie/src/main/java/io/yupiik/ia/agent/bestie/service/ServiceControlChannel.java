/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jdk.net.ExtendedSocketOptions;

/** Bounded, deadline-limited, mutually challenged local frames. No scheduler or model dependencies. */
public final class ServiceControlChannel {
    /** Closed authenticated command vocabulary; textual names retain the existing frame format. */
    public enum Operation {
        STATUS("status"),
        DRAIN("drain"),
        LEARN("learn"),
        RECOVER("recover"),
        RESTORE_CHECK("restore-check"),
        RESTORE_APPLY("restore-apply");

        private final String wireValue;

        Operation(final String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }

        boolean restoration() {
            return this == RESTORE_CHECK || this == RESTORE_APPLY;
        }

        public static Operation fromWire(final String value) {
            for (final var operation : values()) {
                if (operation.wireValue.equals(value)) {
                    return operation;
                }
            }
            throw new IllegalArgumentException("Unknown service control operation");
        }
    }

    enum RestorationOutcome {
        RESTORED("restored", "admissions-restored"),
        ELIGIBLE("eligible", "clean-fence"),
        STALE("blocked", "stale-fence-or-consent"),
        DRAIN_STARTED("blocked", "drain-started"),
        ALREADY_OPEN("blocked", "admissions-already-open"),
        RESOURCES_UNCONFIRMED("blocked", "resources-unconfirmed-or-controller-busy");

        private final String status;
        private final String reason;

        RestorationOutcome(final String status, final String reason) {
            this.status = status;
            this.reason = reason;
        }

        String status() {
            return status;
        }

        String reason() {
            return reason;
        }

        static RestorationOutcome fromWire(final String value) throws IOException {
            for (final var outcome : values()) {
                if (outcome.reason.equals(value)) {
                    return outcome;
                }
            }
            throw new IOException("Unrecognized admission restoration receipt");
        }
    }

    static final int MAX_FRAME_BYTES = 2048;
    static final int SIGNATURE_BYTES = 65; // Delimiter and hex signature.
    static final int NONCE_BYTES = 64;
    private static final long TIMEOUT = Duration.ofSeconds(2).toNanos();
    private final SocketChannel channel;
    private long deadline = System.nanoTime() + TIMEOUT;
    /** After authentication only: eight serial owner exchanges, plus controller and journal work. */
    void awaitDrain() {
        deadline = System.nanoTime() + Duration.ofSeconds(70).toNanos();
    }

    /** After authentication only: wait for one owner to retire and attest its resources. */
    void awaitOwnerDrain() {
        deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
    }

    /** Only after the challenged LEARN request; the learner retains its own shorter batch deadline. */
    public void awaitLearning() {
        deadline = System.nanoTime() + Duration.ofMinutes(16).toNanos();
    }

    void awaitRecovery() {
        deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    }

    public ServiceControlChannel(final SocketChannel channel) throws IOException {
        this.channel = channel;
        final var peer = channel.getOption(ExtendedSocketOptions.SO_PEERCRED);
        if (peer == null || !peer.user().getName().equals(System.getProperty("user.name"))) {
            throw new IOException("Unverified service control peer");
        }
        channel.configureBlocking(false);
    }

    public static SocketChannel connect(final Path socket) throws IOException {
        final var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.configureBlocking(false);
            if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
                try (final var selector = Selector.open()) {
                    channel.register(selector, SelectionKey.OP_CONNECT);
                    if (selector.select(2000) == 0 || !channel.finishConnect()) {
                        throw new IOException("Unreachable service controller");
                    }
                }
            }
            return channel;
        } catch (final IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    public String read(final byte[] key) throws IOException {
        final var size = ByteBuffer.allocate(4);
        transfer(size, false);
        size.flip();
        final var length = size.getInt();
        if (length < SIGNATURE_BYTES || length > MAX_FRAME_BYTES) {
            throw new IOException("Invalid service control frame");
        }
        final var bytes = ByteBuffer.allocate(length);
        transfer(bytes, false);
        final var frame = new String(bytes.array(), StandardCharsets.US_ASCII);
        final var split = frame.lastIndexOf('|');
        if (split < 0) {
            throw new IOException("Invalid service control proof");
        }
        final var body = frame.substring(0, split);
        final byte[] signature;
        try {
            signature = HexFormat.of().parseHex(frame.substring(split + 1));
        } catch (final IllegalArgumentException forged) {
            throw new IOException("Invalid service control proof");
        }
        if (!MessageDigest.isEqual(signature, proof(key, body))) {
            throw new IOException("Unverified service control proof");
        }
        return body;
    }

    public void write(final byte[] key, final String body) throws IOException {
        final var bytes = (body + "|" + HexFormat.of().formatHex(proof(key, body))).getBytes(StandardCharsets.US_ASCII);
        if (bytes.length > MAX_FRAME_BYTES) {
            throw new IOException("Oversized service control frame");
        }
        final var frame =
                ByteBuffer.allocate(4 + bytes.length).putInt(bytes.length).put(bytes);
        frame.flip();
        transfer(frame, true);
    }

    private void transfer(final ByteBuffer bytes, final boolean write) throws IOException {
        try (final var selector = Selector.open()) {
            channel.register(selector, write ? SelectionKey.OP_WRITE : SelectionKey.OP_READ);
            while (bytes.hasRemaining()) {
                final var count = write ? channel.write(bytes) : channel.read(bytes);
                if (count < 0) {
                    throw new IOException("Closed service control peer");
                }
                final var remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IOException("Service control deadline exceeded");
                }
                if (count == 0) {
                    selector.select(Math.max(1, remaining / 1_000_000));
                    selector.selectedKeys().clear();
                }
            }
        }
    }

    private static byte[] proof(final byte[] key, final String body) {
        try {
            final var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.US_ASCII));
        } catch (final GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public static String nonce() {
        final var bytes = new byte[NONCE_BYTES / 2];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public static byte[] key(final Path path) throws IOException {
        final var before = ServiceAdmissionGate.privatePath(path, false);
        if (!before.isRegularFile() || before.size() != 32) {
            throw new IOException("Invalid service control key");
        }
        final var bytes = ByteBuffer.allocate(33);
        try (final var input = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (bytes.hasRemaining() && input.read(bytes) != -1) {
                // Fixed bound, including a concurrently extended file.
            }
        }
        if (bytes.position() != 32
                || !before.fileKey()
                        .equals(ServiceAdmissionGate.privatePath(path, false).fileKey())) {
            throw new IOException("Replaced service control key");
        }
        return Arrays.copyOf(bytes.array(), 32);
    }
}
