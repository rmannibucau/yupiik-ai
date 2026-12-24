/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.FunctionalBean;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.core.configuration.HttpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.MemoryConfiguration;
import io.yupiik.ia.agent.core.configuration.MemoryMode;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SkillsConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import java.lang.reflect.ParameterizedType;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieTypedConfigurationTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @Test
    void taskFilesystemDefaultsToAppendAndOverridePreservesGlobalDenials() {
        final var mapper = support.mapper();
        final var global = mapper.fromString(SandboxConfiguration.class, """
                {"filesystem":{"allowRead":["/global"],"allowWrite":["/global-write"],
                "denyRead":["/global-private"],"denyWrite":["/global-protected"]},
                "network":{"allowedDomains":["example.org:443"]},"enabled":true}
                """);
        final var append = mapper.fromString(TaskSandboxFilesystem.class, """
                {"allowRead":["/java"],"denyWrite":["/java"]}
                """).apply(global);
        assertEquals(List.of("/global", "/java"), append.filesystem().allowRead());
        assertEquals(List.of("/global-write"), append.filesystem().allowWrite());
        final var override = mapper.fromString(TaskSandboxFilesystem.class, """
                {"overrideGlobal":true,"allowRead":["/java"],"denyWrite":["/java"]}
                """).apply(global);
        assertEquals(List.of("/java"), override.filesystem().allowRead());
        assertEquals(List.of(), override.filesystem().allowWrite());
        assertEquals(List.of("/global-private"), override.filesystem().denyRead());
        assertEquals(
                List.of("/global-protected", "/java"), override.filesystem().denyWrite());
        assertEquals(global.network(), override.network());
    }

    @Test
    void generatedCodecBindsProviderOverridesFromJson() {
        final var mapper = support.mapper();
        final var configuration = mapper.fromString(BestieConfiguration.class, """
                {"providerOverrides":{"codex-yupiik":{"enforceCostBudget":false},
                  "other":{"enforceCostBudget":true},"defaults":{}}}
                """);
        assertEquals(
                new ProviderOverrideConfiguration(false),
                configuration.providerOverrides().get("codex-yupiik"));
        assertFalse(configuration.enforcesCostBudget("codex-yupiik"));
        assertTrue(configuration.enforcesCostBudget("other"));
        assertTrue(configuration.enforcesCostBudget("defaults"));
        assertTrue(configuration.enforcesCostBudget("not-configured"));
        assertEquals(configuration, mapper.fromString(BestieConfiguration.class, mapper.toString(configuration)));
    }

    @Test
    void constrainsTypedMemoryAndSkillsWithoutLosingCoreSettingsOrPresence() throws Exception {
        final var service = service();
        final var base = """
            {"memory":{"enabled":false,"mode":"FULL","maxChars":3456,"maxRatio":0.3,
              "compactEnabled":true,"extractMinChars":234,"maxLines":123,"maxKeepLines":12,
              "defaultPriority":4,"extractEveryTurns":7,"extractOnTodosDone":false,
              "automaticExtractionEnabled":true,"projectMemoryRoot":"discarded-relative",
              "futureCoreField":{"retained":["", "  "]}},
             "skills":{"enabled":false,"exclusiveRoots":false,"roots":["discarded-relative"],"futureFlag":true},
             "storageHome":"discarded-storage", "futureCoreRoot":{"value":42},
             "bestie":{"execution":{"tempRoot":"base-scratch"}}}
            """;
        Files.writeString(directory.resolve("configuration.json"), base);
        final var before = service.resolve();
        final var saved = service.importOverlay(
                before.snapshot().revision(),
                "{\"memory\":{\"enabled\":true,\"maxChars\":0},\"skills\":{\"enabled\":true}}");
        final var resolved = service.resolve();
        final var home = directory.resolve("bestie");
        assertEquals(
                new BestieRuntimeConfiguration(
                        home.toString(),
                        new MemoryConfiguration(
                                false,
                                MemoryMode.FULL,
                                0,
                                0.3,
                                false,
                                234,
                                123,
                                12,
                                4,
                                7,
                                false,
                                false,
                                home.resolve("memory/projects").toString()),
                        new SkillsConfiguration(
                                true, true, List.of(home.resolve("skills").toString()))),
                resolved.runtimeConfiguration());
        assertEquals(
                Map.of("retained", List.of("", "  ")),
                object(resolved.effective().get("memory")).get("futureCoreField"));
        assertEquals(true, object(resolved.effective().get("skills")).get("futureFlag"));
        final var typedFields = object(
                support.mapper().fromString(Object.class, support.mapper().toString(resolved.runtimeConfiguration())));
        for (final var section : List.of("memory", "skills")) {
            object(typedFields.get(section))
                    .forEach((key, value) -> assertEquals(
                            value, object(resolved.effective().get(section)).get(key), section + '.' + key));
        }
        final var futureCoreRoot = object(resolved.effective().get("futureCoreRoot"));
        assertEquals(Map.of("value", 42).keySet(), futureCoreRoot.keySet());
        assertEquals(
                0,
                new BigDecimal("42")
                        .compareTo(new BigDecimal(futureCoreRoot.get("value").toString())));
        assertEquals(
                directory.resolve("configuration.json").toString(),
                resolved.snapshot().origins().get("memory.mode"));
        assertEquals(
                home.resolve("configuration.json").toString(),
                resolved.snapshot().origins().get("memory.maxChars"));
        for (final var key : List.of(
                "storageHome",
                "memory.enabled",
                "memory.compactEnabled",
                "memory.automaticExtractionEnabled",
                "memory.projectMemoryRoot",
                "skills.roots",
                "skills.exclusiveRoots")) {
            assertEquals("BESTIE constraint", resolved.snapshot().origins().get(key));
        }
        assertEquals(
                directory.resolve("base-scratch"),
                service.resolvePath(resolved, "bestie.execution.tempRoot", "base-scratch"));
        assertEquals(base, Files.readString(directory.resolve("configuration.json")));
        final var persistedMemory = object(resolved.overlay().get("memory"));
        assertEquals(Set.of("enabled", "maxChars"), persistedMemory.keySet());
        assertEquals(true, persistedMemory.get("enabled")); // Retained owner input, not an effective enablement.
        assertEquals(0, ((Number) persistedMemory.get("maxChars")).intValue());
        assertEquals(saved.revision(), resolved.snapshot().revision());
        assertEquals(
                "<redacted>",
                object(resolved.snapshot().effective().get("memory")).get("projectMemoryRoot"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> resolved.runtimeConfiguration().skills().roots().add("/other"));
    }

    @Test
    void obtainsOmittedValuesFromGeneratedCoreDefaults() {
        final var runtime = service().resolve().runtimeConfiguration();
        assertFalse(runtime.memory().enabled());
        assertEquals(MemoryMode.AUTO, runtime.memory().mode());
        assertEquals(2000, runtime.memory().maxChars());
        assertEquals(0.2, runtime.memory().maxRatio());
        assertEquals(1000, runtime.memory().extractMinChars());
        assertEquals(200, runtime.memory().maxLines());
        assertTrue(runtime.skills().enabled());
        assertFalse(runtime.memory().automaticExtractionEnabled());
        assertFalse(runtime.memory().compactEnabled());
    }

    @Test
    void persistsTypedStringMapsAndListsAndReadsThemThroughGeneratedFactories() throws Exception {
        final var expectedHeaders = Map.of(
                "X-Exact.Key", " leading=value:with\\slashes\nand newline ", "X-Empty", "", "X-Unicode", "caf\u00e9");
        final var expectedAliases = List.of("one,two", "three;four", "five");
        final var input = Map.<String, Object>of(
                "httpClient", Map.of("headers", expectedHeaders), "resumeAliases", expectedAliases);
        final var service = service();
        final String candidate;
        try (final var container = collectionsContainer(new BestieConfigurationSource(input, support.mapper()));
                final var model = container.lookup(CollectionsConfiguration.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            assertEquals(expectedHeaders, model.instance().httpClient().headers());
            assertEquals(expectedAliases, model.instance().resumeAliases());
            candidate = mapper.instance().toString(model.instance());
            assertEquals(model.instance(), mapper.instance().fromString(CollectionsConfiguration.class, candidate));
        }
        final var initial = service.resolve();
        service.importOverlay("typed-collections", initial.snapshot().revision(), candidate);
        final var persisted = BestieConfigurationDocument.parse(
                support.mapper(), Files.readString(directory.resolve("bestie/configuration.json")));
        assertEquals(expectedHeaders, object(persisted.get("httpClient")).get("headers"));
        assertEquals(expectedAliases, persisted.get("resumeAliases"));
        final var resolved = service.resolve();
        try (final var container = collectionsContainer(resolved.configurationSource(support.mapper()));
                final var model = container.lookup(CollectionsConfiguration.class)) {
            assertEquals(expectedHeaders, model.instance().httpClient().headers());
            assertEquals(expectedAliases, model.instance().resumeAliases());
        }
        assertEquals(
                resolved.snapshot().revision(),
                service.importOverlay("typed-collections", initial.snapshot().revision(), candidate)
                        .revision());
        assertThrows(
                IllegalStateException.class,
                () -> service.importOverlay(initial.snapshot().revision(), "{}"));
    }

    @Test
    void emptyCollectionsOverrideDefaultsAndUnrepresentableListsFailRatherThanCorrupt() {
        final var source = new BestieConfigurationSource(
                Map.of("resumeAliases", List.of(), "httpClient", Map.of("headers", Map.of())), support.mapper());
        try (final var container = collectionsContainer(source);
                final var model = container.lookup(CollectionsConfiguration.class)) {
            assertEquals(List.of(), model.instance().resumeAliases());
            assertEquals(Map.of(), model.instance().httpClient().headers());
        }
        final var unsupported =
                new BestieConfigurationSource(Map.of("resumeAliases", List.of(" padded ")), support.mapper());
        assertThrows(IllegalArgumentException.class, () -> unsupported.get("yca.resumeAliases"));
    }

    @Test
    void validatesTypedCandidateBeforeReplacingOverlay() throws Exception {
        final var service = service();
        final var saved = service.importOverlay(service.resolve().snapshot().revision(), "{}");
        final var path = directory.resolve("bestie/configuration.json");
        final var previous = Files.readString(path);
        assertThrows(
                IllegalArgumentException.class,
                () -> service.importOverlay(saved.revision(), "{\"memory\":{\"mode\":\"not-a-mode\"}}"));
        assertEquals(previous, Files.readString(path));
        assertEquals(saved.revision(), service.resolve().snapshot().revision());
    }

    @RootConfiguration("yca")
    @JsonModel
    public record CollectionsConfiguration(
            @Property(documentation = "Core HTTP client settings.")
            HttpClientConfiguration httpClient,

            @Property(defaultValue = "java.util.List.of(\"default\")", documentation = "Core resume aliases.")
            List<String> resumeAliases) {}

    private RuntimeContainer collectionsContainer(final BestieConfigurationSource source) {
        final var builder = ConfiguringContainer.of();
        builder.register(new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (runtime, bean) -> bean.type() == CollectionsConfiguration.class
                        || (bean.type() instanceof ParameterizedType type && type.getRawType() == JsonCodec.class)
                        || bean.type() == JsonMapper.class
                        || bean.type() == Configuration.class
                        || bean.type() == RuntimeContainer.class
                        || bean.type() == EventSender.class
                        || bean instanceof ProvidedInstanceBean<?>;
            }

            @Override
            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                return (runtime, listener) -> false;
            }
        });
        builder.register(new FunctionalBean<Configuration>(
                Configuration.class,
                DefaultScoped.class,
                2000,
                0,
                Map.of(),
                (container, dependents) -> key -> Optional.ofNullable(source.get(key)),
                null,
                null,
                null,
                false));
        return builder.start();
    }

    private BestieConfigurationService service() {
        return support.service(new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("bestie"),
                directory.resolve("bestie/configuration.json")));
    }
}
