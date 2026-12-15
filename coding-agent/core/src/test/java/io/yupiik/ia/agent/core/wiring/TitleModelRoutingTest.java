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
package io.yupiik.ia.agent.core.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.ModelConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TitleModelRoutingTest {
    @TempDir
    static Path storageHome;

    private static ChatSettings settings(final String id) {
        return new ChatSettings(id, "session-model", null, null);
    }

    @Test
    void unconfiguredManagerDoesNotEnableTitles() {
        final var manager = new ProviderManager();
        assertNull(manager.resolvedTitle(null));
        assertNull(manager.resolvedTitleTuning(null));
    }

    @Nested
    @FusionSupport(modules = TitleSources.class)
    class Configured {
        @Test
        void bareNamesArePinnedAndExplicitRoutesArePreserved(
                @Fusion final CodingAgentConfiguration configuration, @Fusion final JsonMapper mapper) {
            final var manager = new ProviderManager(configuration, mapper);
            manager.setProvider("remote");
            assertEquals("$p0/tiny-title", manager.resolvedTitle(settings("p0")));
            assertEquals("$remote/remote-title", manager.resolvedTitle(settings("p1")));
            final var tuning = manager.resolvedTitleTuning(settings("p0"));
            assertSame(
                    configuration
                            .provider()
                            .providers()
                            .get(0)
                            .backgroundModelOverrides()
                            .title(),
                    tuning);
            assertEquals(128, tuning.maxTokens());
            assertEquals(0.2, tuning.temperature());
            assertEquals("none", tuning.reasoningEffort());
            assertSame(tuning, manager.resolvedBackgroundTuning(settings("p0"), "title"));
        }

        @Test
        void absentBlankSentinelAndTuningOnlyDoNotOptInEvenWithGlobalTitle(
                @Fusion final CodingAgentConfiguration configuration, @Fusion final JsonMapper mapper) {
            final var manager = new ProviderManager(configuration, mapper);
            for (final var id : new String[] {"p2", "p3", "p4", "p5", "p6", "remote"}) {
                final var settings = settings(id);
                assertNull(manager.resolvedTitle(settings), id);
                assertNull(manager.resolvedTitleTuning(settings), id);
                assertNull(manager.resolvedBackgroundTuning(settings, "title"), id);
            }
        }

        @Test
        void sessionProviderWinsOtherwiseCurrentProviderWins(
                @Fusion final CodingAgentConfiguration configuration, @Fusion final JsonMapper mapper) {
            final var manager = new ProviderManager(configuration, mapper);
            assertEquals("$p0/tiny-title", manager.resolvedTitle(null));
            manager.setProvider("p1");
            assertEquals("$remote/remote-title", manager.resolvedTitle(null));
            assertEquals("$remote/remote-title", manager.resolvedTitle(ChatSettings.EMPTY));
            assertEquals("$remote/remote-title", manager.resolvedTitle(settings("  ")));
            assertEquals("$p0/tiny-title", manager.resolvedTitle(settings("p0")));
            assertNull(manager.resolvedTitle(settings("p6")));
            manager.setProvider("p6");
            assertNull(manager.resolvedTitle(null));
            assertNull(manager.resolvedTitleTuning(null));
            assertEquals("$p0/tiny-title", manager.resolvedTitle(settings("p0")));
        }

        @Test
        void titleOnlyDoesNotMakeTheExistingBackgroundGroupPresent(
                @Fusion final CodingAgentConfiguration configuration, @Fusion final JsonMapper mapper) {
            final var manager = new ProviderManager(configuration, mapper);
            final var settings = settings("p0");
            assertEquals("$remote/global-compact", manager.resolvedCompact(settings));
            assertEquals("$remote/global-compact", manager.resolvedPrune(settings));
            assertEquals("$remote/global-memory", manager.resolvedMemory(settings));
            assertEquals(
                    800, manager.resolvedBackgroundTuning(settings, "compact").maxTokens());
            assertSame(configuration.model().pruneTuning(), manager.resolvedBackgroundTuning(settings, "prune"));
            assertEquals(
                    900, manager.resolvedBackgroundTuning(settings, "memory").maxTokens());
        }

        @Test
        void titleAlongsideExistingGroupPreservesBlankInheritAndLocalRouting(
                @Fusion final CodingAgentConfiguration configuration, @Fusion final JsonMapper mapper) {
            final var manager = new ProviderManager(configuration, mapper);
            final var settings = settings("p7");
            assertEquals("$p7/local-title", manager.resolvedTitle(settings));
            assertEquals("$p7/local-compact", manager.resolvedCompact(settings));
            assertNull(manager.resolvedPrune(settings));
            assertEquals("$remote/global-memory", manager.resolvedMemory(settings));
            assertEquals(
                    700, manager.resolvedBackgroundTuning(settings, "compact").maxTokens());
            assertSame(
                    configuration
                            .provider()
                            .providers()
                            .get(7)
                            .backgroundModelOverrides()
                            .pruneTuning(),
                    manager.resolvedBackgroundTuning(settings, "prune"));
            assertEquals(
                    "inherit",
                    manager.resolvedBackgroundTuning(settings, "memory").name());
        }

        @Test
        void jsonConfigurationRoundTripsTitleAndItsTuning(
                @Fusion final CodingAgentConfiguration configuration, @Fusion final JsonMapper mapper) {
            final var models = configuration.provider().providers().get(0).backgroundModelOverrides();
            assertEquals(models, mapper.fromString(ModelConfiguration.class, mapper.toString(models)));
            final var noName = mapper.fromString(ModelConfiguration.class, "{\"title\":{\"max_tokens\":128}}");
            assertNull(noName.title().name());
            assertEquals(128, noName.title().maxTokens());
        }
    }

    public static class TitleSources extends ConfigurationTestModule {
        public TitleSources() {
            super(values());
        }

        private static Map<String, String> values() {
            final var values = new HashMap<String, String>();
            values.put("yca.storageHome", storageHome.toString());
            values.put("yca.model.compact.name", "$remote/global-compact");
            values.put("yca.model.compact.max_tokens", "800");
            values.put("yca.model.memory.name", "$remote/global-memory");
            values.put("yca.model.memory.max_tokens", "900");
            values.put("yca.model.title.name", "$remote/global-title");
            values.put("yca.model.title.max_tokens", "256");
            values.put("yca.provider.providers.length", "9");
            for (var i = 0; i < 9; i++) {
                final var prefix = "yca.provider.providers." + i + ".";
                values.put(prefix + "id", i == 8 ? "remote" : "p" + i);
                values.put(prefix + "model", "provider-default-" + i);
            }
            values.put("yca.provider.providers.0.backgroundModelOverrides.title.name", "  tiny-title  ");
            values.put("yca.provider.providers.0.backgroundModelOverrides.title.max_tokens", "128");
            values.put("yca.provider.providers.0.backgroundModelOverrides.title.temperature", "0.2");
            values.put("yca.provider.providers.0.backgroundModelOverrides.title.reasoningEffort", "none");
            values.put("yca.provider.providers.1.backgroundModelOverrides.title.name", " $remote/remote-title ");
            values.put("yca.provider.providers.2.backgroundModelOverrides.title.name", "   ");
            values.put("yca.provider.providers.3.backgroundModelOverrides.title.name", " DeFaUlT ");
            values.put("yca.provider.providers.4.backgroundModelOverrides.title.name", " InHeRiT ");
            // Tuning-only title must remain disabled despite the default name assigned by configuration binding.
            values.put("yca.provider.providers.5.backgroundModelOverrides.title.max_tokens", "100");
            // Existing background models must not implicitly enable titles either.
            values.put("yca.provider.providers.6.backgroundModelOverrides.compact.name", "local-summary");
            values.put("yca.provider.providers.7.backgroundModelOverrides.title.name", "local-title");
            values.put("yca.provider.providers.7.backgroundModelOverrides.compact.name", "local-compact");
            values.put("yca.provider.providers.7.backgroundModelOverrides.compact.max_tokens", "700");
            values.put("yca.provider.providers.7.backgroundModelOverrides.memory.name", "inherit");
            return values;
        }
    }
}
