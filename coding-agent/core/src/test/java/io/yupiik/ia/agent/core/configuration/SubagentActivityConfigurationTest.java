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
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SubagentActivityConfigurationTest {
    @Nested
    @FusionSupport(modules = DefaultsModule.class)
    class Defaults {
        @Test
        void defaultVisibleCountIsFour(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(4, configuration.subagents().activity().visibleAgents());
        }
    }

    @Nested
    @FusionSupport(modules = OverrideModule.class)
    class Override {
        @Test
        void countIsBoundThroughTheGlobalSubagentGraph(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(10, configuration.subagents().activity().visibleAgents());
            assertEquals(4, configuration.subagents().maxConcurrent());
        }
    }

    @Nested
    @FusionSupport(modules = DisabledModule.class)
    class Disabled {
        @Test
        void zeroRemainsDisabled(@Fusion final CodingAgentConfiguration configuration) {
            assertEquals(0, configuration.subagents().activity().visibleAgents());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 4, 10, 100})
    void acceptsAnyNonnegativeVisibleCount(final int count) {
        assertEquals(count, new SubagentActivityConfiguration(count).visibleAgents());
    }

    @Test
    void rejectsNegativeCount() {
        assertThrows(IllegalArgumentException.class, () -> new SubagentActivityConfiguration(-1));
    }

    @Test
    void oldConstructorsRetainTheDefault() {
        assertEquals(
                4,
                new SubagentConfiguration(true, 4, 250, false, List.of(), List.of(), "")
                        .activity()
                        .visibleAgents());
        assertEquals(
                4,
                new SubagentConfiguration(true, 4, 250, false, List.of(), List.of(), "", -1, 2)
                        .activity()
                        .visibleAgents());
    }

    public static class DefaultsModule extends ConfigurationTestModule {
        public DefaultsModule() {
            super(Map.of());
        }
    }

    public static class OverrideModule extends ConfigurationTestModule {
        public OverrideModule() {
            super(Map.of("yca.subagents.activity.visibleAgents", "10"));
        }
    }

    public static class DisabledModule extends ConfigurationTestModule {
        public DisabledModule() {
            super(Map.of("yca.subagents.activity.visibleAgents", "0"));
        }
    }
}
