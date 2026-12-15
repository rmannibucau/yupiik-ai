/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.opentelemetry;

import static io.yupiik.ia.agent.core.opentelemetry.OpenTelemetryClient.Signal.*;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.OpenTelemetryConfiguration;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProtocolException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class OpenTelemetryClientTest {
    private static final Duration WAIT = Duration.ofSeconds(5);

    @Nested
    @FusionSupport(modules = EnabledModule.class)
    class Enabled {
        @Test
        void simultaneousOrdinaryOffersAreBothAccepted(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http);
                    final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var start = new CountDownLatch(1);
                final var offers = new ArrayList<Future<Boolean>>();
                for (int i = 0; i < 2; i++) {
                    offers.add(executor.submit(() -> {
                        start.await();
                        return client.offer(TRACES, Map.of());
                    }));
                }
                start.countDown();
                for (final var offer : offers) {
                    assertTrue(offer.get(5, TimeUnit.SECONDS));
                }
                http.next().respond(200, Map.of());
                http.next().respond(200, Map.of());
                assertTrue(client.flush(WAIT));
                assertEquals(2, client.diagnostics().accepted());
            }
        }

        @Test
        void partialRejectionsAreCountedWithoutMessagesOrRetries(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                final var fields =
                        Map.of(TRACES, "rejectedSpans", LOGS, "rejectedLogRecords", METRICS, "rejectedDataPoints");
                for (final var signal : OpenTelemetryClient.Signal.values()) {
                    assertTrue(client.offer(signal, Map.of()));
                    http.next()
                            .respond(
                                    200,
                                    Map.of(),
                                    "{\"partialSuccess\":{\"" + fields.get(signal)
                                            + "\":\"3\",\"errorMessage\":\"secret diagnostic\"}}");
                    assertTrue(client.flush(WAIT));
                }
                assertEquals(3, client.diagnostics().rejectedSpans());
                assertEquals(3, client.diagnostics().rejectedLogs());
                assertEquals(3, client.diagnostics().rejectedMetrics());
                assertEquals(3, client.diagnostics().failed());
                assertEquals(0, client.diagnostics().exported());
                assertEquals(0, client.diagnostics().retries());
                assertFalse(client.diagnostics().toString().contains("secret"));
                assertTrue(http.sent.isEmpty());
            }
        }

        @Test
        void invalidAndOversizedSuccessBodiesAreTerminal(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                final var invalid = List.of(
                        "",
                        "not-json",
                        "[]",
                        "{}{}",
                        "{\"partialSuccess\":[]}",
                        "{\"partialSuccess\":{\"errorMessage\":123}}",
                        "{\"partialSuccess\":{\"rejectedSpans\":-1}}",
                        "{\"partialSuccess\":{\"rejectedSpans\":\"invalid\"}}",
                        "[".repeat(33) + "0" + "]".repeat(33),
                        " ".repeat(65537));
                for (final var body : invalid) {
                    assertTrue(client.offer(TRACES, Map.of()));
                    final var exchange = http.next();
                    exchange.respond(200, Map.of(), body);
                    assertTrue(client.flush(WAIT));
                    assertEquals(body.length() > 65536, exchange.cancelledBody);
                }
                assertEquals(invalid.size(), client.diagnostics().failed());
                assertEquals(invalid.size(), client.diagnostics().invalidResponses());
                assertEquals(0, client.diagnostics().retries());
                assertTrue(http.sent.isEmpty());
                assertTrue(client.offer(TRACES, Map.of()));
                http.next()
                        .respond(
                                200,
                                Map.of(),
                                "{\"partialSuccess\":{\"rejectedSpans\":0,\"errorMessage\":\"private warning\"}}");
                assertTrue(client.flush(WAIT));
                assertEquals(1, client.diagnostics().exported());
                assertTrue(client.offer(TRACES, Map.of()));
                http.next().respond(200, Map.of(), "{}" + " ".repeat(65534));
                assertTrue(client.flush(WAIT));
                assertEquals(2, client.diagnostics().exported());
            }
        }

        @Test
        void parsingRunsOffCallbackThreadWithoutHoldingAdmissionMutex(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var parsing = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var caller = Thread.currentThread();
            final var parsingThread = new CompletableFuture<Thread>();
            final var intercepted = (JsonMapper) Proxy.newProxyInstance(
                    JsonMapper.class.getClassLoader(), new Class<?>[] {JsonMapper.class}, (proxy, method, args) -> {
                        if (method.getName().equals("fromString")) {
                            parsingThread.complete(Thread.currentThread());
                            parsing.countDown();
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                        }
                        return method.invoke(mapper, args);
                    });
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, intercepted, http)) {
                assertTrue(client.offer(TRACES, Map.of()));
                http.next().respond(200, Map.of());
                assertTrue(parsing.await(5, TimeUnit.SECONDS));
                assertNotSame(caller, parsingThread.join());
                // The parser is paused; offers still acquire the short state mutex and remain queue-bounded.
                assertTrue(client.offer(LOGS, Map.of()));
                assertTrue(client.offer(LOGS, Map.of()));
                assertFalse(client.offer(LOGS, Map.of()));
                release.countDown();
                http.next().respond(200, Map.of());
                http.next().respond(200, Map.of());
                assertTrue(client.flush(WAIT));
            } finally {
                release.countDown();
            }
        }

        @Test
        void gzipOffThreadSnapshotAndSignalOverrides(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            final var caller = Thread.currentThread();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                final var values = new ArrayList<>(List.of("original"));
                assertTrue(client.offer(TRACES, Map.of("resourceSpans", values)));
                values.set(0, "changed");
                final var traces = http.next();
                assertNotSame(caller, traces.thread);
                assertEquals(
                        "http://localhost:4318/base/v1/traces",
                        traces.request.uri().toString());
                assertEquals(
                        "application/json",
                        traces.request.headers().firstValue("Content-Type").orElseThrow());
                assertEquals(
                        "gzip",
                        traces.request.headers().firstValue("Content-Encoding").orElseThrow());
                assertEquals(
                        "one+two three",
                        traces.request.headers().firstValue("X-Common").orElseThrow());
                try (final var gzip = new GZIPInputStream(new ByteArrayInputStream(body(traces.request)))) {
                    assertEquals(
                            "{\"resourceSpans\":[\"original\"]}",
                            new String(gzip.readAllBytes(), StandardCharsets.UTF_8));
                }
                traces.respond(200, Map.of());
                assertTrue(client.offer(LOGS, Map.of("resourceLogs", List.of())));
                final var logs = http.next();
                assertEquals(
                        "http://localhost:4318/custom-logs", logs.request.uri().toString());
                assertEquals(
                        "log-token", logs.request.headers().firstValue("X-Logs").orElseThrow());
                assertTrue(logs.request.headers().firstValue("X-Common").isEmpty());
                assertTrue(logs.request.timeout().orElseThrow().compareTo(Duration.ofMillis(123)) <= 0);
                logs.respond(200, Map.of());
                assertTrue(client.offer(METRICS, Map.of("resourceMetrics", List.of())));
                final var metrics = http.next();
                assertEquals("/base/v1/metrics", metrics.request.uri().getPath());
                metrics.respond(204, Map.of());
                assertTrue(client.flush(WAIT));
                assertEquals(3, client.diagnostics().exported());
                assertEquals(0, client.diagnostics().failed());
            }
            assertFalse(http.closed);
        }

        @Test
        void itemBoundsIncludeInflightAndQueuesAreFair(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                assertTrue(client.offer(TRACES, Map.of()));
                final var first = http.next();
                assertTrue(client.offer(TRACES, Map.of()));
                assertFalse(client.offer(TRACES, Map.of()));
                assertTrue(client.offer(LOGS, Map.of()));
                assertTrue(client.offer(METRICS, Map.of()));
                assertTrue(http.sent.isEmpty(), "max inflight is one");
                first.respond(200, Map.of());
                final var logs = http.next();
                assertEquals("/custom-logs", logs.request.uri().getPath());
                logs.respond(200, Map.of());
                final var metrics = http.next();
                assertEquals("/base/v1/metrics", metrics.request.uri().getPath());
                metrics.respond(200, Map.of());
                final var traces = http.next();
                assertEquals("/base/v1/traces", traces.request.uri().getPath());
                traces.respond(200, Map.of());
                assertTrue(client.flush(WAIT));
                assertEquals(4, client.diagnostics().exported());
                assertEquals(1, client.diagnostics().rejected());
            }
        }

        @Test
        void bytesBoundAndInvalidEnvelopes(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper)
                throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                // Conservative size 624: fits one 1024-byte envelope but not two in the 1024-byte signal queue.
                assertTrue(client.offer(TRACES, Map.of("x", "a".repeat(100))));
                final var first = http.next();
                assertFalse(client.offer(TRACES, Map.of("x", "a".repeat(100))));
                assertFalse(client.offer(TRACES, Map.of("x", "a".repeat(1000))));
                assertFalse(client.offer(TRACES, Map.of("x", Double.NaN)));
                assertFalse(client.offer(TRACES, Map.of("x", new Object())));
                final var cycle = new ArrayList<>();
                cycle.add(cycle);
                assertFalse(client.offer(TRACES, Map.of("x", cycle)));
                assertFalse(client.offer(null, Map.of()));
                first.respond(200, Map.of());
                assertTrue(client.flush(WAIT));
                assertTrue(client.offer(TRACES, Map.of("x", "a".repeat(100))));
                http.next().respond(200, Map.of());
                assertTrue(client.flush(WAIT));
                assertEquals(6, client.diagnostics().rejected());
            }
        }

        @Test
        void retriesOnlyTransientFailuresWithFiniteAttempts(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                for (final int status : List.of(429, 502, 503, 504)) {
                    assertTrue(client.offer(TRACES, Map.of()));
                    http.next().respond(status, Map.of("Retry-After", List.of("0")));
                    http.next().respond(200, Map.of());
                    assertTrue(client.flush(WAIT));
                }
                assertTrue(client.offer(TRACES, Map.of()));
                http.next().result.completeExceptionally(new IOException("secret must not reach diagnostics"));
                http.next().respond(200, Map.of());
                assertTrue(client.flush(WAIT));
                for (final int status : List.of(400, 401, 403, 404, 408, 500, 501, 307)) {
                    assertTrue(client.offer(TRACES, Map.of()));
                    http.next().respond(status, Map.of());
                    assertTrue(client.flush(WAIT));
                    assertTrue(http.sent.isEmpty());
                }
                assertTrue(client.offer(TRACES, Map.of()));
                for (int i = 0; i < 3; i++) {
                    http.next().respond(503, Map.of("Retry-After", List.of("invalid")));
                }
                assertTrue(client.flush(WAIT));
                assertEquals(7, client.diagnostics().retries());
                assertEquals(5, client.diagnostics().exported());
                assertEquals(9, client.diagnostics().failed());
                assertFalse(client.diagnostics().toString().contains("secret"));
            }
        }

        @Test
        void retryAfterSecondsAndHttpDateCannotExceedTotalDeadline(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                final var futureDate =
                        ZonedDateTime.now(ZoneOffset.UTC).plusDays(1).format(DateTimeFormatter.RFC_1123_DATE_TIME);
                for (final var delay : List.of("86400", futureDate, "9223372036854775807")) {
                    assertTrue(client.offer(TRACES, Map.of()));
                    http.next().respond(503, Map.of("Retry-After", List.of(delay)));
                    assertTrue(client.flush(WAIT));
                    assertTrue(http.sent.isEmpty());
                }
                assertEquals(0, client.diagnostics().retries());
                assertEquals(3, client.diagnostics().failed());
            }
        }

        @Test
        void noRetryOnTlsOrProgrammingFailureOrSuccessfulPartialResponse(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                for (final var failure : List.of(
                        new SSLHandshakeException("private"),
                        new IllegalArgumentException("private"),
                        new ProtocolException("private"))) {
                    assertTrue(client.offer(LOGS, Map.of()));
                    http.next().result.completeExceptionally(failure);
                    assertTrue(client.flush(WAIT));
                    assertTrue(http.sent.isEmpty());
                }
                // A full successful response is terminal too.
                assertTrue(client.offer(LOGS, Map.of()));
                http.next().respond(200, Map.of());
                assertTrue(client.flush(WAIT));
                assertEquals(0, client.diagnostics().retries());
                assertEquals(3, client.diagnostics().failed());
                assertEquals(1, client.diagnostics().exported());
            }
        }

        @Test
        void finiteFlushAndCloseCancelWithoutClosingBorrowedTransport(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            final var client = new OpenTelemetryClient(config, mapper, http);
            try {
                assertTrue(client.offer(METRICS, Map.of()));
                final var request = http.next();
                // Queue publication precedes sendAsync returning its future to the client.
                assertTrue(request.registered.await(5, TimeUnit.SECONDS));
                assertFalse(client.flush(Duration.ZERO));
                client.close();
                assertTrue(request.result.isCancelled());
                assertTrue(client.flush(Duration.ZERO));
                assertFalse(client.offer(METRICS, Map.of()));
                assertFalse(http.closed);
                assertEquals(1, client.diagnostics().failed());
            } finally {
                client.close();
            }
        }

        @Test
        void closeCancelsFutureReturnedAfterBorrowedTransportFinishesSynchronously(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            http.returnGate = new CompletableFuture<>();
            final var client = new OpenTelemetryClient(config, mapper, http);
            try {
                assertTrue(client.offer(METRICS, Map.of()));
                final var request = http.next();
                assertEquals(1, request.registered.getCount());
                assertFalse(client.flush(Duration.ZERO));
                client.close();
                // A borrowed interceptor has not returned a future that the client can cancel yet.
                assertFalse(request.result.isDone());
                assertTrue(client.flush(Duration.ZERO));
                assertFalse(client.offer(METRICS, Map.of()));
                http.returnGate.complete(null);
                assertTrue(request.cancelled.await(5, TimeUnit.SECONDS));
                assertTrue(request.result.isCancelled());
                assertFalse(http.closed);
                assertEquals(1, client.diagnostics().failed());
            } finally {
                http.returnGate.complete(null);
                client.close();
            }
        }

        @Test
        void disabledAndNoneAndInvalidConfiguration(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var disabled = new OpenTelemetryClient(
                    variant(config, true, "http/json", "gzip", config.exportDeadline()), mapper, http)) {
                assertFalse(disabled.offer(TRACES, Map.of()));
                assertTrue(disabled.flush(Duration.ZERO));
                assertTrue(http.sent.isEmpty());
            }
            try (final var none = new OpenTelemetryClient(
                    variant(config, false, "http/json", "none", config.exportDeadline()), mapper, http)) {
                assertTrue(none.offer(TRACES, Map.of("x", "y")));
                final var request = http.next();
                assertTrue(
                        request.request.headers().firstValue("Content-Encoding").isEmpty());
                assertEquals("{\"x\":\"y\"}", new String(body(request.request), StandardCharsets.UTF_8));
                request.respond(200, Map.of());
                assertTrue(none.flush(WAIT));
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new OpenTelemetryClient(
                            variant(config, false, "grpc", "gzip", config.exportDeadline()), mapper, http));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new OpenTelemetryClient(
                            variant(config, false, "http/json", "br", config.exportDeadline()), mapper, http));
        }

        @Test
        void totalLifetimeExpiresUnresponsiveRequests(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) {
            final var http = new Transport();
            try (final var client =
                    new OpenTelemetryClient(variant(config, false, "http/json", "none", 1), mapper, http)) {
                assertTrue(client.offer(TRACES, Map.of()));
                assertTrue(client.flush(WAIT));
                assertEquals(1, client.diagnostics().failed());
                assertEquals(0, client.diagnostics().retries());
                final var request = http.sent.poll();
                if (request != null) {
                    assertTrue(request.result.isCancelled());
                }
            }
        }
    }

    @Nested
    @FusionSupport(modules = LifetimeModule.class)
    class LifetimeLimits {
        @Test
        void commonAndLogAndMetricProcessorTimeoutsBoundAllAttempts(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                final var limits = Map.of(TRACES, 1000L, LOGS, 700L, METRICS, 800L);
                for (final var signal : OpenTelemetryClient.Signal.values()) {
                    assertTrue(client.offer(signal, Map.of()));
                    final var request = http.next();
                    assertTrue(request.request.timeout().orElseThrow().compareTo(Duration.ofMillis(limits.get(signal)))
                            < 0);
                    request.respond(503, Map.of("Retry-After", List.of("86400")));
                    assertTrue(client.flush(WAIT));
                }
                assertEquals(3, client.diagnostics().failed());
                assertEquals(0, client.diagnostics().retries());
            }
        }

        @Test
        void nextAttemptUsesRemainingLifetimeNotFreshTimeout(
                @Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                assertTrue(client.offer(TRACES, Map.of()));
                final var first = http.next();
                first.respond(503, Map.of());
                final var second = http.next();
                assertTrue(second.request
                                .timeout()
                                .orElseThrow()
                                .compareTo(first.request.timeout().orElseThrow())
                        < 0);
                second.respond(200, Map.of());
                assertTrue(client.flush(WAIT));
                assertEquals(1, client.diagnostics().retries());
            }
        }
    }

    public static class LifetimeModule extends ConfigurationTestModule {
        public LifetimeModule() {
            super(Map.ofEntries(
                    Map.entry("otel.sdk.disabled", "false"),
                    Map.entry("otel.exporter.otlp.timeout", "1000"),
                    Map.entry("otel.bsp.export.timeout", "2000"),
                    Map.entry("otel.exporter.otlp.logs.timeout", "2000"),
                    Map.entry("otel.blrp.export.timeout", "700"),
                    Map.entry("otel.exporter.otlp.metrics.timeout", "2000"),
                    Map.entry("otel.metric.export.timeout", "800"),
                    Map.entry("otel.exporter.otlp.yca.retry.initial.delay", "1"),
                    Map.entry("otel.exporter.otlp.yca.retry.max.delay", "1"),
                    Map.entry("otel.exporter.otlp.yca.close.timeout", "0")));
        }
    }

    @Nested
    @FusionSupport(modules = BspLimitModule.class)
    class BspLimit {
        @Test
        void traceProcessorLimitsTotalLifetime(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper)
                throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                assertTrue(client.offer(TRACES, Map.of()));
                final var request = http.next();
                assertTrue(request.request.timeout().orElseThrow().compareTo(Duration.ofMillis(900)) < 0);
                request.respond(503, Map.of("Retry-After", List.of("1")));
                assertTrue(client.flush(WAIT));
                assertEquals(0, client.diagnostics().retries());
            }
        }
    }

    public static class BspLimitModule extends ConfigurationTestModule {
        public BspLimitModule() {
            super(Map.of(
                    "otel.sdk.disabled",
                    "false",
                    "otel.exporter.otlp.timeout",
                    "2000",
                    "otel.bsp.export.timeout",
                    "900",
                    "otel.exporter.otlp.yca.close.timeout",
                    "0"));
        }
    }

    @Nested
    @FusionSupport(modules = SignalOverridesModule.class)
    class SignalOverrides {
        @Test
        void compressionIsSelectedPerSignal(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper)
                throws Exception {
            final var http = new Transport();
            try (final var client = new OpenTelemetryClient(config, mapper, http)) {
                for (final var signal : OpenTelemetryClient.Signal.values()) {
                    assertTrue(client.offer(signal, Map.of()));
                    final var request = http.next();
                    assertEquals(
                            signal == LOGS ? Optional.of("gzip") : Optional.empty(),
                            request.request.headers().firstValue("Content-Encoding"));
                    request.respond(200, Map.of());
                    assertTrue(client.flush(WAIT));
                }
            }
        }
    }

    public static class SignalOverridesModule extends ConfigurationTestModule {
        public SignalOverridesModule() {
            super(Map.ofEntries(
                    Map.entry("otel.sdk.disabled", "false"),
                    Map.entry("otel.exporter.otlp.traces.protocol", "http/json"),
                    Map.entry("otel.exporter.otlp.logs.protocol", "http/json"),
                    Map.entry("otel.exporter.otlp.metrics.protocol", "http/json"),
                    Map.entry("otel.exporter.otlp.traces.compression", "none"),
                    Map.entry("otel.exporter.otlp.logs.compression", "gzip"),
                    Map.entry("otel.exporter.otlp.metrics.compression", "none"),
                    Map.entry("otel.exporter.otlp.yca.close.timeout", "0")));
        }
    }

    @Nested
    @FusionSupport(modules = InvalidTracesProtocolModule.class)
    class InvalidTracesProtocol {
        @Test
        void rejectsUnsupportedSignalSetting(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) {
            assertThrows(
                    IllegalArgumentException.class, () -> new OpenTelemetryClient(config, mapper, new Transport()));
        }
    }

    public static class InvalidTracesProtocolModule extends ConfigurationTestModule {
        public InvalidTracesProtocolModule() {
            super(Map.of("otel.exporter.otlp.traces.protocol", "grpc"));
        }
    }

    @Nested
    @FusionSupport(modules = InvalidTracesCompressionModule.class)
    class InvalidTracesCompression {
        @Test
        void rejectsUnsupportedSignalSetting(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) {
            assertThrows(
                    IllegalArgumentException.class, () -> new OpenTelemetryClient(config, mapper, new Transport()));
        }
    }

    public static class InvalidTracesCompressionModule extends ConfigurationTestModule {
        public InvalidTracesCompressionModule() {
            super(Map.of("otel.exporter.otlp.traces.compression", "br"));
        }
    }

    @Nested
    @FusionSupport(modules = InvalidLogsProtocolModule.class)
    class InvalidLogsProtocol {
        @Test
        void rejectsUnsupportedSignalSetting(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) {
            assertThrows(
                    IllegalArgumentException.class, () -> new OpenTelemetryClient(config, mapper, new Transport()));
        }
    }

    public static class InvalidLogsProtocolModule extends ConfigurationTestModule {
        public InvalidLogsProtocolModule() {
            super(Map.of("otel.exporter.otlp.logs.protocol", "grpc"));
        }
    }

    @Nested
    @FusionSupport(modules = InvalidLogsCompressionModule.class)
    class InvalidLogsCompression {
        @Test
        void rejectsUnsupportedSignalSetting(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) {
            assertThrows(
                    IllegalArgumentException.class, () -> new OpenTelemetryClient(config, mapper, new Transport()));
        }
    }

    public static class InvalidLogsCompressionModule extends ConfigurationTestModule {
        public InvalidLogsCompressionModule() {
            super(Map.of("otel.exporter.otlp.logs.compression", "br"));
        }
    }

    @Nested
    @FusionSupport(modules = InvalidMetricsProtocolModule.class)
    class InvalidMetricsProtocol {
        @Test
        void rejectsUnsupportedSignalSetting(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) {
            assertThrows(
                    IllegalArgumentException.class, () -> new OpenTelemetryClient(config, mapper, new Transport()));
        }
    }

    public static class InvalidMetricsProtocolModule extends ConfigurationTestModule {
        public InvalidMetricsProtocolModule() {
            super(Map.of("otel.exporter.otlp.metrics.protocol", "grpc"));
        }
    }

    @Nested
    @FusionSupport(modules = InvalidMetricsCompressionModule.class)
    class InvalidMetricsCompression {
        @Test
        void rejectsUnsupportedSignalSetting(@Fusion final OpenTelemetryConfiguration config, final JsonMapper mapper) {
            assertThrows(
                    IllegalArgumentException.class, () -> new OpenTelemetryClient(config, mapper, new Transport()));
        }
    }

    public static class InvalidMetricsCompressionModule extends ConfigurationTestModule {
        public InvalidMetricsCompressionModule() {
            super(Map.of("otel.exporter.otlp.metrics.compression", "br"));
        }
    }

    private OpenTelemetryConfiguration variant(
            final OpenTelemetryConfiguration c,
            final boolean disabled,
            final String protocol,
            final String compression,
            final long deadline) {
        return new OpenTelemetryConfiguration(
                disabled,
                c.serviceName(),
                c.resourceAttributes(),
                c.endpoint(),
                protocol,
                compression,
                c.headers(),
                c.timeout(),
                c.tracesEndpoint(),
                c.tracesProtocol(),
                c.tracesCompression(),
                c.tracesHeaders(),
                c.tracesTimeout(),
                c.logsEndpoint(),
                c.logsProtocol(),
                c.logsCompression(),
                c.logsHeaders(),
                c.logsTimeout(),
                c.metricsEndpoint(),
                c.metricsProtocol(),
                c.metricsCompression(),
                c.metricsHeaders(),
                c.metricsTimeout(),
                c.bspScheduleDelay(),
                c.bspMaxQueueSize(),
                c.bspMaxExportBatchSize(),
                c.bspExportTimeout(),
                c.blrpScheduleDelay(),
                c.blrpMaxQueueSize(),
                c.blrpMaxExportBatchSize(),
                c.blrpExportTimeout(),
                c.metricExportInterval(),
                c.metricExportTimeout(),
                c.queueItems(),
                c.queueBytes(),
                c.maxPayloadBytes(),
                c.maxInflight(),
                c.maxAttempts(),
                deadline,
                c.retryInitialDelay(),
                c.retryMaxDelay(),
                c.closeTimeout());
    }

    private byte[] body(final HttpRequest request) {
        final var bytes = new ByteArrayOutputStream();
        final var done = new CompletableFuture<byte[]>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final ByteBuffer item) {
                final var buffer = new byte[item.remaining()];
                item.get(buffer);
                bytes.writeBytes(buffer);
            }

            @Override
            public void onError(final Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(bytes.toByteArray());
            }
        });
        return done.join();
    }

    public static class EnabledModule extends ConfigurationTestModule {
        public EnabledModule() {
            super(Map.ofEntries(
                    Map.entry("otel.sdk.disabled", "false"),
                    Map.entry("otel.exporter.otlp.endpoint", "http://localhost:4318/base/"),
                    Map.entry("otel.exporter.otlp.headers", "X-Common=one+two%20three"),
                    Map.entry("otel.exporter.otlp.logs.endpoint", "http://localhost:4318/custom-logs"),
                    Map.entry("otel.exporter.otlp.logs.headers", "X-Logs=log-token"),
                    Map.entry("otel.exporter.otlp.logs.timeout", "123"),
                    Map.entry("otel.exporter.otlp.yca.queue.items", "2"),
                    Map.entry("otel.exporter.otlp.yca.queue.bytes", "1024"),
                    Map.entry("otel.exporter.otlp.yca.max.payload.bytes", "1024"),
                    Map.entry("otel.exporter.otlp.yca.max.inflight", "1"),
                    Map.entry("otel.exporter.otlp.yca.max.attempts", "3"),
                    Map.entry("otel.exporter.otlp.yca.retry.initial.delay", "1"),
                    Map.entry("otel.exporter.otlp.yca.retry.max.delay", "1"),
                    Map.entry("otel.exporter.otlp.yca.close.timeout", "0")));
        }
    }

    private static final class Transport extends HttpClient {
        private final LinkedBlockingQueue<Exchange> sent = new LinkedBlockingQueue<>();
        private CompletableFuture<Void> returnGate = CompletableFuture.completedFuture(null);
        private boolean closed;

        private Exchange next() throws InterruptedException {
            final var exchange = sent.poll(5, TimeUnit.SECONDS);
            assertNotNull(exchange, "Expected an async HTTP request");
            return exchange;
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.of(Duration.ofSeconds(1));
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }

        @Override
        public <T> HttpResponse<T> send(final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            throw new AssertionError("Synchronous HTTP must never be used");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            final var exchange =
                    new Exchange(request, Thread.currentThread(), (HttpResponse.BodyHandler<byte[]>) handler);
            sent.add(exchange);
            returnGate.join();
            return (CompletableFuture<HttpResponse<T>>) (CompletableFuture<?>) exchange.result;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request,
                final HttpResponse.BodyHandler<T> handler,
                final HttpResponse.PushPromiseHandler<T> push) {
            return sendAsync(request, handler);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class Exchange {
        private final HttpRequest request;
        private final Thread thread;
        private final HttpResponse.BodyHandler<byte[]> handler;
        private boolean cancelledBody;
        private final CountDownLatch registered = new CountDownLatch(1);
        private final CountDownLatch cancelled = new CountDownLatch(1);
        private final CompletableFuture<HttpResponse<byte[]>> result = new CompletableFuture<>() {
            @Override
            public CompletableFuture<HttpResponse<byte[]>> whenComplete(
                    final BiConsumer<? super HttpResponse<byte[]>, ? super Throwable> action) {
                final var completion = super.whenComplete(action);
                registered.countDown();
                return completion;
            }

            @Override
            public boolean cancel(final boolean mayInterruptIfRunning) {
                final var result = super.cancel(mayInterruptIfRunning);
                cancelled.countDown();
                return result;
            }
        };

        private Exchange(
                final HttpRequest request, final Thread thread, final HttpResponse.BodyHandler<byte[]> handler) {
            this.handler = handler;
            this.request = request;
            this.thread = thread;
        }

        private void respond(final int status, final Map<String, List<String>> headers) {
            respond(status, headers, "{}");
        }

        private void respond(final int status, final Map<String, List<String>> headers, final String text) {
            final var subscriber = handler.apply(new HttpResponse.ResponseInfo() {
                @Override
                public int statusCode() {
                    return status;
                }

                @Override
                public HttpHeaders headers() {
                    return HttpHeaders.of(headers, (key, value) -> true);
                }

                @Override
                public HttpClient.Version version() {
                    return HttpClient.Version.HTTP_1_1;
                }
            });
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(final long count) {
                    /* Test supplies a controlled body batch below. */
                }

                @Override
                public void cancel() {
                    cancelledBody = true;
                }
            });
            final var raw = text.getBytes(StandardCharsets.UTF_8);
            final int split = raw.length / 2;
            subscriber.onNext(List.of(ByteBuffer.wrap(raw, 0, split), ByteBuffer.wrap(raw, split, raw.length - split)));
            subscriber.onComplete();
            subscriber.getBody().whenComplete((bytes, error) -> {
                if (error != null) {
                    result.completeExceptionally(new CompletionException(new IOException("private", error)));
                    return;
                }
                result.complete(new HttpResponse<>() {
                    @Override
                    public int statusCode() {
                        return status;
                    }

                    @Override
                    public HttpRequest request() {
                        return request;
                    }

                    @Override
                    public Optional<HttpResponse<byte[]>> previousResponse() {
                        return Optional.empty();
                    }

                    @Override
                    public HttpHeaders headers() {
                        return HttpHeaders.of(headers, (key, value) -> true);
                    }

                    @Override
                    public byte[] body() {
                        return bytes;
                    }

                    @Override
                    public Optional<SSLSession> sslSession() {
                        return Optional.empty();
                    }

                    @Override
                    public URI uri() {
                        return request.uri();
                    }

                    @Override
                    public HttpClient.Version version() {
                        return HttpClient.Version.HTTP_1_1;
                    }
                });
            });
        }
    }
}
