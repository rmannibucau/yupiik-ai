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
package io.yupiik.ia.agent.core.llm;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.llm.client.LlmRequestObserver;
import io.yupiik.llm.client.PauseEvent;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Request-scoped counters. Explicit listeners carry them across asynchronous resilience callbacks. */
public final class ProviderObservations {
    private static final ScopedValue<State> CURRENT = ScopedValue.newInstance();

    private ProviderObservations() {}

    @FunctionalInterface
    public interface Operation<T> {
        T run() throws IOException, InterruptedException;
    }

    public static <T> T call(
            final Emitter emitter,
            final ChatCompletionRequest request,
            final String providerId,
            final ProviderRequestObservation.Kind kind,
            final BooleanSupplier cancelled,
            final Operation<T> operation)
            throws IOException, InterruptedException {
        final var turn = TurnObservation.current();
        final var turnId = turn == null ? null : turn.turnId();
        final var sessionId = request.sessionId() == null && turn != null ? turn.sessionId() : request.sessionId();
        if (CURRENT.isBound()
                && Objects.equals(CURRENT.get().turnId, turnId)
                && Objects.equals(CURRENT.get().sessionId, sessionId)) {
            return operation.run(); // public overloads/structured fallback/main streaming share one owner
        }
        final var state = new State(
                emitter == null ? TurnObservation.emitter() : emitter,
                UUID.randomUUID().toString(),
                turnId,
                sessionId,
                turn == null ? null : turn.subagentId(),
                providerId,
                request.model(),
                kind);
        final var start = System.nanoTime();
        var outcome = ProviderRequestObservation.Outcome.FAILED;
        state.emit(ProviderRequestObservation.Phase.STARTED, null, 0);
        try {
            final var result = ScopedValue.where(CURRENT, state).call(operation::run);
            if (result instanceof ChatResult chat) {
                state.usage = chat.usage();
            } else if (result instanceof ChatClient.StructuredResult structured) {
                state.usage = structured.result().usage();
            }
            outcome = ProviderRequestObservation.Outcome.SUCCESS;
            return result;
        } catch (final IOException | InterruptedException | RuntimeException | Error failure) {
            if (failure instanceof InterruptedException
                    || failure instanceof CancellationException
                    || Thread.currentThread().isInterrupted()
                    || (failure instanceof IOException && "Cancelled".equals(failure.getMessage()))) {
                outcome = ProviderRequestObservation.Outcome.CANCELLED;
            }
            throw failure;
        } catch (final Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            state.emit(ProviderRequestObservation.Phase.COMPLETED, outcome, Math.max(0, System.nanoTime() - start));
        }
    }

    public static void usage(final Usage usage) {
        if (CURRENT.isBound() && usage != null) {
            CURRENT.get().usage = usage; // fragmented stream End records replace, never sum
        }
    }

    public static void resolved(final String providerId, final String model) {
        if (CURRENT.isBound()) {
            CURRENT.get().providerId = providerId;
            CURRENT.get().model = model;
        }
    }

    public static void attempt() {
        if (CURRENT.isBound()) {
            CURRENT.get().attempts.incrementAndGet();
        }
    }

    public static void waitRequested(final long millis) {
        if (CURRENT.isBound()) {
            CURRENT.get().waits.incrementAndGet();
            CURRENT.get().waitMillis.addAndGet(Math.max(0, millis));
        }
    }

    public static void waited(final long startedAt) {
        if (CURRENT.isBound()) {
            CURRENT.get().measuredWaitNanos.addAndGet(Math.max(0, System.nanoTime() - startedAt));
        }
    }

    /** Explicit captured state, safe when the stream publisher calls back on another executor. */
    public static Consumer<LlmStreamEvent> streamListener(final Consumer<LlmStreamEvent> delegate) {
        if (!CURRENT.isBound()) {
            return delegate;
        }
        final var state = CURRENT.get();
        return event -> {
            if (event instanceof LlmStreamEvent.TextDelta text
                            && text.text() != null
                            && !text.text().isEmpty()
                    || event instanceof LlmStreamEvent.ReasoningDelta reasoning
                            && reasoning.text() != null
                            && !reasoning.text().isEmpty()
                    || event instanceof LlmStreamEvent.ToolCallDelta) {
                state.firstOutputNanos.compareAndSet(-1, Math.max(0, System.nanoTime() - state.startedAt));
            }
            if (event instanceof LlmStreamEvent.End end && end.usage() != null) {
                state.usage = LlmWire.toUsage(end.usage());
            }
            if (delegate != null) {
                delegate.accept(event);
            }
        };
    }

    public static Consumer<PauseEvent> listener(final Consumer<PauseEvent> delegate) {
        if (!CURRENT.isBound()) {
            return delegate;
        }
        final var state = CURRENT.get();
        return new LlmRequestObserver() {
            @Override
            public void onAttempt() {
                state.attempts.incrementAndGet();
            }

            @Override
            public void onWait(final WaitKind kind, final long durationNanos) {
                state.measuredWaitNanos.addAndGet(Math.max(0, durationNanos));
            }

            @Override
            public void accept(final PauseEvent event) {
                state.waits.incrementAndGet();
                state.waitMillis.addAndGet(Math.max(0, event.waitMs()));
                if (delegate != null) {
                    delegate.accept(event);
                }
            }
        };
    }

    private static final class State {
        private final Emitter emitter;
        private final String requestId;
        private final String turnId;
        private final String sessionId;
        private final String subagentId;
        private String providerId;
        private String model;
        private final ProviderRequestObservation.Kind kind;
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicInteger waits = new AtomicInteger();
        private final AtomicLong waitMillis = new AtomicLong();
        private final AtomicLong measuredWaitNanos = new AtomicLong();
        private final AtomicLong firstOutputNanos = new AtomicLong(-1);
        private final long startedAt = System.nanoTime();
        private volatile Usage usage;

        private State(
                final Emitter emitter,
                final String requestId,
                final String turnId,
                final String sessionId,
                final String subagentId,
                final String providerId,
                final String model,
                final ProviderRequestObservation.Kind kind) {
            this.emitter = emitter;
            this.requestId = requestId;
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.subagentId = subagentId;
            this.providerId = providerId;
            this.model = model;
            this.kind = kind;
        }

        private void emit(
                final ProviderRequestObservation.Phase phase,
                final ProviderRequestObservation.Outcome outcome,
                final long nanos) {
            TurnObservation.emit(
                    emitter,
                    new ProviderRequestObservation(
                            requestId,
                            turnId,
                            sessionId,
                            subagentId,
                            providerId,
                            model,
                            kind,
                            phase,
                            outcome,
                            nanos,
                            attempts.get(),
                            waits.get(),
                            waitMillis.get(),
                            kind == ProviderRequestObservation.Kind.MAIN ? null : usage,
                            Instant.now(),
                            measuredWaitNanos.get(),
                            firstOutputNanos.get()));
        }
    }
}
