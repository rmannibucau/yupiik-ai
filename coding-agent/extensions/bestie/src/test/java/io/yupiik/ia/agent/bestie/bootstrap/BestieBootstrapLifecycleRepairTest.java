/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationImpl;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.json.JsonException;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.core.wiring.LazyJsonConfigurationSource;
import io.yupiik.ia.agent.core.wiring.YcaConfigurationProducer;
import io.yupiik.ia.agent.core.wiring.YcaPrefixShortcutConfigurationSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieBootstrapLifecycleRepairTest {
    @TempDir
    Path directory;

    private ArtifactTestSupport support;

    @BeforeEach
    void openMapper() {
        support = new ArtifactTestSupport(directory.resolve("mapper"));
    }

    @AfterEach
    void closeMapper() {
        support.close();
    }

    @Test
    void mandatorySourceDefersUntilLocationsAreCapturedAndOnlyOwnsIsolationKeys() {
        final var home = directory.resolve("bestie;isolated!home");
        final var mandatory = new BestieRuntimeConstraintConfigurationSource(
                args("--bestie-home", home.toString()), Optional.empty());
        assertNull(mandatory.get("yca.storageHome"));
        final var registration =
                new ConfigurationRegistration(Configuration.of(Map.of()), _ -> fail("Not a JSON source"));
        mandatory.register(registration);
        assertEquals(directory, mandatory.profile().baseHome());
        assertEquals(home.toString(), mandatory.get("yca.storageHome"));
        assertEquals(home.toString(), mandatory.get("yca.storage.home"));
        assertEquals(directory.resolve("configuration.json").toString(), mandatory.get("yca.configuration.json"));
        for (final var key : List.of(
                "yca.memory.automaticExtractionEnabled",
                "yca.memory.compactEnabled",
                "yca.configuration.project.enabled",
                "yca.logging.auto",
                "yca.sessions.startupCleanup",
                "yca.interactiveLogin.enabled")) {
            assertEquals("false", mandatory.get(key));
        }
        assertEquals(home.resolve("memory/projects").toString(), mandatory.get("yca.memory.projectMemoryRoot"));
        assertEquals("true", mandatory.get("yca.skills.exclusiveRoots"));
        assertTrue(mandatory
                .get("yca.skills.roots")
                .contains(home.resolve("skills").toString()));
        assertNull(mandatory.get("yca.provider.model"));
        assertThrows(IllegalStateException.class, () -> mandatory.register(registration));
        assertFalse(Files.exists(home));
    }

    @Test
    void normalRegistrationComposesOverlayAndRetainsTheCoreSources() throws Exception {
        Files.writeString(
                directory.resolve("configuration.json"),
                "{\"provider\":{\"model\":\"base\",\"apiKey\":\"inherited\"}}");
        Files.createDirectory(directory.resolve("bestie"));
        Files.writeString(directory.resolve("bestie/configuration.json"), "{\"provider\":{\"model\":\"overlay\"}}");
        final var args = args();
        final var sources = new ArrayList<ConfigurationSource>();
        final var registration = new ConfigurationRegistration(Configuration.of(Map.of()), sources::add);
        lifecycle(args).register(registration);
        new YcaConfigurationProducer(args).register(registration);
        assertEquals(3, sources.size());
        assertInstanceOf(YcaPrefixShortcutConfigurationSource.class, sources.get(1));
        assertInstanceOf(LazyJsonConfigurationSource.class, sources.getLast());
        final var configuration = new ConfigurationImpl(sources);
        assertEquals("overlay", configuration.get("yca.provider.model").orElseThrow());
        assertEquals("inherited", configuration.get("yca.provider.apiKey").orElseThrow());
        assertEquals(
                directory.resolve("bestie").toString(),
                configuration.get("yca.storageHome").orElseThrow());
        assertFalse(Files.exists(directory.resolve("bestie/sessions")));
    }

    @Test
    void existingHigherPrioritySourcesAndInvocationAliasesKeepPrecedence() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), "{\"provider\":{\"model\":\"file\"}}");
        final var args = args("--provider-model", "invocation");
        final var sources = new ArrayList<ConfigurationSource>();
        final var registration = new ConfigurationRegistration(Configuration.of(Map.of()), sources::add);
        lifecycle(args).register(registration);
        new YcaConfigurationProducer(args).register(registration);
        assertEquals(
                "invocation",
                new ConfigurationImpl(sources).get("yca.provider.model").orElseThrow());
        final var prioritized = new ArrayList<ConfigurationSource>();
        prioritized.add(key -> key.equals("yca.provider.model") ? "custom" : null);
        prioritized.addAll(sources);
        assertEquals(
                "custom",
                new ConfigurationImpl(prioritized).get("yca.provider.model").orElseThrow());
    }

    @Test
    void fileScratchPathsUseTheirSourceDirectoryWithoutStartingAnything() throws Exception {
        Files.writeString(
                directory.resolve("configuration.json"),
                "{\"bestie\":{\"execution\":{\"tempRoot\":\"base-scratch\"}}}");
        Files.createDirectory(directory.resolve("bestie"));
        Files.writeString(
                directory.resolve("bestie/configuration.json"),
                "{\"bestie\":{\"execution\":{\"tempRoot\":\"overlay-scratch\"}}}");
        final var sources = new ArrayList<ConfigurationSource>();
        lifecycle(args()).register(new ConfigurationRegistration(Configuration.of(Map.of()), sources::add));
        assertEquals(
                directory.resolve("bestie/overlay-scratch").toString(),
                sources.getFirst().get("yca.bestie.execution.tempRoot"));
        assertFalse(Files.exists(directory.resolve("bestie/overlay-scratch")));
        assertFalse(Files.exists(directory.resolve("bestie/state")));
    }

    @Test
    void registrationHasOneOwnerAndExplicitScratchCannotBeRelative() {
        final var sources = new ArrayList<ConfigurationSource>();
        final var lifecycle = lifecycle(args("--bestie-execution-tempRoot", "relative"));
        final var registration = new ConfigurationRegistration(Configuration.of(Map.of()), sources::add);
        lifecycle.register(registration);
        assertThrows(IllegalStateException.class, () -> lifecycle.register(registration));
        assertThrows(IllegalArgumentException.class, () -> sources.getFirst().get("yca.bestie.execution.tempRoot"));
    }

    @Test
    void frameworkKeysDoNotReadFilesOrInvokeTheMapper() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), "invalid JSON");
        final var lifecycle = lifecycle(args());
        assertNull(lifecycle.get("fusion.json.maxStringLength"));
        final var failure = assertThrows(IllegalArgumentException.class, () -> lifecycle.get("yca.provider.model"));
        assertInstanceOf(JsonException.class, failure.getCause());
    }

    @Test
    void invocationPolicyIsImmutableAndDoesNotLoadConfigurationOrUnlockAtStartup() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), "invalid JSON");
        final var lifecycle = lifecycle(args("--interactive", "false"));
        final var sources = new ArrayList<ConfigurationSource>();
        lifecycle.register(new ConfigurationRegistration(Configuration.of(Map.of()), sources::add));
        final var policy = lifecycle.invocationPolicy(new Args(List.of("bestie", "tui", "--interactive", "false")));
        assertFalse(policy.interactive());
        assertSame(policy, lifecycle.invocationPolicy(new Args(List.of("bestie", "tui", "--interactive", "true"))));
        assertFalse(Files.exists(directory.resolve("bestie")));
        assertFalse(Files.exists(directory.resolve("scratch")));
    }

    @Test
    void malformedInvocationPolicyFailsBeforeRegisteringAConfigurationSource() {
        for (final var value : List.of("yes", "TRUE", "", "false,true")) {
            final var sources = new ArrayList<ConfigurationSource>();
            final var lifecycle = lifecycle(args("--interactive=" + value));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> lifecycle.register(new ConfigurationRegistration(Configuration.of(Map.of()), sources::add)));
            assertTrue(sources.isEmpty());
        }
        assertFalse(Files.exists(directory.resolve("bestie")));
    }

    @Test
    void loadedDocumentDoesNotReopenTheConfigurationFiles() throws Exception {
        final var base = directory.resolve("configuration.json");
        Files.writeString(base, "{\"provider\":{\"model\":\"loaded-model\"}}");
        final var args = args();
        final var constraints = new BestieRuntimeConstraintConfigurationSource(args, Optional.empty());
        constraints.register(new ConfigurationRegistration(Configuration.of(Map.of()), _ -> {}));
        final var merged = new BestieMergedConfiguration(support.mapper(), constraints);
        assertEquals("loaded-model", merged.get("yca.provider.model"));
        Files.writeString(base, "invalid JSON");
        assertEquals(Map.of("model", "loaded-model"), merged.loadedDocument().get("provider"));
        assertEquals("loaded-model", merged.get("yca.provider.model"));
    }

    private BestieConfigurationLifecycle lifecycle(final ArgsConfigSource args) {
        final var constraints = new BestieRuntimeConstraintConfigurationSource(args, Optional.empty());
        constraints.register(new ConfigurationRegistration(Configuration.of(Map.of()), _ -> {}));
        return new BestieConfigurationLifecycle(
                args, new BestieMergedConfiguration(support.mapper(), constraints), constraints);
    }

    private ArgsConfigSource args(final String... options) {
        final var values = new ArrayList<>(List.of("--storageHome", directory.toString()));
        values.addAll(List.of(options));
        return new ArgsConfigSource(values);
    }
}
