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

import io.yupiik.ia.agent.core.event.EventSender;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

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

    public static String run(
            final EventSender emitter,
            final String sessionId,
            final String subagentId,
            final boolean resumed,
            final Function<State, String> operation) {
        return runResult(emitter, sessionId, subagentId, resumed, operation).answer();
    }

    /** Synchronous result; the failure classification does not depend on telemetry delivery. */
    public record Result(String answer, Outcome outcome, Failure failure, List<String> failureExcerpt) {}

    public enum Failure {
        IO,
        INTERRUPTED,
        BUDGET_DENIED,
        PROVIDER_PROTOCOL,
        INTERNAL,
        NO_PROGRESS,
        EXPLORATION_PLATEAU,
        ITERATION_LIMIT,
        UNKNOWN
    }

    public static Result runResult(
            final EventSender emitter,
            final String sessionId,
            final String subagentId,
            final boolean resumed,
            final Function<State, String> operation) {
        final var identity = new TurnObservation(
                sessionId, subagentId, UUID.randomUUID().toString(), resumed, Phase.STARTED, null, 0, Instant.now());
        final var state = new State(identity, emitter);
        final var start = System.nanoTime();
        emit(emitter, identity);
        try {
            final var answer = operation.apply(state);
            return new Result(answer, state.outcome, state.failure, state.failureExcerpt);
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
    public static void emit(final EventSender emitter, final Object event) {
        if (emitter != null) {
            try {
                emitter.emit(event);
            } catch (final RuntimeException ignored) {
                // Observation is best effort and never changes permissions or execution outcomes.
            }
        }
    }

    /** Immutable attribution that auxiliary and provider requests may retain. */
    public record Correlation(TurnObservation identity, EventSender emitter) {}

    public static final class State {
        private final TurnObservation identity;
        private final EventSender emitter;
        private Outcome outcome = Outcome.STOPPED;
        private Failure failure;
        private List<String> failureExcerpt;

        void fail(final Failure reason) {
            outcome = Outcome.FAILED;
            failure = reason;
            failureExcerpt = null;
        }

        void failInternal(final RuntimeException exception) {
            fail(Failure.INTERNAL);
            try {
                failureExcerpt = TurnFailureExcerpt.capture(exception);
            } catch (final RuntimeException ignored) {
                // Custom Throwables can override stack/cause access. Keep the original failure classification.
            }
        }

        private State(final TurnObservation identity, final EventSender emitter) {
            this.identity = identity;
            this.emitter = emitter;
        }

        public TurnObservation identity() {
            return identity;
        }

        public Correlation correlation() {
            return new Correlation(identity, emitter);
        }

        /** Observes terminal facts on this explicit invocation owner, not the current thread. */
        public void observe(final AgentEvent event) {
            if (!Objects.equals(identity.sessionId(), event.sessionId())
                    || !Objects.equals(identity.subagentId(), event.subagentId())) {
                return;
            }
            if (event instanceof AgentEvent.TurnCancelled) {
                outcome = Outcome.CANCELLED;
                failure = null;
                failureExcerpt = null;
            } else if (event instanceof AgentEvent.Error) {
                outcome = Outcome.FAILED;
                if (failure == null) {
                    failure = Failure.UNKNOWN;
                }
            } else if (event instanceof AgentEvent.TurnDone && outcome == Outcome.STOPPED) {
                outcome = Outcome.SUCCESS;
            }
        }
    }
}
