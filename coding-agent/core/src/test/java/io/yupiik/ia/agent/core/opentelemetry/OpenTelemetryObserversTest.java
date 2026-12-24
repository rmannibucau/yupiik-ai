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
package io.yupiik.ia.agent.core.opentelemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.lifecycle.Stop;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.OpenTelemetryConfiguration;
import io.yupiik.ia.agent.core.context.CompactionResult;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.events.SessionEndedEvent;
import io.yupiik.ia.agent.core.events.hooks.AgentEventHookRouter;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.SessionCreated;
import io.yupiik.ia.agent.core.shell.ConversationCoordinator;
import io.yupiik.ia.agent.core.shell.ShellRegistry;
import io.yupiik.ia.agent.core.wiring.SessionAwareLogRecord;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;

@ExtendWith(TestJsonMapper.class)
@ResourceLock("io.yupiik-jul-handler")
class OpenTelemetryObserversTest {
    @Test
    void disabledByDefaultDoesNotInstallHandlerOrTouchBorrowedResources() {
        final var configuration = configuration(Map.of());
        assertTrue(configuration.sdkDisabled());
        final var before = List.of(Logger.getLogger("").getHandlers());
        final var observer = new OpenTelemetryObservers(configuration, null, null, null, null, null);
        observer.onStart(new Start());
        observer.onStart(new Start());
        observer.onAgent(new AgentEvent.LlmRequestCompleted(Usage.EMPTY, "model", 1, "session", Path.of("/test")));
        observer.observe("bestie.run", Map.of("prompt", "PRIVATE"));
        observer.onStop(new Stop());
        observer.onStop(new Stop());
        assertEquals(before, List.of(Logger.getLogger("").getHandlers()));
    }

    @Test
    void discoveredObserverExportsParentedSpansAuthoritativeUsageAndPeriodicMetrics(final JsonMapper mapper)
            throws Exception {
        // Prime Fusion's runtime collection-map inference with a different element type.
        // Telemetry must use its explicit Object-valued model, not reuse that inferred codec.
        mapper.toString(Map.of("prime", Collections.unmodifiableList(List.of("string"))));
        final var exports = new ConcurrentLinkedQueue<Export>();
        final var periodic = new CountDownLatch(1);
        final var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                final var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                exports.add(new Export(exchange.getRequestURI().getPath(), body));
                if (exchange.getRequestURI().getPath().endsWith("metrics")) {
                    periodic.countDown();
                }
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        final var configuration = configuration(Map.of(
                "otel.sdk.disabled", "false",
                "otel.exporter.otlp.endpoint",
                        "http://localhost:" + server.getAddress().getPort(),
                "otel.exporter.otlp.compression", "none",
                "otel.service.name", "observer-test",
                "otel.resource.attributes", "deployment.environment.name=test",
                // Drain spans and logs at Stop so periodic flushes cannot contend with fixture writes
                // to the non-blocking batch queues. Metrics still have to export before Stop.
                "otel.bsp.schedule.delay", "60000",
                "otel.blrp.schedule.delay", "60000",
                "otel.metric.export.interval", "100"));
        final var clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        final var vault = new SecretVault();
        final var redactor = new SecretRedactor(new SecretRegistry(null, List.of(), vault, List.of()), null);
        final var before = List.of(Logger.getLogger("").getHandlers());
        try (final var transport = HttpClient.newHttpClient();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(transport))) {
            try (final var container = ConfiguringContainer.of()
                            .register(new FusionModule() {
                                @Override
                                public Stream<FusionBean<?>> beans() {
                                    return Stream.of(
                                            new ProvidedInstanceBean<>(
                                                    DefaultScoped.class,
                                                    OpenTelemetryConfiguration.class,
                                                    () -> configuration),
                                            new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, JsonMapper.class, () -> mapper),
                                            new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ExtendedHttpClient.class, () -> http),
                                            new ProvidedInstanceBean<>(DefaultScoped.class, Clock.class, () -> clock),
                                            new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, SecretRedactor.class, () -> redactor),
                                            new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, SecretVault.class, () -> vault),
                                            // Other exact AgentEvent listeners share discovery; isolate their
                                            // collaborators.
                                            new ProvidedInstanceBean<>(
                                                    DefaultScoped.class,
                                                    ShellRegistry.class,
                                                    () -> new ShellRegistry(null, null)),
                                            new ProvidedInstanceBean<>(
                                                    DefaultScoped.class,
                                                    AgentEventHookRouter.class,
                                                    () -> new AgentEventHookRouter(null, null) {
                                                        @Override
                                                        public void onEvent(final AgentEvent event) {
                                                            // Hooks are outside the telemetry contract under test.
                                                        }
                                                    }));
                                }

