/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.container.listener.FunctionalListener;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieBootstrapSourcesTest {
    @TempDir
    Path directory;

    @Test
    void preservesConfigurationSourceBeanPriorityAndDefaultJvmSources() {
        final var values = Map.of(
                "yca.storageHome", directory.toString(),
                "yca.bestie.execution.tempRoot", directory.resolve("scratch").toString(),
                "bestie.bootstrap.probe", "first");
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(List.of())))
                        .register(
                                new ProvidedInstanceBean<>(
                                        DefaultScoped.class, ConfigurationSource.class, () -> values::get) {
                                    @Override
                                    public int priority() {
                                        return 1;
                                    }
                                })
                        .register(
                                new ProvidedInstanceBean<>(
                                        DefaultScoped.class,
                                        ConfigurationSource.class,
                                        () -> key -> "bestie.bootstrap.probe".equals(key) ? "second" : null) {
                                    @Override
                                    public int priority() {
                                        return 2;
                                    }
                                })
                        .start();
                final var configuration = container.lookup(Configuration.class)) {
            assertEquals(
                    "first",
                    configuration.instance().get("bestie.bootstrap.probe").orElseThrow());
            assertEquals(
                    System.getProperty("java.version"),
                    configuration.instance().get("java.version").orElseThrow());
            assertEquals(
                    directory.resolve("bestie").toString(),
                    configuration.instance().get("yca.storageHome").orElseThrow());
        }
    }

    @Test
    void directRegistrationListenerContributesBeforeTypedConfigurationIsCreated() {
        final var calls = new AtomicInteger();
        final var args = new ArgsConfigSource(List.of(
                "--storageHome", directory.toString(),
                "--bestie-execution-tempRoot", directory.resolve("scratch").toString()));
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, ArgsConfigSource.class, () -> args))
                        .register(new FunctionalListener<ConfigurationRegistration>(
                                ConfigurationRegistration.class, Integer.MAX_VALUE, (runtime, registration) -> {
                                    calls.incrementAndGet();
                                    registration
                                            .addSource()
                                            .accept(key ->
                                                    "yca.provider.model".equals(key) ? "registered-model" : null);
                                }))
                        .start();
                final var configuration = container.lookup(Configuration.class)) {
            assertEquals(1, calls.get());
            assertEquals(
                    "registered-model",
                    configuration.instance().get("yca.provider.model").orElseThrow());
        }
    }
}
