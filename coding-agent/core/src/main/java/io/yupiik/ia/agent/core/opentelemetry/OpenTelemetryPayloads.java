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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** OTLP/HTTP JSON envelopes shared by the three signals; no SDK or serialization work. */
public final class OpenTelemetryPayloads {
    private final Map<String, Object> resource;
    private final Map<String, Object> scope = Map.of("name", "io.yupiik.ia.agent", "version", "1");

    public OpenTelemetryPayloads(final String serviceName, final Map<String, String> resourceAttributes) {
        final var values = new LinkedHashMap<String, Object>(resourceAttributes);
        if (serviceName != null && !serviceName.isBlank()) {
            values.put("service.name", serviceName);
        }
        values.putIfAbsent("service.name", "yupiik-coding-agent");
        resource = Map.of("attributes", attributes(values));
    }

    public Map<String, Object> traces(final List<Map<String, Object>> spans) {
        return Map.of(
                "resourceSpans",
                List.of(Map.of(
                        "resource",
                        resource,
                        "scopeSpans",
                        List.of(Map.of("scope", scope, "spans", List.copyOf(spans))))));
    }

    public Map<String, Object> metrics(final List<Map<String, Object>> metrics) {
        return Map.of(
                "resourceMetrics",
                List.of(Map.of(
                        "resource",
                        resource,
                        "scopeMetrics",
                        List.of(Map.of("scope", scope, "metrics", List.copyOf(metrics))))));
    }

    public Map<String, Object> logs(final List<Map<String, Object>> records) {
        return Map.of(
                "resourceLogs",
                List.of(Map.of(
                        "resource",
                        resource,
                        "scopeLogs",
                        List.of(Map.of("scope", scope, "logRecords", List.copyOf(records))))));
    }

    /** Encodes OTLP AnyValue scalars, including protobuf's string representation of int64. */
    public static List<Map<String, Object>> attributes(final Map<String, ?> attributes) {
        final var result = new ArrayList<Map<String, Object>>(attributes.size());
        attributes.forEach((key, value) -> {
            if (value != null) {
                final Map<String, Object> encoded;
                if (value instanceof Boolean bool) {
                    encoded = Map.of("boolValue", bool);
                } else if (value instanceof Byte
                        || value instanceof Short
                        || value instanceof Integer
                        || value instanceof Long) {
                    encoded = Map.of("intValue", value.toString());
                } else if ((value instanceof Double || value instanceof Float)
                        && Double.isFinite(((Number) value).doubleValue())) {
                    final var number = (Number) value;
                    encoded = Map.of("doubleValue", number.doubleValue());
                } else if (value instanceof String string) {
                    encoded = Map.of("stringValue", string);
                } else {
                    throw new IllegalArgumentException("Only scalar telemetry attributes are supported");
                }
                result.add(Map.of("key", key, "value", encoded));
            }
        });
        return List.copyOf(result);
    }

    public static long unixNano(final Instant instant) {
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000_000L), instant.getNano());
    }

    /** Stable identity for trace/log correlation, never a metric dimension. */
    public static String identityHash(final String identity) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
