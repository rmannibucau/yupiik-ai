/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.web.JreAccessLogger;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieWebSecurityTest {
    @TempDir
    Path home;

    private ArtifactTestSupport support;
    private JsonMapper mapper;

    @BeforeEach
    void setUp() {
        support = new ArtifactTestSupport(home);
        mapper = support.mapper();
    }

    @AfterEach
    void tearDown() {
        support.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realDispatcherRequiresPairingForRpcSseAndManagement(final boolean logging) throws Exception {
        final var dispatched = new AtomicInteger();
        final var port = new AtomicInteger();
        final var credentials = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("rpc", "stream", "manage"));
        try (final var logs = new AccessLogs();
                final var client = HttpClient.newHttpClient()) {
            final var security = new BestieWebSecurity(credentials, List.of(), mapper);
            final var endpoints = new ArrayList<>(security.endpoints());
            endpoints.add(Endpoint.of(request -> true, request -> {
                dispatched.incrementAndGet();
                return completedFuture(Response.of().status(200).body("ok").build());
            }));
            final var dispatcher = new WebEndpointDispatcher(endpoints, "127.0.0.1", Optional.of(security), port::get);
            try (final var server = new JreHttpServer(
                    new JreHttpServerConfiguration("127.0.0.1", 0, true),
                    List.of(
                            logging
                                    ? new JreAccessLogger(List.of(dispatcher), security.includeQueryInAccessLog())
                                    : dispatcher))) {
                server.start();
                port.set(server.port());
                final var base = "http://127.0.0.1:" + server.port();
                final var pairing = credentials.createPairing();
                final var payload = mapper.toString(Map.of("credential", pairing));
                assertEquals(
                        403,
                        post(client, base, "/api/pair", "http://foreign.test", payload, null)
                                .statusCode());
                assertEquals(
                        403,
                        post(client, base, "/api/pair", "null", payload, null).statusCode());
                assertEquals(
                        400,
                        post(client, base, "/api/pair?credential=" + pairing, base, payload, null)
                                .statusCode());
                assertEquals(
                        413,
                        post(client, base, "/api/pair", base, " ".repeat(4097), null)
                                .statusCode());
                final var paired = post(client, base, "/api/pair", base, payload, null);
                assertEquals(200, paired.statusCode(), paired.body());
                assertEquals(
                        "no-store", paired.headers().firstValue("cache-control").orElseThrow());
                final var access = BestieConfigurationDocument.parse(mapper, paired.body())
                        .get("accessCapability")
                        .toString();
                assertEquals(
                        401,
                        post(client, base, "/api/pair", base, payload, null).statusCode());
                assertEquals(
                        401, post(client, base, "/api/rpc", base, "{}", null).statusCode());
                assertEquals(0, dispatched.get());
                assertEquals(
                        200, post(client, base, "/api/rpc", base, "{}", access).statusCode());
                assertEquals(
                        403,
                        post(client, base, "/api/rpc", "http://127.0.0.1:1", "{}", access)
                                .statusCode());
                for (final var path : List.of("/api/sessions/one/events", "/api/manage/tasks")) {
                    assertEquals(
                            401,
                            client.send(
                                            HttpRequest.newBuilder(URI.create(base + path))
                                                    .GET()
                                                    .build(),
                                            HttpResponse.BodyHandlers.ofString())
                                    .statusCode());
                    assertEquals(
                            200,
                            client.send(
                                            HttpRequest.newBuilder(URI.create(base + path))
                                                    .header("authorization", "Bearer " + access)
                                                    .GET()
                                                    .build(),
                                            HttpResponse.BodyHandlers.ofString())
                                    .statusCode());
                }
                assertEquals(
                        400,
                        client.send(
                                        HttpRequest.newBuilder(
                                                        URI.create(base + "/api/manage/tasks?access_token=" + access))
                                                .GET()
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                credentials.close();
                assertEquals(
                        401, post(client, base, "/api/rpc", base, "{}", access).statusCode());
                assertFalse(
                        logs.contains(pairing),
                        "Pairing credentials must not appear in access logs, even on rejected requests");
                assertFalse(logs.contains(access), "Access capabilities must not appear in access logs");
            }
        } finally {
            credentials.close();
        }
    }

    private HttpResponse<String> post(
            final HttpClient client,
            final String base,
            final String path,
            final String origin,
            final String body,
            final String token)
            throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + path))
                .header("content-type", "application/json")
                .header("origin", origin)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final class AccessLogs extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger(JreAccessLogger.class.getName());
        private final List<String> messages = new java.util.concurrent.CopyOnWriteArrayList<>();

        private AccessLogs() {
            logger.addHandler(this);
        }

        private boolean contains(final String value) {
            return messages.stream().anyMatch(message -> message.contains(value));
        }

        @Override
        public void publish(final LogRecord record) {
            messages.add(record.getMessage());
        }

        @Override
        public void flush() {}

        @Override
        public void close() {
            logger.removeHandler(this);
        }
    }
}
