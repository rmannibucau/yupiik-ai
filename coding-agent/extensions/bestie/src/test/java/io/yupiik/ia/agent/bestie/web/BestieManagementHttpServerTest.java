/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport.statefulJwt;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieManagementHttpServerTest {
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

    @Test
    void authenticatesAgainstCallerAuthorityWithoutInstallingCodingEndpoints() throws Exception {
        final var reads = new AtomicInteger();
        final var mutations = new AtomicInteger();
        final var owner = new BestieManagement.Owner("controller-owner");
        final var management = new BestieManagement(Map.of("tasks", new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner selected, final String target) {
                assertSame(owner, selected);
                reads.incrementAndGet();
                return completedFuture(new BestieManagement.View(
                        "tasks", "controller-revision", "ready", "Read only", List.of(), List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner selected, final BestieManagement.Command command) {
                assertSame(owner, selected);
                mutations.incrementAndGet();
                throw new SecurityException("Controller is read only");
            }
        }));
        // Even a caller capability permitting ordinary RPC/streams must not create those endpoints.
        try (final var capabilities = new BestieAccessCapabilities(
                        Clock.systemUTC(), Set.of("manage", "rpc", "stream"), statefulJwt());
                final var server = new BestieManagementHttpServer(
                        "127.0.0.1", 0, management, owner, capabilities, resources(), mapper);
                final var client = HttpClient.newHttpClient()) {
            assertEquals(0, reads.get());
            server.start();
            assertEquals(0, reads.get(), "Starting the listener must not inspect or activate controller ports");
            assertEquals(0, mutations.get());
            final var base = "http://127.0.0.1:" + server.port();
            final var shell = send(client, base, "/", null, null, null);
            assertEquals(200, shell.statusCode());
            assertTrue(shell.body().contains("Bestie test shell"));
            assertTrue(shell.headers().firstValue("content-security-policy").isPresent());
            assertEquals(
                    401,
                    send(client, base, "/api/bestie/tasks", null, null, base).statusCode());
            assertEquals(
                    401,
                    send(client, base, "/api/bestie/tasks", "invalid", null, base)
                            .statusCode());

            final var pairing = capabilities.createPairing();
            final var paired =
                    send(client, base, "/api/pair", null, mapper.toString(Map.of("credential", pairing)), base);
            assertEquals(200, paired.statusCode(), paired.body());
            final var token = (String) parse(mapper, paired.body()).get("accessCapability");
            assertTrue(capabilities.permits("Bearer " + token, "manage"));
            assertEquals(
                    401,
                    send(client, base, "/api/pair", null, mapper.toString(Map.of("credential", pairing)), base)
                            .statusCode());
            assertEquals(
                    400,
                    send(client, base, "/api/bestie/tasks?access_token=" + token, token, null, base)
                            .statusCode());
            final var view = send(client, base, "/api/bestie/tasks", token, null, base);
            assertEquals(200, view.statusCode());
            assertEquals("controller-revision", parse(mapper, view.body()).get("revision"));
            assertEquals(
                    200,
                    send(client, base, "/api/bestie/tasks", token, null, null).statusCode());
            assertEquals(2, reads.get(), "Missing Origin is supported for authenticated non-browser clients");
            assertEquals(
                    200,
                    send(client, base, "/api/bestie/activity", token, null, base)
                            .statusCode());
            assertEquals(
                    "unavailable",
                    parse(
                                    mapper,
                                    send(client, base, "/api/bestie/activity", token, null, base)
                                            .body())
                            .get("status"));

            final var command = mapper.toString(Map.of(
                    "target",
                    "task",
                    "expectedRevision",
                    "r1",
                    "targetRevision",
                    "t1",
                    "requestId",
                    "forged-run",
                    "consent",
                    true,
                    "input",
                    Map.of()));
            assertEquals(
                    403,
                    send(client, base, "/api/bestie/tasks/actions/RUN", token, command, base)
                            .statusCode());
            assertEquals(1, mutations.get(), "Controller, not navigation or HTTP, remains the mutation authority");
            assertEquals(
                    404,
                    send(
                                    client,
                                    base,
                                    "/api/rpc",
                                    token,
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"sessions.create\"}",
                                    base)
                            .statusCode());
            for (final var path : List.of("/api/sessions/session/events", "/api/sessions", "/api/unknown")) {
                assertEquals(404, send(client, base, path, token, null, base).statusCode(), path);
            }
            assertEquals(2, reads.get());
            assertEquals(1, mutations.get());

            // Local revocation and HTTP logout both use exactly the controller's store.
            capabilities.revoke("Bearer " + token);
            assertEquals(
                    401,
                    send(client, base, "/api/bestie/tasks", token, null, base).statusCode());
            final var next = capabilities.pair(capabilities.createPairing());
            assertEquals(
                    200,
                    send(client, base, "/api/bestie/logout", next, "{}", base).statusCode());
            assertFalse(capabilities.permits("Bearer " + next, "manage"));
        }
    }

    @Test
    void servesBestieShellOnDirectNavigationWithoutMaskingNotFound() throws Exception {
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"));
                final var server = server(0, capabilities, mapper);
                final var client = HttpClient.newHttpClient()) {
            server.start();
            final var base = "http://127.0.0.1:" + server.port();
            final var shell = send(client, base, "/", null, null, null);
            assertEquals(200, shell.statusCode());
            assertTrue(shell.body().contains("Bestie test shell"));

            for (final var path : List.of(
                    "/chat",
                    "/manage/configuration",
                    "/manage/tasks",
                    "/manage/tasks/build",
                    "/manage/runs/run-1",
                    "/manage/agents/helper",
                    "/manage/projects/demo",
                    "/manage/execution-policies/read-only",
                    "/manage/secrets/nested")) {
                final var direct = send(client, base, path, null, null, null);
                final var head = client.send(
                        HttpRequest.newBuilder(URI.create(base + path))
                                .timeout(Duration.ofSeconds(5))
                                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, direct.statusCode(), path);
                assertEquals(shell.body(), direct.body(), path);
                assertEquals(200, head.statusCode(), path);
                assertEquals("", head.body(), path);
                for (final var header : List.of(
                        "content-type",
                        "cache-control",
                        "content-security-policy",
                        "x-content-type-options",
                        "referrer-policy")) {
                    final var expected = shell.headers().firstValue(header).orElseThrow();
                    assertEquals(expected, direct.headers().firstValue(header).orElseThrow(), path + " " + header);
                    assertEquals(expected, head.headers().firstValue(header).orElseThrow(), path + " " + header);
                }
            }

            final var token = capabilities.pair(capabilities.createPairing());
            for (final var path : List.of("/static/js/missing.js", "/manage/unknown", "/api/unknown")) {
                final var missing = send(client, base, path, token, null, base);
                assertEquals(404, missing.statusCode(), path);
                assertNotEquals(shell.body(), missing.body(), path);
            }
            assertEquals(405, send(client, base, "/chat", null, "{}", base).statusCode());
        }
    }

    @Test
    void exactHostAndOriginGuardCoversPairingAssetsManagementAndUnmatchedPaths() throws Exception {
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"));
                final var server = server(0, capabilities, mapper);
                final var client = HttpClient.newHttpClient()) {
            server.start();
            final var port = server.port();
            final var base = "http://127.0.0.1:" + port;
            final var token = capabilities.pair(capabilities.createPairing());
            final var pairing = capabilities.createPairing();
            for (final var path : List.of(
                    "/",
                    "/chat",
                    "/manage/configuration",
                    "/api/pair",
                    "/api/bestie/tasks",
                    "/api/unknown",
                    "/missing")) {
                final var body = path.equals("/api/pair") ? mapper.toString(Map.of("credential", pairing)) : null;
                for (final var origin : List.of(
                        "http://evil.test",
                        "null",
                        "http://localhost:" + port,
                        "https://127.0.0.1:" + port,
                        "http://127.0.0.1:" + (port == 65535 ? port - 1 : port + 1),
                        base + "/",
                        base + "?x=1")) {
                    assertEquals(
                            403, send(client, base, path, token, body, origin).statusCode(), path + " " + origin);
                }
                for (final var host : List.of(
                        "evil.test:" + port,
                        "localhost:" + port,
                        "127.0.0.1",
                        "127.0.0.1:" + (port == 65535 ? port - 1 : port + 1))) {
                    assertEquals(403, rawStatus(port, path, host, token, body), path + " Host: " + host);
                }
            }
            assertEquals(
                    200,
                    send(client, base, "/api/pair", null, mapper.toString(Map.of("credential", pairing)), base)
                            .statusCode(),
                    "Rejected requests must not consume a pairing credential");
        }
    }

    @Test
    void capabilityCeilingIsNotBroadenedByComposition() throws Exception {
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("rpc", "stream"));
                final var server = server(0, capabilities, mapper);
                final var client = HttpClient.newHttpClient()) {
            server.start();
            final var base = "http://127.0.0.1:" + server.port();
            final var paired = send(
                    client,
                    base,
                    "/api/pair",
                    null,
                    mapper.toString(Map.of("credential", capabilities.createPairing())),
                    base);
            assertEquals(200, paired.statusCode());
            final var token = (String) parse(mapper, paired.body()).get("accessCapability");
            assertEquals(
                    401,
                    send(client, base, "/api/bestie/tasks", token, null, base).statusCode());
            assertEquals(404, send(client, base, "/api/rpc", token, "{}", base).statusCode());
        }
    }

    @Test
    @SuppressWarnings("try") // Explicit close calls are the lifecycle behavior under test.
    void explicitLifecycleDoesNotBindDuringConstructionAndLeavesCallerCapabilitiesOpen() throws Exception {
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"))) {
            try (final var occupied = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"));
                    final var unstarted = server(occupied.getLocalPort(), capabilities, mapper)) {
                assertThrows(IllegalStateException.class, unstarted::port);
                unstarted.close();
                unstarted.close();
                assertThrows(IllegalStateException.class, unstarted::start);
            }
            final var token = capabilities.pair(capabilities.createPairing());
            for (int attempt = 1; ; attempt++) {
                try (final var running = server(0, capabilities, mapper);
                        final var rebound = new ServerSocket()) {
                    rebound.setReuseAddress(true);
                    running.start();
                    final var address = new InetSocketAddress("127.0.0.1", running.port());
                    running.start();
                    assertEquals(address.getPort(), running.port());
                    running.close();
                    try {
                        rebound.bind(address);
                    } catch (final BindException collision) {
                        // Another listener can claim the released port. Repeat with a fresh ephemeral port.
                        if (attempt >= 3) {
                            throw collision;
                        }
                        continue;
                    }
                    running.close();
                    assertThrows(IllegalStateException.class, running::start);
                    assertThrows(IllegalStateException.class, running::port);
                    break;
                }
            }
            assertTrue(capabilities.permits("Bearer " + token, "manage"));
            assertNotNull(capabilities.createPairing());
        }
    }

    @Test
    @SuppressWarnings("try") // A failed listener must also tolerate explicit idempotent shutdown.
    void rejectsUnsafeBindingsAndFailedStartCannotRestart() throws Exception {
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"))) {
            for (final var host : List.of("0.0.0.0", "::", "localhost", "example.test", "127.0.0.2", "")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new BestieManagementHttpServer(
                                host,
                                0,
                                new BestieManagement(Map.of()),
                                new BestieManagement.Owner("owner"),
                                capabilities,
                                resources(),
                                mapper));
            }
            for (final var port : List.of(-1, 65536)) {
                assertThrows(IllegalArgumentException.class, () -> server(port, capabilities, mapper));
            }
            try (final var occupied = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"));
                    final var failed = server(occupied.getLocalPort(), capabilities, mapper)) {
                assertThrows(IllegalStateException.class, failed::start);
                assertThrows(IllegalStateException.class, failed::port);
                assertThrows(IllegalStateException.class, failed::start);
                failed.close();
            }
            assertNotNull(capabilities.createPairing());
        }
    }

    private BestieManagementHttpServer server(
            final int port, final BestieAccessCapabilities capabilities, final JsonMapper mapper) {
        return new BestieManagementHttpServer(
                "127.0.0.1",
                port,
                new BestieManagement(Map.of()),
                new BestieManagement.Owner("owner"),
                capabilities,
                resources(),
                mapper);
    }

    private BestieUiResources resources() {
        // In-memory trusted build output: no frontend build or resource changes are needed by this
        // transport test.
        return new BestieUiResources(new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(final String name) {
                return switch (name) {
                    case "META-INF/bestie/ui/index.html", "META-INF/bestie/ui/viewer.html" ->
                        new ByteArrayInputStream(
                                "<!doctype html><title>Bestie test shell</title>".getBytes(StandardCharsets.UTF_8));
                    default -> null;
                };
            }
        });
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final String base,
            final String path,
            final String token,
            final String body,
            final String origin)
            throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5));
        if (token != null) {
            request.header("authorization", "Bearer " + token);
        }
        if (origin != null) {
            request.header("origin", origin);
        }
        if (body != null) {
            request.header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int rawStatus(final int port, final String path, final String host, final String token, final String body)
            throws Exception {
        // A raw socket avoids changing JVM-wide HttpClient restricted-header settings to forge Host.
        try (final var socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(5000);
            final var payload = body == null ? "" : body;
            final var request = (body == null ? "GET " : "POST ") + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nAuthorization: Bearer " + token + "\r\nConnection: close\r\n"
                    + (body == null
                            ? ""
                            : "Content-Type: application/json\r\nContent-Length: "
                                    + payload.getBytes(StandardCharsets.UTF_8).length + "\r\n")
                    + "\r\n" + payload;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            final var response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return Integer.parseInt(response.split(" ", 3)[1]);
        }
    }
}
