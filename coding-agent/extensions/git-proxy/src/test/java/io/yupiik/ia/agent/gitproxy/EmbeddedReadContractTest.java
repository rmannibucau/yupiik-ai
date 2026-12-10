/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Synthetic host adapters mounted on existing listeners, without Git processes or provider calls. */
class EmbeddedReadContractTest {
    @Test
    void independentEmbeddedHostsKeepCapabilitiesAndExactAliasesIsolated() throws Exception {
        try (final var first = new Host("first");
                final var second = new Host("second");
                final var client =
                        HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            assertEquals(401, send(client, first, "first", null, false).statusCode());
            assertEquals(
                    401,
                    send(client, first, "first", second.authorization(), false).statusCode());
            assertEquals(
                    401,
                    send(client, second, "second", first.authorization(), false).statusCode());
            assertEquals(0, first.dispatched.get());
            assertEquals(
                    200,
                    send(client, first, "first", first.authorization(), false).statusCode());
            assertEquals(
                    404,
                    send(client, first, "second", first.authorization(), false).statusCode());
            assertEquals(
                    400,
                    send(client, first, "first", first.authorization(), true).statusCode());
            assertEquals(1, first.dispatched.get());
            final var response = send(client, second, "second", second.authorization(), false);
            assertEquals(200, response.statusCode());
            assertEquals(
                    "no-store", response.headers().firstValue("cache-control").orElseThrow());
            assertFalse(response.body().contains(first.password));
            assertFalse(response.body().contains(second.password));
            assertFalse(response.headers().map().containsKey("authorization"));
            first.allowed.set(false);
            assertEquals(
                    401,
                    send(client, first, "first", first.authorization(), false).statusCode());
            first.allowed.set(true);
            assertEquals(
                    401,
                    send(client, first, "first", first.authorization(), false).statusCode());
            assertEquals(1, first.dispatched.get());
            assertEquals(
                    200,
                    send(client, second, "second", second.authorization(), false)
                            .statusCode());
        }
    }

    @Test
    void closeFencesOldInvocationAndContinuationCannotReuseItsPassword() throws Exception {
        try (final var old = new Host("repo");
                final var continuation = new Host("repo");
                final var client =
                        HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            old.credentials.close();
            assertEquals(
                    401, send(client, old, "repo", old.authorization(), false).statusCode());
            assertEquals(
                    401,
                    send(client, continuation, "repo", old.authorization(), false)
                            .statusCode());
            assertEquals(
                    200,
                    send(client, continuation, "repo", continuation.authorization(), false)
                            .statusCode());
            assertEquals(0, old.dispatched.get());
        }
    }

    private static HttpResponse<String> send(
            final HttpClient client,
            final Host host,
            final String alias,
            final String authorization,
            final boolean browser)
            throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + host.server.getAddress().getPort() + "/git/" + alias
                                + ".git/info/refs?service=git-upload-pack"))
                .timeout(Duration.ofSeconds(5))
                .GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (browser) {
            request.header("Origin", "https://browser.invalid");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The consumer owns routing, current authority, exact alias lookup and all listener resources. */
    private static final class Host implements AutoCloseable {
        private final AtomicBoolean allowed = new AtomicBoolean(true);
        private final AtomicInteger dispatched = new AtomicInteger();
        private final InvocationCredentials credentials;
        private final HttpServer server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final Map<String, String> snapshots;
        private String password;

        private Host(final String alias) throws IOException {
            snapshots = Map.of(alias, "synthetic pinned snapshot");
            credentials = new InvocationCredentials(
                    "invocation",
                    () -> {
                        if (!allowed.get()) {
                            throw new IllegalStateException("Host authority revoked");
                        }
                    },
                    value -> password = value);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/git/", this::handle);
            server.start();
        }

        private void handle(final HttpExchange exchange) throws IOException {
            try (exchange) {
                int status = 200;
                String response = "Rejected";
                if (!credentials.authenticate(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    status = 401;
                } else if (exchange.getRequestHeaders().containsKey("Origin")) {
                    status = 400;
                } else {
                    try {
                        final var request = ReadOnlyGitRequest.parse(
                                exchange.getRequestURI().getRawPath().substring("/git/".length()),
                                exchange.getRequestMethod(),
                                exchange.getRequestURI().getRawQuery(),
                                exchange.getRequestHeaders().getFirst("Content-Type"),
                                exchange.getRequestHeaders().getFirst("Git-Protocol"));
                        if (!snapshots.containsKey(request.alias())) {
                            status = 404;
                        } else {
                            credentials.check();
                            request.body(
                                    exchange.getRequestBody(),
                                    exchange.getRequestHeaders().getFirst("Content-Length"),
                                    exchange.getRequestHeaders().getFirst("Content-Encoding"));
                            dispatched.incrementAndGet();
                            response = snapshots.get(request.alias());
                        }
                    } catch (final ReadOnlyGitRequest.Rejected rejected) {
                        status = rejected.status();
                    }
                }
                final var bytes = response.getBytes(StandardCharsets.US_ASCII);
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        private String authorization() {
            return "Basic "
                    + Base64.getEncoder()
                            .encodeToString(("invocation:" + password).getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public void close() {
            credentials.close();
            server.stop(0);
            executor.close();
            password = null;
        }
    }
}
