/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.ia.agent.bestie.cli.BestieCommands;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BestieTelemetryIsolationTest {
    @Test
    void workerMasksCollectorCredentialsAndInvocationOverridesWithoutReadingFiles() {
        final var invocation = new Args(List.of("bestie", "worker", "--otel-sdk-disabled", "false"));
        final var mandatory = new BestieRuntimeConstraintConfigurationSource(
                new ArgsConfigSource(List.of(
                        "--otel-exporter-otlp-headers", "Authorization=collector-secret",
                        "--opentelemetry-enabled", "true")),
                Optional.of(invocation));
        mandatory.register(new ConfigurationRegistration(Configuration.of(Map.of()), _ -> {}));
        assertTrue(BestieCommands.isWorker(invocation));
        assertTrue(mandatory.worker());
        assertEquals("true", mandatory.get("otel.sdk.disabled"));
        assertEquals("false", mandatory.get("yca.opentelemetry.enabled"));
        for (final var key : List.of(
                "otel.exporter.otlp.headers", "otel.exporter.otlp.traces.headers",
                "otel.exporter.otlp.metrics.headers", "otel.exporter.otlp.logs.headers",
                "otel.resource.attributes", "yca.opentelemetry.headers")) {
            assertEquals("", mandatory.get(key));
        }
        assertEquals("http://localhost:4318", mandatory.get("otel.exporter.otlp.endpoint"));
        assertNull(mandatory.get("yca.provider.apiKey"), "Provider isolation semantics must stay unchanged");
    }

    @Test
    void ownerDoesNotReceiveWorkerOverrides() {
        final var mandatory =
                new BestieRuntimeConstraintConfigurationSource(new ArgsConfigSource(List.of()), Optional.empty());
        mandatory.register(new ConfigurationRegistration(Configuration.of(Map.of()), _ -> {}));
        assertFalse(mandatory.worker());
        assertNull(mandatory.get("otel.sdk.disabled"));
        assertNull(mandatory.get("otel.exporter.otlp.headers"));
        assertFalse(BestieCommands.isWorker(new Args(List.of("bestie", "configuration"))));
        assertFalse(BestieCommands.isWorker(new Args(List.of("worker"))));
    }
}
