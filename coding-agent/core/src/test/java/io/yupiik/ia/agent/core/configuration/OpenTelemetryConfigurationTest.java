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
package io.yupiik.ia.agent.core.configuration;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class OpenTelemetryConfigurationTest {
    @Nested
    @FusionSupport(modules = ConfigurationTestModule.class)
    class Defaults {
        @Test
        void bindsGeneratedRoot(@Fusion final OpenTelemetryConfiguration config) {
            assertTrue(config.sdkDisabled());
            assertEquals("http://localhost:4318", config.endpoint());
            assertEquals("http/json", config.protocol());
            assertEquals("gzip", config.compression());
            assertEquals("", config.headers());
            assertNull(config.serviceName());
            assertNull(config.tracesProtocol());
            assertNull(config.logsProtocol());
            assertNull(config.metricsProtocol());
            assertNull(config.tracesCompression());
            assertNull(config.logsCompression());
            assertNull(config.metricsCompression());
            assertEquals("", config.resourceAttributes());
            assertNull(config.tracesEndpoint());
            assertNull(config.logsHeaders());
            assertEquals(0, config.metricsTimeout());
            assertEquals(10000, config.timeout());
            assertEquals(5000, config.bspScheduleDelay());
            assertEquals(2048, config.bspMaxQueueSize());
            assertEquals(512, config.bspMaxExportBatchSize());
            assertEquals(30000, config.bspExportTimeout());
            assertEquals(1000, config.blrpScheduleDelay());
            assertEquals(2048, config.blrpMaxQueueSize());
            assertEquals(512, config.blrpMaxExportBatchSize());
            assertEquals(30000, config.blrpExportTimeout());
            assertEquals(60000, config.metricExportInterval());
            assertEquals(30000, config.metricExportTimeout());
            assertEquals(256, config.queueItems());
            assertEquals(8388608, config.queueBytes());
            assertEquals(1048576, config.maxPayloadBytes());
            assertEquals(3, config.maxInflight());
            assertEquals(4, config.maxAttempts());
        }
    }

    @Nested
    @FusionSupport(modules = ResourceOnlyModule.class)
    class ResourceOnly {
        @Test
        void unsetServiceNameDoesNotMaskResourceName(@Fusion final OpenTelemetryConfiguration config) {
            assertNull(config.serviceName());
            assertEquals("service.name=resource-service", config.resourceAttributes());
        }
    }

    public static class ResourceOnlyModule extends ConfigurationTestModule {
        public ResourceOnlyModule() {
            super(Map.of("otel.resource.attributes", "service.name=resource-service"));
        }
    }

    @Nested
    @FusionSupport(modules = OverridesModule.class)
    class Overrides {
        @Test
        void bindsDottedStandardAndBoundKeys(@Fusion final OpenTelemetryConfiguration config) {
            assertFalse(config.sdkDisabled());
            assertEquals("explicit-service", config.serviceName());
            assertEquals("service.name=resource-service", config.resourceAttributes());
            assertEquals("http/json", config.tracesProtocol());
            assertEquals("http/json", config.logsProtocol());
            assertEquals("http/json", config.metricsProtocol());
            assertEquals("gzip", config.tracesCompression());
            assertEquals("none", config.logsCompression());
            assertEquals("gzip", config.metricsCompression());
            assertEquals("http://collector:4318/base", config.endpoint());
            assertEquals("http://traces:4318/custom", config.tracesEndpoint());
            assertEquals("Authorization=token", config.logsHeaders());
            assertEquals(123, config.metricsTimeout());
            assertEquals("none", config.compression());
            assertEquals(7, config.queueItems());
            assertEquals(4096, config.queueBytes());
            assertEquals(99, config.bspScheduleDelay());
            assertEquals(101, config.blrpExportTimeout());
            assertEquals(103, config.metricExportInterval());
        }
    }

    public static class OverridesModule extends ConfigurationTestModule {
        public OverridesModule() {
            super(Map.ofEntries(
                    Map.entry("otel.sdk.disabled", "false"),
                    Map.entry("otel.service.name", "explicit-service"),
                    Map.entry("otel.resource.attributes", "service.name=resource-service"),
                    Map.entry("otel.exporter.otlp.traces.protocol", "http/json"),
                    Map.entry("otel.exporter.otlp.logs.protocol", "http/json"),
                    Map.entry("otel.exporter.otlp.metrics.protocol", "http/json"),
                    Map.entry("otel.exporter.otlp.traces.compression", "gzip"),
                    Map.entry("otel.exporter.otlp.logs.compression", "none"),
                    Map.entry("otel.exporter.otlp.metrics.compression", "gzip"),
                    Map.entry("otel.exporter.otlp.endpoint", "http://collector:4318/base"),
                    Map.entry("otel.exporter.otlp.traces.endpoint", "http://traces:4318/custom"),
                    Map.entry("otel.exporter.otlp.logs.headers", "Authorization=token"),
                    Map.entry("otel.exporter.otlp.metrics.timeout", "123"),
                    Map.entry("otel.exporter.otlp.compression", "none"),
                    Map.entry("otel.exporter.otlp.yca.queue.items", "7"),
                    Map.entry("otel.exporter.otlp.yca.queue.bytes", "4096"),
                    Map.entry("otel.bsp.schedule.delay", "99"),
                    Map.entry("otel.blrp.export.timeout", "101"),
                    Map.entry("otel.metric.export.interval", "103")));
        }
    }
}
