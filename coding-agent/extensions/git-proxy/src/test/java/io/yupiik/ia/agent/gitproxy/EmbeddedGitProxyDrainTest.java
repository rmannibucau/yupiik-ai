/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Actual loopback TLS and independently releasable handler bodies; no remote Git/provider calls. */
class EmbeddedGitProxyDrainTest {
    private static final EmbeddedGitProxy.Authority ID = new EmbeddedGitProxy.Authority("task", "session", "attempt");

    @TempDir
    private static Path directory;

    private static SSLContext tls;

    @BeforeAll
    static void tls() throws Exception {
        // Same private-CA fixture as EmbeddedGitProxyTest (its helpers are private).
        final var file = directory.resolve("upstream.p12");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-alias",
                        "local",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-validity",
                        "2",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=IP:127.0.0.1,DNS:localhost",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        file.toString(),
                        "-storepass",
                        "test-password",
                        "-keypass",
                        "test-password",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
        final var store = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(file)) {
            store.load(input, "test-password".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-password".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
    }

    @Test
    void scopeRevocationJoinsPreActiveAuthenticationWithoutClosingListener() throws Exception {
        assertScopeDrain(false);
    }

    @Test
    void scopeRevocationJoinsActiveResponseWithoutClosingListener() throws Exception {
        assertScopeDrain(true);
    }

    private static void assertScopeDrain(final boolean response) throws Exception {
        try (final var fixture = new Fixture()) {
            assertFalse(fixture.scope.resourcesDrained());
            fixture.holdBody.set(response);
            fixture.holdAdmission.set(!response);
            final var oldRequest = fixture.request();
            final var pending = fixture.client.sendAsync(oldRequest, HttpResponse.BodyHandlers.ofString());
            assertTrue(fixture.bodyEntered.await(5, TimeUnit.SECONDS));
            assertEquals(response ? 1 : 0, fixture.upstreamCalls.get());
            fixture.scope.close();
            fixture.scope.close();
            assertFalse(fixture.scope.resourcesDrained(), "An entered handler is not retired by revocation");
            assertFalse(fixture.proxy.resourcesDrained());
            assertEquals(1, fixture.releaseBody.getCount());
            assertEquals(
                    401,
                    fixture.client
                            .send(oldRequest, HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            fixture.releaseBody.countDown();
            fixture.releaseUpstream.countDown();
            awaitDrained(fixture.scope);
            assertTrue(fixture.bodyReturned.get());
            assertFalse(fixture.proxy.resourcesDrained(), "The logical-task listener must remain live");
            // Either a pre-header rejection or a cancelled response is allowed, but it must settle.
            try {
                pending.get(5, TimeUnit.SECONDS);
            } catch (final ExecutionException cancelled) {
                assertInstanceOf(IOException.class, cancelled.getCause());
            }
            fixture.holdBody.set(false);
            fixture.holdAdmission.set(false);
            final var fresh = fixture.open();
            try {
                assertFalse(fresh.resourcesDrained());
                assertEquals(
                        200,
                        fixture.client
                                .send(fixture.request(fresh), HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                assertEquals(response ? 2 : 1, fixture.upstreamCalls.get());
                assertEquals(
                        401,
                        fixture.client
                                .send(oldRequest, HttpResponse.BodyHandlers.ofString())
                                .statusCode());
            } finally {
                fresh.close();
            }
            awaitDrained(fresh);
            fixture.scope.close();
            assertTrue(fixture.scope.resourcesDrained());
            fixture.proxy.close();
            awaitDrained(fixture.proxy);
        }
    }

    @Test
    void closeRequestCannotProveDrainWhileAnOwnedResponseHandlerIsStillEntered() throws Exception {
        try (final var fixture = new Fixture()) {
            assertFalse(fixture.proxy.resourcesDrained());
            fixture.holdBody.set(true);
            final var request = fixture.client.sendAsync(fixture.request(), HttpResponse.BodyHandlers.ofString());
            assertTrue(fixture.bodyEntered.await(5, TimeUnit.SECONDS));
            assertEquals(1, fixture.upstreamCalls.get());
            assertFalse(fixture.proxy.resourcesDrained());
            fixture.proxy.close();
            fixture.proxy.close();
            assertFalse(fixture.scope.resourcesDrained());
            // shutdownNow interrupts the handler, but the latch deliberately retains its body.
            assertFalse(fixture.proxy.resourcesDrained());
            assertEquals(1, fixture.releaseBody.getCount());
            fixture.assertAdmissionClosed();
            assertThrows(
                    IOException.class,
                    () -> fixture.client.send(fixture.request(), HttpResponse.BodyHandlers.ofString()));
            fixture.releaseBody.countDown();
            fixture.releaseUpstream.countDown();
            awaitDrained(fixture.proxy);
            assertTrue(fixture.scope.resourcesDrained());
            assertTrue(fixture.bodyReturned.get());
            // Shutdown may surface as an HTTP response or as a disconnect. Neither should
            // deliver the upstream byte while the proxy handler is held at the authority check.
            try {
                assertEquals("", request.get(5, TimeUnit.SECONDS).body());
            } catch (final ExecutionException cancelled) {
                assertInstanceOf(IOException.class, cancelled.getCause());
            }
            assertEquals(1, fixture.upstreamCalls.get());
            fixture.proxy.close();
            assertTrue(fixture.proxy.resourcesDrained());
        }
    }

    @Test
    void enteredHandlerBeforeActiveRegistrationAlsoWithholdsProof() throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.holdAdmission.set(true);
            fixture.client.sendAsync(fixture.request(), HttpResponse.BodyHandlers.ofString());
            assertTrue(fixture.bodyEntered.await(5, TimeUnit.SECONDS));
            fixture.proxy.close();
            assertFalse(fixture.proxy.resourcesDrained());
            assertFalse(fixture.scope.resourcesDrained());
            assertEquals(0, fixture.upstreamCalls.get());
            fixture.releaseBody.countDown();
            awaitDrained(fixture.proxy);
            assertTrue(fixture.scope.resourcesDrained());
            assertTrue(fixture.bodyReturned.get());
            assertEquals(0, fixture.upstreamCalls.get());
        }
    }

    @Test
    void expiredScopesDenyNewRequestsAndIdleRepeatedCloseCanReallyDrain() throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.clock.now = fixture.clock.now.plusSeconds(61);
            assertEquals(
                    401,
                    fixture.client
                            .send(fixture.request(), HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    401,
                    fixture.client
                            .send(fixture.request(), HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(0, fixture.upstreamCalls.get());
            awaitDrained(fixture.scope);
            fixture.scope.close();
            assertTrue(fixture.scope.resourcesDrained());
            assertFalse(fixture.proxy.resourcesDrained());
            fixture.proxy.close();
            fixture.proxy.close();
            fixture.assertAdmissionClosed();
            awaitDrained(fixture.proxy);
        }
    }

    private static void awaitDrained(final EmbeddedGitProxy proxy) {
        // Observation only, bounded by the existing five-second transport test deadline; no sleeps.
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!proxy.resourcesDrained() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertTrue(proxy.resourcesDrained(), "Owned resources did not positively terminate");
    }

    private static void awaitDrained(final EmbeddedGitProxy.Scope scope) {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!scope.resourcesDrained() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertTrue(scope.resourcesDrained(), "Scope resources did not positively terminate");
    }

    private static void holdUntilReleased(final CountDownLatch release) {
        boolean interrupted = false;
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (release.getCount() != 0) {
                try {
                    assertTrue(
                            release.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS),
                            "Handler fixture was not released");
                } catch (final InterruptedException cancellationIsNotRetirement) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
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
        private final HttpsServer upstream;
        private final ExecutorService upstreamExecutor = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpClient client = HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        private final AtomicBoolean holdBody = new AtomicBoolean();
        private final AtomicBoolean holdAdmission = new AtomicBoolean();
        private final AtomicBoolean responseStarted = new AtomicBoolean();
        private final AtomicBoolean bodyReturned = new AtomicBoolean();
        private final AtomicInteger upstreamCalls = new AtomicInteger();
        private final CountDownLatch bodyEntered = new CountDownLatch(1);
        private final CountDownLatch releaseBody = new CountDownLatch(1);
        private final CountDownLatch releaseUpstream = new CountDownLatch(1);
        private final EmbeddedGitProxy proxy;
        private final EmbeddedGitProxy.Scope scope;
        private final AtomicReference<String> password = new AtomicReference<>();

        private Fixture() throws Exception {
            upstream = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.setHttpsConfigurator(new HttpsConfigurator(tls));
            upstream.setExecutor(upstreamExecutor);
            upstream.createContext("/", exchange -> {
                try (exchange) {
                    upstreamCalls.incrementAndGet();
                    exchange.getResponseHeaders().set("Content-Type", "application/x-git-upload-pack-advertisement");
                    responseStarted.set(true);
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                    holdUntilReleased(releaseUpstream);
                } catch (final IOException cancelled) {
                    // Expected when the proxy closes its owned upstream response.
                }
            });
            upstream.start();
            proxy = new EmbeddedGitProxy(
                    new InetSocketAddress("127.0.0.1", 0),
                    new EmbeddedGitProxy.Limits(65536, 65536, Duration.ofSeconds(5), 1),
                    clock,
                    tls);
            scope = open();
        }

        private EmbeddedGitProxy.Scope open() {
            return proxy.open(
                    ID,
                    clock.instant().plusSeconds(60),
                    Map.of(
                            "repo",
                            EmbeddedGitProxy.Grant.readOnly(URI.create("https://127.0.0.1:"
                                    + upstream.getAddress().getPort() + "/approved/repository.git"))),
                    id -> {
                        if (holdAdmission.get() || (holdBody.get() && responseStarted.get())) {
                            bodyEntered.countDown();
                            holdUntilReleased(releaseBody);
                            bodyReturned.set(true);
                        }
                    },
                    (id, alias, uri) -> null,
                    value -> password.set(value));
        }

        private HttpRequest request() {
            return request(scope);
        }

        private HttpRequest request(final EmbeddedGitProxy.Scope scope) {
            return HttpRequest.newBuilder(URI.create(scope.repository("repo") + "/info/refs?service=git-upload-pack"))
                    .timeout(Duration.ofSeconds(5))
                    .header(
                            "Authorization",
                            "Basic "
                                    + Base64.getEncoder()
                                            .encodeToString((scope.username() + ":" + password.get())
                                                    .getBytes(StandardCharsets.US_ASCII)))
                    .GET()
                    .build();
        }

        private void assertAdmissionClosed() {
            assertThrows(IllegalStateException.class, this::open);
        }

        @Override
        public void close() {
            releaseBody.countDown();
            releaseUpstream.countDown();
            proxy.close();
            upstream.stop(0);
            upstreamExecutor.close();
            client.close();
        }
    }
}
