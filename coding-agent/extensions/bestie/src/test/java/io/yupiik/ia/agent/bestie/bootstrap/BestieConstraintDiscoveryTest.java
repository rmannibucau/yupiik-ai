/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.InteractiveLoginConfiguration;
import io.yupiik.ia.agent.core.llm.CodexAuthTemplateHelper;
import io.yupiik.llm.client.codex.CodexNotAuthenticatedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieConstraintDiscoveryTest {
    @TempDir
    Path directory;

    @Test
    void registrationAndConsumersShareTheCapturedSourceAndContainersAreIsolated() {
        try (final var first = container("first");
                final var second = container("second");
                final var firstSource = first.lookup(BestieRuntimeConstraintConfigurationSource.class);
                final var secondSource = second.lookup(BestieRuntimeConstraintConfigurationSource.class);
                final var sources = first.lookups(ConfigurationSource.class);
                final var configuration = first.lookup(Configuration.class)) {
            final var source = firstSource.instance();
            final var exposed = sources.instance().stream()
                    .filter(BestieRuntimeConstraintConfigurationSource.class::isInstance)
                    .map(BestieRuntimeConstraintConfigurationSource.class::cast)
                    .toList();
            assertEquals(1, exposed.size());
            assertSame(source.profile(), exposed.getFirst().profile());
            assertEquals(directory.resolve("first/bestie"), source.profile().home());
            assertEquals(
                    directory.resolve("second/bestie"),
                    secondSource.instance().profile().home());
            assertEquals(
                    "false", configuration.instance().get("yca.logging.auto").orElseThrow());
            assertThrows(
                    IllegalStateException.class,
                    () -> source.register(new ConfigurationRegistration(
                            configuration.instance(), _ -> fail("Repeated registration"))));
            assertFalse(Files.exists(directory.resolve("first/sessions")));
        }
    }

    @Test
    void mapperFirstLookupAndTypedBindingDoNotReenterConfigurationConstruction() throws Exception {
        Files.createDirectories(directory.resolve("mapper"));
        Files.writeString(directory.resolve("mapper/configuration.json"), "{\"provider\":{\"model\":\"inherited\"}}");
        try (final var container = container("mapper");
                final var mapper = container.lookup(JsonMapper.class);
                final var configuration = container.lookup(Configuration.class);
                final var typed = container.lookup(CodingAgentConfiguration.class);
                final var login = container.lookup(InteractiveLoginConfiguration.class);
                final var helper = container.lookup(CodexAuthTemplateHelper.class)) {
            assertEquals("\"ready\"", mapper.instance().toString("ready"));
            assertEquals(
                    "inherited",
                    configuration.instance().get("yca.provider.model").orElseThrow());
            assertEquals(
                    List.of(directory.resolve("mapper/bestie/skills").toString()),
                    typed.instance().skills().roots());
            assertFalse(typed.instance().sessions().startupCleanup());
            assertFalse(typed.instance().logging().auto());
            assertFalse(login.instance().enabled());
            assertThrows(
                    CodexNotAuthenticatedException.class,
                    () -> helper.instance().resolveCredentials("absent"));
        }
    }

    @Test
    void workerStartupUsesMandatoryTelemetryMasksWithoutFilteringOtherListeners() {
        final var args = List.of(
                "bestie",
                "worker",
                "--storageHome",
                directory.resolve("worker").toString(),
                "--bestie-execution-tempRoot",
                directory.resolve("worker-scratch").toString(),
                "--otel-sdk-disabled",
                "false",
                "--opentelemetry-enabled",
                "true",
                "--otel-exporter-otlp-headers",
                "Authorization=collector-secret");
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .start();
                final var configuration = container.lookup(Configuration.class);
                final var source = container.lookup(BestieRuntimeConstraintConfigurationSource.class)) {
            assertTrue(source.instance().worker());
            assertEquals(
                    "true", configuration.instance().get("otel.sdk.disabled").orElseThrow());
            assertEquals(
                    "false",
                    configuration.instance().get("yca.opentelemetry.enabled").orElseThrow());
            assertEquals(
                    "",
                    configuration.instance().get("otel.exporter.otlp.headers").orElseThrow());
            assertFalse(Files.exists(directory.resolve("worker/sessions")));
        }
    }

    @Test
    void realConstructorsCannotBypassDependencyValidation() {
        assertThrows(
                NullPointerException.class,
                () -> new BestieRuntimeConstraintConfigurationSource(null, Optional.empty()));
        assertThrows(
                NullPointerException.class,
                () -> new BestieConfigurationLifecycle(new ArgsConfigSource(List.of()), null, null));
    }

    private RuntimeContainer container(final String name) {
        final var args = List.of(
                "bestie",
                "configuration",
                "--storageHome",
                directory.resolve(name).toString(),
                "--bestie-execution-tempRoot",
                directory.resolve(name + "-scratch").toString(),
                "--logging-auto",
                "true",
                "--sessions-startupCleanup",
                "true");
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .start();
    }
}
