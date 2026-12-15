/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Private-home location-only authority. Construction performs no IO and creates no listener/thread.
 * The persisted key is unrelated to report pairing and cannot authorize report reads or management.
 * Files are hints until a fresh, exact-binding transport proof AND a stable source snapshot agree.
 */
public final class ViewerLocationAuthority {
    public static final String PATH = "/api/viewer-location";
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern HTTP_OK = Pattern.compile("HTTP/1\\.[01] 200(?: .*)?");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path home;
    private final Path directory;
    private final Path source;

    public ViewerLocationAuthority(final Path home) {
        this.home = Objects.requireNonNull(home);
        if (!home.isAbsolute() || !home.equals(home.normalize())) {
            throw new IllegalArgumentException("Absolute normalized private home required");
        }
        directory = home.resolve("viewer-control");
        source = directory.resolve("location");
    }

    /** Called only AFTER the explicitly requested listener is ready. Replaces the previous generation. */
    public Registration publish(final URI origin) {
        return publish(origin, false);
    }

    public Registration publish(final URI origin, final boolean localhostBrowser) {
        validateOrigin(origin);
        try {
            privatePath(home, true);
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(
                        directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            privatePath(directory, true);
            final var registration = new Registration(random(), random(), origin, localhostBrowser);
            withPublicationLock(() -> {
                if (Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                    snapshot(); // Never overwrite an unsafe source.
                }
                final var temporary = Files.createTempFile(
                        directory,
                        "pending-",
                        ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    Files.writeString(
                            temporary,
                            registration.document(),
                            StandardCharsets.US_ASCII,
                            StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS);
                    Files.move(temporary, source, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    registration.published = snapshot();
                } finally {
                    Files.deleteIfExists(temporary);
                }
            });
            return registration;
        } catch (final IOException | RuntimeException failure) {
            throw new IllegalStateException("Private viewer location publication unavailable");
        }
    }

    /** One bounded synchronous exchange, only to the literal loopback origin in safe private metadata. */
    public ReportHttpService.Location location(final String reportId) {
        PrivateArtifacts.identifier(reportId);
        try {
            final var before = snapshot();
            final var nonce = random();
            final var proof = exchange(before, nonce, reportId);
            if (equal(
                            proof,
                            mac(
                                    before.secret,
                                    "reply",
                                    before.instance,
                                    nonce,
                                    reportId,
                                    before.origin,
                                    before.localhostBrowser))
                    && before.equals(snapshot())) {
                final var browser = before.localhostBrowser
                        ? "http://localhost:" + before.origin.getPort()
                        : before.origin.toString();
                return new ReportHttpService.Location(reportId, browser + "/reports/" + reportId, "ready", true);
            }
        } catch (final IOException | RuntimeException unavailable) {
            // No exception detail, metadata or credentials enter owner snapshots or diagnostics.
        }
        return new ReportHttpService.Location(reportId, null, "readiness-unknown", true);
    }

    public final class Registration implements AutoCloseable {
        private final String instance;
        private final String secret;
        private final URI origin;
        private final boolean localhostBrowser;
        private final ReentrantLock lifecycle = new ReentrantLock();
        private Snapshot published;
        private boolean closed;

        private Registration(
                final String instance, final String secret, final URI origin, final boolean localhostBrowser) {
            this.instance = instance;
            this.secret = secret;
            this.origin = origin;
            this.localhostBrowser = localhostBrowser;
        }

        /** Location proof only; no report store, credential issuer or mutation authority is reachable. */
        public Response reply(final Request request) {
            lifecycle.lock();
            try {
                final var nonce = request.header("x-bestie-location-nonce");
                final var reportId = request.header("x-bestie-location-report");
                if (!closed
                        && request.method().equals("POST")
                        && request.header("origin") == null
                        && instance.equals(request.header("x-bestie-location-instance"))
                        && nonce != null
                        && HEX.matcher(nonce).matches()
                        && published != null
                        && published.equals(snapshot())) {
                    PrivateArtifacts.identifier(reportId);
                    if (equal(
                            request.header("x-bestie-location-proof"),
                            mac(secret, "request", instance, nonce, reportId, origin, localhostBrowser))) {
                        return Response.of()
                                .status(200)
                                .header("Cache-Control", "no-store")
                                .header("content-type", "text/plain")
                                .header(
                                        "X-Bestie-Location-Proof",
                                        mac(secret, "reply", instance, nonce, reportId, origin, localhostBrowser))
                                .body("")
                                .build();
                    }
                }
            } catch (final IOException | RuntimeException unavailable) {
                // Fail closed, including source replacement and permission changes.
            } finally {
                lifecycle.unlock();
            }
            return Response.of()
                    .status(403)
                    .header("Cache-Control", "no-store")
                    .header("content-type", "text/plain")
                    .body("location-unavailable")
                    .build();
        }

        private String document() {
            return (localhostBrowser ? "bestie-viewer-location-v2\n" : "bestie-viewer-location-v1\n") + instance + "\n"
                    + secret + "\n" + origin + "\n";
        }

        @Override
        public void close() {
            lifecycle.lock();
            try {
                closed = true; // Fence replies even if metadata cleanup fails.
                try {
                    withPublicationLock(() -> {
                        if (published != null && published.equals(snapshot())) {
                            Files.delete(source);
                        }
                    });
                } catch (final IOException | RuntimeException unavailable) {
                    // Disposable hint may remain, but cannot authenticate a closed listener.
                }
            } finally {
                lifecycle.unlock();
            }
        }
    }

    private Snapshot snapshot() throws IOException {
        final var homeKey = privatePath(home, true).fileKey();
        final var directoryKey = privatePath(directory, true).fileKey();
        final var before = privatePath(source, false);
        final byte[] bytes;
        try (final var channel = FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            final var buffer = ByteBuffer.allocate(513);
            while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                // Regular private file, bounded to 512 bytes.
            }
            if (buffer.position() > 512) {
                throw new IOException("Oversized control metadata");
            }
            bytes = Arrays.copyOf(buffer.array(), buffer.position());
        }
        if (!before.fileKey().equals(privatePath(source, false).fileKey())
                || !homeKey.equals(privatePath(home, true).fileKey())
                || !directoryKey.equals(privatePath(directory, true).fileKey())) {
            throw new IOException("Control source changed");
        }
        final var parts = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
        if (parts.length != 5
                || !(parts[0].equals("bestie-viewer-location-v1") || parts[0].equals("bestie-viewer-location-v2"))
                || !HEX.matcher(parts[1]).matches()
                || !HEX.matcher(parts[2]).matches()
                || !parts[4].isEmpty()) {
            throw new IOException("Invalid control metadata");
        }
        final var origin = URI.create(parts[3]);
        validateOrigin(origin);
        return new Snapshot(
                homeKey,
                directoryKey,
                before.fileKey(),
                parts[1],
                parts[2],
                origin,
                parts[0].equals("bestie-viewer-location-v2"));
    }

    private PosixFileAttributes privatePath(final Path path, final boolean isDirectory) throws IOException {
        if (!path.equals(path.toRealPath())) {
            throw new IOException("Unsafe control path");
        }
        final var attributes = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.fileKey() == null
                || (isDirectory ? !attributes.isDirectory() : !attributes.isRegularFile())
                || !attributes
                        .owner()
                        .equals(path.getFileSystem()
                                .getUserPrincipalLookupService()
                                .lookupPrincipalByName(System.getProperty("user.name")))
                || attributes.permissions().stream()
                        .anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))
                || !isDirectory
                        && ((Number) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue()
                                != 1) {
            throw new IOException("Unsafe control permissions");
        }
        return attributes;
    }

    private void withPublicationLock(final IoAction action) throws IOException {
        privatePath(home, true);
        privatePath(directory, true);
        final var path = directory.resolve("publication.lock");
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (final FileAlreadyExistsException existing) {
            // Validate before opening. The lock file is never replaced/deleted by this authority.
        }
        final var before = privatePath(path, false);
        try (final var channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                final var lock = channel.tryLock()) {
            if (lock == null
                    || !before.fileKey().equals(privatePath(path, false).fileKey())) {
                throw new IOException("Control publication busy");
            }
            action.run();
        }
    }

    private String exchange(final Snapshot source, final String nonce, final String reportId) throws IOException {
        final var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        try (final var socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress(source.origin.getHost(), source.origin.getPort()), 200);
            final var request = "POST " + PATH + " HTTP/1.1\r\nHost: " + source.origin.getRawAuthority()
                    + "\r\nConnection: close\r\nContent-Length: 0\r\nX-Bestie-Location-Instance: " + source.instance
                    + "\r\nX-Bestie-Location-Nonce: " + nonce + "\r\nX-Bestie-Location-Report: " + reportId
                    + "\r\nX-Bestie-Location-Proof: "
                    + mac(
                            source.secret,
                            "request",
                            source.instance,
                            nonce,
                            reportId,
                            source.origin,
                            source.localhostBrowser)
                    + "\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            final var input = new BufferedInputStream(socket.getInputStream(), 4096);
            final var headers = new StringBuilder();
            while (headers.length() < 4096 && !headers.toString().endsWith("\r\n\r\n")) {
                final var remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) {
                    throw new IOException("Location deadline exceeded");
                }
                socket.setSoTimeout((int) Math.max(1, remaining));
                final var next = input.read();
                if (next < 0) {
                    throw new IOException("Truncated location response");
                }
                headers.append((char) next);
            }
            final var lines = headers.toString().split("\r\n");
            if (!headers.toString().endsWith("\r\n\r\n")
                    || !HTTP_OK.matcher(lines[0]).matches()) {
                throw new IOException("Invalid location response");
            }
            String proof = null;
            for (var i = 1; i < lines.length; i++) {
                if (lines[i].regionMatches(true, 0, "x-bestie-location-proof:", 0, 24)) {
                    if (proof != null) {
                        throw new IOException("Duplicate location proof");
                    }
                    proof = lines[i].substring(24).trim();
                }
            }
            return proof;
        }
    }

    private static void validateOrigin(final URI origin) {
        if (!"http".equals(origin.getScheme())
                || !Set.of("127.0.0.1", "[::1]", "::1").contains(origin.getHost())
                || origin.getPort() < 1
                || origin.getPort() > 65535
                || !origin.getRawPath().isEmpty()
                || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null
                || origin.getRawFragment() != null) {
            throw new IllegalArgumentException("Exact literal loopback viewer origin required");
        }
    }

    private static String random() {
        final var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String mac(
            final String secret,
            final String purpose,
            final String instance,
            final String nonce,
            final String reportId,
            final URI origin,
            final boolean localhostBrowser) {
        try {
            final var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(secret), "HmacSHA256"));
            return HexFormat.of()
                    .formatHex(mac.doFinal(((localhostBrowser ? "bestie-location-v2\n" : "bestie-location-v1\n")
                                    + purpose + "\n" + instance + "\n" + nonce + "\n"
                                    + reportId + "\n" + origin)
                            .getBytes(StandardCharsets.US_ASCII)));
        } catch (final GeneralSecurityException impossible) {
            throw new IllegalStateException("Location cryptography unavailable");
        }
    }

    private static boolean equal(final String actual, final String expected) {
        return actual != null
                && HEX.matcher(actual).matches()
                && MessageDigest.isEqual(
                        actual.getBytes(StandardCharsets.US_ASCII), expected.getBytes(StandardCharsets.US_ASCII));
    }

    private record Snapshot(
            Object homeKey,
            Object directoryKey,
            Object fileKey,
            String instance,
            String secret,
            URI origin,
            boolean localhostBrowser) {
        @Override
        public String toString() {
            return "ViewerLocationSnapshot[private]";
        }
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }
}
