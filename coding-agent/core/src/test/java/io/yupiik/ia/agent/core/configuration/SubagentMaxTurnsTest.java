/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class SubagentMaxTurnsTest {
    @Test
    void callerPositiveWinsOtherwiseGlobalAndHardCapsRemainSeparate() {
        final var global = new SubagentConfiguration(true, 4, 250, false, List.of(), List.of(), "", 17);
        for (final var providerValue : List.of(-10, -1, 0, 9, 31)) {
            final var caller = new ProviderSubagentConfiguration(null, null, null, null, 1, providerValue);
            final var policy = SubagentMaxTurns.resolve(global, caller);
            assertEquals(providerValue > 0 ? providerValue : 17, policy.defaultValue());
            assertTrue(policy.enabled());
            assertEquals(policy.defaultValue(), policy.executionValue(null));
            assertEquals(7, policy.executionValue(7));
            assertNull(policy.executionValue(0));
            assertNull(policy.executionValue(-3));
        }
        assertEquals(17, SubagentMaxTurns.resolve(global, null).defaultValue());
        assertEquals(250, global.maxIterations());
        assertFalse(SubagentMaxTurns.resolve(null, null).enabled());
        for (final var disabled : List.of(-8, -1, 0)) {
            final var policy = new SubagentMaxTurns(disabled);
            assertFalse(policy.enabled());
            assertNull(policy.executionValue(100));
            assertNull(policy.executionValue(null));
        }
    }

    @Test
    void oldConstructorsKeepArgumentDisabled() {
        assertEquals(-1, new SubagentConfiguration(true, 4, 250, false, null, null, "").maxTurns());
        assertEquals(-1, new ProviderSubagentConfiguration(null, null, null, null, 1).maxTurns());
    }

    @Test
    void jsonRoundTripsBothExistingConfigurationRecords() {
        try (final var json = TestJsonMappers.create(key -> Optional.empty())) {
            final var global = new SubagentConfiguration(true, 4, 250, false, List.of(), List.of(), "", 17);
            final var caller = new ProviderSubagentConfiguration(null, null, null, null, 2, 29);
            assertEquals(global, json.fromString(SubagentConfiguration.class, json.toString(global)));
            assertEquals(caller, json.fromString(ProviderSubagentConfiguration.class, json.toString(caller)));
        }
    }

    @Nested
    @FusionSupport(modules = DefaultsModule.class)
    class Defaults {
        @Test
        void binds(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(-1, configuration.subagents().maxTurns());
            assertEquals(
                    -1,
                    configuration.provider().providers().getFirst().subagents().maxTurns());
        }
    }

    public static class DefaultsModule extends ConfigurationTestModule {
        public DefaultsModule() {
            super(Map.of("yca.provider.providers.length", "1"));
        }
    }

    @Nested
    @FusionSupport(modules = DottedModule.class)
    class Dotted {
        @Test
        void binds(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(17, configuration.subagents().maxTurns());
            final var providers = configuration.provider().providers();
            assertEquals(29, providers.getFirst().subagents().maxTurns());
            assertEquals(0, providers.get(1).subagents().maxTurns());
            assertEquals(
                    29,
                    SubagentMaxTurns.resolve(
                                    configuration.subagents(),
                                    providers.getFirst().subagents())
                            .defaultValue());
            assertEquals(
                    17,
                    SubagentMaxTurns.resolve(
                                    configuration.subagents(), providers.get(1).subagents())
                            .defaultValue());
        }
    }

    public static class DottedModule extends ConfigurationTestModule {
        public DottedModule() {
            super(Map.of(
                    "yca.subagents.maxTurns", "17",
                    "yca.provider.providers.length", "2",
                    "yca.provider.providers.0.subagents.maxTurns", "29",
                    "yca.provider.providers.1.subagents.maxTurns", "0"));
        }
    }
}
