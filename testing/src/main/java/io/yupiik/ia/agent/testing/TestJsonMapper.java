/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.testing;

import static java.util.stream.Collectors.toUnmodifiableSet;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.json.JsonMapper;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;

/**
 * Injects JSON-only mappers owned by the supplied JUnit context, not the test-plan root.
 * Equal unordered, deduplicated model selections share a mapper within that context.
 * JUnit 6 closes stored AutoCloseable mappers when the owning context ends.
 */
public class TestJsonMapper implements ParameterResolver {
    @Override
    public boolean supportsParameter(final ParameterContext parameterContext, final ExtensionContext extensionContext) {
        return parameterContext.getParameter().getType() == JsonMapper.class;
    }

    @Override
    public Object resolveParameter(final ParameterContext parameterContext, final ExtensionContext extensionContext) {
        final Set<Class<?>> selected = parameterContext
                .findAnnotation(JsonModels.class)
                .map(it -> Arrays.stream(it.value()).collect(toUnmodifiableSet()))
                .orElseGet(Set::of);
        return extensionContext
                .getStore(ExtensionContext.Namespace.create(TestJsonMapper.class, extensionContext.getUniqueId()))
                .computeIfAbsent(
                        selected,
                        _ -> TestJsonMappers.forModels(Configuration.of(Map.of()), selected.toArray(Class<?>[]::new)),
                        JsonMapper.class);
    }
}
