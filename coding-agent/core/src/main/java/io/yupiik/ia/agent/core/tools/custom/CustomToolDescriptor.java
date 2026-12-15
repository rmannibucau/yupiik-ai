/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Model-visible metadata only; execution configuration must never be added here. */
@JsonModel
public record CustomToolDescriptor(
        String name, String description, Map<String, Object> schema, boolean readonly, String revision) {
    public CustomToolDescriptor {
        schema = immutableObject(schema);
    }

    private static Map<String, Object> immutableObject(final Map<?, ?> source) {
        final var copy = new TreeMap<String, Object>();
        source.forEach((key, value) -> copy.put((String) key, immutable(value)));
        return Collections.unmodifiableMap(copy);
    }

    private static Object immutable(final Object value) {
        if (value instanceof Map<?, ?> map) {
            return immutableObject(map);
        }
        if (value instanceof List<?> list) {
            final var copy = new ArrayList<Object>(list.size());
            list.forEach(item -> copy.add(immutable(item)));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }
}
