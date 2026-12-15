/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.opentelemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.OpenTelemetryConfiguration;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Opt-in real Collector protocol qualification; no provider calls or Collector process management. */
@EnabledIfSystemProperty(named = "yca.test.otel.collector", matches = "https?://.+")
@FusionSupport(modules = OpenTelemetryCollectorTest.Module.class)
class OpenTelemetryCollectorTest {
    @Test
    void collectorAcceptsAllThreeGzippedJsonSignals(
            @Fusion final OpenTelemetryConfiguration configuration, @Fusion final JsonMapper mapper) {
        // Prove the wire encoder is independent of previously inferred generic collection-map codecs.
        mapper.toString(Map.of("prime", Collections.unmodifiableList(List.of("string"))));
        final var now = OpenTelemetryPayloads.unixNano(Instant.now());
        final var payloads =
                new OpenTelemetryPayloads("yca-collector-qualification", Map.of("test.scenario", "all-signals"));
        final var metrics = new OpenTelemetryMetrics(now - 1_000_000, 8);
        metrics.counter("yca.qualification.requests", 1, Map.of("outcome", "success"));
        metrics.gauge("yca.qualification.active", 1);
        metrics.duration("yca.qualification.duration", 10, Map.of());
        try (final var http = HttpClient.newHttpClient();
                final var client = new OpenTelemetryClient(configuration, mapper, http)) {
            assertTrue(client.offer(
                    OpenTelemetryClient.Signal.TRACES,
                    payloads.traces(List.of(Map.of(
                            "traceId",
                            "0123456789abcdef0123456789abcdef",
                            "spanId",
                            "0123456789abcdef",
                            "parentSpanId",
                            "fedcba9876543210",
                            "name",
                            "yca.qualification.turn",
                            "kind",
                            1,
                            "startTimeUnixNano",
                            Long.toString(now - 1_000_000),
                            "endTimeUnixNano",
                            Long.toString(now),
                            "status",
                            Map.of("code", 1))))));
            assertTrue(client.offer(OpenTelemetryClient.Signal.METRICS, payloads.metrics(metrics.snapshot(now))));
            assertTrue(client.offer(
                    OpenTelemetryClient.Signal.LOGS,
                    payloads.logs(List.of(Map.of(
                            "traceId",
                            "0123456789abcdef0123456789abcdef",
                            "spanId",
                            "0123456789abcdef",
                            "timeUnixNano",
                            Long.toString(now),
                            "observedTimeUnixNano",
                            Long.toString(now),
                            "severityNumber",
                            9,
                            "severityText",
                            "INFO",
                            "body",
                            Map.of("stringValue", "yca all-signal qualification"))))));
            assertTrue(client.flush(Duration.ofSeconds(10)));
            assertEquals(3, client.diagnostics().exported());
            assertEquals(0, client.diagnostics().failed());
        }
    }

    public static class Module extends ConfigurationTestModule {
        public Module() {
            super(Map.of(
                    "otel.sdk.disabled", "false",
                    "otel.exporter.otlp.endpoint", System.getProperty("yca.test.otel.collector"),
                    "otel.exporter.otlp.compression", "gzip"));
        }
    }
}
