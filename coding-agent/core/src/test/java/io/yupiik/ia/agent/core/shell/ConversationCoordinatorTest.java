/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.event.EventSender;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConversationCoordinatorTest {
    @TempDir
    private Path eventWorkdir;

    @Test
    void foldsOnlyRegisteredOwnerEventsIntoTranscriptAndStats() {
        final var coordinator = new ConversationCoordinator();
        final var registry = registry(coordinator);
        final var env = env(coordinator, "s1");
        registry.register(env);
        coordinator.onEvent(new AgentEvent.ToolStarted("bash", "{}", "s1", eventWorkdir));
        coordinator.onEvent(new AgentEvent.ToolFinished("bash", "out", true, "s1", eventWorkdir));
        coordinator.onEvent(new AgentEvent.UsageUpdated(null, 11, 22.0, "s1", eventWorkdir));
        coordinator.onEvent(new AgentEvent.TurnMetrics(2, 30, 40, 45, 1, 500, "s1", eventWorkdir));
        coordinator.onEvent(new AgentEvent.TurnDone("done", "s1", eventWorkdir));
        coordinator.onEvent(new AgentEvent.TurnDone("foreign", "s2", eventWorkdir));
        coordinator.onRegistered(
                new ShellRegistered(new ShellEnv(null, null, new ShellSession().sessionId("s2"), null)));
        coordinator.onUnregistered(
                new ShellUnregistered(new ShellEnv(null, null, new ShellSession().sessionId("s2"), null)));
        assertTrue(coordinator.transcript().transcript().toString().contains("**Assistant**\n\ndone"));
        assertFalse(coordinator.transcript().transcript().toString().contains("foreign"));
        assertEquals(1, coordinator.stats().toolsRun());
        assertNotNull(coordinator.stats().lastUsage());
        assertEquals(11, coordinator.stats().lastUsage().estimatedContextTokens());
        assertEquals(2, coordinator.stats().lastTurnMetrics().llmCalls());
        registry.unregister(env);
        coordinator.onEvent(new AgentEvent.TurnDone("late after unregister", "s1", eventWorkdir));
        assertEquals("", coordinator.transcript().transcript().toString());
        assertEquals(0, coordinator.stats().toolsRun());
        assertNull(coordinator.stats().lastUsage());
        assertNull(coordinator.stats().lastTurnMetrics());
    }

    @Test
    void ownerRetainsGenerationSinkUntilExplicitRebindAndPreservesOrderingAcrossTurns() {
        final var coordinator = new ConversationCoordinator();
        final var registry = registry(coordinator);
        final var env = env(coordinator, "s1");
        registry.register(env);
        coordinator.onEvent(marker("budget_exhausted", 1, "partial"));
        coordinator.onEvent(new AgentEvent.TurnDone("turn one", "s1", eventWorkdir));
        coordinator.onEvent(marker("continuing", 2, "continued"));
        coordinator.onEvent(new AgentEvent.TurnDone("turn two", "s1", eventWorkdir));
        coordinator.onEvent(marker("succeeded", 2, "late terminal"));
        final var completed = coordinator.transcript().transcript().toString();
        coordinator.onEvent(marker("running", 1, "stale prior turn"));
        assertEquals(completed, coordinator.transcript().transcript().toString());
        assertTrue(completed.contains("late terminal"));

        // A producer already bound by the real owner must not acquire the reset generation per delivery.
        coordinator.transcript().reset();
        coordinator.onEvent(marker("failed", 3, "obsolete binding"));
        coordinator.onEvent(new AgentEvent.TurnDone("obsolete text", "s1", eventWorkdir));
        assertEquals("", coordinator.transcript().transcript().toString());
        // CLI same-id resume explicitly resets/rebinds its coordinator.
        coordinator.reset();
        coordinator.onEvent(marker("running", 1, "fresh generation"));
        assertTrue(coordinator.transcript().transcript().toString().contains("fresh generation"));
        registry.unregister(env);
    }

    private AgentEvent marker(final String state, final long invocation, final String summary) {
        return new AgentEvent.SubagentInvocationChanged(
                state, invocation, "budget_exhausted".equals(state), summary, "s1", "child", "Worker", eventWorkdir);
    }

    private ShellRegistry registry(final ConversationCoordinator coordinator) {
        return new ShellRegistry(new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                if (event instanceof ShellRegistered registered) {
                    coordinator.onRegistered(registered);
                } else if (event instanceof ShellUnregistered unregistered) {
                    coordinator.onUnregistered(unregistered);
                }
            }
        }));
    }

    private ShellEnv env(final ConversationCoordinator coordinator, final String id) {
        return new ShellEnv(
                new ShellFrontend() {
                    @Override
                    public void status(final String message) {}

                    @Override
                    public void notice(final AgentEvent.Notice.Level level, final String message) {}

                    @Override
                    public void transcript(final String markdown) {}

                    @Override
                    public void error(final String message) {}

                    @Override
                    public void showThinking(final boolean value) {}

                    @Override
                    public void showToolOutput(final ToolOutputVisibility value) {}
                },
                null,
                new ShellSession().sessionId(id),
                coordinator.transcript());
    }
}
