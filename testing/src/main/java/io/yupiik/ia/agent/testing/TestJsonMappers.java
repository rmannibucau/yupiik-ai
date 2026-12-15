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

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.mapper.DelegatingMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import java.lang.reflect.ParameterizedType;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;

/** Isolated JSON-only Fusion containers for tests and child-process fixtures. */
public final class TestJsonMappers {
    private TestJsonMappers() {}

    /** Discovers all codecs. The caller must close the returned mapper. */
    public static JsonMapper create(final Configuration configuration) {
        return forModels(configuration);
    }

    /**
     * Discovers Fusion modules normally, retaining only JSON beans and the default emitter/runtime.
     * Only codecs whose declared model is exactly one of {@code models} are retained; an empty selection
     * retains all codecs. Dependencies of selected models must be selected explicitly too.
     * Application configuration beans and listeners are excluded in favor of the supplied configuration.
     * Closing the mapper closes its lookup and container, once, even if destruction fails.
     */
    public static JsonMapper forModels(final Configuration configuration, final Class<?>... models) {
        Objects.requireNonNull(configuration, "configuration");
        final Set<Class<?>> selected =
                Arrays.stream(models).map(Objects::requireNonNull).collect(toUnmodifiableSet());
        final var container = ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Configuration.class, () -> configuration))
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (_, bean) -> {
                            final var raw = bean.type() instanceof ParameterizedType parameterized
                                    ? parameterized.getRawType()
                                    : bean.type();
                            if (!(raw instanceof Class<?> type)) {
                                return false;
                            }
                            return JsonMapper.class.isAssignableFrom(type)
                                    || type == Emitter.class
                                    || type == RuntimeContainer.class
                                    || JsonCodec.class.isAssignableFrom(type)
                                            && (selected.isEmpty()
                                                    || bean.type() instanceof ParameterizedType parameterized
                                                            && selected.contains(parameterized
                                                                    .getActualTypeArguments()[0]));
                        };
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (_, _) -> false;
                    }
                })
                .start();
        try {
            final var lookup = container.lookup(JsonMapper.class);
            try {
                return new DelegatingMapper(lookup.instance()) {
                    private final AtomicBoolean closed = new AtomicBoolean();

                    @Override
                    public void close() {
                        if (closed.compareAndSet(false, true)) {
                            try (container;
                                    lookup) {
                                // Reverse resource order closes the lookup before the container.
                            }
                        }
                    }
                };
            } catch (final RuntimeException | Error failure) {
                try (lookup) {
                    throw failure;
                }
            }
        } catch (final RuntimeException | Error failure) {
            try (container) {
                throw failure;
            }
        }
    }
}
