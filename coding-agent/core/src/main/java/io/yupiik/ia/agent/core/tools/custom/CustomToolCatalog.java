/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Immutable startup snapshot. It never starts executables or resolves inherited environment values. */
@ApplicationScoped
public class CustomToolCatalog {
    private final Map<String, CustomExecutableTool> byName;
    private final List<CustomExecutableTool> tools;

    protected CustomToolCatalog() { // Fusion's lazy application-scoped proxy.
        byName = Map.of();
        tools = List.of();
    }

    public CustomToolCatalog(
            final CodingAgentConfiguration configuration, final JsonMapper mapper, final CustomToolExecutor executor) {
        final var entries = new TreeMap<String, CustomExecutableTool>();
        final var configured = configuration.tools() == null
                ? List.<CustomToolConfiguration>of()
                : configuration.tools().custom();
        for (final var config : configured) {
            if (!config.enabled()) {
                continue;
            }
            final var schema = parseSchema(mapper, config.jsonSchema());
            // Constructing the descriptor canonicalizes and deeply freezes schema key order.
            final var metadata =
                    new CustomToolDescriptor(config.name(), config.description(), schema, config.readonly(), "");
            final var revision = revision(mapper.toString(
                    List.of(metadata.name(), metadata.description(), metadata.schema(), metadata.readonly())));
            final var descriptor = new CustomToolDescriptor(
                    metadata.name(), metadata.description(), metadata.schema(), metadata.readonly(), revision);
            if (entries.putIfAbsent(config.name(), new CustomExecutableTool(config, descriptor, executor)) != null) {
                throw new IllegalArgumentException("Duplicate custom tool name: " + config.name());
            }
        }
        byName = Collections.unmodifiableMap(entries);
        tools = List.copyOf(entries.values());
    }

    public CustomExecutableTool find(final String name) {
        return name == null ? null : byName.get(name);
    }

    public List<CustomExecutableTool> tools() {
        return tools;
    }

    private static Map<String, Object> parseSchema(final JsonMapper mapper, final String json) {
        final Object parsed;
        try {
            StrictJsonDocument.validate(json, () -> {});
            parsed = mapper.fromString(Object.class, json);
        } catch (final RuntimeException | StackOverflowError failure) {
            // Do not echo configuration or parser diagnostics, which can contain sensitive input.
            throw new IllegalArgumentException("Custom tool jsonSchema must be a JSON object schema");
        }
        if (!(parsed instanceof Map<?, ?> object) || !"object".equals(object.get("type"))) {
            throw new IllegalArgumentException("Custom tool jsonSchema must have type object");
        }
        final var schema = new TreeMap<String, Object>();
        object.forEach((key, value) -> schema.put((String) key, value));
        return schema;
    }

    private static String revision(final String metadata) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(metadata.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }
}
