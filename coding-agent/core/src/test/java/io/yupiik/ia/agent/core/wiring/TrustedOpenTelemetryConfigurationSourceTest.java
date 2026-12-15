/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.configuration.impl.MapConfigSource;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationImpl;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TrustedOpenTelemetryConfigurationSourceTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"$inherit\":false}", "{\"$inherit\":true}"})
    void globalTelemetrySurvivesProjectInheritance(final String project) throws IOException {
        Files.writeString(
                directory.resolve("global.json"),
                "{\"otel\":{\"sdk\":{\"disabled\":false},\"exporter\":{\"otlp\":{\"endpoint\":\"https://trusted.invalid\"}}}}");
        writeProject(project);
        final var source = source(Map.of());
        assertEquals("false", source.get("otel.sdk.disabled"));
        assertEquals("https://trusted.invalid", source.get("otel.exporter.otlp.endpoint"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"otel\":{\"sdk\":{\"disabled\":false}}}",
                "{\"otel.exporter.otlp.endpoint\":\"https://repository.invalid\"}",
                "{\"otel-sdk-disabled\":false}",
                "{\"yca\":{\"otel\":{\"sdk\":{\"disabled\":false}}}}"
            })
    void repositoryCannotConfigureExport(final String project) throws IOException {
        writeProject(project);
        assertThrows(IllegalArgumentException.class, () -> source(Map.of()).get("otel.sdk.disabled"));
    }

    @Test
    void disabledProjectSourceIsNotRead() throws IOException {
        Files.writeString(directory.resolve("global.json"), "{\"otel\":{\"sdk\":{\"disabled\":true}}}");
        writeProject("{\"otel\":{\"sdk\":{\"disabled\":false}}}");
        assertEquals(
                "true",
                source(Map.of("yca.configuration.project.enabled", "false")).get("otel.sdk.disabled"));
    }

    private LazyJsonConfigurationSource source(final Map<String, String> overrides) {
        final var values = new HashMap<String, String>(overrides);
        values.put("yca.workingDir", directory.toString());
        values.put("yca.configuration.json", directory.resolve("global.json").toString());
        return new LazyJsonConfigurationSource(new ConfigurationImpl(List.of(new MapConfigSource(values))));
    }

    private void writeProject(final String json) throws IOException {
        Files.createDirectories(directory.resolve(".yca"));
        Files.writeString(directory.resolve(".yca/configuration.json"), json);
    }
}
