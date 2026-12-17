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
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.secrets.BestieVaultConfiguration;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.ui.BestieSecretsPage;
import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieSecretsDiscoveryTest {
    @TempDir
    private Path home;

    @Test
    void discoveredLazyServicesDoNotResolveDependenciesOrCreateStorageOnLookupAndClose() {
        final var resolutions = new AtomicInteger();
        try (final var container = container(resolutions);
                final var service = container.lookup(BestieVaultService.class);
                final var page = container.lookup(BestieSecretsPage.class);
                final var prompts = container.lookup(BestieVaultPrompts.class)) {
            assertNotEquals(BestieVaultService.class, service.instance().getClass());
            assertNotEquals(BestieSecretsPage.class, page.instance().getClass());
            assertNotEquals(BestieVaultPrompts.class, prompts.instance().getClass());
            assertEquals(0, resolutions.get());
            assertFalse(Files.exists(home.resolve("secrets")));
        }
        assertEquals(0, resolutions.get());
        assertFalse(Files.exists(home.resolve("secrets")));
    }

    @Test
    void firstUseCreatesOnlyLockedVaultAndContainerShutdownFencesIt() {
        final var resolutions = new AtomicInteger();
        final BestieVaultService service;
        final Pkcs12Vault vault;
        try (final var container = container(resolutions);
                final var lookup = container.lookup(BestieVaultService.class)) {
            service = lookup.instance();
            assertEquals(0, resolutions.get());
            vault = service.vault();
            assertEquals(2, resolutions.get());
            assertSame(vault, service.vault());
            assertFalse(vault.isUnlocked());
            assertTrue(Files.isDirectory(home.resolve("secrets")));
        }
        assertEquals(2, resolutions.get());
        assertFalse(vault.isUnlocked());
        assertThrows(IllegalStateException.class, service::vault);
    }

    @Test
    void reportPasswordPolicyUsesTheSecureDefaultUnlessConfigured() {
        try (final var container = container(new AtomicInteger());
                final var configuration = container.lookup(BestieVaultConfiguration.class)) {
            assertEquals(600_000, configuration.instance().reportPbkdf2Iterations());
        }
        try (final var container = container(
                        new AtomicInteger(),
                        key -> "yca.bestie.vault.reportPbkdf2Iterations".equals(key)
                                ? Optional.of("1234")
                                : Optional.empty());
                final var configuration = container.lookup(BestieVaultConfiguration.class)) {
            assertEquals(1234, configuration.instance().reportPbkdf2Iterations());
        }
        assertThrows(IllegalArgumentException.class, () -> new BestieVaultConfiguration(null, 0));
    }

    private RuntimeContainer container(final AtomicInteger resolutions) {
        return container(resolutions, key -> Optional.empty());
    }

    private RuntimeContainer container(final AtomicInteger resolutions, final Configuration configuration) {
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, BestieProductProfile.class, () -> {
                    resolutions.incrementAndGet();
                    return new BestieProductProfile(
                            home.resolve("ordinary"),
                            home.resolve("ordinary/configuration.json"),
                            home,
                            home.resolve("bestie.json"));
                }))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Configuration.class, () -> {
                    resolutions.incrementAndGet();
                    return configuration;
                }))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, BestieInvocationPolicy.class, () -> new BestieInvocationPolicy(false)))
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> bean.type() == BestieVaultService.class
                                || bean.type() == BestieVaultConfiguration.class
                                || bean.type() == BestieVaultPrompts.class
                                || bean.type() == BestieSecretsPage.class
                                || bean instanceof ProvidedInstanceBean<?>;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start();
    }
}
