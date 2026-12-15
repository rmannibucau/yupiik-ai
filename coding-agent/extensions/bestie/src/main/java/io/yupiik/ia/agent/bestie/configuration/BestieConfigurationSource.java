/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.configuration.JsonConfigurationSource;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** JSON/configuration boundary. String maps are properties; string lists are delimited scalars. */
public final class BestieConfigurationSource implements ConfigurationSource {
    private static final Set<String> STRING_MAPS =
            Set.of("httpClient.headers", "prompt.colors", "sandbox.environment.set");
    private final ConfigurationSource delegate;
    private final Map<String, Object> collections;

    public BestieConfigurationSource(final Map<String, Object> document, final JsonMapper mapper) {
        final var immutable = BestieConfigurationDocument.freeze(document);
        delegate = new JsonConfigurationSource(new StringReader(mapper.toString(immutable)));
        final var values = new LinkedHashMap<String, Object>();
        collect(immutable, "", values);
        collections = Map.copyOf(values);
    }

    @Override
    public String get(final String key) {
        final var normalized = (key.startsWith("yca.") ? key.substring(4) : key).replace('-', '.');
        final var value = collections.get(normalized);
        if (value instanceof Map<?, ?> map) {
            return stringMap(normalized, map);
        }
        if (value instanceof List<?> list) {
            return encodeStringList(normalized, list);
        }
        return delegate.get(normalized);
    }

    void validateEncodings() {
        collections.forEach((path, value) -> {
            if (value instanceof Map<?, ?> map) {
                stringMap(path, map);
            } else if (value instanceof List<?> list) {
                encodeStringList(path, list);
            }
        });
    }

    private void collect(final Object value, final String path, final Map<String, Object> values) {
        if (value instanceof Map<?, ?> map) {
            if (STRING_MAPS.contains(path)
                    || (path.startsWith("tools.custom.") && path.endsWith(".environment.set"))
                    || (path.startsWith("provider.providers.")
                            && (path.endsWith(".headers") || path.endsWith(".dynamicHeaders")))) {
                values.put(path, map);
            } else {
                map.forEach((key, child) -> collect(child, path.isEmpty() ? key.toString() : path + '.' + key, values));
            }
        } else if (value instanceof List<?> list) {
            if (list.stream().allMatch(String.class::isInstance)) {
                values.put(path, list);
            } else {
                for (var index = 0; index < list.size(); index++) {
                    collect(list.get(index), path + '.' + index, values);
                }
            }
        }
    }

    private String stringMap(final String path, final Map<?, ?> map) {
        final var properties = new Properties();
        for (final var entry : map.entrySet()) {
            if (!(entry.getValue() instanceof String text)) {
                throw new IllegalArgumentException(path + " values must be strings");
            }
            properties.setProperty(entry.getKey().toString(), text);
        }
        try (final var writer = new StringWriter()) {
            properties.store(writer, null);
            return writer.toString();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Lossless scalar-list representation shared by JSON and mandatory bootstrap sources. */
    public static String encodeStringList(final String path, final List<?> list) {
        final var strings = list.stream().map(String.class::cast).toList();
        if (strings.stream().anyMatch(item -> item.isBlank() || !item.equals(item.strip()))) {
            // Fusion's scalar list factory strips items and drops blanks. Never silently change data.
            throw new IllegalArgumentException(path + " contains a blank or whitespace-padded list item");
        }
        final var separator = List.of(";", "!", "#", "%", ":", "/", "@", "_", "=").stream()
                .filter(candidate -> strings.stream().noneMatch(item -> item.contains(candidate)))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(path + " has no lossless list separator"));
        return strings.isEmpty() ? "" : "sep=" + separator + '\n' + String.join(separator, strings);
    }
}
