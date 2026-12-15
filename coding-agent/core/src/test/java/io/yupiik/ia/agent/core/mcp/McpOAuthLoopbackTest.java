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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class McpOAuthLoopbackTest {
    @Test
    void onlyAnExactCallbackWithMatchingStateReturnsTheCode() throws Exception {
        final var opened = new CountDownLatch(1);
        try (final var browser = new McpOAuthLoopback(uri -> opened.countDown());
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var http = HttpClient.newHttpClient()) {
            final var code = executor.submit(() -> browser.authorize(URI.create("https://auth.example"), "expected"));
            try {
                if (!opened.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Browser was not notified");
                }
                final var callback = browser.redirect().toString();
                assertEquals("127.0.0.1", browser.redirect().getHost());
                assertEquals(400, send(http, callback + "?state=wrong&code=injected"));
                assertEquals(400, send(http, callback + "?state=expected&state=wrong&code=injected"));
                assertEquals(400, send(http, callback + "/extra?state=expected&code=injected"));
                assertFalse(code.isDone());
                assertEquals(
                        200, send(http, callback + "?state=expected&code=valid%2Bcode&iss=https%3A%2F%2Fauth.example"));
                final var response = code.get(5, TimeUnit.SECONDS);
                assertEquals("valid+code", response.code());
                assertEquals("https://auth.example", response.issuer());
            } finally {
                code.cancel(true);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "127.0.0.1"})
    void fixedCallbackPreservesHostPortAndRawPath(final String host) throws Exception {
        final int port;
        try (final var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            port = socket.getLocalPort();
        }
        final var authority = "http://" + host + ":" + port;
        final var callback = authority + "/registered/%63allback";
        final var query = "?state=expected&code=valid";
        final var opened = new CountDownLatch(1);
        try (final var browser =
                        new McpOAuthLoopback(uri -> opened.countDown(), McpOAuthLoopback.fixedRedirect(callback));
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var http = HttpClient.newHttpClient()) {
            assertEquals(callback, browser.redirect().toString());
            final var code = executor.submit(() -> browser.authorize(URI.create("https://auth.example"), "expected"));
            try {
                if (!opened.await(5, TimeUnit.SECONDS)) {
                    fail("Browser was not notified");
                }
                final var otherHost = "localhost".equals(host) ? "127.0.0.1" : "localhost";
                assertEquals(400, send(http, "http://" + otherHost + ":" + port + "/registered/%63allback" + query));
                assertEquals(400, send(http, authority + "/registered/callback" + query));
                assertEquals(400, send(http, callback + "/extra" + query));
                assertFalse(code.isDone());
                assertEquals(200, send(http, callback + query));
                assertEquals("valid", code.get(5, TimeUnit.SECONDS).code());
            } finally {
                code.cancel(true);
            }
        }
    }

    @Test
    void occupiedFixedPortDoesNotFallBackToAnotherPort() throws Exception {
        try (final var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            final var redirect =
                    McpOAuthLoopback.fixedRedirect("http://localhost:" + socket.getLocalPort() + "/callback");
            assertThrows(IOException.class, () -> {
                try (final var browser = new McpOAuthLoopback(uri -> fail("Browser opened"), redirect)) {
                    fail("An occupied fixed port should not be replaced by " + browser.redirect());
                }
            });
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://localhost:1234/callback",
                "http://example.test:1234/callback",
                "http://[::1]:1234/callback",
                "http://localhost/callback",
                "http://localhost:0/callback",
                "http://localhost:65536/callback",
                "http://user@localhost:1234/callback",
                "http://localhost:1234/callback?query=1",
                "http://localhost:1234/callback#fragment",
                "http://localhost:1234/path/../callback"
            })
    void refusesInvalidFixedRedirects(final String callback) {
        assertThrows(IllegalArgumentException.class, () -> McpOAuthLoopback.fixedRedirect(callback));
    }

    private int send(final HttpClient client, final String url) throws Exception {
        return client.send(
                        HttpRequest.newBuilder(URI.create(url))
                                .timeout(Duration.ofSeconds(5))
                                .build(),
                        HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }
}
