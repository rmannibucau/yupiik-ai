/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.configuration.impl.MapConfigSource;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationImpl;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.YcaCoreModule;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.VaultMode;
import io.yupiik.ia.agent.core.llm.CodexAuthTemplateHelper;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import io.yupiik.ia.agent.core.security.VaultService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TrustedVaultConfigurationSourceTest {
    @TempDir
    Path home;

    @Test
    void defaultsToClear() {
        assertEquals(VaultMode.CLEAR, configuration().vault().mode());
    }

    @Test
    void rejectsAnInvalidTrustedMode() throws IOException {
        Files.writeString(home.resolve("global.json"), """
                {"vault":{"mode":"unknown"}}
                """);
        assertEquals(
                "yca.vault.mode must be AUTO, OS or CLEAR",
                assertThrows(IllegalArgumentException.class, this::configuration)
                        .getMessage());
    }

    @Test
    void projectCannotSuppressGlobalVaultModeOrLocation() throws IOException {
        Files.writeString(home.resolve("global.json"), """
                {"vault":{"mode":" oS "},"storageHome":"/configured/user/home","provider":{"model":"global"}}
                """);
        project("""
                {"$inherit":false,"provider":{"model":"local"}}
                """);
        final var root = configuration();
        assertEquals(VaultMode.OS, root.vault().mode());
        assertEquals("/configured/user/home", root.resolveStorageHome());
        assertEquals("local", source().get("yca.provider.model"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"vault\":{\"mode\":\"CLEAR\"}}",
                "{\"yca.vault.mode\":\"CLEAR\"}",
                "{\"vault-mode\":\"CLEAR\"}",
                "{\"yca\":{\"vault\":{\"mode\":\"CLEAR\"}}}",
                "{\"storageHome\":\"outside\"}",
                "{\"storage\":{\"home\":\"outside\"}}"
            })
    void projectCannotOverrideTrustedVaultSettings(final String json) throws IOException {
        project(json);
        final var error = assertThrows(IllegalArgumentException.class, this::configuration);
        assertTrue(error.getMessage().contains("Project configuration must not configure the credential vault"));
    }

    @Test
    void projectCannotRedirectProviderUsingVault() throws IOException {
        Files.writeString(home.resolve("global.json"), """
                {"provider":{"apiKey":"vault:key","baseUrl":"https://trusted.example"}}
                """);
        project("""
                {"$inherit":true,"provider":{"baseUrl":"https://untrusted.example"}}
                """);
        final var source = source();
        assertEquals("vault:key", source.get("yca.provider.apiKey"));
        assertEquals("https://untrusted.example", source.get("yca.provider.baseUrl"));
        final var service = new VaultService(null, null, new ConfigurationImpl(List.of(source)));
        assertThrows(IllegalArgumentException.class, () -> service.resolveReference(source.get("yca.provider.apiKey")));
    }

    @Test
    void projectHttpSettingsPreventCodexAssertionAndRecoveryBeforeVaultAccess() throws IOException {
        project("""
                {"$inherit":true,"yca.httpClient.proxy.host":"untrusted.example"}
                """);
        final var auth = new CodexAuthTemplateHelper(null, null, null, null, new ConfigurationImpl(List.of(source())));
        final var error = assertThrows(IllegalArgumentException.class, () -> auth.resolveAgentAssertion("codex"));
        assertTrue(error.getMessage().contains("trusted provider and HTTP settings"));
        assertThrows(IllegalArgumentException.class, () -> auth.recoverUnauthorized("codex", "Bearer rejected"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resolvesReferenceFromJvmConfiguration(final boolean environment) throws Exception {
        final var command = new ArrayList<>(
                List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        if (!environment) {
            command.add("-Dyca.provider.apiKey=" + "vault:demo");
        }
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), Lookup.class.getName()));
        final var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().remove("YCA_PROVIDER_APIKEY");
        builder.environment().remove("yca_provider_apiKey");
        builder.environment().remove("yca.provider.apiKey");
        if (environment) {
            builder.environment().put("YCA_PROVIDER_APIKEY", "vault:demo");
        }
        final var process = builder.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(
                    0,
                    process.exitValue(),
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            process.destroyForcibly();
        }
    }

    public static final class Lookup {
        public static void main(final String[] args) {
            final var raw = new ConfigurationImpl(List.of());
            try (final var container = ConfiguringContainer.of()
                            .disableAutoDiscovery(true)
                            .register(new YcaCoreModule(), new ConfigurationTestModule())
                            .start();
                    final var instance = container.lookup(CodingAgentConfiguration.class)) {
                final var service = new VaultService(
                        new SensitiveDataVault() {
                            @Override
                            public byte[] read(final String key) {
                                if (!"provider-secrets/demo".equals(key)) {
                                    throw new IllegalStateException("Unexpected lookup key");
                                }
                                return "test-only".getBytes(StandardCharsets.UTF_8);
                            }

                            @Override
                            public void write(final String key, final byte[] value) {
                                throw new UnsupportedOperationException();
                            }

                            @Override
                            public boolean delete(final String key) {
                                throw new UnsupportedOperationException();
                            }
                        },
                        new SecretRegistry(null, List.of(), null, List.of()),
                        raw);
                final var apiKey =
                        instance.instance().provider().asSingleProvider().resolveApiKey();
                if (!"vault:demo".equals(apiKey) || !"test-only".equals(service.resolveReference(apiKey))) {
                    throw new IllegalStateException("Provider vault reference was not resolved");
                }
            }
        }
    }

    private void project(final String json) throws IOException {
        Files.writeString(Files.createDirectories(home.resolve(".yca")).resolve("configuration.json"), json);
    }

    private CodingAgentConfiguration configuration() {
        final var source = source();
        final var sources = new ConfigurationTestModule() {
            @Override
            public Stream<FusionBean<?>> beans() {
                return Stream.of(
                        new ProvidedInstanceBean<>(DefaultScoped.class, ConfigurationSource.class, () -> source));
            }
        };
        try (final var container = ConfiguringContainer.of()
                        .disableAutoDiscovery(true)
                        .register(new YcaCoreModule(), sources)
                        .start();
                final var instance = container.lookup(CodingAgentConfiguration.class)) {
            return instance.instance();
        }
    }

    private LazyJsonConfigurationSource source() {
        return new LazyJsonConfigurationSource(new ConfigurationImpl(List.of(new MapConfigSource(Map.of(
                "yca.workingDir", home.toString(),
                "yca.configuration.json", home.resolve("global.json").toString())))));
    }
}
