/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.ui.UiTestSupport;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@SuppressWarnings("try") // The resource restores discovery context on every success/failure path.
public class FixtureOwnershipTest {
    private static final ThreadLocal<Probe> ACTIVE = new ThreadLocal<>();

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void constructorFailureClosesAcquiredMapperAndContainerWithoutMaskingTheFailure(final boolean artifact)
            throws Exception {
        final var probe = new Probe();
        probe.failClose = true;
        try (final var discovery = discovery(probe)) {
            final var failure =
                    assertThrows(IllegalArgumentException.class, () -> fixture(artifact, Path.of("relative")));
            assertEquals("State directory must be absolute and normalized", failure.getMessage());
            assertEquals(1, failure.getSuppressed().length);
            assertSame(probe.closeFailure, failure.getSuppressed()[0]);
            assertEquals(1, probe.mapperClosed);
            assertEquals(1, probe.containerClosed);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mapperLookupFailureStillClosesItsContainer(final boolean artifact) throws Exception {
        final var probe = new Probe();
        probe.failLookup = true;
        try (final var discovery = discovery(probe)) {
            assertSame(
                    probe.lookupFailure, assertThrows(IllegalStateException.class, () -> fixture(artifact, directory)));
            assertEquals(0, probe.mapperClosed);
            assertEquals(1, probe.containerClosed);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closeFailureStillClosesContainerAndOwnedStreams(final boolean artifact) throws Exception {
        final var probe = new Probe();
        probe.failClose = true;
        try (final var discovery = discovery(probe)) {
            final var support = fixture(artifact, directory);
            assertSame(probe.closeFailure, assertThrows(IllegalStateException.class, support::close));
            assertEquals(1, probe.mapperClosed);
            assertEquals(1, probe.containerClosed);
            if (support instanceof ArtifactTestSupport artifacts) {
                artifacts.streams().stdout().stream().print("after-close");
                assertEquals("", artifacts.streams().output());
            }
        }
    }

    private AutoCloseable fixture(final boolean artifact, final Path home) {
        return artifact ? new ArtifactTestSupport(home) : new UiTestSupport(home);
    }

    private AutoCloseable discovery(final Probe probe) throws IOException {
        final var service = directory.resolve("spi/META-INF/services/" + FusionModule.class.getName());
        Files.createDirectories(service.getParent());
        Files.writeString(service, TrackingModule.class.getName() + '\n');
        final var original = Thread.currentThread().getContextClassLoader();
        final var loader = new ClassLoader(original) {
            @Override
            public Enumeration<URL> getResources(final String name) throws IOException {
                final var resources = Collections.list(super.getResources(name));
                if (name.equals("META-INF/services/" + FusionModule.class.getName())) {
                    resources.add(service.toUri().toURL());
                }
                return Collections.enumeration(resources);
            }
        };
        ACTIVE.set(probe);
        Thread.currentThread().setContextClassLoader(loader);
        return () -> {
            Thread.currentThread().setContextClassLoader(original);
            ACTIVE.remove();
        };
    }

    private static final class Probe {
        private final IllegalStateException lookupFailure = new IllegalStateException("mapper lookup");
        private final IllegalStateException closeFailure = new IllegalStateException("mapper close");
        private boolean failLookup;
        private boolean failClose;
        private int mapperClosed;
        private int containerClosed;
    }

    /** Discovered through a test-local service descriptor, just like ordinary application modules. */
    public static final class TrackingModule implements FusionModule {
        @Override
        public Stream<FusionBean<?>> beans() {
            final var probe = ACTIVE.get();
            return Stream.of(
                    new ProvidedInstanceBean<>(
                            ApplicationScoped.class, Configuration.class, () -> Configuration.of(Map.of())) {
                        @Override
                        public int priority() {
                            return 20_000;
                        }

                        @Override
                        public void destroy(final RuntimeContainer container, final Configuration instance) {
                            probe.containerClosed++;
                        }
                    },
                    new ProvidedInstanceBean<>(
                            DefaultScoped.class, JsonMapper.class, () -> (JsonMapper) Proxy.newProxyInstance(
                                    JsonMapper.class.getClassLoader(),
                                    new Class<?>[] {JsonMapper.class},
                                    (proxy, method, args) -> null)) {
                        @Override
                        public int priority() {
                            return 20_000;
                        }

                        @Override
                        public JsonMapper create(final RuntimeContainer container, final List<Instance<?>> dependents) {
                            // Force an application-owned dependency whose destruction proves container closure.
                            try (final var configuration = container.lookup(Configuration.class)) {
                                configuration.instance().get("probe");
                            }
                            if (probe.failLookup) {
                                throw probe.lookupFailure;
                            }
                            return super.create(container, dependents);
                        }

                        @Override
                        public void destroy(final RuntimeContainer container, final JsonMapper instance) {
                            probe.mapperClosed++;
                            if (probe.failClose) {
                                throw probe.closeFailure;
                            }
                        }
                    });
        }
    }
}
