/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProviderSubagentConfigurationTest {
    @Nested
    @FusionSupport(modules = DefaultsModule.class)
    class Defaults {
        @Test
        void omittedOverrideRemainsNullable(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(4, configuration.subagents().maxConcurrent());
            assertNull(
                    configuration.provider().providers().getFirst().subagents().maxConcurrent());
        }
    }

    @Nested
    @FusionSupport(modules = OverridesModule.class)
    class Overrides {
        @Test
        void bindsOverridesWithoutNormalizingOrChangingOtherCaps(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(4, configuration.subagents().maxConcurrent());
            final var providers = configuration.provider().providers();
            assertNull(providers.getFirst().subagents().maxConcurrent());
            assertEquals(-7, providers.get(1).subagents().maxConcurrent());
            assertEquals(0, providers.get(2).subagents().maxConcurrent());
            assertEquals(6, providers.get(3).subagents().maxConcurrent());
            assertEquals(3, providers.get(3).maxConcurrent());
        }
    }

    @Test
    void existingConstructorsInheritGlobalConcurrency() {
        assertNull(new ProviderSubagentConfiguration(null, null, null, null, 1).maxConcurrent());
        final var configuration = new ProviderSubagentConfiguration(null, null, null, null, 2, 29);
        assertNull(configuration.maxConcurrent());
        assertEquals(2, configuration.maxDepth());
        assertEquals(29, configuration.maxTurns());
    }

    @ParameterizedTest
    @ValueSource(ints = {-7, -1, 0, 1, 6})
    void jsonPreservesOverrideValues(final int maxConcurrent) {
        try (final var json = TestJsonMappers.create(key -> Optional.empty())) {
            final var configuration = new ProviderSubagentConfiguration(null, null, null, null, 2, 29, maxConcurrent);
            assertEquals(
                    configuration, json.fromString(ProviderSubagentConfiguration.class, json.toString(configuration)));
        }
    }

    @Test
    void jsonNullOrOmittedOverrideInherits() {
        try (final var json = TestJsonMappers.create(key -> Optional.empty())) {
            assertNull(
                    json.fromString(ProviderSubagentConfiguration.class, "{}").maxConcurrent());
            assertNull(json.fromString(ProviderSubagentConfiguration.class, "{\"maxConcurrent\":null}")
                    .maxConcurrent());
        }
    }

    @Nested
    @FusionSupport(modules = ImplicitModule.class)
    class Implicit {
        @Test
        void implicitProviderHasNoOverride(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(3, configuration.subagents().maxConcurrent());
            assertEquals(0, configuration.provider().providers().size());
            assertNull(configuration.provider().asSingleProvider().subagents());
        }
    }

    public static class ImplicitModule extends ConfigurationTestModule {
        public ImplicitModule() {
            super(Map.of("yca.provider.providers.length", "0", "yca.subagents.maxConcurrent", "3"));
        }
    }

    public static class DefaultsModule extends ConfigurationTestModule {
        public DefaultsModule() {
            super(Map.of("yca.provider.providers.length", "1"));
        }
    }

    public static class OverridesModule extends ConfigurationTestModule {
        public OverridesModule() {
            super(Map.of(
                    "yca.subagents.maxConcurrent", "4",
                    "yca.provider.providers.length", "4",
                    "yca.provider.providers.1.subagents.maxConcurrent", "-7",
                    "yca.provider.providers.2.subagents.maxConcurrent", "0",
                    "yca.provider.providers.3.subagents.maxConcurrent", "6",
                    "yca.provider.providers.3.maxConcurrent", "3"));
        }
    }
}
