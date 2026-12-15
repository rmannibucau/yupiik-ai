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
package io.yupiik.ia.agent.core.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.yupiik.ai.mcp.client.McpOAuth;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class McpOAuthLoopback implements McpOAuth.Browser, AutoCloseable {
    private static final String PATH = "/mcp/oauth/callback";
    private static final Pattern AMPERSAND = Pattern.compile("&");
    private final HttpServer server;
    private final URI redirect;
    private final String callbackPath;
    private final Consumer<URI> openBrowser;
    private final CompletableFuture<McpOAuth.Response> result = new CompletableFuture<>();
    private volatile String expectedState;

    McpOAuthLoopback(final Consumer<URI> openBrowser) throws IOException {
        this(openBrowser, null);
    }

    McpOAuthLoopback(final Consumer<URI> openBrowser, final URI fixedRedirect) throws IOException {
        this.openBrowser = openBrowser;
        // Bind only to literal loopback, even when the registered URI uses localhost.
        server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", fixedRedirect == null ? 0 : fixedRedirect.getPort()), 0);
        redirect = fixedRedirect == null
                ? URI.create("http://127.0.0.1:" + server.getAddress().getPort() + PATH)
                : fixedRedirect;
        callbackPath = redirect.getRawPath().isEmpty() ? "/" : redirect.getRawPath();
        // HttpServer uses decoded prefix matching; the handler checks the exact raw path instead.
        server.createContext("/", this::callback);
        server.start();
    }

    static URI fixedRedirect(final String value) {
        final var message =
                "MCP OAuth redirectUri requires HTTP localhost or 127.0.0.1 with a fixed port and no query or fragment";
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(message);
        }
        final var host = uri.getHost();
        if (!"http".equalsIgnoreCase(uri.getScheme())
                || !("127.0.0.1".equals(host) || "localhost".equals(host))
                || uri.getRawUserInfo() != null
                || uri.getPort() <= 0
                || uri.getPort() > 65535
                || !(host + ":" + uri.getPort()).equals(uri.getRawAuthority())
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || !uri.normalize().equals(uri)
                || !uri.toASCIIString().equals(value)) {
            throw new IllegalArgumentException(message);
        }
        return uri;
    }

    URI redirect() {
        return redirect;
    }

    @Override
    public McpOAuth.Response authorize(final URI authorization, final String state)
            throws IOException, InterruptedException {
        if (!isSecureEndpoint(authorization) || state == null || state.isBlank()) {
            throw new IOException("Invalid MCP OAuth authorization request");
        }
        expectedState = state;
        openBrowser.accept(authorization);
        try {
            return result.get(3, TimeUnit.MINUTES);
        } catch (final TimeoutException e) {
            throw new IOException("MCP OAuth authorization timed out");
        } catch (final ExecutionException e) {
            throw new IOException("MCP OAuth authorization was denied");
        }
    }

    static boolean isSecureEndpoint(final URI uri) {
        return uri.getHost() != null
                && uri.getRawUserInfo() == null
                && uri.getRawFragment() == null
                && uri.getPort() <= 65535
                && ("https".equalsIgnoreCase(uri.getScheme())
                        || ("http".equalsIgnoreCase(uri.getScheme())
                                && ("127.0.0.1".equals(uri.getHost()) || "[::1]".equals(uri.getHost()))));
    }

    private void callback(final HttpExchange exchange) throws IOException {
        try (exchange) {
            final var parameters = query(exchange.getRequestURI().getRawQuery());
            final var state = parameters.get("state");
            final var expected = expectedState;
            if (!"GET".equals(exchange.getRequestMethod())
                    || exchange.getRequestURI().getRawAuthority() != null
                    || !callbackPath.equals(exchange.getRequestURI().getRawPath())
                    || !matchesHost(exchange.getRequestHeaders().get("Host"))
                    || result.isDone()
                    || expected == null
                    || state == null
                    || !MessageDigest.isEqual(
                            expected.getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8))) {
                respond(exchange, 400, "Invalid authorization callback.");
                return;
            }
            final var code = parameters.get("code");
            final var denied = parameters.containsKey("error");
            if (denied || (code != null && !code.isBlank())) {
                try {
                    respond(exchange, 200, "Authorization response received. Return to YCA to see the result.");
                } finally {
                    result.complete(new McpOAuth.Response(code, parameters.get("iss"), denied));
                }
            } else {
                respond(exchange, 400, "Invalid authorization callback.");
            }
        }
    }

    private boolean matchesHost(final List<String> host) {
        return List.of(redirect.getRawAuthority()).equals(host)
                || (redirect.getPort() == 80 && List.of(redirect.getHost()).equals(host));
    }

    private static Map<String, String> query(final String raw) {
        if (raw == null || raw.length() > 8192) {
            return Map.of();
        }
        final var values = new HashMap<String, String>();
        try {
            for (final var pair : AMPERSAND.split(raw)) {
                final var equals = pair.indexOf('=');
                if (equals <= 0
                        || values.putIfAbsent(
                                        URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                                        URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8))
                                != null) {
                    return Map.of();
                }
            }
            return values;
        } catch (final IllegalArgumentException e) {
            return Map.of();
        }
    }

    private static void respond(final HttpExchange exchange, final int status, final String message)
            throws IOException {
        final var bytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
