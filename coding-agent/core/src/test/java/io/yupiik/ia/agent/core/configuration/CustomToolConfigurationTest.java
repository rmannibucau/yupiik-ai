/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class CustomToolConfigurationTest {
    @Test
    void legacyConstructorDefaultsToSimpleJson() {
        assertEquals(
                "simple-json",
                config("tool", "/bin/tool", null, List.of(), null, 60, 1024, 1024)
                        .outputProtocol());
    }

    @Test
    void onlySimpleJsonIsAccepted() {
        assertEquals("simple-json", protocol(null).outputProtocol());
        assertEquals("simple-json", protocol("simple-json").outputProtocol());
        for (final var value :
                List.of("", "json", "JSON", "effects-v1", "effects-v2", " simple-json", "simple-json ")) {
            assertThrows(IllegalArgumentException.class, () -> protocol(value));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new CustomToolConfiguration(
                        null, null, null, null, null, null, null, false, false, 0, 0, 0, "unknown"));
    }

    @Test
    void generatedCodecPreservesProtocolAndNormalizesOmission(final JsonMapper mapper) {
        assertEquals(
                "simple-json",
                mapper.fromString(CustomToolConfiguration.class, "{\"enabled\":false}")
                        .outputProtocol());
        assertEquals(
                "simple-json",
                mapper.fromString(CustomToolConfiguration.class, "{\"enabled\":false,\"outputProtocol\":null}")
                        .outputProtocol());
        final var optedIn = protocol("simple-json");
        assertEquals(optedIn, mapper.fromString(CustomToolConfiguration.class, mapper.toString(optedIn)));
        assertThrows(
                RuntimeException.class,
                () -> mapper.fromString(
                        CustomToolConfiguration.class, "{\"enabled\":false,\"outputProtocol\":\"unknown\"}"));
        for (final var legacy : List.of("json", "effects-v1")) {
            assertThrows(
                    RuntimeException.class,
                    () -> mapper.fromString(
                            CustomToolConfiguration.class,
                            "{\"enabled\":false,\"outputProtocol\":\"" + legacy + "\"}"));
        }
    }

    private CustomToolConfiguration protocol(final String value) {
        return new CustomToolConfiguration(
                "tool", "Description", "{}", "/bin/tool", List.of(), null, null, true, false, 60, 1024, 1024, value);
    }

    @Test
    void omittedEnvironmentComponentsRemainEmptyAndLiteral() {
        final var empty = new SandboxEnvironmentConfiguration(null, null);
        assertEquals(List.of(), empty.inherit());
        assertEquals(Map.of(), empty.set());
        final var literal = new SandboxEnvironmentConfiguration(null, Map.of("TOKEN", "${not.interpolated}"));
        assertEquals(List.of(), literal.inherit());
        assertEquals(Map.of("TOKEN", "${not.interpolated}"), literal.set());
        assertThrows(UnsupportedOperationException.class, () -> literal.set().clear());
    }

    @Test
    void acceptsAbsoluteAndHomePathsAndSnapshotsLiteralArguments() {
        final var args = new ArrayList<>(List.of("${literal}", "space argument"));
        final var config = config("tool_1-name", "~/bin/tool", "~/work", args, null, 3600, 16777216, 1);
        args.clear();
        assertEquals(List.of("${literal}", "space argument"), config.args());
        assertEquals("~/bin/tool", config.binary());
        assertEquals(List.of(), config.environment().inherit());
        assertEquals(Map.of(), config.environment().set());
        assertThrows(UnsupportedOperationException.class, () -> config.args().clear());
        config("_tool", "/usr/bin/tool", "/work", List.of(), null, 1, 1, 16777216);
    }

    @Test
    void rejectsUnsafeNamesAndPaths() {
        for (final var name : List.of("", "1tool", "tool.name", "tool:name", "with space", "a".repeat(65))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> config(name, "/bin/tool", null, List.of(), null, 60, 1024, 1024));
        }
        for (final var path : List.of("tool", "./tool", "~someone/tool", "~", "/bin/tool\0")) {
            assertThrows(
                    IllegalArgumentException.class, () -> config("tool", path, null, List.of(), null, 60, 1024, 1024));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> config("tool", "/bin/tool", path, List.of(), null, 60, 1024, 1024));
        }
        assertThrows(IllegalArgumentException.class, () -> config("tool", null, null, List.of(), null, 60, 1024, 1024));
        assertThrows(
                IllegalArgumentException.class,
                () -> config("tool", "/bin/tool", null, List.of("bad\0arg"), null, 60, 1024, 1024));
    }

    @Test
    void rejectsUnboundedLimits() {
        for (final var timeout : List.of(-1, 0, 3601, Integer.MAX_VALUE)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> config("tool", "/bin/tool", null, List.of(), null, timeout, 1024, 1024));
        }
        for (final var bytes : List.of(-1, 0, 16777217, Integer.MAX_VALUE)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> config("tool", "/bin/tool", null, List.of(), null, 60, bytes, 1024));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> config("tool", "/bin/tool", null, List.of(), null, 60, 1024, bytes));
        }
    }

    @Test
    void validatesEnvironmentWithoutResolvingOrInterpolatingValues() {
        for (final var name : List.of("CUSTOM_TOOL_INPUT", "custom_tool_input", "BAD=NAME", "BAD-NAME", "1BAD")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> config(
                            "tool",
                            "/bin/tool",
                            null,
                            List.of(),
                            new SandboxEnvironmentConfiguration(List.of(name), Map.of()),
                            60,
                            1024,
                            1024));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> config(
                            "tool",
                            "/bin/tool",
                            null,
                            List.of(),
                            new SandboxEnvironmentConfiguration(List.of(), Map.of(name, "literal")),
                            60,
                            1024,
                            1024));
        }
        final var environment = new SandboxEnvironmentConfiguration(
                List.of("CUSTOM_NOT_PRESENT_IN_AMBIENT"), Map.of("TOKEN", "${not.interpolated}"));
        final var config = config("tool", "/bin/tool", null, List.of(), environment, 60, 1024, 1024);
        assertEquals(environment, config.environment());
    }

    private static CustomToolConfiguration config(
            final String name,
            final String binary,
            final String directory,
            final List<String> args,
            final SandboxEnvironmentConfiguration environment,
            final int timeout,
            final int input,
            final int output) {
        return new CustomToolConfiguration(
                name,
                "Description",
                "{\"type\":\"object\"}",
                binary,
                args,
                directory,
                environment,
                true,
                false,
                timeout,
                input,
                output);
    }
}
