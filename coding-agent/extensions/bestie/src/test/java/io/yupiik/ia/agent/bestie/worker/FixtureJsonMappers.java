/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/** Selects real generated codecs for short-lived fixture protocols, without application beans. */
public final class FixtureJsonMappers {
    private FixtureJsonMappers() {}

    /**
     * Includes record components, generic collection elements and enums transitively.
     * Polymorphic Object components require explicit concrete roots from the caller.
     * Reflection selects model types only; all JSON is handled by production generated codecs.
     */
    public static JsonMapper forRecords(final Class<?>... roots) {
        return TestJsonMappers.forModels(
                key -> Optional.empty(), modelTypes(roots).toArray(Class<?>[]::new));
    }

    /** Model selection for fixture-owned Fusion containers using the same codec filter. */
    public static Set<Class<?>> modelTypes(final Class<?>... roots) {
        final var models = new LinkedHashSet<Class<?>>();
        for (final var root : roots) {
            collect(root, models);
        }
        if (models.isEmpty()) {
            throw new IllegalArgumentException("Fixture mapper requires record or enum roots");
        }
        return Set.copyOf(models);
    }

    private static void collect(final Type type, final Set<Class<?>> models) {
        if (type instanceof ParameterizedType parameterized) {
            collect(parameterized.getRawType(), models);
            for (final var argument : parameterized.getActualTypeArguments()) {
                collect(argument, models);
            }
        } else if (type instanceof Class<?> model) {
            if (model.isArray()) {
                collect(model.getComponentType(), models);
            } else if ((model.isRecord() || model.isEnum()) && models.add(model) && model.isRecord()) {
                for (final var component : model.getRecordComponents()) {
                    collect(component.getGenericType(), models);
                }
            }
        }
    }
}