                                @Override
                                public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                    return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                            || bean.type() == OpenTelemetryObservers.class
                                            || bean.type() == ConversationCoordinator.class;
                                }

                                @Override
                                public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                    // Keep generated domain listeners, never application lifecycle listeners.
                                    final var allowed = Set.of(
                                            TurnObservation.class,
                                            ProviderRequestObservation.class,
                                            SessionCreated.class,
                                            AgentEvent.class);
                                    return (runtime, listener) -> allowed.contains(listener.eventType());
                                }
                            })
                            .start();
                    final var lookup = container.lookup(OpenTelemetryObservers.class)) {
                final var observer = lookup.instance();
                try {
                    observer.onStart(new Start());
                    assertEquals(before.size() + 1, Logger.getLogger("").getHandlers().length);
                    final var sender = new EventSender(container);
                    sender.emit(new SessionCreated("session-a"));
                    observer.onStart(new Start());
                    assertEquals(before.size() + 1, Logger.getLogger("").getHandlers().length);
                    sender.emit(new TurnObservation(
                            "session-a",
                            null,
                            "turn-a",
                            false,
                            TurnObservation.Phase.STARTED,
                            null,
                            0,
                            clock.instant()));
                    sender.emit(new ProviderRequestObservation(
                            "request-a",
                            "turn-a",
                            "session-a",
                            null,
                            "provider",
                            "model",
                            ProviderRequestObservation.Kind.MAIN,
                            ProviderRequestObservation.Phase.STARTED,
                            null,
                            0,
                            0,
                            0,
                            0,
                            null,
                            clock.instant(),
                            -1,
                            -1));
                    sender.emit(new ProviderRequestObservation(
                            "request-a",
                            "turn-a",
                            "session-a",
                            null,
                            "provider",
                            "model",
                            ProviderRequestObservation.Kind.MAIN,
                            ProviderRequestObservation.Phase.COMPLETED,
                            ProviderRequestObservation.Outcome.SUCCESS,
                            2_000_000,
                            2,
                            1,
                            30,
                            null,
                            clock.instant().plusNanos(2_000_000),
                            1_000_000,
                            500_000));
                    sender.emit(new AgentEvent.LlmRequestCompleted(
                            new Usage(7, 3, 10), "model", 1, "session-a", Path.of("/private/workdir")));
                    sender.emit(new AgentEvent.UsageUpdated(
                            new Usage(700, 300, 1_000), 1_000, 50, "session-a", Path.of("/private/workdir")));
                    sender.emit(new AgentEvent.ToolDiagnostic(
                            "read", "PRIVATE-DIAGNOSTIC", 1, "session-a", null, null, Path.of("/private/workdir")));
                    sender.emit(new AgentEvent.ToolTimingEvent(
                            "read", 12, 12, false, "session-a", Path.of("/private/workdir")));
                    sender.emit(new AgentEvent.CompactionPass(
                            "compact-a",
                            AgentEvent.CompactionPass.Status.STARTED,
                            CompactionResult.Mode.SUMMARY,
                            "PRIVATE-COMPACTION",
                            "session-a",
                            null,
                            null,
                            Path.of("/private/workdir")));
                    sender.emit(new AgentEvent.CompactionPass(
                            "compact-a",
                            AgentEvent.CompactionPass.Status.FAILED,
                            CompactionResult.Mode.SUMMARY,
                            "PRIVATE-COMPACTION",
                            "session-a",
                            null,
                            null,
                            Path.of("/private/workdir")));
                    Logger.getLogger("")
                            .log(SessionAwareLogRecord.of(
                                    Logger.getLogger("otel.test"), "session-a", Level.INFO, "active-turn-log"));
                    Logger.getLogger("").log(new LogRecord(Level.INFO, "global-log"));
                    sender.emit(new TurnObservation(
                            "session-a",
                            "child-a",
                            "child-turn",
                            false,
                            TurnObservation.Phase.STARTED,
                            null,
                            0,
                            clock.instant()));
                    Logger.getLogger("")
                            .log(SessionAwareLogRecord.of(
                                    Logger.getLogger("otel.test"), "session-a", Level.INFO, "ambiguous-log"));
                    sender.emit(new ProviderRequestObservation(
                            "aux-request",
                            "child-turn",
                            "session-a",
                            "child-a",
                            "provider",
                            "model",
                            ProviderRequestObservation.Kind.AUXILIARY,
                            ProviderRequestObservation.Phase.STARTED,
                            null,
                            0,
                            0,
                            0,
                            0,
                            null,
                            clock.instant(),
                            -1,
                            -1));
                    sender.emit(new ProviderRequestObservation(
                            "aux-request",
                            "child-turn",
                            "session-a",
                            "child-a",
                            "provider",
                            "model",
                            ProviderRequestObservation.Kind.AUXILIARY,
                            ProviderRequestObservation.Phase.COMPLETED,
                            ProviderRequestObservation.Outcome.SUCCESS,
                            1_000_000,
                            1,
                            0,
                            0,
                            new Usage(11, 2, 13),
                            clock.instant().plusNanos(1_000_000),
                            0,
                            -1));
                    sender.emit(new TurnObservation(
                            "session-a",
                            "child-a",
                            "child-turn",
                            false,
                            TurnObservation.Phase.COMPLETED,
                            TurnObservation.Outcome.FAILED,
                            2_000_000,
                            clock.instant().plusNanos(2_000_000)));
                    sender.emit(new TurnObservation(
                            "session-a",
                            null,
                            "overlapping-turn",
                            true,
                            TurnObservation.Phase.STARTED,
                            null,
                            0,
                            clock.instant()));
                    sender.emit(new TurnObservation(
                            "session-a",
                            null,
                            "turn-a",
                            false,
                            TurnObservation.Phase.COMPLETED,
                            TurnObservation.Outcome.SUCCESS,
                            20_000_000,
                            clock.instant().plusNanos(20_000_000)));
                    sender.emit(new TurnObservation(
                            "session-a",
                            null,
                            "overlapping-turn",
                            true,
                            TurnObservation.Phase.COMPLETED,
                            TurnObservation.Outcome.SUCCESS,
                            1_000_000,
                            clock.instant().plusNanos(1_000_000)));
                    observer.observe(
                            "bestie.run",
                            Map.of(
                                    "bestie.run.id",
                                    "a".repeat(64),
                                    "bestie.run.status",
                                    "RUNNING",
                                    "prompt",
                                    "PRIVATE-PROMPT",
                                    "error",
                                    new IllegalStateException("PRIVATE-THROWABLE")));
                    observer.observe(
                            "bestie.budget",
                            Map.of("bestie.run.id", "a".repeat(64), "bestie.budget.stage", "RESERVED"));
                    sender.emit(new AgentEvent.LlmRequestCompleted(
                            null, "model", 1, "session-a", Path.of("/private/workdir")));
                    Logger.getLogger("")
                            .log(SessionAwareLogRecord.of(
                                    Logger.getLogger("otel.test"), "session-a", Level.INFO, "safe-log"));
                    assertNotNull(observer.diagnostics().client());
                    assertTrue(
                            periodic.await(5, TimeUnit.SECONDS),
                            () -> "Metrics must be exported before Stop: " + observer.diagnostics());
                } finally {
                    observer.onStop(new Stop());
                    assertTrue(observer.diagnostics().client().accepted() > 0);
                }
            }
            assertEquals(before, List.of(Logger.getLogger("").getHandlers()));
            // The observer/client must not close this shared client.
            assertFalse(transport.isTerminated());
        } finally {
            server.stop(0);
        }
        final var all = exports.toString();
        assertTrue(all.contains("resourceSpans"));
        assertTrue(all.contains("resourceMetrics"));
        assertTrue(all.contains("resourceLogs"));
        assertTrue(all.contains("observer-test"));
        assertTrue(all.contains("safe-log"));
        assertTrue(all.contains("RUNNING"));
        assertFalse(all.contains("PRIVATE"));
        assertFalse(all.contains("/private/workdir"));
        assertFalse(all.contains("PRIVATE-DIAGNOSTIC"));
        assertFalse(all.contains("session-a"));
        final var records = exports.stream()
                .filter(value -> value.path.endsWith("logs"))
                .flatMap(value -> logs(map(mapper.fromString(Object.class, value.body))).stream())
                .toList();
        final var correlatedLog = records.stream()
                .filter(value -> map(value.get("body")).get("stringValue").equals("active-turn-log"))
                .findFirst()
                .orElseThrow();
        for (final var body : List.of("global-log", "ambiguous-log", "safe-log")) {
            final var log = records.stream()
                    .filter(value -> map(value.get("body")).get("stringValue").equals(body))
                    .findFirst()
                    .orElseThrow();
            assertFalse(log.containsKey("traceId"), body);
            assertFalse(log.containsKey("spanId"), body);
        }
        final var spans = exports.stream()
                .filter(value -> value.path.endsWith("traces"))
                .flatMap(value -> spans(map(mapper.fromString(Object.class, value.body))).stream())
                .toList();
        final var turn = spans.stream()
                .filter(span -> "agent.turn".equals(span.get("name")) && !span.containsKey("parentSpanId"))
                .findFirst()
                .orElseThrow();
        final var provider = spans.stream()
                .filter(span -> "provider.request".equals(span.get("name"))
                        && span.get("attributes").toString().contains("MAIN"))
                .findFirst()
                .orElseThrow();
        assertTrue(((String) turn.get("traceId")).matches("[0-9a-f]{32}"));
        assertTrue(((String) turn.get("spanId")).matches("[0-9a-f]{16}"));
        assertEquals(turn.get("traceId"), correlatedLog.get("traceId"));
        assertEquals(turn.get("spanId"), correlatedLog.get("spanId"));
        assertTrue(turn.get("attributes").toString().contains(OpenTelemetryPayloads.identityHash("session-a")));
        assertEquals(turn.get("traceId"), provider.get("traceId"));
        assertEquals(turn.get("spanId"), provider.get("parentSpanId"));
        assertEquals("1767225600000000000", turn.get("startTimeUnixNano"));
        assertEquals("1767225600020000000", turn.get("endTimeUnixNano"));
        assertEquals(1, ((Number) map(turn.get("status")).get("code")).intValue());
        assertNotNull(provider.get("parentSpanId"));
        final var child = spans.stream()
                .filter(span -> "agent.turn".equals(span.get("name")) && span.containsKey("parentSpanId"))
                .findFirst()
                .orElseThrow();
        assertEquals(turn.get("spanId"), child.get("parentSpanId"));
        assertEquals(turn.get("traceId"), child.get("traceId"));
        assertEquals(2, ((Number) map(child.get("status")).get("code")).intValue());
        final var overlapping = spans.stream()
                .filter(span -> "agent.turn".equals(span.get("name"))
                        && ((List<?>) span.get("attributes"))
                                .stream()
                                        .map(this::map)
                                        .anyMatch(attribute -> "resumed".equals(attribute.get("key"))
                                                && Boolean.TRUE.equals(map(attribute.get("value"))
                                                        .get("boolValue"))))
                .findFirst()
                .orElseThrow();
        assertFalse(
                overlapping.containsKey("parentSpanId"),
                "Concurrent foreground turns must not invent a session-wide trace");
        assertFalse(turn.get("traceId").equals(overlapping.get("traceId")));
        final var compaction = spans.stream()
                .filter(span -> "context.compaction".equals(span.get("name")))
                .findFirst()
                .orElseThrow();
        assertEquals(turn.get("spanId"), compaction.get("parentSpanId"));
        assertEquals(2, ((Number) map(compaction.get("status")).get("code")).intValue());
        final var bestie = spans.stream()
                .filter(value -> ((String) value.get("name")).startsWith("bestie."))
                .toList();
        assertEquals(2, bestie.size());
        assertTrue(bestie.stream().allMatch(value -> "a".repeat(32).equals(value.get("traceId"))));
        assertFalse(bestie.getFirst().get("spanId").equals(bestie.getLast().get("spanId")));
        final var usageKnown = exports.stream()
                .filter(value -> value.path.endsWith("metrics"))
                .flatMap(value -> metrics(map(mapper.fromString(Object.class, value.body))).stream())
                .filter(value -> "yca.llm.usage.observations".equals(value.get("name")))
                .toList()
                .getLast();
        assertTrue(usageKnown.toString().contains("boolValue=false"), "Missing usage is not zero known tokens");
        final var tokens = exports.stream()
                .filter(value -> value.path.endsWith("metrics"))
                .flatMap(value -> metrics(map(mapper.fromString(Object.class, value.body))).stream())
                .filter(value -> "yca.llm.tokens".equals(value.get("name")))
                .toList()
                .getLast();
        final var tokenPoints = list(map(tokens.get("sum")).get("dataPoints"));
        assertEquals(
                10L,
                tokenPoints.stream()
                        .map(this::map)
                        .filter(value -> value.get("attributes").toString().contains("MAIN"))
                        .mapToLong(value -> Long.parseLong((String) value.get("asInt")))
                        .sum());
        assertEquals(
                13L,
                tokenPoints.stream()
                        .map(this::map)
                        .filter(value -> value.get("attributes").toString().contains("AUXILIARY"))
                        .mapToLong(value -> Long.parseLong((String) value.get("asInt")))
                        .sum());
        assertFalse(tokens.toString().contains("session-a"), "Metrics never have session labels");
    }

    @Test
    void authenticatedWorkerSessionJoinsRunTurnProviderAndLogsUntilScopeCloses(final JsonMapper mapper)
            throws Exception {
        final var exports = new ConcurrentLinkedQueue<Export>();
        final var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                exports.add(new Export(
                        exchange.getRequestURI().getPath(),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        final var configuration = configuration(Map.of(
                "otel.sdk.disabled", "false",
                "otel.exporter.otlp.endpoint",
                        "http://localhost:" + server.getAddress().getPort(),
                "otel.exporter.otlp.compression", "none",
                "otel.bsp.schedule.delay", "60000",
                "otel.blrp.schedule.delay", "60000"));
        final var clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        final var vault = new SecretVault();
        final var redactor = new SecretRedactor(new SecretRegistry(null, List.of(), vault, List.of()), null);
        try (final var transport = HttpClient.newHttpClient();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(transport))) {
            final var observer = new OpenTelemetryObservers(configuration, mapper, http, clock, redactor, vault);
            observer.onStart(new Start());
            try {
                observer.observe(
                        "bestie.worker.session",
                        Map.of(
                                "bestie.run.id",
                                "a".repeat(64),
                                "session.id",
                                "s0123",
                                "bestie.worker.state",
                                "OPENED"));
                observer.onTurn(new TurnObservation(
                        "s0123", null, "worker-turn", false, TurnObservation.Phase.STARTED, null, 0, clock.instant()));
                observer.onProvider(new ProviderRequestObservation(
                        "worker-request",
                        "worker-turn",
                        "s0123",
                        null,
                        "worker",
                        "worker",
                        ProviderRequestObservation.Kind.MAIN,
                        ProviderRequestObservation.Phase.STARTED,
                        null,
                        0,
                        0,
                        0,
                        0,
                        null,
                        clock.instant(),
                        -1,
                        -1));
                final var logger = Logger.getLogger("otel.worker.test");
                logger.log(SessionAwareLogRecord.of(logger, "s0123", Level.INFO, "worker-correlation"));
                observer.onProvider(new ProviderRequestObservation(
                        "worker-request",
                        "worker-turn",
                        "s0123",
                        null,
                        "worker",
                        "worker",
                        ProviderRequestObservation.Kind.MAIN,
                        ProviderRequestObservation.Phase.COMPLETED,
                        ProviderRequestObservation.Outcome.SUCCESS,
                        1_000_000,
                        1,
                        0,
                        0,
                        null,
                        clock.instant(),
                        -1,
                        -1));
                observer.onTurn(new TurnObservation(
                        "s0123",
                        null,
                        "worker-turn",
                        false,
                        TurnObservation.Phase.COMPLETED,
                        TurnObservation.Outcome.SUCCESS,
                        2_000_000,
                        clock.instant()));
                observer.onSessionEnded(new SessionEndedEvent(null, "s0123", null));
                observer.onTurn(new TurnObservation(
                        "s0123",
                        null,
                        "ordinary-turn",
                        false,
                        TurnObservation.Phase.STARTED,
                        null,
                        0,
                        clock.instant()));
                observer.onTurn(new TurnObservation(
                        "s0123",
                        null,
                        "ordinary-turn",
                        false,
                        TurnObservation.Phase.COMPLETED,
                        TurnObservation.Outcome.SUCCESS,
                        3_000_000,
                        clock.instant()));
            } finally {
                observer.onStop(new Stop());
            }
        } finally {
            server.stop(0);
        }
        final var spans = exports.stream()
                .filter(value -> value.path.endsWith("traces"))
                .flatMap(value -> spans(map(mapper.fromString(Object.class, value.body))).stream())
                .toList();
        final var session = spans.stream()
                .filter(value -> "bestie.worker.session".equals(value.get("name")))
                .findFirst()
                .orElseThrow();
        final var workerTurn = spans.stream()
                .filter(value -> "agent.turn".equals(value.get("name")) && value.containsKey("parentSpanId"))
                .findFirst()
                .orElseThrow();
        final var provider = spans.stream()
                .filter(value -> "provider.request".equals(value.get("name")))
                .findFirst()
                .orElseThrow();
        final var ordinary = spans.stream()
                .filter(value -> "agent.turn".equals(value.get("name")) && !value.containsKey("parentSpanId"))
                .findFirst()
                .orElseThrow();
        assertEquals("a".repeat(32), session.get("traceId"));
        assertEquals(session.get("traceId"), workerTurn.get("traceId"));
        assertEquals(session.get("spanId"), workerTurn.get("parentSpanId"));
        assertEquals(workerTurn.get("traceId"), provider.get("traceId"));
        assertEquals(workerTurn.get("spanId"), provider.get("parentSpanId"));
        assertFalse(session.get("traceId").equals(ordinary.get("traceId")), "Closed scope must not leak run lineage");
        final var log = exports.stream()
                .filter(value -> value.path.endsWith("logs"))
                .flatMap(value -> logs(map(mapper.fromString(Object.class, value.body))).stream())
                .filter(value ->
                        "worker-correlation".equals(map(value.get("body")).get("stringValue")))
                .findFirst()
                .orElseThrow();
        assertEquals(workerTurn.get("traceId"), log.get("traceId"));
        assertEquals(workerTurn.get("spanId"), log.get("spanId"));
        final var metricBodies = exports.stream()
                .filter(value -> value.path.endsWith("metrics"))
                .map(Export::body)
                .toList()
                .toString();
        assertFalse(metricBodies.contains("a".repeat(64)));
        assertFalse(metricBodies.contains(OpenTelemetryPayloads.identityHash("s0123")));
    }

    @Test
    void processorOverflowDiagnosticsRemainLocalWhenExportIsDisabled(final JsonMapper mapper) throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                if (Thread.currentThread().getName().equals("yca-otel-processors")) {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("processor stopped");
                    }
                }
                return Instant.parse("2026-01-01T00:00:00Z");
            }
        };
        final var config = configuration(Map.of(
                "otel.sdk.disabled",
                "false",
                "otel.traces.exporter",
                "none",
                "otel.logs.exporter",
                "none",
                "otel.metrics.exporter",
                "none",
                "otel.metric.export.interval",
                "1",
                "otel.bsp.schedule.delay",
                "60000",
                "otel.blrp.schedule.delay",
                "60000",
                "otel.bsp.max.queue.size",
                "2",
                "otel.bsp.max.export.batch.size",
                "2"));
        final var vault = new SecretVault();
        try (final var transport = HttpClient.newHttpClient();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(transport))) {
            final var observer =
                    new OpenTelemetryObservers(config, mapper, http, clock, new SecretRedactor(null, null), vault);
            observer.onStart(new Start());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                // The scheduler is held by the controllable clock, not a sleep or a network stall.
                for (var i = 0; i < 4; i++) {
                    observer.observe("bestie.run", Map.of("bestie.run.id", "a".repeat(64)));
                }
                assertEquals(2, observer.diagnostics().traceFullDrops());
                assertEquals(0, observer.diagnostics().traceLockDrops());
            } finally {
                // Stop interrupts the controlled snapshot and flushes the accepted batch.
                observer.onStop(new Stop());
                release.countDown();
            }
            assertEquals(2, observer.diagnostics().traceFullDrops());
            assertNotNull(observer.diagnostics().client());
        }
    }

    private OpenTelemetryConfiguration configuration(final Map<String, String> values) {
        try (final var container = ConfiguringContainer.of()
                        .register(new TestConfiguration(values))
                        .start();
                final var instance = container.lookup(OpenTelemetryConfiguration.class)) {
            return instance.instance();
        }
    }

    private static final class TestConfiguration extends ConfigurationTestModule {
        private TestConfiguration(final Map<String, String> values) {
            super(values);
        }
    }

    private List<Map<String, Object>> spans(final Map<String, Object> envelope) {
        return list(envelope.get("resourceSpans")).stream()
                .map(this::map)
                .flatMap(resource -> list(resource.get("scopeSpans")).stream())
                .map(this::map)
                .flatMap(scope -> list(scope.get("spans")).stream())
                .map(this::map)
                .toList();
    }

    private List<Map<String, Object>> logs(final Map<String, Object> envelope) {
        return list(envelope.get("resourceLogs")).stream()
                .map(this::map)
                .flatMap(resource -> list(resource.get("scopeLogs")).stream())
                .map(this::map)
                .flatMap(scope -> list(scope.get("logRecords")).stream())
                .map(this::map)
                .toList();
    }

    private List<Map<String, Object>> metrics(final Map<String, Object> envelope) {
        return list(envelope.get("resourceMetrics")).stream()
                .map(this::map)
                .flatMap(resource -> list(resource.get("scopeMetrics")).stream())
                .map(this::map)
                .flatMap(scope -> list(scope.get("metrics")).stream())
                .map(this::map)
                .toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(final Object value) {
        return (Map<String, Object>) value;
    }

    private List<?> list(final Object value) {
        return (List<?>) value;
    }

    private record Export(String path, String body) {}
}
