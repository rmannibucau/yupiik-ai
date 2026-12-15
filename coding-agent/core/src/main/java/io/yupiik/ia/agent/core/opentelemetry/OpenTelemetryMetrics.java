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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/** Bounded, cumulative process metrics. Snapshotting never resets accepted observations. */
public final class OpenTelemetryMetrics {
    private static final List<Double> BOUNDS = List.of(1d, 5d, 10d, 50d, 100d, 500d, 1_000d, 5_000d, 10_000d, 60_000d);
    private static final Map<String, Object> OVERFLOW = Map.of("otel.metric.overflow", true);
    private static final int MAX_INSTRUMENTS = 64;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Instrument> instruments = new LinkedHashMap<>();
    private final long startedAt;
    private final int maxSeries;

    public OpenTelemetryMetrics(final long startedAt, final int maxSeries) {
        this.startedAt = startedAt;
        this.maxSeries = Math.max(1, Math.min(1_024, maxSeries));
    }

    public void counter(final String name, final long increment, final Map<String, ?> labels) {
        if (increment < 0) {
            return;
        }
        update(name, "sum", "{event}", labels, increment, false);
    }

    /** Samples an external cumulative counter without adding the same observations twice. */
    public void cumulativeCounter(final String name, final long total, final Map<String, ?> labels) {
        if (total >= 0) {
            update(name, "sum", "{event}", labels, total, true);
        }
    }

    public void gauge(final String name, final long value) {
        update(name, "gauge", "{session}", Map.of(), value, false);
    }

    /** Duration histograms use milliseconds, non-cumulative bucket counts and cumulative temporality. */
    public void duration(final String name, final long milliseconds, final Map<String, ?> labels) {
        if (milliseconds < 0) {
            return;
        }
        update(name, "histogram", "ms", labels, milliseconds, false);
    }

    private void update(
            final String name,
            final String kind,
            final String unit,
            final Map<String, ?> labels,
            final long value,
            final boolean total) {
        lock.lock();
        try {
            var instrument = instruments.get(name);
            if (instrument == null) {
                if (instruments.size() >= MAX_INSTRUMENTS) {
                    return;
                }
                instrument = new Instrument(kind, unit);
                instruments.put(name, instrument);
            }
            if (!instrument.kind.equals(kind)) {
                throw new IllegalArgumentException("Metric instrument kind must be stable");
            }
            Map<String, ?> key = Map.copyOf(labels);
            if (!instrument.points.containsKey(key) && instrument.points.size() >= maxSeries) {
                key = OVERFLOW;
            }
            final var point = instrument.points.computeIfAbsent(key, ignored -> new Point());
            switch (kind) {
                case "gauge" -> point.value = value;
                case "sum" -> point.value = total ? Math.max(point.value, value) : saturatedAdd(point.value, value);
                case "histogram" -> {
                    point.count = saturatedAdd(point.count, 1);
                    point.sum += value;
                    var bucket = 0;
                    while (bucket < BOUNDS.size() && value > BOUNDS.get(bucket)) {
                        bucket++;
                    }
                    point.buckets[bucket] = saturatedAdd(point.buckets[bucket], 1);
                }
                default -> throw new IllegalArgumentException("Unknown metric kind");
            }
        } finally {
            lock.unlock();
        }
    }

    public List<Map<String, Object>> snapshot(final long now) {
        lock.lock();
        try {
            final var metrics = new ArrayList<Map<String, Object>>(instruments.size());
            instruments.forEach((name, instrument) -> {
                final var points = new ArrayList<Map<String, Object>>(instrument.points.size());
                instrument.points.forEach((labels, point) -> {
                    final var data = new LinkedHashMap<String, Object>();
                    data.put("attributes", OpenTelemetryPayloads.attributes(labels));
                    data.put("timeUnixNano", Long.toString(now));
                    if (!"gauge".equals(instrument.kind)) {
                        data.put("startTimeUnixNano", Long.toString(startedAt));
                    }
                    if ("histogram".equals(instrument.kind)) {
                        data.put("count", Long.toString(point.count));
                        data.put("sum", point.sum);
                        data.put("explicitBounds", BOUNDS);
                        data.put(
                                "bucketCounts",
                                Arrays.stream(point.buckets)
                                        .mapToObj(Long::toString)
                                        .toList());
                    } else {
                        data.put("asInt", Long.toString(point.value));
                    }
                    points.add(Map.copyOf(data));
                });
                final var aggregation = new LinkedHashMap<String, Object>();
                aggregation.put("dataPoints", List.copyOf(points));
                if (!"gauge".equals(instrument.kind)) {
                    aggregation.put("aggregationTemporality", 2);
                }
                if ("sum".equals(instrument.kind)) {
                    aggregation.put("isMonotonic", true);
                }
                metrics.add(Map.of("name", name, "unit", instrument.unit, instrument.kind, Map.copyOf(aggregation)));
            });
            return List.copyOf(metrics);
        } finally {
            lock.unlock();
        }
    }

    private static long saturatedAdd(final long left, final long right) {
        return Long.MAX_VALUE - left < right ? Long.MAX_VALUE : left + right;
    }

    private static final class Instrument {
        private final String kind;
        private final String unit;
        private final Map<Map<String, ?>, Point> points = new LinkedHashMap<>();

        private Instrument(final String kind, final String unit) {
            this.kind = kind;
            this.unit = unit;
        }
    }

    private static final class Point {
        private long value;
        private long count;
        private double sum;
        private final long[] buckets = new long[BOUNDS.size() + 1];
    }
}
