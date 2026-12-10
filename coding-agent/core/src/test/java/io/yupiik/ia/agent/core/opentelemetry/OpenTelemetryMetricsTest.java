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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OpenTelemetryMetricsTest {
    @Test
    void samplesExternalHealthCountersWithoutDoubleCountingOrDecreasing() {
        final var metrics = new OpenTelemetryMetrics(123, 2);
        metrics.cumulativeCounter("drops", 3, Map.of());
        metrics.cumulativeCounter("drops", 3, Map.of());
        metrics.cumulativeCounter("drops", 1, Map.of());
        assertEquals(
                "3",
                points(map(metrics.snapshot(456).getFirst().get("sum")))
                        .getFirst()
                        .get("asInt"));
        metrics.cumulativeCounter("drops", 7, Map.of());
        assertEquals(
                "7",
                points(map(metrics.snapshot(789).getFirst().get("sum")))
                        .getFirst()
                        .get("asInt"));
        assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                OpenTelemetryPayloads.identityHash("abc"));
        assertThrows(
                IllegalArgumentException.class,
                () -> OpenTelemetryPayloads.attributes(Map.of("value", new AtomicInteger(1))));
        assertThrows(
                IllegalArgumentException.class, () -> OpenTelemetryPayloads.attributes(Map.of("value", Double.NaN)));
    }

    @Test
    void cumulativeCountersGaugesAndHistogramUseStringInt64AndBoundedOverflow() {
        final var metrics = new OpenTelemetryMetrics(123, 2);
        metrics.counter("requests", 3, Map.of("model", "one"));
        metrics.counter("requests", 2, Map.of("model", "one"));
        metrics.counter("requests", 1, Map.of("model", "two"));
        for (var i = 0; i < 100; i++) {
            metrics.counter("requests", 1, Map.of("model", "unbounded-" + i));
        }
        metrics.counter("requests", -1, Map.of("model", "one"));
        metrics.gauge("sessions", 2);
        metrics.gauge("sessions", 1);
        metrics.duration("duration", 1, Map.of());
        metrics.duration("duration", 6, Map.of());
        metrics.duration("duration", 60_001, Map.of());
        final var snapshot = metrics.snapshot(456);
        final var sum = map(snapshot.getFirst().get("sum"));
        assertEquals(2, sum.get("aggregationTemporality"));
        assertEquals(true, sum.get("isMonotonic"));
        final var points = points(sum);
        assertEquals(3, points.size(), "Two label sets plus one shared overflow bucket");
        assertEquals("5", points.getFirst().get("asInt"));
        assertEquals("123", points.getFirst().get("startTimeUnixNano"));
        assertEquals("456", points.getFirst().get("timeUnixNano"));
        assertEquals("100", points.getLast().get("asInt"));
        assertTrue(points.getLast().get("attributes").toString().contains("otel.metric.overflow"));
        assertEquals("1", points(map(snapshot.get(1).get("gauge"))).getFirst().get("asInt"));
        final var histogram = points(map(snapshot.get(2).get("histogram"))).getFirst();
        assertEquals("3", histogram.get("count"));
        assertEquals(60_008d, histogram.get("sum"));
        final var buckets = (List<?>) histogram.get("bucketCounts");
        assertEquals("1", buckets.getFirst());
        assertEquals("1", buckets.get(2));
        assertEquals("1", buckets.getLast());
        assertEquals(
                3L,
                buckets.stream()
                        .mapToLong(value -> Long.parseLong((String) value))
                        .sum());
        assertEquals(
                "5",
                points(map(metrics.snapshot(789).getFirst().get("sum")))
                        .getFirst()
                        .get("asInt"));
        assertEquals("456", points.getFirst().get("timeUnixNano"), "Earlier snapshots are immutable");
    }

    @Test
    void completeResourceScopeEnvelopesUseCommonResourceAndScalarTypes() {
        final var payloads = new OpenTelemetryPayloads(
                "explicit-service", Map.of("service.name", "resource-service", "deployment.environment.name", "test"));
        final var attributes =
                OpenTelemetryPayloads.attributes(Map.of("count", Long.MAX_VALUE, "flag", true, "ratio", 1.5));
        assertTrue(attributes.toString().contains("intValue=" + Long.MAX_VALUE));
        final var traces = payloads.traces(List.of(Map.of("attributes", attributes)));
        final var metrics = payloads.metrics(List.of());
        final var logs = payloads.logs(List.of());
        final var traceResource = map(((List<?>) traces.get("resourceSpans")).getFirst());
        assertTrue(traceResource.get("resource").toString().contains("explicit-service"));
        assertFalse(traceResource.get("resource").toString().contains("resource-service"));
        assertEquals(
                traceResource.get("resource"),
                map(((List<?>) metrics.get("resourceMetrics")).getFirst()).get("resource"));
        assertEquals(
                traceResource.get("resource"),
                map(((List<?>) logs.get("resourceLogs")).getFirst()).get("resource"));
        assertTrue(traceResource.get("scopeSpans").toString().contains("io.yupiik.ia.agent"));
        assertTrue(new OpenTelemetryPayloads(null, Map.of("service.name", "from-resource"))
                .traces(List.of())
                .toString()
                .contains("from-resource"));
        assertTrue(new OpenTelemetryPayloads(null, Map.of())
                .traces(List.of())
                .toString()
                .contains("yupiik-coding-agent"));
        assertEquals(1_234_567_890L, OpenTelemetryPayloads.unixNano(Instant.ofEpochSecond(1, 234_567_890)));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(final Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> points(final Map<String, Object> value) {
        return (List<Map<String, Object>>) value.get("dataPoints");
    }
}
