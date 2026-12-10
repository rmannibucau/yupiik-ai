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

import static io.yupiik.ia.agent.testing.JsonFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TestJsonMappersTest {
    @TempDir
    Path directory;

    @Test
    void exactSelectionsAndBuiltIns() {
        try (final var mapper = TestJsonMappers.forModels(Configuration.of(Map.of()), First.class)) {
            final var expected = new First("selected");
            assertEquals(expected, mapper.fromString(First.class, mapper.toString(expected)));
            assertEquals(Map.of("ok", true), mapper.fromString(Map.class, "{\"ok\":true}"));
            assertThrows(RuntimeException.class, () -> mapper.fromString(Second.class, "{}"));
            assertThrows(RuntimeException.class, () -> mapper.fromString(Composite.class, "{}"));
        }
        // No implicit transitive selection, nor assignability/package-based selection.
        try (final var mapper = TestJsonMappers.forModels(Configuration.of(Map.of()), Composite.class)) {
            assertThrows(
                    RuntimeException.class, () -> mapper.fromString(Composite.class, "{\"first\":{\"value\":\"v\"}}"));
        }
        try (final var mapper = TestJsonMappers.forModels(Configuration.of(Map.of()), Object.class)) {
            assertThrows(RuntimeException.class, () -> mapper.fromString(First.class, "{}"));
        }
        try (final var mapper = TestJsonMappers.forModels(Configuration.of(Map.of()), Composite.class, First.class)) {
            final var expected = new Composite(new First("nested"));
            assertEquals(expected, mapper.fromString(Composite.class, mapper.toString(expected)));
        }
        try (final var mapper = TestJsonMappers.create(Configuration.of(Map.of()))) {
            final var expected = new Second(42);
            assertEquals(expected, mapper.fromString(Second.class, mapper.toString(expected)));
        }
    }

    @Test
    void discoveryConfigurationDefaultDependenciesAndIdempotentClose() throws Exception {
        final var state = new ProbeState();
        final var configuration = Configuration.of(Map.of("fusion.json.rejectDuplicateKeys", "true"));
        state.configuration = configuration;
        try (final var loader = probeLoader(directory, state)) {
            withLoader(loader, () -> {
                final var mapper = TestJsonMappers.forModels(configuration, First.class);
                assertEquals(new First("v"), mapper.fromString(First.class, "{\"value\":\"v\"}"));
                assertThrows(RuntimeException.class, () -> mapper.fromString(Map.class, "{\"a\":1,\"a\":2}"));
                assertEquals(1, state.created.get());
                assertEquals(0, state.destroyed.get());
                mapper.close();
                mapper.close();
                assertEquals(1, state.destroyed.get());
                assertEquals(state.codecsCreated.get(), state.codecsDestroyed.get());
                try (final var all = TestJsonMappers.create(configuration)) {
                    assertEquals(new Second(2), all.fromString(Second.class, "{\"value\":2}"));
                }
            });
        }
        assertEquals(2, state.discovered.get());
        assertEquals(2, state.destroyed.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedLookupClosesAlreadyInitializedContainerResources(final boolean lazy) throws Exception {
        final var state = new ProbeState();
        state.failCreation = true;
        state.applicationScopedMapper = lazy;
        try (final var loader = probeLoader(directory, state)) {
            withLoader(loader, () -> {
                final var failure = assertThrows(
                        IllegalStateException.class,
                        () -> TestJsonMappers.forModels(Configuration.of(Map.of()), First.class));
                assertEquals("create failure", failure.getMessage());
            });
        }
        assertTrue(state.codecsCreated.get() > 0);
        assertEquals(state.codecsCreated.get(), state.codecsDestroyed.get());
    }

    @Test
    void failedLookupDestructionStillClosesContainerAndIsNotRepeated() throws Exception {
        final var state = new ProbeState();
        state.failDestruction = true;
        state.failCodecDestruction = true;
        try (final var loader = probeLoader(directory, state)) {
            withLoader(loader, () -> {
                final var mapper = TestJsonMappers.forModels(Configuration.of(Map.of()), First.class);
                final var failure = assertThrows(RuntimeException.class, mapper::close);
                assertEquals("destroy failure", failure.getMessage());
                assertEquals(1, failure.getSuppressed().length, "Container cleanup failure must be suppressed");
                assertEquals(1, state.destroyed.get());
                assertEquals(state.codecsCreated.get(), state.codecsDestroyed.get());
                assertDoesNotThrow(mapper::close);
                assertEquals(1, state.destroyed.get());
            });
        }
    }

    public static URLClassLoader probeLoader(final Path directory, final ProbeState state) throws Exception {
        final var descriptor = directory.resolve("META-INF/services/" + FusionModule.class.getName());
        Files.createDirectories(descriptor.getParent());
        Files.writeString(descriptor, ProbeModule.class.getName() + "\n");
        return new ProbeLoader(
                new URL[] {directory.toUri().toURL()}, Thread.currentThread().getContextClassLoader(), state);
    }

    public static void withLoader(final ClassLoader loader, final Runnable task) {
        final var thread = Thread.currentThread();
        final var previous = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(loader);
            task.run();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    public static final class ProbeState {
        public final AtomicInteger discovered = new AtomicInteger();
        public final AtomicInteger created = new AtomicInteger();
        public final AtomicInteger destroyed = new AtomicInteger();
        public final AtomicInteger codecsCreated = new AtomicInteger();
        public final AtomicInteger codecsDestroyed = new AtomicInteger();
        public final Map<JsonMapper, AtomicInteger> destructions = new ConcurrentHashMap<>();
        public volatile Configuration configuration;
        public volatile boolean failCreation;
        public volatile boolean failDestruction;
        public volatile boolean failCodecDestruction;
        public volatile boolean applicationScopedMapper;
    }

    private static final class ProbeLoader extends URLClassLoader {
        private final ProbeState state;

        private ProbeLoader(final URL[] urls, final ClassLoader parent, final ProbeState state) {
            super(urls, parent);
            this.state = state;
        }
    }

    // Only exposed for ServiceLoader. No generated binding classes are referenced.
    public static final class ProbeModule implements FusionModule {
        private final ProbeState state;

        public ProbeModule() {
            state = ((ProbeLoader) Thread.currentThread().getContextClassLoader()).state;
            state.discovered.incrementAndGet();
        }

        @Override
        public Stream<FusionBean<?>> beans() {
            return Stream.of(
                    new ProvidedInstanceBean<>(ApplicationScoped.class, Runnable.class, () -> {
                        fail("Application beans must not initialize");
                        return () -> {};
                    }),
                    new ProvidedInstanceBean<>(DefaultScoped.class, Configuration.class, () -> {
                        fail("Discovered configuration must not initialize");
                        return Configuration.of(Map.of());
                    }));
        }

        @Override
        public Stream<FusionListener<?>> listeners() {
            return Stream.of(new FusionListener<Start>() {
                @Override
                public Type eventType() {
                    return Start.class;
                }

                @Override
                public void onEvent(final RuntimeContainer container, final Start event) {
                    fail("Listeners must not run");
                }
            });
        }

        @Override
        public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
            return (_, bean) -> {
                final var raw = bean.type() instanceof ParameterizedType pt ? pt.getRawType() : bean.type();
                if (raw == JsonMapper.class) {
                    return wrap(bean, true);
                }
                if (raw == JsonCodec.class) {
                    return wrap(bean, false);
                }
                return bean;
            };
        }

        private <T> FusionBean<T> wrap(final FusionBean<T> delegate, final boolean mapper) {
            return new FusionBean<>() {
                @Override
                public Type type() {
                    return delegate.type();
                }

                @Override
                public Class<?> scope() {
                    return mapper && !state.applicationScopedMapper ? DefaultScoped.class : ApplicationScoped.class;
                }

                @Override
                @SuppressWarnings("rawtypes") // Fusion's lookups API uses JsonCodec.class as its raw class token.
                public T create(final RuntimeContainer container, final List<Instance<?>> dependents) {
                    if (mapper) {
                        try (final var runtime = container.lookup(RuntimeContainer.class);
                                final var emitter = container.lookup(Emitter.class);
                                final var configuration = container.lookup(Configuration.class)) {
                            assertSame(container, runtime.instance());
                            assertSame(container, emitter.instance());
                            if (state.configuration != null) {
                                assertSame(state.configuration, configuration.instance());
                            }
                        }
                        if (state.failCreation) {
                            try (final var codecs = container.lookups(JsonCodec.class, instances -> {
                                instances.forEach(Instance::instance);
                                return instances.size();
                            })) {
                                assertTrue(codecs.instance() > 0);
                            }
                            throw new IllegalStateException("create failure");
                        }
                    }
                    final var instance = delegate.create(container, dependents);
                    if (mapper) {
                        state.created.incrementAndGet();
                        state.destructions.put((JsonMapper) instance, new AtomicInteger());
                    } else {
                        state.codecsCreated.incrementAndGet();
                    }
                    return instance;
                }

                @Override
                public void destroy(final RuntimeContainer container, final T instance) {
                    delegate.destroy(container, instance);
                    if (mapper) {
                        state.destroyed.incrementAndGet();
                        state.destructions.get((JsonMapper) instance).incrementAndGet();
                        if (state.failDestruction) {
                            throw new IllegalStateException("destroy failure");
                        }
                    } else {
                        state.codecsDestroyed.incrementAndGet();
                        if (state.failCodecDestruction) {
                            throw new IllegalStateException("codec destroy failure");
                        }
                    }
                }
            };
        }
    }
}
