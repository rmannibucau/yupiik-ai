/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ai.mcp.client;

import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.empty;
import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.json;
import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.request;
import static io.yupiik.ai.mcp.client.RemoteMcpTestServer.result;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.ai.mcp.test.TestJsonMapper;
import io.yupiik.fusion.json.JsonMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class McpOAuthTest {
    @Test
    void selectsRegistrationInPriorityOrderAndPinsRegisteredClients(final JsonMapper mapper) throws Exception {
        final var issuer = new AtomicReference<String>();
        final var cimd = new AtomicBoolean(true);
        final var advertiseIssuer = new AtomicBoolean(true);
        final var registrations = new AtomicInteger();
        final var document = URI.create("https://clients.example.com/yca.json");
        final var callback = URI.create("http://localhost:53682/callback");
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            final var root = issuer.get();
            switch (exchange.getRequestURI().getPath()) {
                case "/mcp" -> empty(exchange, 401);
                case "/.well-known/oauth-protected-resource/mcp" ->
                    json(
                            exchange,
                            mapper.toString(Map.of(
                                    "resource",
                                    root + "/mcp",
                                    "authorization_servers",
                                    advertiseIssuer.get()
                                            ? List.of(root + "/other", root)
                                            : List.of(root + "/other"))));
                case "/.well-known/oauth-authorization-server", "/.well-known/oauth-authorization-server/other" ->
                    json(
                            exchange,
                            mapper.toString(Map.of(
                                    "issuer",
                                    exchange.getRequestURI().getPath().endsWith("/other") ? root + "/other" : root,
                                    "authorization_endpoint",
                                    root + "/authorize",
                                    "token_endpoint",
                                    root + "/token",
                                    "registration_endpoint",
                                    root + "/register",
                                    "client_id_metadata_document_supported",
                                    cimd.get(),
                                    "code_challenge_methods_supported",
                                    List.of("S256"))));
                case "/register" -> {
                    registrations.incrementAndGet();
                    json(exchange, "{\"client_id\":\"dynamic\"}");
                }
                default -> empty(exchange, 404);
            }
        })) {
            issuer.set(server.url("").replace("localhost", "127.0.0.1"));
            final var endpoint = URI.create(issuer.get() + "/mcp");
            final var options = new McpOAuth.Configuration()
                    .setAllowLoopbackAuthorization(true)
                    .setClientMetadataDocument(document);
            final var portable =
                    new McpOAuth(endpoint, mapper, null, List.of(), new Store(), Duration.ofSeconds(5), 8192, options);
            assertSelectedClient(portable, callback, document.toString());
            assertEquals(0, registrations.get());
            final var registered = new McpOAuth(
                    endpoint,
                    mapper,
                    "registered",
                    List.of(),
                    new Store(),
                    Duration.ofSeconds(5),
                    8192,
                    options.setClientIssuer(URI.create(issuer.get())));
            assertSelectedClient(registered, callback, "registered");
            assertEquals(0, registrations.get());
            advertiseIssuer.set(false);
            assertTrue(assertThrows(
                            IOException.class,
                            () -> registered.login(
                                    callback,
                                    (authorization, state) -> fail("must reject an issuer change before consent")))
                    .getMessage()
                    .contains("issuer"));
            cimd.set(false);
            assertSelectedClient(portable, callback, "dynamic");
            assertEquals(1, registrations.get());
        }
    }

    private static void assertSelectedClient(final McpOAuth oauth, final URI callback, final String clientId) {
        assertTrue(assertThrows(
                        IOException.class,
                        () -> oauth.login(callback, (authorization, state) -> {
                            assertEquals(
                                    clientId, form(authorization.getRawQuery()).get("client_id"));
                            return new McpOAuth.Response(null, null, true);
                        }))
                .getMessage()
                .contains("denied"));
    }

    @Test
    void registeredClientAuthenticatesOnlyAtTokenEndpoint(final JsonMapper mapper) throws Exception {
        final var issuer = new AtomicReference<String>();
        final var tokens = new AtomicInteger();
        final var redirect = "http://localhost:53682/callback";
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            final var auth = exchange.getRequestHeaders().getFirst("Authorization");
            switch (exchange.getRequestURI().getPath()) {
                case "/mcp" -> {
                    assertEquals(null, auth);
                    exchange.getResponseHeaders()
                            .set("WWW-Authenticate", "Bearer resource_metadata=\"" + issuer.get() + "/metadata\"");
                    empty(exchange, 401);
                }
                case "/metadata" -> {
                    assertEquals(null, auth);
                    json(
                            exchange,
                            mapper.toString(Map.of(
                                    "resource",
                                    issuer.get() + "/mcp",
                                    "authorization_servers",
                                    List.of(issuer.get()))));
                }
                case "/.well-known/oauth-authorization-server" -> {
                    assertEquals(null, auth);
                    json(
                            exchange,
                            mapper.toString(Map.of(
                                    "issuer",
                                    issuer.get(),
                                    "authorization_endpoint",
                                    issuer.get() + "/authorize",
                                    "token_endpoint",
                                    issuer.get() + "/token",
                                    "code_challenge_methods_supported",
                                    List.of("S256"),
                                    "token_endpoint_auth_methods_supported",
                                    List.of("client_secret_basic"))));
                }
                case "/token" -> {
                    assertEquals(
                            "Basic "
                                    + Base64.getEncoder()
                                            .encodeToString(
                                                    "client:secret%3Avalue".getBytes(StandardCharsets.US_ASCII)),
                            auth);
                    final var body = form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    assertEquals(issuer.get() + "/mcp", body.get("resource"));
                    assertEquals(null, body.get("client_secret"));
                    assertEquals(null, body.get("client_id"));
                    if (tokens.incrementAndGet() == 1) {
                        assertEquals("authorization_code", body.get("grant_type"));
                        assertEquals(redirect, body.get("redirect_uri"));
                    } else {
                        assertEquals("refresh_token", body.get("grant_type"));
                        assertEquals("refresh", body.get("refresh_token"));
                    }
                    json(
                            exchange,
                            "{\"access_token\":\"token\",\"refresh_token\":\"refresh\",\"token_type\":\"Bearer\"}");
                }
                default -> empty(exchange, 404);
            }
        })) {
            issuer.set(server.url("").replace("localhost", "127.0.0.1"));
            final var oauth = new McpOAuth(
                    URI.create(issuer.get() + "/mcp"),
                    mapper,
                    "client",
                    List.of("read"),
                    new Store(),
                    Duration.ofSeconds(5),
                    8192,
                    new McpOAuth.Configuration()
                            .setAllowLoopbackAuthorization(true)
                            .setClientSecret("secret:value", URI.create(issuer.get())));
            oauth.login(URI.create(redirect), (authorization, state) -> {
                final var query = form(authorization.getRawQuery());
                assertEquals(redirect, query.get("redirect_uri"));
                assertEquals("client", query.get("client_id"));
                assertEquals(null, query.get("client_secret"));
                return new McpOAuth.Response("code", null, false);
            });
            assertEquals("token", oauth.accessToken());
            oauth.rejected("token");
            assertEquals("token", oauth.accessToken());
            assertEquals(2, tokens.get());
        }
    }

    @Test
    void discoversRegistersAndRefreshesWithoutReplayingToolCalls(final JsonMapper mapper) throws Exception {
        final var issuer = new AtomicReference<String>();
        final var consent = new AtomicReference<Map<String, String>>();
        final var refreshes = new AtomicInteger();
        final var calls = new AtomicInteger();
        final var registered = new AtomicReference<Map<?, ?>>();
        final var refuseRegistration = new AtomicBoolean(true);
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            final var path = exchange.getRequestURI().getPath();
            switch (path) {
                case "/mcp" -> {
                    final var message = request(mapper, exchange);
                    final var authorization = exchange.getRequestHeaders().getFirst("Authorization");
                    if (authorization == null) {
                        exchange.getResponseHeaders()
                                .set(
                                        "WWW-Authenticate",
                                        "Basic realm=\"a,b\", Bearer " + "scope=\"read list\", resource_metadata=\""
                                                + issuer.get() + "/metadata\"");
                        empty(exchange, 401);
                        return;
                    }
                    switch (String.valueOf(message.get("method"))) {
                        case "initialize" -> {
                            assertEquals("Bearer initial", authorization);
                            result(mapper, exchange, message.get("id"), Map.of("protocolVersion", "2025-06-18"));
                        }
                        case "notifications/initialized" -> empty(exchange, 202);
                        case "tools/list" -> {
                            if ("Bearer initial".equals(authorization)) {
                                empty(exchange, 401);
                            } else {
                                assertEquals("Bearer token-" + refreshes.get(), authorization);
                                result(mapper, exchange, message.get("id"), Map.of("tools", List.of()));
                            }
                        }
                        case "tools/call" -> {
                            if (calls.incrementAndGet() == 1) {
                                empty(exchange, 401);
                            } else {
                                exchange.getResponseHeaders()
                                        .set(
                                                "WWW-Authenticate",
                                                "Bearer error=\"insufficient_scope\", scope=\"write\"");
                                empty(exchange, 403);
                            }
                        }
                        default -> empty(exchange, 400);
                    }
                }
                case "/metadata" ->
                    json(
                            exchange,
                            mapper.toString(Map.of(
                                    "resource",
                                    issuer.get() + "/mcp",
                                    "authorization_servers",
                                    List.of(issuer.get() + "/auth"))));
                // Exercise OIDC discovery after the RFC 8414 path fails.
                case "/auth/.well-known/openid-configuration" ->
                    json(
                            exchange,
                            mapper.toString(Map.of(
                                    "issuer",
                                    issuer.get() + "/auth",
                                    "authorization_endpoint",
                                    issuer.get() + "/authorize",
                                    "token_endpoint",
                                    issuer.get() + "/token",
                                    "registration_endpoint",
                                    issuer.get() + "/register",
                                    "authorization_response_iss_parameter_supported",
                                    true,
                                    "code_challenge_methods_supported",
                                    List.of("S256"),
                                    "token_endpoint_auth_methods_supported",
                                    List.of("none"))));
                case "/register" -> {
                    final var registration = request(mapper, exchange);
                    registered.set(registration);
                    if (refuseRegistration.get()) {
                        if (registration.get("redirect_uris").equals(List.of("http://127.0.0.1:43/callback"))) {
                            final var error = """
                                    {"error":"invalid_redirect_uri","error_description":"do not display this"}
                                    """.getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(400, error.length);
                            try (exchange) {
                                exchange.getResponseBody().write(error);
                            }
                        } else {
                            empty(exchange, 403);
                        }
                    } else {
                        json(exchange, "{\"client_id\":\"dynamic-client\",\"token_endpoint_auth_method\":\"none\"}");
                    }
                }
                case "/token" -> {
                    final var body = form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    assertEquals(issuer.get() + "/mcp", body.get("resource"));
                    assertEquals("dynamic-client", body.get("client_id"));
                    if ("authorization_code".equals(body.get("grant_type"))) {
                        assertEquals("some code", body.get("code"));
                        assertEquals(consent.get().get("redirect_uri"), body.get("redirect_uri"));
                        assertEquals(consent.get().get("code_challenge"), pkce(body.get("code_verifier")));
                        json(
                                exchange,
                                "{\"access_token\":\"initial\",\"token_type\":\"Bearer\",\"refresh_token\":\"refresh-0\",\"expires_in\":3600}");
                    } else {
                        assertEquals("refresh_token", body.get("grant_type"));
                        assertEquals("refresh-" + refreshes.get(), body.get("refresh_token"));
                        final var next = refreshes.incrementAndGet();
                        json(
                                exchange,
                                mapper.toString(Map.of(
                                        "access_token",
                                        "token-" + next,
                                        "token_type",
                                        "bearer",
                                        "refresh_token",
                                        "refresh-" + next)));
                    }
                }
                default -> empty(exchange, 404);
            }
        })) {
            issuer.set(server.url("").replace("localhost", "127.0.0.1"));
            final var endpoint = URI.create(issuer.get() + "/mcp");
            final var store = new Store();
            final var oauth = new McpOAuth(
                    endpoint,
                    mapper,
                    null,
                    List.of(),
                    store,
                    Duration.ofSeconds(5),
                    8192,
                    new McpOAuth.Configuration().setAllowLoopbackAuthorization(true));
            final var redirect = URI.create("http://127.0.0.1:42/callback");
            final var refusal = assertThrows(
                    McpOAuth.EndpointFailure.class,
                    () -> oauth.login(redirect, (authorization, state) -> fail("registration failed before consent")));
            assertTrue(refusal.getMessage().contains("registration failed (HTTP 403)"));
            assertTrue(refusal.getMessage().contains("provider-approved public client ID"));
            final var invalidRedirect = assertThrows(
                    McpOAuth.EndpointFailure.class,
                    () -> oauth.login(
                            URI.create("http://127.0.0.1:43/callback"),
                            (authorization, state) -> fail("registration failed before consent")));
            assertEquals(
                    "MCP OAuth registration failed (HTTP 400). invalid_redirect_uri: the provider rejected the callback URI.",
                    invalidRedirect.getMessage());
            refuseRegistration.set(false);
            try (final var client =
                    new HttpMcpClient("local", endpoint.toString(), null, List.of(), 10, mapper, server.http, oauth)) {
                assertTrue(assertThrows(IOException.class, client::initialize)
                        .getMessage()
                        .contains("login required"));
                assertTrue(assertThrows(
                                IOException.class,
                                () -> oauth.login(
                                        redirect,
                                        (authorization, state) -> new McpOAuth.Response("some code", null, false)))
                        .getMessage()
                        .contains("issuer"));
                assertTrue(assertThrows(
                                IOException.class,
                                () -> oauth.login(
                                        redirect,
                                        (authorization, state) ->
                                                new McpOAuth.Response(null, issuer.get() + "/auth/", true)))
                        .getMessage()
                        .contains("issuer"));
                oauth.login(redirect, (authorization, state) -> {
                    assertEquals("/authorize", authorization.getPath());
                    consent.set(form(authorization.getRawQuery()));
                    assertEquals(state, consent.get().get("state"));
                    assertEquals("S256", consent.get().get("code_challenge_method"));
                    assertEquals("read list", consent.get().get("scope"));
                    assertEquals(issuer.get() + "/mcp", consent.get().get("resource"));
                    return new McpOAuth.Response("some code", issuer.get() + "/auth", false);
                });
                assertEquals(List.of(redirect.toString()), registered.get().get("redirect_uris"));
                assertEquals("native", registered.get().get("application_type"));
                assertEquals("none", registered.get().get("token_endpoint_auth_method"));
                client.initialize();
                assertEquals(List.of(), client.listTools());
                assertEquals(1, refreshes.get());
                assertThrows(IOException.class, () -> client.callTool("mutate", Map.of()));
                assertEquals(1, calls.get());
                assertEquals(1, refreshes.get());
                client.listTools();
                assertEquals(2, refreshes.get());
                assertEquals("refresh-2", store.load().refreshToken());
                assertTrue(assertThrows(IOException.class, () -> client.callTool("mutate", Map.of()))
                        .getMessage()
                        .contains("additional scope"));
                assertEquals(2, calls.get());
                oauth.login(redirect, (authorization, state) -> {
                    consent.set(form(authorization.getRawQuery()));
                    assertEquals("read list write", consent.get().get("scope"));
                    return new McpOAuth.Response("some code", issuer.get() + "/auth", false);
                });
                assertEquals(List.of("read", "list", "write"), store.load().requestedScopes());
                assertEquals(List.of("read", "list", "write"), store.load().grantedScopes());
                for (int i = 0; i < 2; i++) {
                    assertTrue(assertThrows(IOException.class, () -> client.callTool("mutate", Map.of()))
                            .getMessage()
                            .contains("additional scope"));
                    oauth.login(redirect, (authorization, state) -> {
                        consent.set(form(authorization.getRawQuery()));
                        return new McpOAuth.Response("some code", issuer.get() + "/auth", false);
                    });
                }
                assertEquals(
                        403,
                        assertThrows(McpHttpException.class, () -> client.callTool("mutate", Map.of()))
                                .statusCode());
                assertTrue(assertThrows(IOException.class, () -> client.callTool("another-tool", Map.of()))
                        .getMessage()
                        .contains("additional scope"));
            }
        }
    }

    @Test
    void rejectsAParentResourceInChallengeMetadata(final JsonMapper mapper) throws Exception {
        final var origin = new AtomicReference<String>();
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            if (exchange.getRequestURI().getPath().equals("/mcp")) {
                exchange.getResponseHeaders()
                        .set("WWW-Authenticate", "Bearer resource_metadata=\"" + origin.get() + "/metadata\"");
                empty(exchange, 401);
            } else {
                json(exchange, mapper.toString(Map.of("resource", origin.get())));
            }
        })) {
            origin.set(server.url("").replace("localhost", "127.0.0.1"));
            final var oauth = new McpOAuth(
                    URI.create(origin.get() + "/mcp"),
                    mapper,
                    null,
                    List.of(),
                    new Store(),
                    Duration.ofSeconds(5),
                    8192);
            assertTrue(assertThrows(
                            IOException.class,
                            () -> oauth.login(
                                    URI.create("http://127.0.0.1:42/callback"),
                                    (authorization, state) -> fail("must reject metadata before opening the browser")))
                    .getMessage()
                    .contains("does not match the discovery resource URI"));
        }
    }

    @Test
    void rejectsOversizedMetadataBeforeBrowserConsent(final JsonMapper mapper) throws Exception {
        try (final var server = new RemoteMcpTestServer(mapper, exchange -> {
            if (exchange.getRequestURI().getPath().equals("/mcp")) {
                empty(exchange, 401);
            } else {
                json(exchange, "x".repeat(4096));
            }
        })) {
            final var endpoint = URI.create(server.url("/mcp").replace("localhost", "127.0.0.1"));
            final var oauth = new McpOAuth(endpoint, mapper, null, List.of(), new Store(), Duration.ofSeconds(5), 512);
            assertThrows(
                    IOException.class,
                    () -> oauth.login(
                            URI.create("http://127.0.0.1:42/callback"),
                            (authorization, state) -> fail("must stay offline")));
        }
    }

    private static String pkce(final String verifier) {
        try {
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(
                            MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> form(final String body) {
        final var result = new HashMap<String, String>();
        for (final var entry : body.split("&")) {
            final var pair = entry.split("=", 2);
            result.put(
                    URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return result;
    }

    private static final class Store implements McpOAuth.Store {
        private McpOAuth.Credentials value;

        @Override
        public McpOAuth.Credentials load() {
            return value;
        }

        @Override
        public void save(final McpOAuth.Credentials credentials) {
            value = credentials;
        }
    }
}
