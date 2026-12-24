/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentBudget;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SessionRuntimeFactorySubagentConcurrencyTest {
    private static final EventSender NOOP = new EventSender(new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    });

    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(ints = {2, 0, -3})
    void providerCapReplacesGlobalIncludingNonpositiveDefaults(final int global, final JsonMapper mapper) {
        try (final var container = ConfiguringContainer.of()
                        .register(new Module(root, global))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class)) {
            final var runtime = factory(configuration.instance(), mapper).create("session", root, false);
            try {
                final var loop = runtime.loop();
                final var budget = loop.subagentBudget();
                assertCapacity(budget, Math.max(0, global));
                for (final var provider : List.of("inherit", "negative")) {
                    loop.updateChatSettings(new ChatSettings(provider, "model", null, null));
                    assertSame(budget, loop.subagentBudget());
                    assertCapacity(budget, Math.max(0, global));
                }
                loop.updateChatSettings(new ChatSettings("large", "model", null, null));
                assertCapacity(budget, 4);
                loop.updateChatSettings(new ChatSettings("small", "model", null, null));
                assertCapacity(budget, 1);
                loop.updateChatSettings(new ChatSettings("disabled", "model", null, null));
                assertCapacity(budget, 0);
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void settingsChangesKeepExistingReservationsWhenShrinkingDisablingAndGrowing(final JsonMapper mapper) {
        try (final var container =
                        ConfiguringContainer.of().register(new Module(root, 2)).start();
                final var configuration = container.lookup(CodingAgentConfiguration.class)) {
            final var runtime = factory(configuration.instance(), mapper).create("session", root, false);
            try {
                final var loop = runtime.loop();
                final var budget = loop.subagentBudget();
                loop.updateChatSettings(new ChatSettings("large", "model", null, null));
                assertTrue(budget.tryAcquire());
                assertTrue(budget.tryAcquire());
                assertTrue(budget.tryAcquire());

                loop.updateChatSettings(new ChatSettings("small", "model", null, null));
                assertSame(budget, loop.subagentBudget());
                assertEquals(1, budget.maxConcurrent());
                assertFalse(budget.tryAcquire(), "Shrinking must not discard three in-flight reservations");
                budget.release();
                budget.release();
                assertFalse(budget.tryAcquire(), "The final in-flight child still occupies the single slot");

                loop.updateChatSettings(new ChatSettings("disabled", "model", null, null));
                assertEquals(0, budget.maxConcurrent());
                assertFalse(budget.tryAcquire(), "Zero disables new children even while one is in flight");
                loop.updateChatSettings(new ChatSettings("large", "model", null, null));
                assertSame(budget, loop.subagentBudget());
                assertEquals(3, budget.available(), "Re-enabling preserves the outstanding reservation");
                assertTrue(budget.tryAcquire());
                assertTrue(budget.tryAcquire());
                assertTrue(budget.tryAcquire());
                assertFalse(budget.tryAcquire());

                loop.updateChatSettings(ChatSettings.EMPTY);
                assertEquals(2, budget.maxConcurrent());
                budget.release();
                budget.release();
                assertFalse(budget.tryAcquire(), "Returning to global defaults also retains reservations");
                budget.release();
                assertTrue(budget.tryAcquire());
                assertFalse(budget.tryAcquire());
                budget.release();
                budget.release();
                assertCapacity(budget, 2);
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void sessionsResolveTheirOwnSettingsAndExplicitModelRouteWins(final JsonMapper mapper) {
        try (final var container =
                        ConfiguringContainer.of().register(new Module(root, 2)).start();
                final var configuration = container.lookup(CodingAgentConfiguration.class)) {
            final var factory = factory(configuration.instance(), mapper);
            final var first = factory.create("first", root, false);
            try {
                final var second = factory.create("second", root, false);
                try {
                    final var firstBudget = first.loop().subagentBudget();
                    final var secondBudget = second.loop().subagentBudget();
                    assertNotSame(firstBudget, secondBudget);
                    first.loop().updateChatSettings(new ChatSettings("small", "$large/routed-model", null, null));
                    assertCapacity(firstBudget, 4);
                    assertCapacity(secondBudget, 2);
                    assertTrue(firstBudget.tryAcquire());

                    second.loop().updateChatSettings(new ChatSettings("disabled", "model", null, null));
                    assertCapacity(secondBudget, 0);
                    assertEquals(4, firstBudget.maxConcurrent());
                    assertEquals(3, firstBudget.available());

                    first.loop().updateChatSettings(new ChatSettings("large", "$small/routed-model", null, null));
                    assertSame(firstBudget, first.loop().subagentBudget());
                    assertEquals(1, firstBudget.maxConcurrent());
                    assertFalse(firstBudget.tryAcquire(), "The routed provider's cap includes the existing child");
                    firstBudget.release();
                    assertCapacity(firstBudget, 1);
                    assertCapacity(secondBudget, 0);
                } finally {
                    second.close();
                }
            } finally {
                first.close();
            }
        }
    }

    private static void assertCapacity(final SubagentBudget budget, final int expected) {
        assertEquals(expected, budget.maxConcurrent());
        assertEquals(expected, budget.available());
        for (int i = 0; i < expected; i++) {
            assertTrue(budget.tryAcquire());
        }
        assertFalse(budget.tryAcquire());
        for (int i = 0; i < expected; i++) {
            budget.release();
        }
        assertEquals(expected, budget.available());
    }

    private static SessionRuntimeFactory factory(
            final CodingAgentConfiguration configuration, final JsonMapper mapper) {
        final var client = new ChatClient() {};
        return new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                new SubagentDeliveryBus(),
                client,
                ToolRegistry.isolated(List.of()),
                new ToolExecutionService(configuration, NOOP, List.of()),
                configuration,
                null,
                null,
                new MemoryStore(configuration),
                new AgentProvider(configuration),
                new ProviderManager(configuration, mapper),
                new TodoPromptResolver(),
                null,
                null,
                null,
                mapper,
                NOOP,
                Clock.systemUTC(),
                new PrecisionDurationMarkerProvider(),
                new BackoffSleeper(),
                null,
                null,
                null,
                null,
                null,
                null);
    }

    private static class Module extends ConfigurationTestModule {
        private Module(final Path root, final int global) {
            super(values(root, global));
        }

        private static Map<String, String> values(final Path root, final int global) {
            final var values = new HashMap<String, String>();
            values.put("yca.workingDir", root.toString());
            values.put("yca.storageHome", root.resolve("storage").toString());
            values.put("yca.compaction.enabled", "false");
            values.put("yca.memory.mode", "NEVER");
            values.put("yca.subagents.enabled", "true");
            values.put("yca.subagents.maxConcurrent", Integer.toString(global));
            final var providers = List.of("inherit", "negative", "disabled", "small", "large");
            values.put("yca.provider.providers.length", Integer.toString(providers.size()));
            for (int i = 0; i < providers.size(); i++) {
                final var prefix = "yca.provider.providers." + i + ".";
                values.put(prefix + "id", providers.get(i));
                values.put(prefix + "model", "model");
                values.put(prefix + "maxConcurrent", "0");
                if (i > 0) {
                    values.put(prefix + "subagents.maxConcurrent", Integer.toString(new int[] {-1, 0, 1, 4}[i - 1]));
                }
            }
            return values;
        }
    }
}
