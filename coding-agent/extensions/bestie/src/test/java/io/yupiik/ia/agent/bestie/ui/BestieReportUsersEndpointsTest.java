/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieWebSecurity;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportUsersEndpointsTest {
    @Test
    void reportAccountsRequireTemporaryManagementAuthAndExactOrigin(@TempDir final Path home) throws Exception {
        final var calls = new AtomicInteger();
        final var owner = new BestieManagement.Owner("owner");
        final var users = new BestieManagement.Port() {
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner caller, final String target) {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(new BestieManagement.View(
                        "report-users",
                        "accounts",
                        "available",
                        "",
                        List.of(new BestieManagement.Row(
                                "reader", "account", "reader", Map.of(), List.of(BestieManagement.Action.DELETE))),
                        List.of(BestieManagement.Action.SAVE)));
            }

            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner caller, final BestieManagement.Command command) {
                calls.incrementAndGet();
                return CompletableFuture.failedFuture(new IllegalArgumentException("SECRET-MUST-NOT-ECHO"));
            }
        };
        try (final var support = new UiTestSupport(home);
                final var capabilities =
                        new BestieAccessCapabilities(support.clock(), Set.of("manage"), statefulJwt());
                final var client = HttpClient.newHttpClient()) {
            final var adapter = new BestieManagementEndpoints(
                    new BestieManagement(Map.of("report-users", users)), capabilities, owner, support.mapper());
            final var security = new BestieWebSecurity(capabilities, adapter.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var server =
                    new JreHttpServer(new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                server.start();
                port.set(server.port());
                final var origin = "http://127.0.0.1:" + server.port();
                final var token =
                        capabilities.exchange(capabilities.createPairing()).accessCapability();
                assertEquals(401, send(client, origin, null, null, origin).statusCode());
                assertEquals(
                        401,
                        send(client, origin, "Basic cmVhZGVyOnBhc3N3b3Jk", null, origin)
                                .statusCode());
                assertEquals(
                        403,
                        send(client, origin, "Bearer " + token, null, "http://foreign.test")
                                .statusCode());
                assertEquals(0, calls.get());
                final var list = send(client, origin, "Bearer " + token, null, origin);
                assertEquals(200, list.statusCode());
                assertTrue(list.body().contains("reader"));
                assertEquals(
                        "private, no-store",
                        list.headers().firstValue("cache-control").orElseThrow());
                final var failure = send(client, origin, "Bearer " + token, """
                        {"target":"reader","expectedRevision":"accounts","targetRevision":"account",
                        "requestId":"create","consent":true,"input":{"password":"SECRET-MUST-NOT-ECHO"}}
                        """, origin);
                assertEquals(400, failure.statusCode());
                assertFalse(failure.body().contains("SECRET-MUST-NOT-ECHO"));
                capabilities.revoke("Bearer " + token);
                assertEquals(
                        401,
                        send(client, origin, "Bearer " + token, null, origin).statusCode());
            }
        }
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final String origin,
            final String authorization,
            final String body,
            final String requestOrigin)
            throws Exception {
        final var request = HttpRequest.newBuilder(
                        URI.create(origin + "/api/bestie/report-users" + (body == null ? "" : "/actions/SAVE")))
                .header("origin", requestOrigin);
        if (authorization != null) {
            request.header("authorization", authorization);
        }
        if (body != null) {
            request.header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
