/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.parser.BufferProvider;
import io.yupiik.fusion.json.internal.parser.JsonParser;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Strict, bounded configuration JSON. No helpers, interpolation or executable configuration. */
public final class BestieConfigurationDocument {
    public static final int MAX_BYTES = 1024 * 1024;

    private BestieConfigurationDocument() {}
    /** Reads the trusted YCA base, including its optional namespace and editor metadata. */
    public static Map<String, Object> parseBase(final JsonMapper mapper, final String text) {
        final var base = new LinkedHashMap<>(parse(mapper, text));
        base.remove("x-disabled-providers");
        final var namespace = base.remove("yca");
        if (namespace != null) {
            object(namespace).forEach((key, value) -> {
                if (base.putIfAbsent(key, value) != null) {
                    throw new IllegalArgumentException("Ambiguous YCA base configuration key: " + key);
                }
            });
        }
        return Collections.unmodifiableMap(base);
    }

    public static Map<String, Object> parse(final JsonMapper mapper, final String text) {
        if (text.length() > MAX_BYTES) {
            throw new IllegalArgumentException("Configuration exceeds size limit");
        }
        // Object codecs overwrite duplicate keys: reject them before decoding, including escaped aliases.
        try (final var parser = new JsonParser(new StringReader(text), 8192, new BufferProvider(8192, 2), true)) {
            final var objects = new ArrayDeque<Set<String>>();
            var depth = 0;
            while (parser.hasNext()) {
                final var event = parser.next();
                switch (event) {
                    case START_OBJECT -> {
                        objects.push(new HashSet<>());
                        depth++;
                    }
                    case START_ARRAY -> depth++;
                    case END_OBJECT -> {
                        objects.pop();
                        depth--;
                    }
                    case END_ARRAY -> depth--;
                    case KEY_NAME -> {
                        if (!objects.peek().add(parser.getString())) {
                            throw new IllegalArgumentException("Duplicate configuration key");
                        }
                    }
                    case VALUE_NULL ->
                        throw new IllegalArgumentException("Configuration null values are not supported");
                    default -> {}
                }
                if (depth > 64) {
                    throw new IllegalArgumentException("Configuration nesting exceeds limit");
                }
            }
        }
        final var value = mapper.fromString(Object.class, text);
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Configuration must be a JSON object");
        }
        return object(freeze(value));
    }

    public static Object freeze(final Object value) {
        return freeze(value, 0);
    }

    private static Object freeze(final Object value, final int depth) {
        if (depth > 64) {
            throw new IllegalArgumentException("Configuration nesting exceeds limit");
        }
        if (value instanceof Map<?, ?> map) {
            final var copy = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> {
                if (!(key instanceof String name)) {
                    throw new IllegalArgumentException("Configuration object keys must be strings");
                }
                copy.put(name, freeze(item, depth + 1));
            });
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            final var copy = new ArrayList<Object>();
            list.forEach(item -> copy.add(freeze(item, depth + 1)));
            return Collections.unmodifiableList(copy);
        }
        if (value == null) {
            throw new IllegalArgumentException("Configuration null values are not supported");
        }
        if (value instanceof String
                || value instanceof Boolean
                || value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long
                || value instanceof BigInteger
                || value instanceof BigDecimal) {
            return value;
        }
        if (value instanceof Double number && Double.isFinite(number)) {
            return number;
        }
        if (value instanceof Float number && Float.isFinite(number)) {
            return number;
        }
        throw new IllegalArgumentException("Configuration values must be immutable finite JSON values");
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(final Object value) {
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Expected configuration object");
        }
        return (Map<String, Object>) value;
    }
}
