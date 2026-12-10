/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Real transport/public API regression tests and an opt-in, payload-free socket-read probe. */
class ViewerLocationSocketTest {
    private enum ResponseCase {
        VALID,
        FRAGMENTED,
        EXACT_CAP,
        OVER_CAP,
        TRUNCATED,
        MALFORMED_STATUS,
        REDIRECT,
        LF_ONLY,
        MISSING_PROOF,
        DUPLICATE_PROOF,
        WRONG_PROOF,
        WRONG_NONCE,
        WRONG_REPORT,
        WRONG_INSTANCE,
        WRONG_ORIGIN,
        REPLACED_INODE,
        CHANGED_PERMISSIONS
    }

    @ParameterizedTest
    @EnumSource(ResponseCase.class)
    void authenticatedSocketResponse(final ResponseCase scenario, @TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var location = fixture.exchange(scenario);
            final var ready = scenario == ResponseCase.VALID
                    || scenario == ResponseCase.FRAGMENTED
                    || scenario == ResponseCase.EXACT_CAP;
            assertEquals("report", location.reportId());
            assertEquals(ready ? "ready" : "readiness-unknown", location.servingStatus(), scenario.name());
            assertEquals(ready ? fixture.origin + "/reports/report" : null, location.viewerUrl());
            assertTrue(location.localOnly());
            fixture.noConnection(); // In particular, redirects and invalid replies never retry.
        }
    }

    @Test
    void freshProofIsRequiredOnEveryCall(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            assertEquals("ready", fixture.exchange(ResponseCase.VALID).servingStatus());
            assertEquals(
                    "readiness-unknown",
                    fixture.exchange(ResponseCase.WRONG_PROOF).servingStatus());
            assertEquals("ready", fixture.exchange(ResponseCase.FRAGMENTED).servingStatus());
            fixture.noConnection();
        }
    }

    @Test
    void unsafeSourcesAreRejectedBeforeConnecting(@TempDir final Path home) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var source = home.resolve("viewer-control/location");
            final var saved = Files.readString(source);
            Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rw-r-----"));
            fixture.unknownWithoutConnection();
            Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rw-------"));
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-x---"));
            fixture.unknownWithoutConnection();
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
            final var held = home.resolve("held");
            Files.move(source, held);
            Files.createSymbolicLink(source, held);
            fixture.unknownWithoutConnection();
            Files.delete(source);
            Files.createLink(source, held);
            fixture.unknownWithoutConnection();
            Files.delete(source);
            Files.move(held, source);
            Files.writeString(source, saved.replace(fixture.origin.toString(), "http://localhost:" + fixture.port()));
            fixture.unknownWithoutConnection();
        }
    }

    /**
     * Run in a fresh JVM with the selected authority first on the classpath.
     * Argument 0 is an existing isolated scratch directory; optional argument 1 caps observed reads.
     * JFR SocketRead events count completed Java socket reads (not kernel syscalls).
     * Stack filtering excludes the fixture's request reads; no payload or secret is emitted.
     */
    public static void main(final String[] args) throws Exception {
        final var root = Path.of(args[0]);
        final var home = Files.createTempDirectory(root, "location-home-");
        final var recordingFile = home.resolve("socket-reads.jfr");
        long reads = 0;
        long bytes = 0;
        try {
            try (final var fixture = new Fixture(home);
                    final var recording = new Recording()) {
                recording.enable("jdk.SocketRead").withThreshold(Duration.ZERO).withStackTrace();
                recording.start();
                assertEquals("ready", fixture.exchange(ResponseCase.EXACT_CAP).servingStatus());
                recording.stop();
                recording.dump(recordingFile);
                fixture.noConnection();
            }
            try (final var events = new RecordingFile(recordingFile)) {
                while (events.hasMoreEvents()) {
                    final var event = events.readEvent();
                    if (event.getEventType().getName().equals("jdk.SocketRead")
                            && event.getStackTrace() != null
                            && event.getStackTrace().getFrames().stream()
                                    .anyMatch(frame -> frame.getMethod()
                                                    .getType()
                                                    .getName()
                                                    .equals(ViewerLocationAuthority.class.getName())
                                            && frame.getMethod().getName().equals("exchange"))) {
                        reads++;
                        bytes += event.getLong("bytesRead");
                    }
                }
            }
            assertEquals(4096, bytes);
            assertTrue(reads > 0, "The recording must observe the real location exchange");
            System.out.println(
                    "LocationIoEvidence[status=ready,headerBytes=" + bytes + ",socketReadEvents=" + reads + "]");
            if (args.length > 1) {
                assertTrue(reads <= Long.parseLong(args[1]), "Redundant socket read operations: " + reads);
            }
        } finally {
            Files.deleteIfExists(recordingFile);
            try (final var paths = Files.walk(home)) {
                for (final var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
            assertFalse(Files.exists(home));
            assertFalse(Files.exists(recordingFile));
            System.out.println("LocationIoCleanup[homeAbsent=true,recordingAbsent=true]");
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Path home;
        private final ServerSocketChannel listener;
        private final URI origin;
        private final ViewerLocationAuthority authority;
        private final ViewerLocationAuthority.Registration registration;

        private Fixture(final Path home) throws Exception {
            this.home = home;
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
            listener = ServerSocketChannel.open();
            try {
                listener.bind(new InetSocketAddress("127.0.0.1", 0));
                listener.socket().setSoTimeout(2000);
                origin = URI.create("http://127.0.0.1:" + port());
                authority = new ViewerLocationAuthority(home);
                registration = authority.publish(origin);
            } catch (final Exception failure) {
                listener.close();
                throw failure;
            }
        }

        private int port() throws Exception {
            return ((InetSocketAddress) listener.getLocalAddress()).getPort();
        }

        private ReportHttpService.Location exchange(final ResponseCase scenario) throws Exception {
            listener.configureBlocking(true);
            // Trusted fixture derives fresh MACs from a real publication, never from client-supplied credentials.
            final var metadata =
                    Files.readString(home.resolve("viewer-control/location")).split("\n");
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var response = executor.submit(() -> {
                    try (final var socket = listener.socket().accept()) {
                        socket.setSoTimeout(2000); // Fixture bound, not a production readiness deadline.
                        socket.setTcpNoDelay(true);
                        final var input = new BufferedInputStream(socket.getInputStream(), 4096);
                        final var request = new StringBuilder();
                        while (!request.toString().endsWith("\r\n\r\n") && request.length() < 4096) {
                            final var next = input.read();
                            assertTrue(next >= 0, "Complete location request required");
                            request.append((char) next);
                        }
                        assertTrue(request.toString()
                                .startsWith("POST " + ViewerLocationAuthority.PATH + " HTTP/1.1\r\n"));
                        assertFalse(request.toString().toLowerCase(Locale.ROOT).contains("authorization:"));
                        final var nonce = header(request.toString(), "X-Bestie-Location-Nonce");
                        assertEquals(metadata[1], header(request.toString(), "X-Bestie-Location-Instance"));
                        assertEquals("report", header(request.toString(), "X-Bestie-Location-Report"));
                        assertEquals(
                                mac(metadata, "request", nonce, "report", metadata[1], metadata[3]),
                                header(request.toString(), "X-Bestie-Location-Proof"));
                        final var proof = scenario == ResponseCase.WRONG_PROOF
                                ? "0".repeat(64)
                                : mac(
                                        metadata,
                                        "reply",
                                        scenario == ResponseCase.WRONG_NONCE ? "0".repeat(64) : nonce,
                                        scenario == ResponseCase.WRONG_REPORT ? "other" : "report",
                                        scenario == ResponseCase.WRONG_INSTANCE ? "0".repeat(64) : metadata[1],
                                        scenario == ResponseCase.WRONG_ORIGIN ? "http://127.0.0.1:1" : metadata[3]);
                        final var source = home.resolve("viewer-control/location");
                        if (scenario == ResponseCase.REPLACED_INODE) {
                            final var replacement = home.resolve("replacement");
                            Files.copy(source, replacement);
                            Files.setPosixFilePermissions(replacement, PosixFilePermissions.fromString("rw-------"));
                            // Keep the old inode allocated to rule out inode reuse.
                            Files.move(source, home.resolve("held-inode"));
                            Files.move(replacement, source, StandardCopyOption.ATOMIC_MOVE);
                        } else if (scenario == ResponseCase.CHANGED_PERMISSIONS) {
                            Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rw-r-----"));
                        }
                        var reply = "HTTP/1.1 200 OK\r\nX-Bestie-Location-Proof: " + proof + "\r\n";
                        if (scenario == ResponseCase.DUPLICATE_PROOF) {
                            reply += "x-bestie-location-proof: " + proof + "\r\n";
                        } else if (scenario == ResponseCase.MISSING_PROOF) {
                            reply = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n";
                        } else if (scenario == ResponseCase.EXACT_CAP || scenario == ResponseCase.OVER_CAP) {
                            final var size = scenario == ResponseCase.EXACT_CAP ? 4096 : 4097;
                            reply += "X-Padding: " + "a".repeat(size - reply.length() - 15) + "\r\n";
                        }
                        reply += "\r\n";
                        if (scenario == ResponseCase.TRUNCATED) {
                            reply = reply.substring(0, reply.length() - 1);
                        } else if (scenario == ResponseCase.MALFORMED_STATUS) {
                            reply = reply.replace("HTTP/1.1 200 OK", "NOT-HTTP 200 OK");
                        } else if (scenario == ResponseCase.REDIRECT) {
                            reply = reply.replace("200 OK", "302 Found")
                                    .replace(
                                            "\r\n\r\n",
                                            "\r\nLocation: " + origin + ViewerLocationAuthority.PATH + "\r\n\r\n");
                        } else if (scenario == ResponseCase.LF_ONLY) {
                            reply = reply.replace("\r\n", "\n");
                        }
                        final var data = reply.getBytes(US_ASCII);
                        if (scenario == ResponseCase.FRAGMENTED) {
                            for (final var b : data) {
                                socket.getOutputStream().write(b);
                                socket.getOutputStream().flush();
                            }
                        } else {
                            socket.getOutputStream().write(data);
                        }
                        socket.shutdownOutput();
                    }
                    return null;
                });
                final var result = authority.location("report");
                response.get(3, TimeUnit.SECONDS);
                return result;
            }
        }

        private static String header(final String request, final String name) {
            return request.lines()
                    .filter(line -> line.startsWith(name + ": "))
                    .map(line -> line.substring(name.length() + 2))
                    .findFirst()
                    .orElseThrow();
        }

        private static String mac(
                final String[] metadata,
                final String purpose,
                final String nonce,
                final String report,
                final String instance,
                final String origin)
                throws Exception {
            final var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(metadata[2]), "HmacSHA256"));
            return HexFormat.of()
                    .formatHex(mac.doFinal(("bestie-location-v1\n" + purpose + "\n" + instance + "\n" + nonce + "\n"
                                    + report + "\n" + origin)
                            .getBytes(US_ASCII)));
        }

        private void unknownWithoutConnection() throws Exception {
            final var result = authority.location("report");
            assertEquals("readiness-unknown", result.servingStatus());
            assertNull(result.viewerUrl());
            noConnection();
        }

        private void noConnection() throws Exception {
            listener.configureBlocking(false);
            try (final var unexpected = listener.accept()) {
                assertNull(unexpected, "No retry, redirect, or unsafe-source connection permitted");
            }
        }

        @Override
        public void close() throws IOException {
            try {
                registration.close();
            } finally {
                listener.close();
            }
        }
    }
}
