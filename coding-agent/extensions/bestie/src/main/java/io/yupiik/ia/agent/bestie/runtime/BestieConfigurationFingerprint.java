/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Stable configuration identity across processes; object key order is not configuration authority. */
public final class BestieConfigurationFingerprint {
    private BestieConfigurationFingerprint() {}

    public static String digest(final JsonMapper mapper, final Object configuration) {
        Objects.requireNonNull(mapper, "JSON mapper required");
        Objects.requireNonNull(configuration, "Configuration required");
        // Use the injected model codecs first. Only the resulting JSON value tree is canonicalized;
        // there is no alternate model serializer, reflection or provider-specific field omission.
        final var value = mapper.fromString(Object.class, mapper.toString(configuration));
        return digestValue(mapper, value);
    }

    private static String digestValue(final JsonMapper mapper, final Object value) {
        // An explicit Object-valued model field preserves JSON number/string distinctions through
        // Fusion's generic value codec instead of selecting a BigDecimal-specific root-map codec.
        final var canonical = mapper.toString(new Document(ordered(value)));
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Configuration fingerprint unavailable", unavailable);
        }
    }

    /** Custom executables have a separate pin; presentation settings have no worker authority. */
    public static String workerRuntimeDigest(final JsonMapper mapper, final Object configuration) {
        final var value = mapper.fromString(Object.class, mapper.toString(configuration));
        if (value instanceof Map<?, ?> source) {
            final var root = new TreeMap<String, Object>();
            source.forEach((key, item) -> root.put((String) key, item));
            // Deliberately keep all other fields (including providers, logging, secrets, hooks,
            // sandbox, and permissions) by default. New settings remain pinned until reviewed.
            root.keySet().removeAll(List.of("labels", "maxLineLength", "metrics", "prompt", "view"));
            if (root.get("tools") instanceof Map<?, ?> sourceTools) {
                final var tools = new TreeMap<String, Object>();
                sourceTools.forEach((key, item) -> tools.put((String) key, item));
                tools.put("custom", List.of());
                root.put("tools", tools);
            }
            return digestValue(mapper, root);
        }
        throw new IllegalArgumentException("Runtime configuration object required");
    }

    private static Object ordered(final Object value) {
        if (value instanceof Map<?, ?> map) {
            final var result = new TreeMap<String, Object>();
            for (final var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("JSON object key required");
                }
                result.put(key, ordered(entry.getValue()));
            }
            return result;
        }
        if (value instanceof List<?> list) {
            // Lists, unlike object keys, retain their policy-relevant order.
            return list.stream().map(BestieConfigurationFingerprint::ordered).toList();
        }
        return value;
    }

    @JsonModel
    public record Document(Object value) {}
}
