/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SubagentRegistryBudgetOverrideTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(ints = {2, 0, -1})
    void suppliedBudgetOverridesGlobalAndIsSharedAcrossDescendantsAndProviders(
            final int global, final JsonMapper mapper) {
        try (final var container = ConfiguringContainer.of()
                        .register(new Module(root, global, true))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var registry = new SubagentRegistry(
                        configuration.instance(), new ProviderManager(configuration.instance(), mapper))) {
            final var budget = new SubagentBudget(() -> 3);
            assertTrue(registry.enabled(), "Administrative enablement must not depend on the global cap");
            assertTrue(registry.enabled(budget));
            final var child = registry.start(spec("root"), "first", budget);
            assertTrue(child.admitted());
            assertSame(budget, child.state().subagentBudget());
            final var descendant = registry.start(spec(child.state().childSessionId()), "second", budget);
            assertTrue(descendant.admitted(), "A descendant uses the root budget on another provider");
            assertSame(budget, descendant.state().subagentBudget());
            assertTrue(registry.start(spec("root"), "first", budget).admitted(), "Override can exceed the global cap");
            assertEquals(0, budget.available());
            assertEquals(
                    SubagentRegistry.RefusalReason.SESSION_FULL,
                    registry.start(spec(descendant.state().childSessionId()), "second", budget)
                            .reason());

            final var independent = new SubagentBudget(1);
            assertTrue(
                    registry.start(spec("independent"), "second", independent).admitted());
            assertEquals(0, budget.available(), "Another session must not reset the shared root reservations");
            registry.complete(child.state().id(), SubagentRegistry.SubagentResult.success("done", "", List.of()));
            assertEquals(1, budget.available());
            assertTrue(registry.start(spec("root"), "second", budget).admitted());
            assertEquals(0, budget.available());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 0, -1})
    void zeroBudgetDisablesEvenWhenAdministrativeEnablementIsTrue(final int global, final JsonMapper mapper) {
        try (final var container = ConfiguringContainer.of()
                        .register(new Module(root, global, true))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var registry = new SubagentRegistry(
                        configuration.instance(), new ProviderManager(configuration.instance(), mapper))) {
            final var budget = new SubagentBudget(() -> 0);
            assertTrue(registry.enabled());
            assertFalse(registry.enabled(budget));
            assertEquals(global > 0, registry.enabled(null), "No supplied budget falls back to the global cap");
            assertEquals(
                    SubagentRegistry.RefusalReason.DISABLED,
                    registry.start(spec("root"), "first", budget).reason());
            if (global <= 0) {
                assertEquals(
                        SubagentRegistry.RefusalReason.DISABLED,
                        registry.start(spec("root"), "first", null).reason());
            }
            assertEquals(0, budget.available());
        }
    }

    @Test
    void administrativeDisableWinsOverPositiveBudget(final JsonMapper mapper) {
        try (final var container = ConfiguringContainer.of()
                        .register(new Module(root, 0, false))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var registry = new SubagentRegistry(
                        configuration.instance(), new ProviderManager(configuration.instance(), mapper))) {
            final var budget = new SubagentBudget(3);
            assertFalse(registry.enabled());
            assertFalse(registry.enabled(budget));
            assertEquals(
                    SubagentRegistry.RefusalReason.DISABLED,
                    registry.start(spec("root"), "first", budget).reason());
            assertEquals(3, budget.available());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 0})
    void resumeUsesLiveRootBudgetAndDoesNotLoseReservations(final int global, final JsonMapper mapper) {
        try (final var container = ConfiguringContainer.of()
                        .register(new Module(root, global, true))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var registry = new SubagentRegistry(
                        configuration.instance(), new ProviderManager(configuration.instance(), mapper))) {
            final var cap = new AtomicInteger(3);
            final var budget = new SubagentBudget(cap::get);
            final var resumed = new AtomicInteger();
            final var child = registry.start(spec("root"), "first", budget).state();
            assertNotNull(child);
            registry.retain(child.id(), 1, resumed::incrementAndGet, () -> {});
            assertTrue(registry.complete(
                    child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted("partial", "turn limit")));
            assertTrue(child.result().resumable());
            assertEquals(3, budget.available());
            final var sibling = registry.start(spec("root"), "second", budget).state();
            assertNotNull(sibling);

            cap.set(0);
            assertEquals(
                    SubagentRegistry.RefusalReason.DISABLED,
                    registry.resume("root", child.id(), 1).reason());
            assertEquals(0, resumed.get());
            assertEquals(1, child.invocation());
            cap.set(1);
            assertEquals(
                    SubagentRegistry.RefusalReason.SESSION_FULL,
                    registry.resume("root", child.id(), 1).reason());
            assertEquals(0, resumed.get());

            cap.set(3);
            assertEquals(2, budget.available(), "Failed resumes must preserve the sibling's reservation");
            assertTrue(registry.resume("root", child.id(), 1).admitted());
            assertEquals(1, resumed.get());
            assertEquals(2, child.invocation());
            assertSame(budget, child.subagentBudget());
            assertEquals(1, budget.available());
            registry.complete(child.id(), 2, SubagentRegistry.SubagentResult.success("done", "", List.of()));
            assertEquals(2, budget.available());
            registry.complete(sibling.id(), SubagentRegistry.SubagentResult.success("done", "", List.of()));
            assertEquals(3, budget.available());
        }
    }

    @Test
    void completedStateRetentionScalesWithOverrideRatherThanGlobalZero(final JsonMapper mapper) {
        try (final var container = ConfiguringContainer.of()
                        .register(new Module(root, 0, true))
                        .start();
                final var configuration = container.lookup(CodingAgentConfiguration.class);
                final var registry = new SubagentRegistry(
                        configuration.instance(), new ProviderManager(configuration.instance(), mapper))) {
            final var cap = new AtomicInteger(3);
            final var budget = new SubagentBudget(cap::get);
            for (int i = 0; i < 10; i++) {
                final var state = registry.start(spec("root"), "first", budget).state();
                assertNotNull(state);
                registry.complete(state.id(), SubagentRegistry.SubagentResult.success("done", "", List.of()));
            }
            assertEquals(9, registry.listAll("root").size());
            cap.set(0);
            assertEquals(9, registry.listAll("root").size(), "Disabling admission must not discard retained results");
        }
    }

    private static AgentRunSpec spec(final String parent) {
        return new AgentRunSpec(parent, "task", "worker", null, null, null, null, null);
    }

    private static class Module extends ConfigurationTestModule {
        private Module(final Path root, final int global, final boolean enabled) {
            super(Map.ofEntries(
                    Map.entry("yca.storageHome", root.resolve("storage").toString()),
                    Map.entry("yca.subagents.enabled", Boolean.toString(enabled)),
                    Map.entry("yca.subagents.maxConcurrent", Integer.toString(global)),
                    Map.entry("yca.subagents.maxContinues", "2"),
                    Map.entry("yca.llm.maxConcurrent", "8"),
                    Map.entry("yca.provider.providers.length", "2"),
                    Map.entry("yca.provider.providers.0.id", "first"),
                    Map.entry("yca.provider.providers.0.model", "model"),
                    Map.entry("yca.provider.providers.0.maxConcurrent", "8"),
                    Map.entry("yca.provider.providers.1.id", "second"),
                    Map.entry("yca.provider.providers.1.model", "model"),
                    Map.entry("yca.provider.providers.1.maxConcurrent", "8")));
        }
    }
}
