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
import java.nio.file.Files;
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
    void configurationJsonOptionLoadsReadOnlyDropInsBeforeTheOverlay() throws Exception {
        final var base = Files.createDirectory(directory.resolve("base"));
        Files.writeString(base.resolve("configuration.json"), """
                {"yca":{"provider":{"model":"base-model","baseUrl":"https://example.invalid/v1"},
                "bestie":{"execution":{"tempRoot":"scratch"}}}}
                """);
        Files.writeString(base.resolve("2_model.sorted.yca.json"), "{\"provider\":{\"model\":\"second\"}}");
        Files.writeString(base.resolve("10_model.sorted.yca.json"), "{\"provider\":{\"model\":\"tenth\"}}");
        Files.writeString(base.resolve("unrelated.json"), "invalid");
        Files.createSymbolicLink(base.resolve("99_link.sorted.yca.json"), base.resolve("unrelated.json"));
        final var home = Files.createDirectory(directory.resolve("bestie"));
        Files.writeString(
                home.resolve("configuration.json"), "{\"provider\":{\"baseUrl\":\"https://overlay.invalid/v1\"}}");
        // Keep startup independent of the suite's build-directory scratch setting.
        final var scratch = directory.resolve("scratch").toString();
        final var args = new ArgsConfigSource(List.of(
                "--storageHome", directory.resolve("ordinary").toString(),
                "--configuration-json", base.toString(),
                "--bestie-home", home.toString(),
                "--bestie-execution-tempRoot", scratch));
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, ArgsConfigSource.class, () -> args))
                        .start();
                final var configuration = container.lookup(Configuration.class);
                final var merged = container.lookup(BestieMergedConfiguration.class)) {
            final var values = configuration.instance();
            assertEquals("tenth", values.get("yca.provider.model").orElseThrow());
            assertEquals(
                    "https://overlay.invalid/v1",
                    values.get("yca.provider.baseUrl").orElseThrow());
            assertEquals(scratch, values.get("yca.bestie.execution.tempRoot").orElseThrow());
            assertEquals(base.resolve("scratch").toString(), merged.instance().get("yca.bestie.execution.tempRoot"));
        }
    }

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
