/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieAdmissionTestDefaults;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieConfigurationFingerprintTest {
    @TempDir
    private Path home;

    @Test
    void workerMaskRetainsDefaultIdentityAndExcludesOnlyCustomDefinitions() {
        try (final var container = ConfiguringContainer.of()
                        .register(
                                new FingerprintConfiguration(BestieAdmissionTestDefaults.configuration(home, Map.of())))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            final var json = mapper.instance();
            final var defaults = configuration.instance();
            assertTrue(defaults.tools().custom().isEmpty());
            assertEquals(
                    BestieConfigurationFingerprint.digest(json, defaults),
                    BestieConfigurationFingerprint.workerRuntimeDigest(json, defaults));

            final var document = new LinkedHashMap<>(object(json.fromString(Object.class, json.toString(defaults))));
            final var tools = new LinkedHashMap<>(object(document.get("tools")));
            tools.put(
                    "custom",
                    List.of(Map.of(
                            "name",
                            "mail",
                            "description",
                            "Mail reader",
                            "jsonSchema",
                            "{\"type\":\"object\"}",
                            "binary",
                            "/private/reader",
                            "environment",
                            Map.of("set", Map.of("TOKEN", "private-token")))));
            document.put("tools", tools);
            final var secret = json.fromString(CodingAgentConfiguration.class, json.toString(document));
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(json, defaults),
                    BestieConfigurationFingerprint.digest(json, secret));
            assertEquals(
                    BestieConfigurationFingerprint.digest(json, defaults),
                    BestieConfigurationFingerprint.workerRuntimeDigest(json, secret));
            tools.put("custom", List.of());
            final var masked = json.fromString(CodingAgentConfiguration.class, json.toString(document));
            assertEquals(
                    BestieConfigurationFingerprint.digest(json, masked),
                    BestieConfigurationFingerprint.workerRuntimeDigest(json, secret));
        }
    }

    @Test
    void recursivelyIgnoresObjectInsertionOrder() {
        try (final var support = new ArtifactTestSupport(home)) {
            assertEquals(
                    BestieConfigurationFingerprint.digest(support.mapper(), configuration(false)),
                    BestieConfigurationFingerprint.digest(support.mapper(), configuration(true)));
        }
    }

    @Test
    void preservesListOrderAndEncodedValues() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(mapper, List.of("first", "second")),
                    BestieConfigurationFingerprint.digest(mapper, List.of("second", "first")));
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(mapper, configuration(false)),
                    BestieConfigurationFingerprint.digest(mapper, Map.of("prompt", Map.of("colors", "changed"))));
            final var withNull = new LinkedHashMap<String, Object>();
            withNull.put("present", null);
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(mapper, withNull),
                    BestieConfigurationFingerprint.digest(mapper, Map.of()));
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(mapper, Map.of("value", "1")),
                    BestieConfigurationFingerprint.digest(mapper, Map.of("value", 1)));
        }
    }

    @Test
    void preservesFullPrecisionIntegerAuthority() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            // Neighboring integers above double precision must not collapse at generic decoding.
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(mapper, Map.of("limit", 9_007_199_254_740_992L)),
                    BestieConfigurationFingerprint.digest(mapper, Map.of("limit", 9_007_199_254_740_993L)));
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(mapper, Map.of("limit", Long.MAX_VALUE - 1)),
                    BestieConfigurationFingerprint.digest(mapper, Map.of("limit", Long.MAX_VALUE)));
            assertNotEquals(
                    BestieConfigurationFingerprint.digest(mapper, Map.of("limit", Long.MIN_VALUE)),
                    BestieConfigurationFingerprint.digest(mapper, Map.of("limit", Long.MIN_VALUE + 1)));
        }
    }

    @Test
    void independentJvmProducesTheSameIdentity() throws Exception {
        final String expected;
        try (final var support = new ArtifactTestSupport(home)) {
            expected = BestieConfigurationFingerprint.digest(support.mapper(), configuration(false));
        }
        assertChildOutput(expected, "map");
    }

    @Test
    void injectedRuntimeDefaultsAreStableAcrossProcesses() throws Exception {
        assertChildOutput(runtimeFingerprint(), "runtime");
    }

    @Test
    void ordinaryMissingConfigurationRetainsTheGeneratedDefaults() throws Exception {
        assertChildOutput("unconfigured-defaults", "missing");
    }

    @Test
    void typedRuntimeAuthorityChangesAlterIdentity() {
        final var defaults = runtimeFingerprint();
        assertNotEquals(defaults, runtimeFingerprint(Map.of("yca.mode", "BUILD")));
        assertNotEquals(defaults, runtimeFingerprint(Map.of("yca.sandbox.enabled", "false")));
        assertNotEquals(defaults, runtimeFingerprint(Map.of("yca.workingDir", home.toString())));
        assertNotEquals(
                defaults,
                runtimeFingerprint(Map.of(
                        "yca.secrets.maven.settings",
                        home.resolve("changed.xml").toString())));
        assertNotEquals(
                defaults,
                runtimeFingerprint(Map.of(
                        "yca.secrets.maven.masterSecret",
                        home.resolve("changed-security.xml").toString())));
        assertNotEquals(
                defaults, runtimeFingerprint(Map.of("yca.secrets.maven.profilePropertyNames", "changed-policy")));
    }

    @Test
    void foregroundLearningAndWorkerUseTheSameProviderIdentity() {
        try (final var container = ConfiguringContainer.of()
                        .register(new FingerprintConfiguration(BestieAdmissionTestDefaults.configuration(
                                home, Map.of("yca.provider.model", "fixture"))))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            final var runtime = configuration.instance();
            final var provider = runtime.provider().asSingleProvider();
            final var fingerprint = BestieConfigurationFingerprint.digest(mapper.instance(), provider);
            assertEquals(fingerprint, BestieLearningSettings.fingerprint(provider, mapper.instance()));
            assertEquals(
                    BestieWorkerSessionFactory.knowledgeDestination(provider.id(), fingerprint, "fixture"),
                    new BestieForegroundRoutes(new ProviderManager(runtime, mapper.instance()), mapper.instance())
                            .destination(new ChatSettings(provider.id(), "fixture", null, null)));
        }
    }

    private void assertChildOutput(final String expected, final String kind) throws Exception {
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:TieredStopAtLevel=1",
                        "-XX:ActiveProcessorCount=2",
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        DigestProcess.class.getName(),
                        home.toString(),
                        kind)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Fingerprint child did not exit");
            final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            assertEquals(0, process.exitValue());
            assertEquals(expected, output);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Fingerprint child did not close");
            }
            assertFalse(process.isAlive());
        }
    }

    private static Map<String, Object> configuration(final boolean reverse) {
        final var colors = new LinkedHashMap<String, Object>();
        final var headers = new LinkedHashMap<String, Object>();
        for (final var key : reverse ? List.of("second", "first") : List.of("first", "second")) {
            colors.put(key, key + "-color");
            headers.put(key, key + "-header");
        }
        // Include randomized immutable-map ordering as well as explicit reversed insertion order.
        return Map.of(
                "prompt",
                Map.of("colors", colors),
                "provider",
                Map.of("headers", headers),
                "ordered",
                List.of("first", "second"));
    }

    private String runtimeFingerprint() {
        return runtimeFingerprint(Map.of());
    }

    private String runtimeFingerprint(final Map<String, String> settings) {
        return runtimeFingerprint(home, settings);
    }

    private static String runtimeFingerprint(final Path home, final Map<String, String> settings) {
        try (final var container = ConfiguringContainer.of()
                        .register(
                                new FingerprintConfiguration(BestieAdmissionTestDefaults.configuration(home, settings)))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            return BestieConfigurationFingerprint.digest(mapper.instance(), configuration.instance());
        }
    }

    /** Module-local fixture: core's unpublished test helpers are not distribution dependencies. */
    private record FingerprintConfiguration(Map<String, String> values) implements FusionModule {
        private FingerprintConfiguration {
            values = Map.copyOf(values);
        }

        @Override
        public Stream<FusionBean<?>> beans() {
            return Stream.of(
                    new ProvidedInstanceBean<>(DefaultScoped.class, ConfigurationSource.class, () -> values::get));
        }

        @Override
        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
            return (container, bean) -> !(bean.type() instanceof Class<?> type)
                    || !ConfigurationSource.class.isAssignableFrom(type)
                    || bean instanceof ProvidedInstanceBean<?>;
        }

        @Override
        public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
            return (container, listener) -> false;
        }
    }

    /** Test-only child process protocol; no application startup or provider services. */
    public static final class DigestProcess {
        public static void main(final String[] args) {
            if (args.length > 1 && "missing".equals(args[1])) {
                try (final var container = ConfiguringContainer.of()
                                .register(new FingerprintConfiguration(Map.of()))
                                .start();
                        final var configuration = container.lookup(CodingAgentConfiguration.class)) {
                    final var maven = configuration.instance().secrets().maven();
                    assertEquals("~/.m2/settings.xml", maven.settings());
                    assertEquals("~/.m2/settings-security4.xml", maven.masterSecret());
                    System.out.print("unconfigured-defaults");
                }
                return;
            }
            if (args.length > 1 && "runtime".equals(args[1])) {
                System.out.print(runtimeFingerprint(Path.of(args[0]), Map.of()));
                return;
            }
            try (final var support = new ArtifactTestSupport(Path.of(args[0]))) {
                System.out.print(BestieConfigurationFingerprint.digest(support.mapper(), configuration(true)));
            }
        }
    }
}
