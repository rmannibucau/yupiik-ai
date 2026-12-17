package io.yupiik.ai.mcp.client;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.mcp.client.MCPClient;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Execution(ExecutionMode.CONCURRENT) // Each exchange owns its loopback port, executor and client.
class LegacyClientTimeoutTest {
    private static final Duration CI_GUARD = Duration.ofSeconds(10);
    private static final Duration TEST_DEADLINE = Duration.ofMillis(350);

    // Both deadlines start before the GET. Bring up the actual loopback connection outside the budget.
    private URI startAndConnect(final HttpServer server, final HttpClient http) throws Exception {
        server.createContext("/ready", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        final var endpoint =
                URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        final var probe = HttpRequest.newBuilder(endpoint.resolve("/ready"))
                .timeout(CI_GUARD)
                .build();
        assertEquals(
                204, http.send(probe, HttpResponse.BodyHandlers.discarding()).statusCode());
        return endpoint;
    }

    @ParameterizedTest
    @ValueSource(strings = {"opening", "reading", "closing"})
    void cancellingTheOpenOrTheReaderReleasesTheExchange(final String mode) throws Exception {
        final var sendHeaders = "reading".equals(mode);
        final var ready = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final var http = HttpClient.newHttpClient();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    if (sendHeaders) {
                        exchange.getResponseHeaders().set("content-type", "text/event-stream");
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody().write(": ready\n\n".getBytes(StandardCharsets.UTF_8));
                        exchange.getResponseBody().flush();
                    }
                    ready.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            server.start();
            final var client = new MCPClient(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort()), http)
                    .requestTimeout(Duration.ofSeconds(30))
                    .streamTimeout(Duration.ofSeconds(30));
            try {
                final var opening = client.openSse().toCompletableFuture();
                assertTrue(ready.await(CI_GUARD.toSeconds(), TimeUnit.SECONDS));
                final var pending = sendHeaders
                        ? client.nextMessage(opening.get(CI_GUARD.toSeconds(), TimeUnit.SECONDS))
                                .toCompletableFuture()
                        : opening;
                if ("closing".equals(mode)) {
                    client.close();
                    assertTrue(pending.isCancelled());
                } else {
                    assertTrue(pending.cancel(true));
                }
                http.shutdown();
                assertTrue(http.awaitTermination(CI_GUARD), "cancellation must release the HTTP exchange");
            } finally {
                release.countDown();
                client.close();
            }
        } finally {
            release.countDown();
            http.shutdownNow();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedHeadersAreBounded(final boolean streamDeadline) throws Exception {
        final var received = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var http = HttpClient.newHttpClient()) {
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    if ("DELETE".equals(exchange.getRequestMethod())) {
                        exchange.sendResponseHeaders(204, -1);
                        return;
                    }
                    received.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            try (final var client = new MCPClient(startAndConnect(server, http), http)
                    .session("test")
                    .requestTimeout(streamDeadline ? Duration.ofSeconds(30) : TEST_DEADLINE)
                    .streamTimeout(streamDeadline ? TEST_DEADLINE : Duration.ofSeconds(30))) {
                final var opening = client.openSse().toCompletableFuture();
                assertTrue(received.await(CI_GUARD.toSeconds(), TimeUnit.SECONDS), "peer must receive the GET");
                final var failure = assertThrows(
                        ExecutionException.class, () -> opening.get(CI_GUARD.toSeconds(), TimeUnit.SECONDS));
                assertInstanceOf(HttpTimeoutException.class, failure.getCause());
            } finally {
                release.countDown();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stalledSseIsBoundedAfterOpening() throws Exception {
        final var release = new CountDownLatch(1);
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var http = HttpClient.newHttpClient()) {
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("content-type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(": ready\n\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            try (final var client = new MCPClient(startAndConnect(server, http), http).streamTimeout(TEST_DEADLINE)) {
                final var lines = client.openSse().toCompletableFuture().get(CI_GUARD.toSeconds(), TimeUnit.SECONDS);
                assertEquals(": ready", lines.next());
                assertThrows(
                        ExecutionException.class,
                        () -> client.nextMessage(lines)
                                .toCompletableFuture()
                                .get(CI_GUARD.toSeconds(), TimeUnit.SECONDS));
                http.shutdown();
                assertTrue(http.awaitTermination(CI_GUARD), "the deadline must release the HTTP exchange");
                assertThrows(IllegalArgumentException.class, () -> client.requestTimeout(Duration.ZERO));
                assertThrows(IllegalArgumentException.class, () -> client.streamTimeout(null));
            } finally {
                release.countDown();
            }
        } finally {
            server.stop(0);
        }
    }
}
