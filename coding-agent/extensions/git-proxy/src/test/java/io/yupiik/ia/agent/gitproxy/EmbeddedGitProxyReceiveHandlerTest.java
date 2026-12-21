/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Synthetic loopback only. The upstream socket counts even attempted TLS forwarding. */
class EmbeddedGitProxyReceiveHandlerTest {
    private static final EmbeddedGitProxy.Authority ID = new EmbeddedGitProxy.Authority("task", "session", "attempt");
    private static final String ADVERTISEMENT = "/info/refs?service=git-receive-pack";
    private static final String POST = "/git-receive-pack";
    private static final String REQUEST_TYPE = "application/x-git-receive-pack-request";

    @Test
    void bothReceiveRoutesUseControllerIdentityAndOwnedBytesNeverUpstreamCredentialsOrTransport() throws Exception {
        // The client can finish reading the GET before its server handler releases the permit.
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5), 2)) {
            final var advertisements = new AtomicInteger();
            final var posts = new AtomicInteger();
            final var payload = new byte[] {0, 1, 2, (byte) 255, 't', 'a', 's', 'k'};
            fixture.handler.set((authority, alias, upstream, advertisement, bytes, live) -> {
                assertSame(ID, authority);
                assertEquals("repo", alias);
                assertEquals(fixture.upstream, upstream);
                live.run();
                if (advertisement) {
                    advertisements.incrementAndGet();
                    assertArrayEquals(new byte[0], bytes);
                    return "advertisement".getBytes(StandardCharsets.US_ASCII);
                }
                posts.incrementAndGet();
                assertArrayEquals(payload, bytes);
                bytes[0] = 42; // Owned request, no shared/replayed worker buffer.
                live.run();
                return bytes;
            });
            final var discovery = fixture.send(
                    fixture.request("GET", ADVERTISEMENT, new byte[0]).build());
            assertEquals(200, discovery.statusCode());
            assertEquals("advertisement", new String(discovery.body(), StandardCharsets.US_ASCII));
            assertEquals(
                    "application/x-git-receive-pack-advertisement",
                    discovery.headers().firstValue("Content-Type").orElseThrow());
            final var result =
                    fixture.send(fixture.request("POST", POST, payload).build());
            assertEquals(200, result.statusCode());
            final var expected = payload.clone();
            expected[0] = 42;
            assertArrayEquals(expected, result.body());
            assertEquals(0, payload[0]);
            assertEquals(
                    "application/x-git-receive-pack-result",
                    result.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(
                    "no-store", result.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(result.headers().firstValue("Authorization").isEmpty());
            assertTrue(result.headers().firstValue("Set-Cookie").isEmpty());
            assertEquals(1, advertisements.get());
            assertEquals(1, posts.get());
            assertEquals(2, fixture.calls.get());
            fixture.assertNoUpstream();
        }
    }

    @Test
    void readOnlyAndAbsentMediatorFailClosedIncludingLegacyWriteGrants() throws Exception {
        for (final var write : new boolean[] {false, true}) {
            for (final var mediated : new boolean[] {false, true}) {
                if (write && mediated) {
                    continue;
                }
                try (final var fixture = new Fixture(write, mediated, Duration.ofSeconds(5))) {
                    assertEquals(
                            403,
                            fixture.send(fixture.request("GET", ADVERTISEMENT, new byte[0])
                                            .build())
                                    .statusCode());
                    assertEquals(
                            403,
                            fixture.send(fixture.request("POST", POST, new byte[0])
                                            .build())
                                    .statusCode());
                    assertEquals(0, fixture.calls.get());
                    fixture.assertNoUpstream();
                }
            }
        }
    }

    @Test
    void rejectsWorkerSuppliedIdentityRoutesMethodsEncodingAndTypesBeforeCallback() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            final var wrongAuth = HttpRequest.newBuilder(URI.create(fixture.scope.repository("repo") + ADVERTISEMENT))
                    .header(
                            "Authorization",
                            "Basic "
                                    + Base64.getEncoder()
                                            .encodeToString((fixture.scope.username() + ":wrong-password")
                                                    .getBytes(StandardCharsets.US_ASCII)))
                    .GET()
                    .build();
            assertEquals(401, fixture.send(wrongAuth).statusCode());
            assertEquals(
                    401,
                    fixture.send(HttpRequest.newBuilder(wrongAuth.uri()).GET().build())
                            .statusCode());
            for (final var suffix : new String[] {
                "/info/refs?service=git-receive-pack&task=task",
                "/info/refs?service=git%2dreceive-pack",
                POST + "?attempt=attempt",
                "/info/refs?service=git-receive-pack&service=git-upload-pack"
            }) {
                assertEquals(
                        400,
                        fixture.send(fixture.request("GET", suffix, new byte[0]).build())
                                .statusCode());
            }
            for (final var method : new String[] {"GET", "PUT", "DELETE"}) {
                assertEquals(
                        400,
                        fixture.send(fixture.request(method, POST, new byte[0]).build())
                                .statusCode());
            }
            assertEquals(
                    400,
                    fixture.send(fixture.request("POST", ADVERTISEMENT, new byte[0])
                                    .build())
                            .statusCode());
            assertEquals(
                    400,
                    fixture.send(fixture.request("POST", POST, new byte[0])
                                    .setHeader("Content-Type", "text/plain")
                                    .build())
                            .statusCode());
            assertEquals(
                    400,
                    fixture.send(fixture.request("POST", POST, new byte[0])
                                    .header("Content-Encoding", "gzip")
                                    .build())
                            .statusCode());
            assertEquals(
                    400,
                    fixture.send(fixture.request("GET", ADVERTISEMENT, new byte[0])
                                    .header("Content-Type", REQUEST_TYPE)
                                    .build())
                            .statusCode());
            final var unknown =
                    URI.create((fixture.scope.repository("repo") + ADVERTISEMENT).replace("/repo.git/", "/other.git/"));
            assertEquals(
                    404,
                    fixture.send(HttpRequest.newBuilder(unknown)
                                    .header("Authorization", fixture.authorization())
                                    .GET()
                                    .build())
                            .statusCode());
            final var otherPassword = new AtomicReference<String>();
            try (final var other = fixture.proxy.open(
                    new EmbeddedGitProxy.Authority("other-task", "other-session", "other-attempt"),
                    fixture.clock.instant().plusSeconds(60),
                    Map.of("repo", new EmbeddedGitProxy.Grant(fixture.upstream, true)),
                    id -> {},
                    (id, alias, upstream) -> null,
                    value -> otherPassword.set(value),
                    (id, alias, upstream, advertisement, body, live) -> fail("Wrong scope callback"))) {
                final var otherAuth = "Basic "
                        + Base64.getEncoder()
                                .encodeToString((other.username() + ":" + otherPassword.get())
                                        .getBytes(StandardCharsets.US_ASCII));
                assertEquals(
                        401,
                        fixture.send(HttpRequest.newBuilder(wrongAuth.uri())
                                        .header("Authorization", otherAuth)
                                        .GET()
                                        .build())
                                .statusCode());
            }
            assertEquals(0, fixture.calls.get());
            fixture.assertNoUpstream();
        }
    }

    @Test
    void oversizedDeclaredRequestIsRejectedBeforeDispatch() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            assertEquals(
                    413,
                    fixture.send(fixture.request("POST", POST, new byte[65]).build())
                            .statusCode());
            assertEquals(0, fixture.calls.get());
            fixture.assertNoUpstream();
        }
    }

    @Test
    void oversizedChunkedRequestIsRejectedBeforeDispatch() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            final var chunked = fixture.request("POST", POST, new byte[0])
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[65])))
                    .build();
            final var oversized = fixture.send(chunked);
            assertEquals(502, oversized.statusCode());
            assertEquals(0, fixture.calls.get());
            fixture.assertNoUpstream();
        }
    }

    @Test
    void requestAtLimitSucceeds() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            assertEquals(
                    200,
                    fixture.send(fixture.request("POST", POST, new byte[64]).build())
                            .statusCode());
            fixture.assertNoUpstream();
        }
    }

    @Test
    void oversizedResponseIsRejectedWithoutRenderingBody() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            fixture.handler.set((id, alias, upstream, advertisement, body, live) -> new byte[65]);
            final var tooLarge =
                    fixture.send(fixture.request("POST", POST, new byte[0]).build());
            assertEquals(502, tooLarge.statusCode());
            assertEquals(0, tooLarge.body().length);
            fixture.assertNoUpstream();
        }
    }

    @Test
    void nullResponseIsRejectedWithoutRenderingBody() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            fixture.handler.set((id, alias, upstream, advertisement, body, live) -> null);
            final var failed = fixture.send(
                    fixture.request("GET", ADVERTISEMENT, new byte[0]).build());
            assertEquals(502, failed.statusCode());
            assertEquals(0, failed.body().length);
            fixture.assertNoUpstream();
        }
    }

    @Test
    void handlerExceptionIsRejectedWithoutRenderingDiagnostic() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            fixture.handler.set((id, alias, upstream, advertisement, body, live) -> {
                throw new IOException("Bearer controller-secret-must-not-be-rendered");
            });
            final var failed =
                    fixture.send(fixture.request("POST", POST, new byte[0]).build());
            assertEquals(502, failed.statusCode());
            assertEquals(0, failed.body().length);
            fixture.assertNoUpstream();
        }
    }

    @Test
    void responseAtLimitSucceedsWithCompleteBody() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            fixture.handler.set((id, alias, upstream, advertisement, body, live) -> new byte[64]);
            final var response =
                    fixture.send(fixture.request("POST", POST, new byte[0]).build());
            assertEquals(200, response.statusCode());
            assertEquals(64, response.body().length);
            fixture.assertNoUpstream();
        }
    }

    @Test
    void emptyResponseSucceedsWithEmptyBody() throws Exception {
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            fixture.handler.set((id, alias, upstream, advertisement, body, live) -> new byte[0]);
            final var empty =
                    fixture.send(fixture.request("POST", POST, new byte[0]).build());
            assertEquals(200, empty.statusCode());
            assertEquals(0, empty.body().length);
            fixture.assertNoUpstream();
        }
    }

    @Test
    void staleOrRevokedScopesCannotEnterHandlerAgain() throws Exception {
        for (final var cause : new String[] {"revoked", "expired", "authority"}) {
            try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
                switch (cause) {
                    case "revoked" -> fixture.scope.close();
                    case "expired" -> fixture.clock.now = fixture.clock.now.plusSeconds(61);
                    case "authority" -> fixture.stale.set(true);
                    default -> fail(cause);
                }
                assertEquals(
                        401,
                        fixture.send(fixture.request("GET", ADVERTISEMENT, new byte[0])
                                        .build())
                                .statusCode());
                assertEquals(
                        401,
                        fixture.send(fixture.request("POST", POST, new byte[0]).build())
                                .statusCode());
                assertEquals(0, fixture.calls.get());
                fixture.assertNoUpstream();
            }
        }
    }

    @Test
    void cancellationChecksAndInterruptsDoNotCertifyDrainUntilCallbackActuallyReturns() throws Exception {
        for (final var cause : new String[] {"revoked", "expired", "authority", "deadline", "proxy"}) {
            final var entered = new CountDownLatch(1);
            final var inspect = new CountDownLatch(1);
            final var checked = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var interrupted = new CountDownLatch(1);
            try (final var fixture = new Fixture(
                    true, true, "deadline".equals(cause) ? Duration.ofMillis(300) : Duration.ofSeconds(5))) {
                fixture.handler.set((id, alias, upstream, advertisement, body, live) -> {
                    entered.countDown();
                    hold(inspect, interrupted);
                    Thread.interrupted(); // Prove the check also sees revocation/deadline without interrupt status.
                    assertThrows(IllegalStateException.class, live::run, cause);
                    checked.countDown();
                    hold(release, interrupted); // Cancellation is deliberately not retirement.
                    return "must-not-escape".getBytes(StandardCharsets.US_ASCII);
                });
                final var response = fixture.client.sendAsync(
                        fixture.request("POST", POST, new byte[0]).build(), HttpResponse.BodyHandlers.ofByteArray());
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS), cause);
                    switch (cause) {
                        case "revoked" -> fixture.scope.close();
                        case "expired" -> fixture.clock.now = fixture.clock.now.plusSeconds(61);
                        case "authority" -> fixture.stale.set(true);
                        case "deadline" -> assertTrue(interrupted.await(5, TimeUnit.SECONDS));
                        case "proxy" -> fixture.proxy.close();
                        default -> fail(cause);
                    }
                    if ("revoked".equals(cause) || "proxy".equals(cause)) {
                        assertTrue(interrupted.await(5, TimeUnit.SECONDS), cause);
                    }
                    inspect.countDown();
                    assertTrue(checked.await(5, TimeUnit.SECONDS), cause);
                    fixture.proxy.close();
                    assertFalse(fixture.proxy.resourcesDrained(), cause);
                    assertEquals(1, release.getCount());
                    fixture.assertNoUpstream();
                } finally {
                    inspect.countDown();
                    release.countDown();
                }
                awaitDrained(fixture.proxy);
                response.handle((value, failure) -> {
                            if (failure == null) {
                                assertNotEquals(200, value.statusCode());
                            }
                            return null;
                        })
                        .get(5, TimeUnit.SECONDS);
                assertEquals(1, fixture.calls.get());
                fixture.assertNoUpstream();
            } finally {
                inspect.countDown();
                release.countDown();
            }
        }
    }

    @Test
    void enteredMediatorSharesTheTransportConcurrencyLimit() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var fixture = new Fixture(true, true, Duration.ofSeconds(5))) {
            fixture.handler.set((id, alias, upstream, advertisement, body, live) -> {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                live.run();
                return new byte[0];
            });
            final var response = fixture.client.sendAsync(
                    fixture.request("POST", POST, new byte[0]).build(), HttpResponse.BodyHandlers.ofByteArray());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(
                        429,
                        fixture.send(fixture.request("GET", ADVERTISEMENT, new byte[0])
                                        .build())
                                .statusCode());
                assertEquals(
                        429,
                        fixture.send(fixture.request("POST", POST, new byte[0]).build())
                                .statusCode());
                assertEquals(1, fixture.calls.get());
            } finally {
                release.countDown();
            }
            assertEquals(200, response.get(5, TimeUnit.SECONDS).statusCode());
            fixture.assertNoUpstream();
        } finally {
            release.countDown();
        }
    }

    private static void hold(final CountDownLatch release, final CountDownLatch interrupted) {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (release.getCount() != 0) {
            try {
                assertTrue(release.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            } catch (final InterruptedException expected) {
                interrupted.countDown();
            }
        }
    }

    private static void awaitDrained(final EmbeddedGitProxy proxy) {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!proxy.resourcesDrained() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertTrue(proxy.resourcesDrained());
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-01T00:00:00Z");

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
            return now;
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final MutableClock clock = new MutableClock();
        private final ServerSocket upstreamSocket = new ServerSocket();
        private final Thread upstreamThread;
        private final AtomicInteger upstreamCalls = new AtomicInteger();
        private final AtomicInteger lookups = new AtomicInteger();
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicBoolean stale = new AtomicBoolean();
        private final AtomicReference<String> password = new AtomicReference<>();
        private final AtomicReference<EmbeddedGitProxy.ReceiveHandler> handler = new AtomicReference<>(
                (id, alias, upstream, advertisement, bytes, live) -> "0000".getBytes(StandardCharsets.US_ASCII));
        private final HttpClient client = HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        private final URI upstream;
        private final EmbeddedGitProxy proxy;
        private final EmbeddedGitProxy.Scope scope;

        private Fixture(final boolean write, final boolean mediated, final Duration timeout) throws Exception {
            this(write, mediated, timeout, 1);
        }

        private Fixture(final boolean write, final boolean mediated, final Duration timeout, final int concurrency)
                throws Exception {
            upstreamSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            upstream = URI.create("https://127.0.0.1:" + upstreamSocket.getLocalPort() + "/approved/repository.git");
            upstreamThread = Thread.ofVirtual().start(() -> {
                while (!upstreamSocket.isClosed()) {
                    try (final var socket = upstreamSocket.accept()) {
                        assertTrue(socket.isConnected());
                        upstreamCalls.incrementAndGet();
                    } catch (final IOException stopped) {
                        if (!upstreamSocket.isClosed()) {
                            throw new IllegalStateException(stopped);
                        }
                    }
                }
            });
            proxy = new EmbeddedGitProxy(
                    new InetSocketAddress("127.0.0.1", 0),
                    new EmbeddedGitProxy.Limits(64, 64, timeout, concurrency),
                    clock,
                    null);
            final EmbeddedGitProxy.AuthorityCheck authorityCheck = id -> {
                assertSame(ID, id);
                if (stale.get()) {
                    throw new IllegalStateException("Stale authority");
                }
            };
            final EmbeddedGitProxy.UpstreamCredentials credentials = (id, alias, uri) -> {
                lookups.incrementAndGet();
                return "Bearer host-only";
            };
            final var aliases = Map.of("repo", new EmbeddedGitProxy.Grant(upstream, write));
            if (mediated) {
                scope = proxy.open(
                        ID,
                        clock.instant().plusSeconds(60),
                        aliases,
                        authorityCheck,
                        credentials,
                        value -> password.set(value),
                        (id, alias, uri, advertisement, bytes, live) -> {
                            calls.incrementAndGet();
                            return handler.get().handle(id, alias, uri, advertisement, bytes, live);
                        });
            } else {
                scope = proxy.open(
                        ID,
                        clock.instant().plusSeconds(60),
                        aliases,
                        authorityCheck,
                        credentials,
                        value -> password.set(value));
            }
        }

        private String authorization() {
            return "Basic "
                    + Base64.getEncoder()
                            .encodeToString(
                                    (scope.username() + ":" + password.get()).getBytes(StandardCharsets.US_ASCII));
        }

        private HttpRequest.Builder request(final String method, final String suffix, final byte[] body) {
            final var request = HttpRequest.newBuilder(URI.create(scope.repository("repo") + suffix))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", authorization());
            if ("POST".equals(method)) {
                request.header("Content-Type", REQUEST_TYPE);
            }
            return request.method(
                    method,
                    body.length == 0
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(body));
        }

        private HttpResponse<byte[]> send(final HttpRequest request) throws Exception {
            return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        }

        private void assertNoUpstream() {
            assertEquals(0, lookups.get(), "Mediator must not fetch transport credentials");
            assertEquals(0, upstreamCalls.get(), "Receive-pack must never open an upstream connection");
        }

        @Override
        public void close() throws IOException {
            final Closeable drain = () -> {
                try {
                    upstreamThread.join(TimeUnit.SECONDS.toMillis(5));
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while joining synthetic upstream", interrupted);
                }
                assertFalse(upstreamThread.isAlive());
                awaitDrained(proxy);
            };
            try (drain;
                    upstreamSocket;
                    client;
                    proxy;
                    scope) {
                // Close in reverse ownership order, then join even if another close fails.
            }
        }
    }
}
