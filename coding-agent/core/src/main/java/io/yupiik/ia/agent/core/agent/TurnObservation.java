/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.agent;

import io.yupiik.fusion.framework.api.event.Emitter;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Content-free invocation boundaries, including rejected, cancelled and exceptional turns. */
public record TurnObservation(
        String sessionId,
        String subagentId,
        String turnId,
        boolean resumed,
        Phase phase,
        Outcome outcome,
        long durationNanos,
        Instant occurredAt) {
    public enum Phase {
        STARTED,
        COMPLETED
    }

    public enum Outcome {
        SUCCESS,
        CANCELLED,
        FAILED,
        STOPPED
    }

    private static final ScopedValue<State> CURRENT = ScopedValue.newInstance();

    public static TurnObservation current() {
        return CURRENT.isBound() ? CURRENT.get().identity : null;
    }

    public static Emitter emitter() {
        return CURRENT.isBound() ? CURRENT.get().emitter : null;
    }

    /** Observes existing terminal facts instead of inferring success from returned UI text. */
    public static void observe(final AgentEvent event) {
        if (!CURRENT.isBound()) {
            return;
        }
        final var state = CURRENT.get();
        if (!Objects.equals(state.identity.sessionId(), event.sessionId())
                || !Objects.equals(state.identity.subagentId(), event.subagentId())) {
            return;
        }
        if (event instanceof AgentEvent.TurnCancelled) {
            state.outcome = Outcome.CANCELLED;
        } else if (event instanceof AgentEvent.Error) {
            state.outcome = Outcome.FAILED;
        } else if (event instanceof AgentEvent.TurnDone && state.outcome == Outcome.STOPPED) {
            state.outcome = Outcome.SUCCESS;
        }
    }

    public static String run(
            final Emitter emitter,
            final String sessionId,
            final String subagentId,
            final boolean resumed,
            final Supplier<String> operation) {
        final var identity = new TurnObservation(
                sessionId, subagentId, UUID.randomUUID().toString(), resumed, Phase.STARTED, null, 0, Instant.now());
        final var state = new State(identity, emitter);
        final var start = System.nanoTime();
        emit(emitter, identity);
        try {
            return ScopedValue.where(CURRENT, state).call(operation::get);
        } catch (final RuntimeException | Error failure) {
            state.outcome = Outcome.FAILED;
            throw failure;
        } finally {
            emit(
                    emitter,
                    new TurnObservation(
                            sessionId,
                            subagentId,
                            identity.turnId(),
                            resumed,
                            Phase.COMPLETED,
                            state.outcome,
                            Math.max(0, System.nanoTime() - start),
                            Instant.now()));
        }
    }

    /** Telemetry listeners cannot veto domain operations. */
    public static void emit(final Emitter emitter, final Object event) {
        if (emitter != null) {
            try {
                emitter.emit(event);
            } catch (final RuntimeException ignored) {
                // Observation is best effort and never changes permissions or execution outcomes.
            }
        }
    }

    private static final class State {
        private final TurnObservation identity;
        private final Emitter emitter;
        private Outcome outcome = Outcome.STOPPED;

        private State(final TurnObservation identity, final Emitter emitter) {
            this.identity = identity;
            this.emitter = emitter;
        }
    }
}
