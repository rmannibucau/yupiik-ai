/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SingleAttemptTaskTransportTest {
    @Test
    @SuppressWarnings("try") // Early close is the behavior under test; try-with-resources is failure cleanup.
    void closeBeforeSocketPublicationCannotConnect() throws Exception {
        final var checked = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var listener = ServerSocketChannel.open();
                final var executor = Executors.newSingleThreadExecutor();
                final var attempt = new SingleAttemptTaskTransport()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            final var port = ((InetSocketAddress) listener.getLocalAddress()).getPort();
            final var request = request("http://127.0.0.1:" + port + "/").build();
            final var result = executor.submit(() -> assertThrows(
                    IOException.class,
                    () -> attempt.send(
                            request,
                            new byte[0],
                            () -> {
                                checked.countDown();
                                await(release);
                                return false;
                            },
                            Clock.systemUTC())));
            try {
                assertTrue(checked.await(2, TimeUnit.SECONDS));
                attempt.close();
            } finally {
                release.countDown();
            }
            result.get(2, TimeUnit.SECONDS);
            listener.configureBlocking(false);
            try (final var extra = listener.accept()) {
                assertNull(extra);
            }
            assertThrows(
                    IllegalStateException.class, () -> attempt.send(request, new byte[0], null, Clock.systemUTC()));
        }
    }

    @Test
    void cancellationClosesBlockedResponseHeadersAndReleasesWatcher() throws Exception {
        blockedIo("headers", "cancel");
    }

    @Test
    void closeClosesBlockedResponseBodyAndReleasesWatcher() throws Exception {
        blockedIo("body", "close");
    }

    @Test
    void injectedDeadlineClosesBlockedResponseAndReleasesWatcher() throws Exception {
        blockedIo("body", "deadline");
    }

    @Test
    void cancellationClosesBlockedTlsHandshakeAndReleasesWatcher() throws Exception {
        blockedIo("tls", "cancel");
    }

    @Test
    void ownerInterruptionClosesBlockedWriteAndReleasesWatcher() throws Exception {
        blockedIo("write", "interrupt");
    }

    @SuppressWarnings("try") // Exercise early/concurrent close while retaining failure cleanup.
    private void blockedIo(final String phase, final String stop) throws Exception {
        final var cancelled = new AtomicBoolean();
        final var owner = new AtomicReference<Thread>();
        final var watcher = new AtomicReference<Thread>();
        final var watching = new CountDownLatch(1);
        final var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final var clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        try (final var listener = new ServerSocket();
                final var executor = Executors.newSingleThreadExecutor();
                final var attempt = new SingleAttemptTaskTransport()) {
            listener.setReceiveBufferSize(1024);
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            listener.setSoTimeout(2000);
            final var request = request(
                            ("tls".equals(phase) ? "https" : "http") + "://127.0.0.1:" + listener.getLocalPort() + "/")
                    .timeout(Duration.ofMinutes(1))
                    .build();
            final var body = new byte["write".equals(phase) ? 16 * 1024 * 1024 : 0];
            final var result = executor.submit(() -> {
                owner.set(Thread.currentThread());
                return assertThrows(
                        IOException.class,
                        () -> attempt.send(
                                request,
                                body,
                                () -> {
                                    if (Thread.currentThread() != owner.get()) {
                                        watcher.set(Thread.currentThread());
                                        watching.countDown();
                                    }
                                    return cancelled.get();
                                },
                                clock));
            });
            try (final var peer = listener.accept()) {
                peer.setSoTimeout(2000);
                final var input = peer.getInputStream();
                if ("tls".equals(phase)) {
                    assertEquals(22, input.read(), "TLS handshake started, never plaintext HTTP");
                } else {
                    int end = 0;
                    while (end != 0x0d0a0d0a) {
                        final var value = input.read();
                        assertTrue(value >= 0);
                        end = (end << 8) | value;
                    }
                    if ("body".equals(phase)) {
                        peer.getOutputStream()
                                .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nx"
                                        .getBytes(StandardCharsets.US_ASCII));
                        peer.getOutputStream().flush();
                    } else if ("write".equals(phase)) {
                        assertEquals(0, input.read(), "Request body write started");
                    }
                }
                assertTrue(watching.await(2, TimeUnit.SECONDS));
                switch (stop) {
                    case "cancel" -> cancelled.set(true);
                    case "close" -> attempt.close();
                    case "deadline" -> now.set(now.get().plusSeconds(61));
                    case "interrupt" -> owner.get().interrupt();
                    default -> fail("Unknown stop");
                }
                result.get(2, TimeUnit.SECONDS);
                watcher.get().join(2000);
                assertFalse(watcher.get().isAlive(), "Attempt watcher must terminate");
                assertThrows(IllegalStateException.class, () -> attempt.send(request, body, null, Clock.systemUTC()));
            } finally {
                attempt.close();
            }
        }
    }

    private void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(2, TimeUnit.SECONDS));
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    @Test
    void actualWireAttemptsCannotReplayOnSuccessLostReplyFramingErrorsOrRetryableStatuses() throws Exception {
        SingleAttemptTransportFixture.run(null);
    }

    @Test
    void guardIsTransportShapeOnlyAndNeverUsesJvmRetryFlags() {
        for (final var endpoint : List.of("http://127.0.0.1:1234/chat/completions", "https://example.invalid/v1")) {
            assertNull(TaskTransportQualification.endpointRejectionReason(URI.create(endpoint)));
            assertDoesNotThrow(() -> TaskTransportQualification.requireSupported(
                    request(endpoint).build()));
        }
        for (final var endpoint : List.of(
                "ftp://example.invalid/",
                "http://user@example.invalid/",
                "http://example.invalid/?route=other",
                "http://example.invalid/#route",
                "http://example.invalid:0/",
                "http://example.invalid:65536/")) {
            assertNotNull(TaskTransportQualification.endpointRejectionReason(URI.create(endpoint)));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> TaskTransportQualification.requireSupported(
                        request("http://example.invalid/caf\u00e9").build()));
    }

    @Test
    void unsupportedRequestCannotConsumeANetworkAttemptOrSmuggleFraming() {
        for (final var header : List.of("Transfer-Encoding", "Accept-Encoding", "Proxy-Authorization", "TE")) {
            final var request =
                    request("http://127.0.0.1:1/").header(header, "test").build();
            final var attempt = new SingleAttemptTaskTransport();
            assertThrows(
                    IllegalArgumentException.class, () -> attempt.send(request, new byte[0], null, Clock.systemUTC()));
            assertThrows(
                    IllegalStateException.class, () -> attempt.send(request, new byte[0], null, Clock.systemUTC()));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> TaskTransportQualification.requireSupported(
                        request("http://127.0.0.1:1/").GET().build()));
        assertThrows(
                IllegalArgumentException.class,
                () -> TaskTransportQualification.requireSupported(
                        request("http://127.0.0.1:1/").expectContinue(true).build()));
    }

    private HttpRequest.Builder request(final String uri) {
        return HttpRequest.newBuilder(URI.create(uri))
                .timeout(Duration.ofSeconds(1))
                .POST(HttpRequest.BodyPublishers.noBody());
    }
}
