/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ai.mcp.client;

import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.empty;
import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.event;
import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.json;
import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.request;
import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.result;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import io.yupiik.ai.mcp.test.TestJsonMapper;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.mcp.model.ReadResourceResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class StatelessHttpMcpClientTest {
    private static final String VERSION = "2026-07-28";

    @Test
    void discoversThenListsAndCallsWithoutOpeningASession(final JsonMapper mapper) throws Exception {
        final var calls = new CopyOnWriteArrayList<String>();
        final var descriptor = Map.of("name", "hello", "inputSchema", Map.of("type", "object"));
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            calls.add(exchange.getRequestMethod());
            final var message = request(mapper, exchange);
            final var method = (String) message.get("method");
            calls.add(method);
            statelessHeaders(exchange, method);
            assertEquals("custom", exchange.getRequestHeaders().getFirst("X-Test"));
            final var params = (Map<?, ?>) message.get("params");
            final var meta = (Map<?, ?>) params.get("_meta");
            assertEquals(VERSION, meta.get("io.modelcontextprotocol/protocolVersion"));
            assertEquals(Map.of("name", "yca", "version", "1.0.0"), meta.get("io.modelcontextprotocol/clientInfo"));
            assertEquals(Map.of(), meta.get("io.modelcontextprotocol/clientCapabilities"));
            final var id = message.get("id");
            switch (method) {
                case "server/discover" -> {
                    assertNull(exchange.getRequestHeaders().getFirst("Mcp-Name"));
                    // Even an unexpected session header must never establish a session.
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "ignore-me");
                    discover(mapper, exchange, id);
                }
                case "tools/list" -> {
                    assertNull(exchange.getRequestHeaders().getFirst("Mcp-Name"));
                    if (params.get("cursor") == null) {
                        result(
                                mapper,
                                exchange,
                                id,
                                Map.of("resultType", "complete", "tools", List.of(descriptor), "nextCursor", "page-2"));
                    } else {
                        assertEquals("page-2", params.get("cursor"));
                        result(mapper, exchange, id, Map.of("resultType", "complete", "tools", List.of()));
                    }
                }
                case "tools/call" -> {
                    assertEquals("hello", exchange.getRequestHeaders().getFirst("Mcp-Name"));
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    event(exchange, "message", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}");
                    event(
                            exchange,
                            "message",
                            mapper.toString(Map.of(
                                    "jsonrpc",
                                    "2.0",
                                    "id",
                                    id,
                                    "result",
                                    Map.of(
                                            "resultType",
                                            "complete",
                                            "content",
                                            List.of(Map.of("type", "text", "text", "hi"))))));
                    exchange.close();
                }
                case "resources/read" -> {
                    assertEquals("example://file", exchange.getRequestHeaders().getFirst("Mcp-Name"));
                    assertEquals("keep", meta.get("extension"));
                    result(
                            mapper,
                            exchange,
                            id,
                            Map.of(
                                    "resultType",
                                    "complete",
                                    "contents",
                                    List.of(Map.of("uri", "example://file", "text", "body"))));
                }
                default -> empty(exchange, 500);
            }
        })) {
            try (final var client = new HttpMcpClient(
                    "test",
                    server.url("/mcp"),
                    "secret",
                    List.of(
                            "Mcp-Session-Id=configured",
                            "Mcp-Name=configured",
                            "Mcp-Method=configured",
                            "Mcp-Protocol-Version=configured",
                            "X-Test=custom"),
                    5,
                    mapper,
                    server.http)) {
                client.initialize();
                assertEquals(
                        List.of("hello"),
                        client.listTools().stream().map(McpServerTool::name).toList());
                assertEquals("hi", client.callTool("hello", Map.of()));
                final var meta = Map.of("io.modelcontextprotocol/protocolVersion", "old", "extension", "keep");
                final var read = client.call(
                        "resources/read", Map.of("uri", "example://file", "_meta", meta), ReadResourceResponse.class);
                assertEquals("body", read.contents().getFirst().text());
                assertEquals("old", meta.get("io.modelcontextprotocol/protocolVersion"));
            }
            assertEquals(
                    List.of(
                            "POST",
                            "server/discover",
                            "POST",
                            "tools/list",
                            "POST",
                            "tools/list",
                            "POST",
                            "tools/call",
                            "POST",
                            "resources/read"),
                    calls);
        }
    }

    @Test
    void oauthRefreshesDiscoveryButNeverReplaysMutation(final JsonMapper mapper) throws Exception {
        final var requests = new CopyOnWriteArrayList<String>();
        final var refreshes = new AtomicInteger();
        final var issuer = new AtomicReference<String>();
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            if ("/.well-known/oauth-protected-resource/mcp"
                    .equals(exchange.getRequestURI().getPath())) {
                json(
                        exchange,
                        mapper.toString(Map.of(
                                "resource", issuer.get() + "/mcp", "authorization_servers", List.of(issuer.get()))));
                return;
            }
            if ("/token".equals(exchange.getRequestURI().getPath())) {
                exchange.getRequestBody().readAllBytes();
                json(
                        exchange,
                        "{\"access_token\":\"token-" + refreshes.incrementAndGet()
                                + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
                return;
            }
            final var message = request(mapper, exchange);
            final var method = (String) message.get("method");
            final var authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization == null) {
                empty(exchange, 401);
                return;
            }
            statelessHeaders(exchange, method);
            requests.add(method + " " + authorization);
            switch (method) {
                case "server/discover" -> {
                    if ("Bearer token-0".equals(authorization)) {
                        empty(exchange, 401);
                    } else {
                        discover(mapper, exchange, message.get("id"));
                    }
                }
                case "tools/call" -> empty(exchange, 401);
                case "tools/list" ->
                    result(mapper, exchange, message.get("id"), Map.of("resultType", "complete", "tools", List.of()));
                default -> empty(exchange, 500);
            }
        })) {
            final var origin = server.url("").replace("localhost", "127.0.0.1");
            issuer.set(origin);
            final var endpoint = URI.create(origin + "/mcp");
            final var credentials = new AtomicReference<>(new McpOAuth.Credentials(
                    origin, endpoint.toString(), origin + "/token", "client", "token-0", "refresh", Long.MAX_VALUE));
            final var oauth = new McpOAuth(
                    endpoint,
                    mapper,
                    "client",
                    List.of(),
                    new McpOAuth.Store() {
                        @Override
                        public McpOAuth.Credentials load() {
                            return credentials.get();
                        }

                        @Override
                        public void save(final McpOAuth.Credentials value) {
                            credentials.set(value);
                        }
                    },
                    Duration.ofSeconds(5),
                    8192,
                    new McpOAuth.Configuration().setAllowLoopbackAuthorization(true));
            try (final var client =
                    new HttpMcpClient("test", endpoint.toString(), null, List.of(), 5, mapper, server.http, oauth)) {
                client.initialize();
                assertEquals(1, refreshes.get());
                assertEquals(
                        401,
                        assertThrows(McpHttpException.class, () -> client.callTool("mutate", Map.of()))
                                .statusCode());
                assertEquals(1, refreshes.get());
                assertEquals(List.of(), client.listTools());
                assertEquals(2, refreshes.get());
            }
            assertEquals(
                    List.of(
                            "server/discover Bearer token-0",
                            "server/discover Bearer token-1",
                            "tools/call Bearer token-1",
                            "tools/list Bearer token-2"),
                    requests);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429, 500})
    void discoveryFailureDoesNotDowngrade(final int status, final JsonMapper mapper) throws Exception {
        final var methods = new CopyOnWriteArrayList<>();
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            methods.add(request(mapper, exchange).get("method"));
            empty(exchange, status);
        })) {
            assertEquals(
                    status,
                    assertThrows(McpHttpException.class, server.http()::initialize)
                            .statusCode());
            assertEquals(List.of("server/discover"), methods);
        }
    }

    @Test
    void unsupportedDiscoveryRpcFallsBackToLegacy(final JsonMapper mapper) throws Exception {
        final var methods = new CopyOnWriteArrayList<>();
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            final var message = request(mapper, exchange);
            methods.add(message.get("method"));
            switch ((String) message.get("method")) {
                case "server/discover" ->
                    json(
                            exchange,
                            mapper.toString(Map.of(
                                    "jsonrpc",
                                    "2.0",
                                    "id",
                                    message.get("id"),
                                    "error",
                                    Map.of("code", -32601, "message", "Method not found"))));
                case "initialize" -> {
                    assertNull(exchange.getRequestHeaders().getFirst("Mcp-Method"));
                    assertNull(exchange.getRequestHeaders().getFirst("Mcp-Protocol-Version"));
                    result(mapper, exchange, message.get("id"), Map.of("protocolVersion", "2025-06-18"));
                }
                default -> empty(exchange, 202);
            }
        })) {
            server.http().initialize();
            assertEquals(List.of("server/discover", "initialize", "notifications/initialized"), methods);
        }
    }

    @Test
    void missingStatelessToolAndInputRequiredAreNotRetried(final JsonMapper mapper) throws Exception {
        final var methods = new CopyOnWriteArrayList<>();
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            final var message = request(mapper, exchange);
            methods.add(message.get("method"));
            switch ((String) message.get("method")) {
                case "server/discover" -> discover(mapper, exchange, message.get("id"));
                case "tools/list" -> empty(exchange, 404);
                case "tools/call" ->
                    result(
                            mapper,
                            exchange,
                            message.get("id"),
                            Map.of("resultType", "input_required", "requestState", "never-replay"));
                default -> empty(exchange, 500);
            }
        })) {
            final var client = server.http();
            client.initialize();
            assertEquals(
                    404, assertThrows(McpHttpException.class, client::listTools).statusCode());
            assertTrue(assertThrows(IOException.class, () -> client.callTool("mutate", Map.of()))
                    .getMessage()
                    .contains("requires input"));
            assertEquals(List.of("server/discover", "tools/list", "tools/call"), methods);
        }
    }

    private static void discover(final JsonMapper mapper, final HttpExchange exchange, final Object id)
            throws IOException {
        result(
                mapper,
                exchange,
                id,
                Map.of(
                        "supportedVersions",
                        List.of(VERSION),
                        "resultType",
                        "complete",
                        "capabilities",
                        Map.of(),
                        "serverInfo",
                        Map.of("name", "fixture", "version", "1")));
    }

    private static void statelessHeaders(final HttpExchange exchange, final String method) {
        assertEquals(VERSION, exchange.getRequestHeaders().getFirst("Mcp-Protocol-Version"));
        assertEquals(List.of(method), exchange.getRequestHeaders().get("Mcp-Method"));
        assertNull(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
    }
}
