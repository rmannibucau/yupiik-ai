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
package io.yupiik.ia.agent.core.wiring;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.CustomCertificateConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientCertificateConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientProxyConfiguration;
import io.yupiik.ia.agent.core.configuration.NativeProviderConfiguration;
import io.yupiik.ia.agent.core.mcp.SessionMcpHttpClient;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

/** This class mutates the JVM-wide {@code java.util.logging} hierarchy, see {@link #setUp()}. */
@ResourceLock("java.util.logging")
class HttpClientProducerTest {

    private HttpServer server;
    private ExecutorService executor;
    private ByteArrayOutputStream logs;
    private Logger logger;
    private Handler handler;
    private boolean disabled;

    @BeforeEach
    void setUp() throws Exception {
        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.setExecutor(executor);
        server.start();
        logs = new ByteArrayOutputStream();
        logger = Logger.getLogger("yca.http");
        // the handler is asserted on, so the logger must not leak records to the console: tests
        // run in parallel and the JVM-wide hierarchy is not exclusive unless we ask for it
        handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                try {
                    logs.write(record.getMessage().getBytes(StandardCharsets.UTF_8));
                } catch (final IOException e) {
                    throw new IllegalStateException(e);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(handler);
        disabled = logger.getUseParentHandlers();
        logger.setUseParentHandlers(false);
    }

    @AfterEach
    void tearDown() {
        logger.removeHandler(handler);
        logger.setUseParentHandlers(disabled);
        server.stop(0);
        executor.shutdownNow();
    }

    private static boolean isNoProxy(final ProxySelector selector, final String uri) {
        return isNoProxy(selector, URI.create(uri));
    }

    private static boolean isNoProxy(final ProxySelector selector, final URI uri) {
        return selector.select(uri).stream().allMatch(p -> p.type() == Proxy.Type.DIRECT);
    }

    private static String pem() {
        try {
            return Files.readString(Path.of("src/test/resources/io/yupiik/ia/agent/core/wiring/localhost.pem"));
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An HTTPS server whose private key/certificate are the committed localhost.p12 fixture. */
    private static HttpsServer httpsServer() throws Exception {
        return httpsServer(new InetSocketAddress("127.0.0.1", 0));
    }

    private static HttpsServer httpsServer(final InetSocketAddress address) throws Exception {
        final var keyStore = KeyStore.getInstance("PKCS12");
        try (final var in =
                Files.newInputStream(Path.of("src/test/resources/io/yupiik/ia/agent/core/wiring/localhost.p12"))) {
            keyStore.load(in, "changeit".toCharArray());
        }
        final var kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, "changeit".toCharArray());
        final var ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, new SecureRandom());

        final var https = HttpsServer.create(address, 0);
        https.setHttpsConfigurator(new HttpsConfigurator(ssl));
        https.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, -1);
            }
        });
        https.start();
        return https;
    }

    @Test
    void restrictedHttpsSharesTlsButNotClientOwnership() throws Exception {
        final var transport = new HttpClientProducer.RestrictedHttps(null);
        final var timeout = Duration.ofSeconds(2);
        try (transport;
                final var isolated = transport.isolated(timeout);
                final var other = transport.isolated(timeout)) {
            final var shared = transport.shared();
            Assertions.assertSame(shared, transport.shared());
            Assertions.assertNotSame(shared, isolated);
            Assertions.assertNotSame(other, isolated);
            Assertions.assertSame(shared.sslContext(), isolated.sslContext());
            Assertions.assertEquals("", transport.trustId());
            Assertions.assertEquals(HttpClient.Version.HTTP_2, shared.version());
            Assertions.assertEquals(
                    Duration.ofSeconds(10), shared.connectTimeout().orElseThrow());
            Assertions.assertEquals(HttpClient.Version.HTTP_1_1, isolated.version());
            Assertions.assertEquals(timeout, isolated.connectTimeout().orElseThrow());
            transport.close();
            assertTrue(shared.isTerminated());
            assertFalse(isolated.isTerminated());
            assertThrows(IllegalStateException.class, transport::shared);
            assertThrows(IllegalStateException.class, () -> transport.isolated(timeout));
            isolated.shutdownNow();
            assertTrue(isolated.awaitTermination(timeout));
            assertTrue(isolated.isTerminated());
        }
    }

    @Test
    void restrictedHttpsUsesConfiguredSharedConnectTimeout() {
        final var sharedTimeout = Duration.ofSeconds(20);
        final var isolatedTimeout = Duration.ofSeconds(2);
        try (final var transport = new HttpClientProducer.RestrictedHttps(null, sharedTimeout);
                final var isolated = transport.isolated(isolatedTimeout)) {
            Assertions.assertEquals(
                    sharedTimeout, transport.shared().connectTimeout().orElseThrow());
            Assertions.assertEquals(isolatedTimeout, isolated.connectTimeout().orElseThrow());
        }
        assertThrows(IllegalArgumentException.class, () -> new HttpClientProducer.RestrictedHttps(null, Duration.ZERO));
    }

    @Test
    void restrictedHttpsTrustIdBindsEffectiveCertificatesAndImportMode() {
        try (final var custom = restricted(false, pem());
                final var same = restricted(false, "\n" + pem(), pem());
                final var empty = restricted(false);
                final var global = restricted(true, pem())) {
            assertTrue(custom.trustId().matches("[0-9a-f]{64}"));
            Assertions.assertEquals(custom.trustId(), same.trustId());
            Assertions.assertNotEquals(custom.trustId(), empty.trustId());
            Assertions.assertNotEquals(custom.trustId(), global.trustId());
        }
        assertThrows(IllegalStateException.class, () -> restricted(false, "not-a-pem"));
        assertThrows(IllegalStateException.class, () -> restricted(false, " "));
        assertThrows(
                IllegalArgumentException.class,
                () -> HttpClientProducer.RestrictedHttps.forTrustManagers(new TrustManager[0]));
    }

    @Test
    void restrictedHttpsVerifiesTlsAndOnlyLogsStatus() throws Exception {
        final var https = httpsServer(new InetSocketAddress(0));
        final var authority = ":" + https.getAddress().getPort();
        https.createContext("/secret-path", exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().containsKey("X-Global")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Location", "https://localhost" + authority + "/");
                exchange.getResponseHeaders().set("Set-Cookie", "cookie-secret=1");
                final var body = "body-secret".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(302, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        final var request = HttpRequest.newBuilder(
                        URI.create("https://localhost" + authority + "/secret-path?q=secret"))
                .header("Authorization", "Bearer header-secret")
                .build();
        final var handler = HttpResponse.BodyHandlers.discarding();
        try (final var defaults = new HttpClientProducer.RestrictedHttps(null);
                final var custom = restricted(false, pem());
                final var empty = restricted(false)) {
            assertThrows(SSLHandshakeException.class, () -> defaults.shared().send(request, handler));
            assertThrows(SSLException.class, () -> empty.shared().send(request, handler));
            final var client = custom.shared();
            assertTrue(isNoProxy(client.proxy().orElseThrow(), request.uri()));
            assertTrue(client.authenticator().isEmpty());
            assertTrue(client.cookieHandler().isEmpty());
            Assertions.assertEquals(302, client.send(request, handler).statusCode());
            final var mismatch = HttpRequest.newBuilder(URI.create("https://127.0.0.2" + authority + "/"))
                    .timeout(Duration.ofSeconds(5))
                    .build();
            assertThrows(SSLHandshakeException.class, () -> client.send(mismatch, handler));
            final var cleartext = HttpRequest.newBuilder(URI.create("http://localhost" + authority))
                    .build();
            assertThrows(IllegalArgumentException.class, () -> client.send(cleartext, handler));
            assertThrows(IllegalArgumentException.class, () -> client.sendAsync(cleartext, handler));
            final var trace = logs.toString(StandardCharsets.UTF_8);
            assertTrue(trace.contains("Restricted HTTPS status 302"), trace);
            assertTrue(trace.contains("Restricted HTTPS exchange failed"), trace);
            assertFalse(trace.contains("secret"), trace);
        } finally {
            https.stop(0);
        }
    }

    @Test
    void restrictedHttpsAsyncCancellationAllowsGracefulDrain() throws Exception {
        final var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        final var certificate = CertificateFactory.getInstance("X.509");
        try (final var in =
                Files.newInputStream(Path.of("src/test/resources/io/yupiik/ia/agent/core/wiring/localhost.pem"))) {
            store.setCertificateEntry("localhost", certificate.generateCertificate(in));
        }
        final var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        final var https = httpsServer();
        final var started = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        https.createContext("/stall", exchange -> {
            try (exchange) {
                started.countDown();
                release.await(15, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        final var timeout = Duration.ofSeconds(5);
        try (final var transport = HttpClientProducer.RestrictedHttps.forTrustManagers(tmf.getTrustManagers());
                final var client = transport.isolated(timeout)) {
            try {
                assertTrue(transport.trustId().matches("[0-9a-f]{64}"));
                final var request = HttpRequest.newBuilder(URI.create(
                                "https://localhost:" + https.getAddress().getPort() + "/stall"))
                        .build();
                final var future = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
                assertTrue(started.await(5, TimeUnit.SECONDS));
                client.shutdown();
                assertFalse(client.awaitTermination(Duration.ofMillis(50)));
                assertTrue(future.cancel(true));
                assertTrue(client.awaitTermination(timeout));
            } finally {
                release.countDown();
                client.shutdownNow();
            }
        } finally {
            https.stop(0);
        }
    }

    private static HttpClientProducer.RestrictedHttps restricted(final boolean importGlobal, final String... pems) {
        return new HttpClientProducer.RestrictedHttps(new HttpClientConfiguration(
                Map.of("X-Global", "global-secret"),
                true,
                true,
                "HTTP/1.1",
                1,
                true,
                null,
                new HttpClientCertificateConfiguration(
                        importGlobal,
                        Arrays.stream(pems)
                                .map(CustomCertificateConfiguration::new)
                                .toList())));
    }

    @Test
    void sessionCanReuseAnAlreadyNoRedirectTransportWithoutOwningIt() {
        try (final var transport = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {
            final var request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"))
                    .build();
            try (final var view = new SessionMcpHttpClient(transport, List.of(), false, Set.of())) {
                Assertions.assertSame(transport, view.delegate());
                Assertions.assertEquals(200, view.send(request).statusCode());
            }
            assertFalse(transport.isTerminated());
            try (final var view = new SessionMcpHttpClient(transport, List.of(), false, Set.of())) {
                Assertions.assertEquals(200, view.send(request).statusCode());
            }
        }
    }

    @Test
    void sessionRejectsRedirectingTransports() {
        try (final var transport = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new SessionMcpHttpClient(transport, List.of(), false, Set.of()));
        }
    }

    @Test
    void noProxyHelperPreservesLiteralGlobDotAndCaseSemantics() {
        assertTrue(HttpClientProducer.matchesNoProxy("API.EXAMPLE", List.of(" api.example ")));
        assertFalse(HttpClientProducer.matchesNoProxy("x.api.example", List.of("api.example")));
        assertTrue(HttpClientProducer.matchesNoProxy("example", List.of(".EXAMPLE")));
        assertTrue(HttpClientProducer.matchesNoProxy("a.b.example", List.of(".example")));
        assertFalse(HttpClientProducer.matchesNoProxy("notexample", List.of(".example")));
        assertFalse(HttpClientProducer.matchesNoProxy("example", List.of("*.example")));
        assertTrue(HttpClientProducer.matchesNoProxy("a.b.example", List.of("*.example")));
        assertTrue(HttpClientProducer.matchesNoProxy("myCORPservice", List.of("*corp*")));
        assertTrue(HttpClientProducer.matchesNoProxy("a[1].example", List.of("a[1].*")));
        assertFalse(HttpClientProducer.matchesNoProxy("a1.example", List.of("a[1].*")));
        assertFalse(HttpClientProducer.matchesNoProxy("example", Arrays.asList(null, "", "  ")));
        assertTrue(HttpClientProducer.matchesNoProxy("anything", List.of("*")));
    }

    @Nested
    @FusionSupport(modules = GlobalHeadersSources.class)
    class GlobalHeaders {
        @Test
        void publishesClientWhileTransportBuildIsQueued(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var release = new CountDownLatch(1);
            try (final var workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>())) {
                final var blocker = workers.submit(() -> release.await(5, TimeUnit.SECONDS));
                try (final var shared = new HttpClientProducer()
                        .httpClient(configuration, new NativeProviderConfiguration(null, null), workers)) {
                    try {
                        Assertions.assertEquals(1, workers.getQueue().size());
                        assertFalse(blocker.isDone());
                    } finally {
                        release.countDown();
                    }
                    assertTrue(blocker.get());
                    Assertions.assertEquals(HttpClient.Redirect.NORMAL, shared.followRedirects());
                    Assertions.assertSame(shared.sslContext(), shared.sslContext());
                } finally {
                    release.countDown();
                }
                assertFalse(workers.isShutdown());
            }
        }

        @Test
        void sessionHeadersOverrideGlobalsWithoutChangingApplicationPrecedence(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            server.createContext("/headers", exchange -> {
                try (exchange) {
                    final var bytes = (exchange.getRequestHeaders().getFirst("Authorization") + "/"
                                    + exchange.getRequestHeaders().getFirst("X-Default") + "/"
                                    + exchange.getRequestHeaders().getFirst("User-Agent"))
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            final var config = configuration;
            final var request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/headers"))
                    .header("aUtHoRiZaTiOn", "ide-secret")
                    .header("USER-AGENT", "ide-agent")
                    .build();
            try (final var shared =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                try (final var view = shared.openSession(Set.of("aUtHoRiZaTiOn", "USER-AGENT"))) {
                    Assertions.assertEquals(
                            "ide-secret/default/ide-agent", view.send(request).body());
                    Assertions.assertEquals(
                            "global/default/configured-agent",
                            shared.send(request).body());
                    Assertions.assertEquals(
                            "global/default/configured-agent",
                            shared.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                                    .get(5, TimeUnit.SECONDS)
                                    .body());
                }
                Assertions.assertEquals(
                        "global/default/configured-agent", shared.send(request).body());
            }
        }
    }

    public static class GlobalHeadersSources extends ConfigurationTestModule {
        public GlobalHeadersSources() {
            super(Map.of(
                    "yca.httpClient.headers", "authorization=global\nx-default=default\nuser-agent=configured-agent"));
        }
    }

    @Nested
    @FusionSupport(modules = DefaultsSources.class)
    class Defaults {
        @Test
        void httpClientInjectionUsesTheSharedBean(
                @Fusion final HttpClient client, @Fusion final HttpClientProducer.SessionCapableClient shared) {
            assertSame(shared, client);
        }

        @Test
        void sessionBlocksRedirectsBeforeForwardingSyncAndAsync(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var reached = new AtomicInteger();
            final var destination = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            destination.createContext("/", exchange -> {
                try (exchange) {
                    reached.incrementAndGet();
                    exchange.sendResponseHeaders(200, -1);
                }
            });
            destination.start();
            server.createContext("/redirect", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders()
                            .set(
                                    "Location",
                                    "http://127.0.0.1:"
                                            + destination.getAddress().getPort() + "/");
                    exchange.sendResponseHeaders(307, -1);
                }
            });
            try (final var shared = new HttpClientProducer()
                            .httpClient(configuration, new NativeProviderConfiguration(null, null));
                    final var view = shared.openSession(Set.of("X-Arbitrary"))) {
                final var request = HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + server.getAddress().getPort() + "/redirect"))
                        .header("X-Arbitrary", "secret")
                        .build();
                Assertions.assertEquals(HttpClient.Redirect.NORMAL, shared.followRedirects());
                Assertions.assertEquals(HttpClient.Redirect.NEVER, view.followRedirects());
                Assertions.assertEquals(307, view.send(request).statusCode());
                Assertions.assertEquals(
                        307,
                        view.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                                .join()
                                .statusCode());
                Assertions.assertEquals(
                        307,
                        view.sendAsync(
                                        request,
                                        HttpResponse.BodyHandlers.discarding(),
                                        (initial, push, acceptor) -> Assertions.fail("Unexpected push"))
                                .join()
                                .statusCode());
                Assertions.assertEquals(0, reached.get());
                Assertions.assertEquals(200, shared.send(request).statusCode());
                Assertions.assertEquals(1, reached.get());
            } finally {
                destination.stop(0);
            }
        }

        @Test
        void applicationCloseAbortsUnconsumedSessionBodies(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var bodyOpen = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            server.createContext("/open-stream", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(": open\n\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    bodyOpen.countDown();
                    try {
                        release.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            final var shared =
                    new HttpClientProducer().httpClient(configuration, new NativeProviderConfiguration(null, null));
            final var workers = Executors.newVirtualThreadPerTaskExecutor();
            try (final var view = shared.openSession(Set.of())) {
                final var request = HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + server.getAddress().getPort() + "/open-stream"))
                        .build();
                try (final var body = view.send(request, HttpResponse.BodyHandlers.ofInputStream())
                        .body()) {
                    assertTrue(body != null);
                    assertTrue(bodyOpen.await(5, TimeUnit.SECONDS));
                    workers.submit(shared::close).get(5, TimeUnit.SECONDS);
                    assertTrue(view.delegate().isTerminated());
                    assertThrows(IllegalStateException.class, () -> shared.openSession(Set.of()));
                }
            } finally {
                release.countDown();
                workers.shutdownNow();
                shared.close();
            }
        }

        @Test
        void sessionDebugDisabledProducesNoLogs(@Fusion final CodingAgentConfiguration configuration) {
            try (final var shared = new HttpClientProducer()
                            .httpClient(configuration, new NativeProviderConfiguration(null, null));
                    final var view = shared.openSession(Set.of())) {
                view.send(HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + server.getAddress().getPort() + "/"))
                        .build());
            }
            Assertions.assertEquals(0, logs.size());
        }

        @Test
        void nativeSocketComesFromExplicitConfiguration(@Fusion final CodingAgentConfiguration configuration) {
            final var config = configuration;
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new HttpClientProducer()
                            .httpClient(config, new NativeProviderConfiguration("relative", null)));
        }

        @Test
        void noProxyKeepsJdkDefaultSelection(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                Assertions.assertTrue(
                        client.proxy().isEmpty(), "no explicit proxy selector expected without proxy config");
            }
        }

        @Test
        void withoutCertificatesSelfSignedIsRejected(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var config = configuration;
            final var https = httpsServer();
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var resp = client.send(HttpRequest.newBuilder(URI.create(
                                "https://localhost:" + https.getAddress().getPort() + "/"))
                        .build());
                Assertions.fail("the self-signed server must be rejected without the custom certificate, got "
                        + resp.statusCode());
            } catch (final IllegalStateException expected) {
                // ExtendedHttpClient.send wraps the underlying SSLHandshakeException in an
                // IllegalStateException
                if (!(expected.getCause() instanceof SSLHandshakeException)) {
                    throw expected;
                }
            } finally {
                https.stop(0);
            }
        }
    }

    public static class DefaultsSources extends ConfigurationTestModule {
        public DefaultsSources() {
            super(Map.of());
        }
    }

    @Nested
    @FusionSupport(modules = SessionDebugSources.class)
    class SessionDebug {
        @Test
        void sessionDebugNeverLogsHeaderUrlOrEchoedSecrets(@Fusion final CodingAgentConfiguration configuration) {
            server.createContext("/secret-path", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Location", "https://example.test/?token=response-secret");
                    exchange.getResponseHeaders().set("X-Arbitrary", "response-header-secret");
                    final var body = "echoed-secret".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            final var config = configuration;
            try (final var shared =
                            new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null));
                    final var view = shared.openSession(Set.of("X-Arbitrary", "Authorization", "Cookie"))) {
                view.send(HttpRequest.newBuilder(URI.create("http://user:url-secret@127.0.0.1:"
                                + server.getAddress().getPort() + "/secret-path?token=query-secret"))
                        .header("x-arbitrary", "arbitrary-secret")
                        .header("Authorization", "Bearer auth-secret")
                        .header("Cookie", "cookie-secret")
                        .POST(HttpRequest.BodyPublishers.ofString("payload-secret"))
                        .build());
            }
            final var trace = logs.toString(StandardCharsets.UTF_8);
            assertTrue(trace.contains("Session MCP HTTP POST"), trace);
            assertTrue(trace.contains("HTTP status 200"), trace);
            assertTrue(trace.contains("******"), trace);
            assertFalse(trace.contains("secret"), trace);
        }
    }

    public static class SessionDebugSources extends ConfigurationTestModule {
        public SessionDebugSources() {
            super(Map.of("yca.httpClient.debug", "true", "yca.httpClient.headers", "X-Global=global-secret"));
        }
    }

    @Nested
    @FusionSupport(modules = CookiesSources.class)
    class Cookies {
        @Test
        void sessionInheritsCookiesAndReusesOneApplicationOwnedTransport(
                @Fusion final CodingAgentConfiguration configuration) {
            server.createContext("/set-cookie", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Set-Cookie", "route=shared; Path=/");
                    exchange.sendResponseHeaders(200, -1);
                }
            });
            server.createContext("/cookie", exchange -> {
                try (exchange) {
                    final var cookie =
                            String.valueOf(exchange.getRequestHeaders().getFirst("Cookie"));
                    final var bytes = cookie.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            final var config = configuration;
            final var shared = new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null));
            final HttpClient sessionTransport;
            try (shared) {
                final var root = "http://127.0.0.1:" + server.getAddress().getPort();
                shared.send(
                        HttpRequest.newBuilder(URI.create(root + "/set-cookie")).build());
                final var first = shared.openSession(Set.of());
                sessionTransport = first.delegate();
                try (first;
                        final var second = shared.openSession(Set.of())) {
                    Assertions.assertSame(first.delegate(), second.delegate());
                    Assertions.assertSame(
                            shared.cookieHandler().orElseThrow(),
                            first.cookieHandler().orElseThrow());
                    assertTrue(first.send(HttpRequest.newBuilder(URI.create(root + "/cookie"))
                                    .build())
                            .body()
                            .contains("route=shared"));
                }
                try (final var third = shared.openSession(Set.of())) {
                    Assertions.assertSame(first.delegate(), third.delegate());
                    Assertions.assertEquals(
                            200,
                            third.send(HttpRequest.newBuilder(URI.create(root + "/"))
                                            .build())
                                    .statusCode());
                }
                Assertions.assertEquals(
                        200,
                        shared.send(HttpRequest.newBuilder(URI.create(root + "/"))
                                        .build())
                                .statusCode());
            }
            assertTrue(sessionTransport.isTerminated(), "application close must close the lazy session transport");
            assertThrows(IllegalStateException.class, () -> shared.openSession(Set.of()));
        }
    }

    public static class CookiesSources extends ConfigurationTestModule {
        public CookiesSources() {
            super(Map.of("yca.httpClient.enableCookies", "true"));
        }
    }

    @Nested
    @FusionSupport(modules = CustomCertificateSources.class)
    class CustomCertificate {
        @Test
        void sessionCustomCertificateIsTrusted(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            final var https = httpsServer();
            try (final var shared =
                            new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null));
                    final var view = shared.openSession(Set.of())) {
                final var response = view.send(HttpRequest.newBuilder(URI.create(
                                "https://localhost:" + https.getAddress().getPort() + "/"))
                        .build());
                Assertions.assertEquals(200, response.statusCode());
            } finally {
                https.stop(0);
            }
        }

        @Test
        void customCertificateIsTrusted(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            final var https = httpsServer();
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var resp = client.send(HttpRequest.newBuilder(URI.create(
                                "https://localhost:" + https.getAddress().getPort() + "/"))
                        .build());
                Assertions.assertEquals(200, resp.statusCode(), "the custom CA must be trusted");
            } finally {
                https.stop(0);
            }
        }
    }

    public static class CustomCertificateSources extends ConfigurationTestModule {
        public CustomCertificateSources() {
            super(Map.of(
                    "yca.httpClient.certificates.importGlobalCertificate", "false",
                    "yca.httpClient.certificates.custom.length", "1",
                    "yca.httpClient.certificates.custom.0.pem", pem()));
        }
    }

    @Nested
    @FusionSupport(modules = ProxyAndTimeoutSources.class)
    class ProxyAndTimeout {
        @Test
        void sessionPreservesProxyTlsAndTimeoutSettings(@Fusion final CodingAgentConfiguration configuration) {
            final var config = configuration;
            try (final var shared =
                            new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null));
                    final var view = shared.openSession(Set.of())) {
                Assertions.assertSame(shared.proxy().orElseThrow(), view.proxy().orElseThrow());
                Assertions.assertSame(
                        shared.authenticator().orElseThrow(),
                        view.authenticator().orElseThrow());
                Assertions.assertSame(shared.sslContext(), view.sslContext());
                Assertions.assertEquals(shared.connectTimeout(), view.connectTimeout());
                Assertions.assertEquals(shared.version(), view.version());
                Assertions.assertArrayEquals(
                        shared.sslParameters().getProtocols(),
                        view.sslParameters().getProtocols());
                Assertions.assertArrayEquals(
                        shared.sslParameters().getCipherSuites(),
                        view.sslParameters().getCipherSuites());
            }
        }
    }

    public static class ProxyAndTimeoutSources extends ConfigurationTestModule {
        public ProxyAndTimeoutSources() {
            super(Map.of(
                    "yca.httpClient.proxy.host",
                    "proxy.example.test",
                    "yca.httpClient.proxy.port",
                    "3128",
                    "yca.httpClient.proxy.user",
                    "user",
                    "yca.httpClient.proxy.password",
                    "secret",
                    "yca.httpClient.connectTimeoutSeconds",
                    "17"));
        }
    }

    @Nested
    @FusionSupport(modules = DebugEnabledSources.class)
    class DebugEnabled {
        @Test
        void debugEnablesCurlLoggerWithPayload(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            final var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/echo";
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                client.send(HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer secret-token")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"a\":1}"))
                        .build());
            }
            final var trace = logs.toString(StandardCharsets.UTF_8);
            Assertions.assertTrue(trace.contains("curl -i -X POST"), () -> "missing curl post in: " + trace);
            Assertions.assertTrue(trace.contains(url), () -> "missing url in: " + trace);
            Assertions.assertTrue(trace.contains("--data-raw '{\"a\":1}'"), () -> "missing payload in: " + trace);
            assertFalse(trace.contains("secret-token"), () -> "authorization must be redacted in: " + trace);
            assertTrue(trace.contains("HTTP/1.1 200"), () -> "missing response line in: " + trace);
        }
    }

    public static class DebugEnabledSources extends ConfigurationTestModule {
        public DebugEnabledSources() {
            super(Map.of("yca.httpClient.debug", "true"));
        }
    }

    @Nested
    @FusionSupport(modules = DebugDisabledSources.class)
    class DebugDisabled {
        @Test
        void debugDisabledSkipsCurlLogger(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/echo";
                client.send(HttpRequest.newBuilder(URI.create(url))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"a\":1}"))
                        .build());
            }
            Assertions.assertEquals(0, logs.size(), () -> "no curl trace expected when debug disabled, got: " + logs);
        }
    }

    public static class DebugDisabledSources extends ConfigurationTestModule {
        public DebugDisabledSources() {
            super(Map.of("yca.httpClient.debug", "false"));
        }
    }

    @Nested
    @FusionSupport(modules = ProxyHostSources.class)
    class ProxyHost {
        @Test
        void proxyHostConfiguresSelector(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var selector = client.proxy().orElseThrow(() -> new AssertionError("proxy selector expected"));
                final var proxies = selector.select(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"));
                assertFalse(proxies.isEmpty(), "select() must return the configured proxy");
                final var address = proxies.getFirst().address();
                Assertions.assertEquals("proxy.example.com", ((InetSocketAddress) address).getHostString());
                Assertions.assertEquals(3128, ((InetSocketAddress) address).getPort());
            }
        }

        @Test
        void proxyWithoutUserLeavesAuthenticatorUnset(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                Assertions.assertTrue(
                        client.authenticator().isEmpty(), "no authenticator expected without proxy credentials");
            }
        }

        @Test
        void noProxyHostsBlankHostUriIsNoProxy(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var selector = client.proxy().orElseThrow(() -> new AssertionError("proxy selector expected"));
                assertTrue(isNoProxy(selector, URI.create("file:///tmp/x")), "a URI without host cannot be proxied");
            }
        }
    }

    public static class ProxyHostSources extends ConfigurationTestModule {
        public ProxyHostSources() {
            super(Map.of(
                    "yca.httpClient.proxy.host", "proxy.example.com",
                    "yca.httpClient.proxy.port", "3128"));
        }
    }

    @Nested
    @FusionSupport(modules = ProxyCredentialsSources.class)
    class ProxyCredentials {
        @Test
        void proxyCredentialsWireProxyAuthenticator(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            // a local fake HTTP proxy: challenges with 407 + Basic realm, accepts once the
            // client retries with the expected Proxy-Authorization header (JDK AuthenticationFilter)
            final var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            final var challenged = new AtomicInteger();
            final var expected =
                    "Basic " + Base64.getEncoder().encodeToString("alice:s3cret".getBytes(StandardCharsets.UTF_8));
            proxy.createContext("/", exchange -> {
                final var auth = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
                if (expected.equals(auth)) {
                    exchange.sendResponseHeaders(200, 2);
                    try (final var out = exchange.getResponseBody()) {
                        out.write("ok".getBytes(StandardCharsets.UTF_8));
                    }
                } else {
                    challenged.incrementAndGet();
                    exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
                    exchange.sendResponseHeaders(407, -1);
                    exchange.close();
                }
            });
            proxy.start();
            try {
                final var config =
                        withProxyPort(configuration, proxy.getAddress().getPort());
                try (final var client =
                        new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                    final var resp = client.send(HttpRequest.newBuilder(URI.create("http://test.invalid/"))
                            .build());
                    Assertions.assertEquals(200, resp.statusCode(), "the proxy must accept the authenticated retry");
                    Assertions.assertTrue(challenged.get() > 0, "the proxy must have challenged the client first");
                }
            } finally {
                proxy.stop(0);
            }
        }
    }

    public static class ProxyCredentialsSources extends ConfigurationTestModule {
        public ProxyCredentialsSources() {
            super(Map.of(
                    "yca.httpClient.proxy.host", "127.0.0.1",
                    "yca.httpClient.proxy.port", "3128",
                    "yca.httpClient.proxy.user", "alice",
                    "yca.httpClient.proxy.password", "s3cret"));
        }
    }

    @Nested
    @FusionSupport(modules = NoProxyPatternsSources.class)
    class NoProxyPatterns {
        @Test
        void noProxyHostsBypassConfiguredProxy(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var selector = client.proxy().orElseThrow(() -> new AssertionError("proxy selector expected"));
                assertTrue(isNoProxy(selector, "http://127.0.0.1:8080/path"), "exact host must bypass");
                assertTrue(
                        isNoProxy(selector, "http://api.internal.corp/"),
                        "leading-dot suffix must match the domain itself");
                assertTrue(isNoProxy(selector, "http://x.internal.corp/"), "leading-dot suffix must match sub-domains");
                assertTrue(
                        isNoProxy(selector, "https://a.b.wild.corp:8443/"),
                        "wildcard must match sub-domains over https");
                assertTrue(isNoProxy(selector, "http://foo.bar.corp/"), "multi-level wildcard must match");
                assertFalse(isNoProxy(selector, "http://example.com/"), "unlisted host must go through the proxy");
                assertFalse(isNoProxy(selector, "http://wild.corp/"), "*.wild.corp must not match the apex");
                assertFalse(isNoProxy(selector, "http://corp/"), "unrelated host must go through the proxy");
            }
        }
    }

    public static class NoProxyPatternsSources extends ConfigurationTestModule {
        public NoProxyPatternsSources() {
            super(Map.of(
                    "yca.httpClient.proxy.host",
                    "proxy.example.com",
                    "yca.httpClient.proxy.port",
                    "3128",
                    "yca.httpClient.proxy.noProxyHosts",
                    "127.0.0.1,.internal.corp,*.wild.corp,foo.*.corp"));
        }
    }

    @Nested
    @FusionSupport(modules = RepeatedNoProxySelectionsSources.class)
    class RepeatedNoProxySelections {
        @Test
        void noProxySelectorRepeatedSelectionsKeepMatchingSemantics(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var entries = List.of("API.EXAMPLE", ".internal.corp", "*.wild.corp", "foo.*.corp", "*corp*");
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var selector = client.proxy().orElseThrow();
                for (int i = 0; i < 3; i++) {
                    for (final var host : List.of(
                            "API.EXAMPLE",
                            "x.api.example",
                            "internal.corp",
                            "a.internal.corp",
                            "a.b.wild.corp",
                            "foo.bar.corp",
                            "mycorpservice",
                            "unlisted.example")) {
                        Assertions.assertEquals(
                                HttpClientProducer.matchesNoProxy(host, entries),
                                isNoProxy(selector, "https://" + host + "/"),
                                host);
                    }
                }
                assertTrue(isNoProxy(selector, URI.create("file:///tmp/no-host")));
            }
        }
    }

    public static class RepeatedNoProxySelectionsSources extends ConfigurationTestModule {
        public RepeatedNoProxySelectionsSources() {
            super(Map.of(
                    "yca.httpClient.proxy.host", "proxy.example.com",
                    "yca.httpClient.proxy.port", "3128",
                    "yca.httpClient.proxy.noProxyHosts", "API.EXAMPLE,.internal.corp,*.wild.corp,foo.*.corp,*corp*"));
        }
    }

    @Nested
    @FusionSupport(modules = CaseInsensitiveNoProxySources.class)
    class CaseInsensitiveNoProxy {
        @Test
        void noProxyHostsCaseInsensitive(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var selector = client.proxy().orElseThrow(() -> new AssertionError("proxy selector expected"));
                assertTrue(isNoProxy(selector, "http://api.internal.corp/"), "host matching must be case-insensitive");
            }
        }
    }

    public static class CaseInsensitiveNoProxySources extends ConfigurationTestModule {
        public CaseInsensitiveNoProxySources() {
            super(Map.of(
                    "yca.httpClient.proxy.host", "proxy.example.com",
                    "yca.httpClient.proxy.port", "3128",
                    "yca.httpClient.proxy.noProxyHosts", "API.INTERNAL.CORP"));
        }
    }

    @Nested
    @FusionSupport(modules = WildcardNoProxySources.class)
    class WildcardNoProxy {
        @Test
        void noProxyHostsWildcardOnlyBypassesEverything(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var config = configuration;
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var selector = client.proxy().orElseThrow(() -> new AssertionError("proxy selector expected"));
                assertTrue(isNoProxy(selector, "http://anything.example.com/"), "a lone * must bypass every host");
            }
        }
    }

    public static class WildcardNoProxySources extends ConfigurationTestModule {
        public WildcardNoProxySources() {
            super(Map.of(
                    "yca.httpClient.proxy.host", "proxy.example.com",
                    "yca.httpClient.proxy.port", "3128",
                    "yca.httpClient.proxy.noProxyHosts", "*"));
        }
    }

    @Nested
    @FusionSupport(modules = DirectProxyBypassSources.class)
    class DirectProxyBypass {
        @Test
        void noProxyHostsEndToEndBypassNeverReachesProxy(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            // a local fake proxy that counts every request it receives
            final var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            final var proxied = new AtomicInteger();
            proxy.createContext("/", exchange -> {
                proxied.incrementAndGet();
                exchange.sendResponseHeaders(502, -1);
                exchange.close();
            });
            proxy.start();
            try {
                final var config =
                        withProxyPort(configuration, proxy.getAddress().getPort());
                final var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/direct";
                try (final var client =
                        new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                    final var resp =
                            client.send(HttpRequest.newBuilder(URI.create(url)).build());
                    Assertions.assertEquals(200, resp.statusCode(), "the request must reach the real server directly");
                }
                Assertions.assertEquals(0, proxied.get(), "the proxy must never see a bypassed request");
            } finally {
                proxy.stop(0);
            }
        }
    }

    public static class DirectProxyBypassSources extends ConfigurationTestModule {
        public DirectProxyBypassSources() {
            super(Map.of(
                    "yca.httpClient.proxy.host", "127.0.0.1",
                    "yca.httpClient.proxy.port", "3128",
                    "yca.httpClient.proxy.noProxyHosts", "127.0.0.1"));
        }
    }

    @Nested
    @FusionSupport(modules = MalformedCertificateSources.class)
    class MalformedCertificate {
        @Test
        void customCertificateMalformedFailsOnClientCreation(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var config = configuration;
            assertThrows(
                    IllegalStateException.class,
                    () -> new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null)),
                    "a malformed PEM must fail the client creation loudly");
        }
    }

    public static class MalformedCertificateSources extends ConfigurationTestModule {
        public MalformedCertificateSources() {
            super(Map.of(
                    "yca.httpClient.certificates.importGlobalCertificate", "false",
                    "yca.httpClient.certificates.custom.length", "1",
                    "yca.httpClient.certificates.custom.0.pem", "not-a-pem"));
        }
    }

    @Nested
    @FusionSupport(modules = GlobalAndCustomCertificatesSources.class)
    class GlobalAndCustomCertificates {
        @Test
        void importGlobalCertificateWithCustomPemIsTrusted(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var config = configuration;
            final var https = httpsServer();
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var resp = client.send(HttpRequest.newBuilder(URI.create(
                                "https://localhost:" + https.getAddress().getPort() + "/"))
                        .build());
                Assertions.assertEquals(200, resp.statusCode(), "global store + custom cert must be trusted");
            } finally {
                https.stop(0);
            }
        }
    }

    public static class GlobalAndCustomCertificatesSources extends ConfigurationTestModule {
        public GlobalAndCustomCertificatesSources() {
            super(Map.of(
                    "yca.httpClient.certificates.importGlobalCertificate", "true",
                    "yca.httpClient.certificates.custom.length", "1",
                    "yca.httpClient.certificates.custom.0.pem", pem()));
        }
    }

    @Nested
    @FusionSupport(modules = TlsCheckDisabledSources.class)
    class TlsCheckDisabled {
        @Test
        void disableTlsCheckOverridesCertificateConfig(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var config = configuration;
            final var https = httpsServer();
            try (final var client =
                    new HttpClientProducer().httpClient(config, new NativeProviderConfiguration(null, null))) {
                final var resp = client.send(HttpRequest.newBuilder(URI.create(
                                "https://localhost:" + https.getAddress().getPort() + "/"))
                        .build());
                Assertions.assertEquals(200, resp.statusCode(), "disableTlsCheck must win over the certificates group");
            } finally {
                https.stop(0);
            }
        }
    }

    public static class TlsCheckDisabledSources extends ConfigurationTestModule {
        public TlsCheckDisabledSources() {
            super(Map.of(
                    "yca.httpClient.disableTlsCheck", "true",
                    "yca.httpClient.certificates.importGlobalCertificate", "false",
                    "yca.httpClient.certificates.custom.length", "0"));
        }
    }

    private static CodingAgentConfiguration withProxyPort(final CodingAgentConfiguration baseline, final int port) {
        final var http = baseline.httpClient();
        final var proxy = http.proxy();
        final var configured = new HttpClientConfiguration(
                http.headers(),
                http.disableTlsCheck(),
                http.enableCookies(),
                http.version(),
                http.connectTimeoutSeconds(),
                http.debug(),
                new HttpClientProxyConfiguration(
                        proxy.host(), port, proxy.user(), proxy.password(), proxy.noProxyHosts()),
                http.certificates());
        return new CodingAgentConfiguration(
                baseline.storageHome(),
                baseline.home(),
                baseline.workingDir(),
                baseline.projectDir(),
                baseline.provider(),
                baseline.model(),
                baseline.llm(),
                baseline.compaction(),
                baseline.pruning(),
                baseline.compression(),
                baseline.memory(),
                baseline.todos(),
                baseline.optimize(),
                baseline.permissions(),
                baseline.sandbox(),
                baseline.mcp(),
                baseline.mavenRepositoryKnowledge(),
                baseline.structuralCodeGraph(),
                baseline.sessions(),
                baseline.skills(),
                baseline.agents(),
                baseline.mode(),
                configured,
                baseline.tools(),
                baseline.subagents(),
                baseline.schedulerThreads(),
                baseline.metrics(),
                baseline.maxLineLength(),
                baseline.resumeAliases(),
                baseline.slashcommands(),
                baseline.prompt(),
                baseline.labels(),
                baseline.logging(),
                baseline.hooks(),
                baseline.notifications(),
                baseline.secrets(),
                null,
                baseline.vault(),
                baseline.acp());
    }
}
