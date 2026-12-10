/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@JsonModel
public record CustomToolConfiguration(
        @Property(
                documentation =
                        "Unique name the model uses to call this tool. Use at most 64 letters, digits, underscores, or hyphens.")
        String name,

        @Property(
                documentation =
                        "Description shown to the model. Explain when to use the tool and what it returns. Do not include secrets.")
        String description,

        @Property(
                documentation =
                        "JSON Schema for the tool's input parameters. Supply a JSON object encoded as a string.")
        String jsonSchema,

        @Property(
                documentation =
                        "Path to the executable. Use an absolute path or a path starting with `~/`; YCA does not search `PATH`.")
        String binary,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation = "Arguments passed to the executable as written. Defaults to no arguments.")
        List<String> args,

        @Property(
                documentation =
                        "Working directory for the executable. Use an absolute path or a path starting with `~/`. If unset, use the "
                                + "session's working directory.")
        String directory,

        @Property(
                documentation =
                        "Which variables to inherit and which literal values to set for the process. Values are not interpolated.")
        SandboxEnvironmentConfiguration environment,

        @Property(defaultValue = "true", documentation = "Register this custom tool. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "false",
                documentation = "Declare this tool read-only if it does not change state. Off by default.")
        boolean readonly,

        @Property(
                defaultValue = "60",
                documentation = "Maximum execution time in seconds. Defaults to 60; accepts 1-3,600.")
        int timeoutSeconds,

        @Property(
                defaultValue = "1048576",
                documentation = "Maximum tool input in bytes. Defaults to 1,048,576 (1 MiB); accepts 1-16,777,216.")
        int maxInputBytes,

        @Property(
                defaultValue = "1048576",
                documentation = "Maximum tool output in bytes. Defaults to 1,048,576 (1 MiB); accepts 1-16,777,216.")
        int maxOutputBytes,

        @Property(
                defaultValue = "\"simple-json\"",
                documentation =
                        "Response format. Defaults to `simple-json`: the executable returns a typed JSON object before it exits.")
        String outputProtocol) {
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");
    private static final Pattern ENVIRONMENT_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    public CustomToolConfiguration {
        outputProtocol = outputProtocol == null ? "simple-json" : outputProtocol;
        if (!"simple-json".equals(outputProtocol)) {
            throw new IllegalArgumentException("Invalid custom tool output protocol");
        }
        args = args == null ? List.of() : List.copyOf(args);
        environment = environment == null ? new SandboxEnvironmentConfiguration(List.of(), Map.of()) : environment;
        if (enabled) {
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid custom tool name");
            }
            if (description == null || description.isBlank()) {
                throw new IllegalArgumentException("Custom tool description is required");
            }
            validatePath(binary, false);
            validatePath(directory, true);
            if (args.stream().anyMatch(arg -> arg.contains("\0"))) {
                throw new IllegalArgumentException("Invalid custom tool argument");
            }
            if (timeoutSeconds < 1
                    || timeoutSeconds > 3600
                    || maxInputBytes < 1
                    || maxInputBytes > 16777216
                    || maxOutputBytes < 1
                    || maxOutputBytes > 16777216) {
                throw new IllegalArgumentException("Custom tool limits are out of bounds");
            }
            environment.inherit().forEach(CustomToolConfiguration::validateEnvironmentName);
            environment.set().forEach((key, value) -> {
                validateEnvironmentName(key);
                if (value.contains("\0")) {
                    throw new IllegalArgumentException("Invalid custom tool environment value");
                }
            });
        }
    }

    public CustomToolConfiguration(
            final String name,
            final String description,
            final String jsonSchema,
            final String binary,
            final List<String> args,
            final String directory,
            final SandboxEnvironmentConfiguration environment,
            final boolean enabled,
            final boolean readonly,
            final int timeoutSeconds,
            final int maxInputBytes,
            final int maxOutputBytes) {
        this(
                name,
                description,
                jsonSchema,
                binary,
                args,
                directory,
                environment,
                enabled,
                readonly,
                timeoutSeconds,
                maxInputBytes,
                maxOutputBytes,
                "simple-json");
    }

    private static void validatePath(final String value, final boolean optional) {
        if (optional && (value == null || value.isBlank())) {
            return;
        }
        if (value == null
                || value.isBlank()
                || value.contains("\0")
                || (!value.startsWith("~/") && !Path.of(value).isAbsolute())) {
            throw new IllegalArgumentException("Custom tool path must be absolute or home-relative");
        }
    }

    private static void validateEnvironmentName(final String name) {
        if (!ENVIRONMENT_NAME.matcher(name).matches() || "CUSTOM_TOOL_INPUT".equalsIgnoreCase(name)) {
            throw new IllegalArgumentException("Invalid or reserved custom tool environment name");
        }
    }
}
