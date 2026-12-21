/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentInvocationState;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

@ResourceLock("java.util.logging")
class SubagentLifecycleTest {
    @TempDir
    private Path workdir;

    @Test
    void preservesExactWireStatesAndExposesTypedStates() {
        final var tokens =
                List.of("running", "continuing", "budget_exhausted", "succeeded", "failed", "cancelled", "taken_over");
        assertEquals(tokens.size(), SubagentInvocationState.values().length);
        for (final var token : tokens) {
            final var event = marker(token, 1, "s", "child");
            assertEquals(token, event.state());
            assertEquals(token, event.invocationState().wireToken());
        }
        assertEquals(
                SubagentInvocationState.BUDGET_EXHAUSTED,
                marker("budget_exhausted", 1, "s", "child").invocationState());
        for (final var token : List.of("future_state", "RUNNING", "running ")) {
            assertThrows(IllegalArgumentException.class, () -> marker(token, 1, "s", "child"));
        }
        assertThrows(NullPointerException.class, () -> marker(null, 1, "s", "child"));
        assertThrows(IllegalArgumentException.class, () -> marker("running", 0, "s", "child"));
    }

    @Test
    void versionsAndTransitionsAreMonotonicForEachActor() {
        for (final var terminal : List.of("succeeded", "failed", "cancelled", "taken_over")) {
            final var lifecycle = new SubagentLifecycle();
            assertTrue(lifecycle.accept(marker("running", 1, "s", "child")));
            assertTrue(lifecycle.accept(marker("continuing", 1, "s", "child")));
            assertTrue(lifecycle.accept(marker("budget_exhausted", 1, "s", "child")));
            assertFalse(lifecycle.accept(marker("continuing", 1, "s", "child")));
            assertTrue(lifecycle.accept(marker("continuing", 2, "s", "child")));
            assertFalse(lifecycle.accept(marker("continuing", 2, "s", "child")));
            assertFalse(lifecycle.accept(marker("failed", 1, "s", "child")));
            assertFalse(lifecycle.accept(marker("running", 2, "s", "child")));
            assertTrue(lifecycle.accept(marker("budget_exhausted", 2, "s", "child")));
            assertTrue(lifecycle.accept(marker(terminal, 2, "s", "child")));
            assertFalse(lifecycle.accept(marker(terminal, 2, "s", "child")));
            assertFalse(lifecycle.accept(marker("failed".equals(terminal) ? "succeeded" : "failed", 2, "s", "child")));
            assertFalse(lifecycle.accept(marker("continuing", 2, "s", "child")));
            assertFalse(lifecycle.accept(
                    new AgentEvent.SubagentCompleted("legacy", false, "s", "child", "Worker", workdir)));
            assertTrue(lifecycle.accept(marker("running", 1, "other-session", "child")));
            assertTrue(lifecycle.accept(marker("running", 3, "s", "child")));
            assertTrue(lifecycle.accept(marker("running", 1, "s", "other-child")));
        }
    }

    private AgentEvent.SubagentInvocationChanged marker(
            final String state, final long invocation, final String sessionId, final String child) {
        return new AgentEvent.SubagentInvocationChanged(
                state, invocation, "budget_exhausted".equals(state), null, sessionId, child, "Worker", workdir);
    }

    @Test
    void resetInvalidatesCapturedDeliveriesButAllowsFreshInvocationNumbers() {
        final var lifecycle = new SubagentLifecycle();
        final var oldGeneration = lifecycle.generation();
        assertTrue(lifecycle.accept(marker("succeeded", 10, "s", "child"), oldGeneration));
        lifecycle.reset();
        assertFalse(lifecycle.accept(marker("failed", 11, "s", "child"), oldGeneration));
        assertFalse(lifecycle.accept(new AgentEvent.TextDelta("late", "s", workdir), oldGeneration));
        assertTrue(lifecycle.accept(marker("running", 1, "s", "child")));
    }

    @Test
    void disposalFencesEvenPreviouslyUnseenActorsAndNonLifecycleEvents() {
        final var lifecycle = new SubagentLifecycle();
        assertTrue(lifecycle.accept(marker("running", 1, "s", "child")));
        lifecycle.disposeSession("s");
        assertFalse(lifecycle.accept(marker("succeeded", 1, "s", "child")));
        assertFalse(lifecycle.accept(marker("running", 1, "s", "unseen")));
        assertFalse(lifecycle.accept(new AgentEvent.TextDelta("late", "s", workdir)));
        assertTrue(lifecycle.accept(marker("running", 1, "other", "child")));
        lifecycle.disposeSession("never-seen");
        assertFalse(lifecycle.accept(marker("running", 1, "never-seen", "child")));
    }

    @Test
    void boundedAdmissionNeverEvictsOrderingNeededByLateTerminalMarkers() {
        final var lifecycle = new SubagentLifecycle();
        for (int i = 0; i < 4096; i++) {
            assertTrue(lifecycle.accept(marker("running", 1, "s", "child-" + i)));
        }
        assertFalse(lifecycle.accept(marker("running", 1, "s", "overflow")));
        assertTrue(lifecycle.accept(marker("succeeded", 1, "s", "child-0")));
        assertFalse(lifecycle.accept(marker("running", 1, "s", "child-0")));
        assertFalse(
                lifecycle.accept(new AgentEvent.SubagentCompleted("legacy", false, "s", "child-0", "Worker", workdir)));
        for (int i = 1; i < 128; i++) {
            assertTrue(lifecycle.accept(marker("running", 1, "s-" + i, "child")));
        }
        assertFalse(lifecycle.accept(marker("running", 1, "overflow", "child")));
        assertTrue(lifecycle.accept(marker("succeeded", 1, "s-1", "child")));
        lifecycle.disposeSession("s-1");
        assertFalse(lifecycle.accept(marker("running", 2, "s-1", "child")));
        // Disposal must not turn a retired session into an eviction/re-admission loophole.
        assertFalse(lifecycle.accept(marker("running", 1, "overflow", "child")));
        assertFalse(lifecycle.accept(new AgentEvent.TextDelta("unadmitted session", "overflow", workdir)));
        assertTrue(lifecycle.accept(new AgentEvent.TextDelta("new actor stream", "s", "overflow", "Worker", workdir)));
    }

    @Test
    void saturationHasOneExplicitDiagnosticPerBoundAndResetRestoresAdmission() {
        final var messages = new ArrayList<String>();
        final var logger = Logger.getLogger(SubagentLifecycle.class.getName());
        final var handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(handler);
        try {
            final var lifecycle = new SubagentLifecycle();
            for (int i = 0; i < 4098; i++) {
                lifecycle.accept(marker("running", 1, "s", "child-" + i));
            }
            for (int i = 0; i < 130; i++) {
                lifecycle.accept(marker("running", 1, "s-" + i, "child"));
            }
            assertEquals(2, messages.size());
            assertTrue(messages.getFirst().contains("4096 actors"));
            assertTrue(messages.getLast().contains("128 sessions"));
            lifecycle.reset();
            assertTrue(lifecycle.accept(marker("running", 1, "s-129", "child")));
        } finally {
            logger.removeHandler(handler);
        }
    }
}
