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
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;

/** Standard OTEL settings. All durations are milliseconds; signal overrides fall back to OTLP settings. */
@RootConfiguration("otel")
public record OpenTelemetryConfiguration(
        @Property(
                value = "sdk.disabled",
                defaultValue = "true",
                documentation =
                        "Disable OpenTelemetry export. Defaults to `true`; set to `false` to send telemetry to a configured collector.")
        boolean sdkDisabled,

        @Property(
                value = "service.name",
                documentation =
                        "Name used to identify YCA in exported telemetry. Leave unset to keep `service.name` from the resource "
                                + "attributes.")
        String serviceName,

        @Property(
                value = "resource.attributes",
                defaultValue = "\"\"",
                documentation =
                        "Comma-separated `key=value` labels describing the service that produced the telemetry. Defaults to no extra "
                                + "labels.")
        String resourceAttributes,

        @Property(
                value = "exporter.otlp.endpoint",
                defaultValue = "\"http://localhost:4318\"",
                documentation =
                        "Base URL for the OpenTelemetry Protocol (OTLP) HTTP collector. Defaults to `http://localhost:4318`. YCA adds "
                                + "`/v1/traces`, `/v1/logs`, or `/v1/metrics` unless a signal-specific URL is configured.")
        String endpoint,

        @Property(
                value = "exporter.otlp.protocol",
                defaultValue = "\"http/json\"",
                documentation =
                        "Protocol for sending telemetry. The only supported value, and the default, is `http/json`.")
        String protocol,

        @Property(
                value = "exporter.otlp.compression",
                defaultValue = "\"gzip\"",
                documentation =
                        "Compression for outgoing telemetry. Defaults to `gzip`; use `none` to send it uncompressed.")
        String compression,

        @Property(
                value = "exporter.otlp.headers",
                defaultValue = "\"\"",
                documentation =
                        "Comma-separated, percent-encoded `key=value` HTTP headers for collector requests. Defaults to no extra "
                                + "headers.")
        String headers,

        @Property(
                value = "exporter.otlp.timeout",
                defaultValue = "10000",
                documentation =
                        "Total time in milliseconds for an export, including retry waits. Defaults to 10,000 (10 seconds).")
        long timeout,

        @Property(
                value = "exporter.otlp.traces.endpoint",
                documentation =
                        "Full URL for trace exports. If set, YCA uses it as-is instead of deriving the URL from the base endpoint.")
        String tracesEndpoint,

        @Property(
                value = "exporter.otlp.traces.protocol",
                documentation =
                        "Protocol for trace exports. Unset uses the common protocol; only `http/json` is supported.")
        String tracesProtocol,

        @Property(
                value = "exporter.otlp.traces.compression",
                documentation =
                        "Compression for trace exports: `gzip` or `none`. Unset uses the common compression setting.")
        String tracesCompression,

        @Property(
                value = "exporter.otlp.traces.headers",
                documentation =
                        "HTTP headers for trace exports, in the same format as the common headers. If set, replaces the common headers.")
        String tracesHeaders,

        @Property(
                value = "exporter.otlp.traces.timeout",
                defaultValue = "0",
                documentation =
                        "Total timeout in milliseconds for trace exports. `0` (default) uses the common timeout.")
        long tracesTimeout,

        @Property(
                value = "exporter.otlp.logs.endpoint",
                documentation =
                        "Full URL for log exports. If set, YCA uses it as-is instead of deriving the URL from the base endpoint.")
        String logsEndpoint,

        @Property(
                value = "exporter.otlp.logs.protocol",
                documentation =
                        "Protocol for log exports. Unset uses the common protocol; only `http/json` is supported.")
        String logsProtocol,

        @Property(
                value = "exporter.otlp.logs.compression",
                documentation =
                        "Compression for log exports: `gzip` or `none`. Unset uses the common compression setting.")
        String logsCompression,

        @Property(
                value = "exporter.otlp.logs.headers",
                documentation =
                        "HTTP headers for log exports, in the same format as the common headers. If set, replaces the common headers.")
        String logsHeaders,

        @Property(
                value = "exporter.otlp.logs.timeout",
                defaultValue = "0",
                documentation = "Total timeout in milliseconds for log exports. `0` (default) uses the common timeout.")
        long logsTimeout,

        @Property(
                value = "exporter.otlp.metrics.endpoint",
                documentation =
                        "Full URL for metric exports. If set, YCA uses it as-is instead of deriving the URL from the base endpoint.")
        String metricsEndpoint,

        @Property(
                value = "exporter.otlp.metrics.protocol",
                documentation =
                        "Protocol for metric exports. Unset uses the common protocol; only `http/json` is supported.")
        String metricsProtocol,

        @Property(
                value = "exporter.otlp.metrics.compression",
                documentation =
                        "Compression for metric exports: `gzip` or `none`. Unset uses the common compression setting.")
        String metricsCompression,

        @Property(
                value = "exporter.otlp.metrics.headers",
                documentation =
                        "HTTP headers for metric exports, in the same format as the common headers. If set, replaces the common "
                                + "headers.")
        String metricsHeaders,

        @Property(
                value = "exporter.otlp.metrics.timeout",
                defaultValue = "0",
                documentation =
                        "Total timeout in milliseconds for metric exports. `0` (default) uses the common timeout.")
        long metricsTimeout,

        @Property(
                value = "bsp.schedule.delay",
                defaultValue = "5000",
                documentation =
                        "Interval in milliseconds between scheduled trace batches. Defaults to 5,000 (5 seconds).")
        long bspScheduleDelay,

        @Property(
                value = "bsp.max.queue.size",
                defaultValue = "2048",
                documentation = "Maximum number of trace spans waiting to be batched. Defaults to 2,048.")
        int bspMaxQueueSize,

        @Property(
                value = "bsp.max.export.batch.size",
                defaultValue = "512",
                documentation = "Maximum number of trace spans per export batch. Defaults to 512.")
        int bspMaxExportBatchSize,

        @Property(
                value = "bsp.export.timeout",
                defaultValue = "30000",
                documentation =
                        "Time limit in milliseconds for exporting a trace batch. Defaults to 30,000 (30 seconds).")
        long bspExportTimeout,

        @Property(
                value = "blrp.schedule.delay",
                defaultValue = "1000",
                documentation = "Interval in milliseconds between scheduled log batches. Defaults to 1,000 (1 second).")
        long blrpScheduleDelay,

        @Property(
                value = "blrp.max.queue.size",
                defaultValue = "2048",
                documentation = "Maximum number of log records waiting to be batched. Defaults to 2,048.")
        int blrpMaxQueueSize,

        @Property(
                value = "blrp.max.export.batch.size",
                defaultValue = "512",
                documentation = "Maximum number of log records per export batch. Defaults to 512.")
        int blrpMaxExportBatchSize,

        @Property(
                value = "blrp.export.timeout",
                defaultValue = "30000",
                documentation =
                        "Time limit in milliseconds for exporting a log batch. Defaults to 30,000 (30 seconds).")
        long blrpExportTimeout,

        @Property(
                value = "metric.export.interval",
                defaultValue = "60000",
                documentation =
                        "Interval in milliseconds between scheduled metric exports. Defaults to 60,000 (1 minute).")
        long metricExportInterval,

        @Property(
                value = "metric.export.timeout",
                defaultValue = "30000",
                documentation =
                        "Time limit in milliseconds for a scheduled metric export. Defaults to 30,000 (30 seconds).")
        long metricExportTimeout,

        @Property(
                value = "exporter.otlp.yca.queue.items",
                defaultValue = "256",
                documentation =
                        "Maximum retained export batches per signal (traces, logs, or metrics). Defaults to 256, including batches "
                                + "being sent or waiting to retry.")
        int queueItems,

        @Property(
                value = "exporter.otlp.yca.queue.bytes",
                defaultValue = "8388608",
                documentation =
                        "Maximum estimated JSON bytes retained per signal, including batches being sent or waiting to retry. Defaults "
                                + "to 8,388,608 bytes (8 MiB).")
        long queueBytes,

        @Property(
                value = "exporter.otlp.yca.max.payload.bytes",
                defaultValue = "1048576",
                documentation =
                        "Maximum estimated JSON size of a single export payload. Defaults to 1,048,576 bytes (1 MiB).")
        int maxPayloadBytes,

        @Property(
                value = "exporter.otlp.yca.max.inflight",
                defaultValue = "3",
                documentation = "Maximum simultaneous HTTP sends across traces, logs, and metrics. Defaults to 3.")
        int maxInflight,

        @Property(
                value = "exporter.otlp.yca.max.attempts",
                defaultValue = "4",
                documentation = "Maximum send attempts per export, including the first. Defaults to 4.")
        int maxAttempts,

        @Property(
                value = "exporter.otlp.yca.export.deadline",
                defaultValue = "30000",
                documentation =
                        "Maximum time in milliseconds an export payload can live, from joining the queue through all retries. Defaults "
                                + "to 30,000 (30 seconds).")
        long exportDeadline,

        @Property(
                value = "exporter.otlp.yca.retry.initial.delay",
                defaultValue = "200",
                documentation =
                        "Starting delay in milliseconds before retrying an export. Defaults to 200. The delay grows exponentially with "
                                + "a small random variation.")
        long retryInitialDelay,

        @Property(
                value = "exporter.otlp.yca.retry.max.delay",
                defaultValue = "5000",
                documentation =
                        "Maximum retry delay in milliseconds calculated by YCA. Defaults to 5,000 (5 seconds). A collector's "
                                + "`Retry-After` can request a longer wait.")
        long retryMaxDelay,

        @Property(
                value = "exporter.otlp.yca.close.timeout",
                defaultValue = "2000",
                documentation =
                        "Maximum time in milliseconds to send remaining telemetry on shutdown before abandoning it. Defaults to 2,000 "
                                + "(2 seconds).")
        long closeTimeout) {}
