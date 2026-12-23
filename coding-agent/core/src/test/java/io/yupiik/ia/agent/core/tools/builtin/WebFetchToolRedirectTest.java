/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.builtin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.httpclient.core.listener.RequestListener;
import io.yupiik.htmltomarkdown.HtmlLightParser;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebFetchToolRedirectTest {
    @TempDir
    Path root;

    @Test
    void followsRelativeQueryAndCrossOriginRedirectsWithoutAmbientCredentials() throws Exception {
        final var requests = new CopyOnWriteArrayList<String>();
        final var leaked = new CopyOnWriteArrayList<String>();
        final var result = viaProxy("http://8.8.8.8/docs/start#local-only", exchange -> {
            final var target = exchange.getRequestURI().toString();
            requests.add(target);
            for (final var name : List.of("Authorization", "Cookie", "Cookie2", "X-Custom-Secret", "Referer")) {
                if (exchange.getRequestHeaders().containsKey(name)) {
                    leaked.add(name);
                }
            }
            switch (target) {
                case "http://8.8.8.8/docs/start" -> {
                    exchange.getResponseHeaders().add("Set-Cookie", "redirect-secret=value; Path=/");
                    redirect(exchange, 301, "page");
                }
                case "http://8.8.8.8/docs/page" -> redirect(exchange, 303, "?version=1");
                case "http://8.8.8.8/docs/page?version=1" -> redirect(exchange, 308, "//1.1.1.1/final#local-only");
                default -> {
                    final var body = "final response".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/plain");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        assertTrue(result.success(), result.output());
        assertEquals("final response", result.output());
        assertEquals(
                List.of(
                        "http://8.8.8.8/docs/start", "http://8.8.8.8/docs/page",
                        "http://8.8.8.8/docs/page?version=1", "http://1.1.1.1/final"),
                requests);
        assertEquals(List.of(), leaked);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://127.0.0.1/", "http://169.254.169.254/", "http://[fc00::1]/",
                "file:///not-http", "http:/missing-host", "http://8.8.8.8:65536/",
                "http://user:redirect-secret@1.1.1.1/", "http://[redirect-secret", ""
            })
    void rejectsInvalidRedirectBeforeSendingTheNextRequest(final String location) throws Exception {
        final var requests = new AtomicInteger();
        final var result = viaProxy("http://8.8.8.8/start?initial-secret=value", exchange -> {
            requests.incrementAndGet();
            redirect(exchange, 302, location);
        });
        assertFalse(result.success(), result.output());
        assertTrue(result.output().contains("redirect") || result.output().contains("non-routable"), result.output());
        assertEquals(1, requests.get());
        assertFalse(result.output().contains("redirect-secret"), result.output());
        assertFalse(result.output().contains("initial-secret"), result.output());
    }

    @Test
    void rejectsMissingOrDuplicateLocations() throws Exception {
        for (final var locations : List.of(List.<String>of(), List.of("/first", "/second"))) {
            final var requests = new AtomicInteger();
            final var result = viaProxy("http://8.8.8.8/start", exchange -> {
                requests.incrementAndGet();
                locations.forEach(location -> exchange.getResponseHeaders().add("Location", location));
                exchange.sendResponseHeaders(307, -1);
            });
            assertFalse(result.success(), result.output());
            assertTrue(result.output().contains("exactly one"), result.output());
            assertEquals(1, requests.get());
        }
    }

    @Test
    void stopsRedirectLoopAfterFiveHops() throws Exception {
        final var requests = new AtomicInteger();
        final var result = viaProxy("http://8.8.8.8/loop", exchange -> {
            requests.incrementAndGet();
            redirect(exchange, 302, "/loop");
        });
        assertFalse(result.success(), result.output());
        assertTrue(result.output().contains("Too many HTTP redirects"), result.output());
        assertEquals(6, requests.get());
    }

    @Test
    void rejectsInitialUserInfoWithoutAnExchange() throws Exception {
        final var requests = new AtomicInteger();
        final var result = viaProxy("http://user:initial-secret@8.8.8.8/start", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
        });
        assertFalse(result.success(), result.output());
        assertTrue(result.output().contains("user info"), result.output());
        assertFalse(result.output().contains("initial-secret"), result.output());
        assertEquals(0, requests.get());
    }

    @Test
    void retainsProxyAuthenticationButDoesNotOfferOriginAuthentication() throws Exception {
        final var proxyChallenges = new AtomicInteger();
        final var authenticatedHops = new CopyOnWriteArrayList<String>();
        final var originAttempts = new AtomicInteger();
        final var result = viaProxy("http://8.8.8.8/start", exchange -> {
            if (exchange.getRequestHeaders().containsKey("Authorization")) {
                originAttempts.incrementAndGet();
            }
            if (!exchange.getRequestHeaders().containsKey("Proxy-Authorization")) {
                proxyChallenges.incrementAndGet();
                exchange.getResponseHeaders().set("Proxy-Authenticate", "Basic realm=\"local-proxy\"");
                exchange.sendResponseHeaders(407, -1);
            } else {
                final var host = exchange.getRequestURI().getHost();
                authenticatedHops.add(host);
                if (host.equals("8.8.8.8")) {
                    redirect(exchange, 302, "http://1.1.1.1/final");
                } else {
                    exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"origin\"");
                    exchange.sendResponseHeaders(401, -1);
                }
            }
        });
        assertFalse(result.success(), result.output());
        assertTrue(proxyChallenges.get() > 0);
        assertEquals(List.of("8.8.8.8", "1.1.1.1"), authenticatedHops);
        assertEquals(0, originAttempts.get());
    }

    private ToolResult viaProxy(final String url, final HttpHandler handler) throws IOException {
        // Never forwards requests. Literal public targets exercise validation without external DNS or traffic.
        final var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            proxy.createContext("/", exchange -> {
                try (exchange) {
                    handler.handle(exchange);
                }
            });
            proxy.start();
            final var cookies = new CookieManager();
            cookies.getCookieStore().add(URI.create("http://8.8.8.8/"), new HttpCookie("ambient", "secret"));
            try (final var sandbox = new DisabledSandbox(root);
                    final var base = HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.ALWAYS)
                            .proxy(ProxySelector.of(proxy.getAddress()))
                            .cookieHandler(cookies)
                            .authenticator(new Authenticator() {
                                @Override
                                protected PasswordAuthentication getPasswordAuthentication() {
                                    return new PasswordAuthentication("fixture", "secret".toCharArray());
                                }
                            })
                            .build();
                    final var client = new ExtendedHttpClient(new ExtendedHttpClientConfiguration()
                            .setDelegate(base)
                            .setRequestListeners(List.of(new RequestListener<Void>() {
                                @Override
                                public State<Void> before(final long count, final HttpRequest request) {
                                    return new State<>(
                                            HttpRequest.newBuilder(request, (name, value) -> true)
                                                    .header("Authorization", "Bearer fixture")
                                                    .header("X-Custom-Secret", "fixture")
                                                    .build(),
                                            null);
                                }
                            })))) {
                return new WebFetchTool(client, new HtmlLightParser())
                        .execute(Map.of("url", url, "timeout_seconds", 5), ToolContext.empty(root, sandbox));
            }
        } finally {
            proxy.stop(0);
        }
    }

    private static void redirect(final HttpExchange exchange, final int status, final String location)
            throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(status, -1);
    }
}
