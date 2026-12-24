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

import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.llm.client.LlmHttpFailureException;
import io.yupiik.llm.client.LlmRequestObserver;
import io.yupiik.llm.client.PauseEvent;
import io.yupiik.llm.client.codex.CodexNotAuthenticatedException;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Request-scoped counters. Explicit listeners carry them across asynchronous resilience callbacks. */
public final class ProviderObservations {
    private ProviderObservations() {}

    @FunctionalInterface
    public interface Operation<T> {
        T run(Request observation) throws IOException, InterruptedException;
    }

    public static <T> T call(
            final EventSender emitter,
            final ChatCompletionRequest request,
            final String providerId,
            final ProviderRequestObservation.Kind kind,
            final BooleanSupplier cancelled,
            final Operation<T> operation)
            throws IOException, InterruptedException {
        final var owner = request.context() == null ? null : request.context().turn();
        final var turn = owner == null ? null : owner.identity();
        final var turnId = turn == null ? null : turn.turnId();
        final var sessionId = request.sessionId() == null && turn != null ? turn.sessionId() : request.sessionId();
        final var state = new Request(
                emitter == null && owner != null ? owner.emitter() : emitter,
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
            final var result = operation.run(state);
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
            } else {
                state.failure = classify(failure, state.failure);
            }
            throw failure;
        } finally {
            state.emit(ProviderRequestObservation.Phase.COMPLETED, outcome, Math.max(0, System.nanoTime() - start));
        }
    }

    static ProviderRequestObservation.Failure classify(
            final Throwable failure, final ProviderRequestObservation.Failure fallback) {
        final var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (var cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof TaskDispatchBudget.ReservationDenied) {
                return ProviderRequestObservation.Failure.BUDGET_DENIED;
            }
            if (cause instanceof CodexNotAuthenticatedException) {
                return ProviderRequestObservation.Failure.AUTH_REQUIRED;
            }
            if (cause instanceof LlmHttpFailureException http) {
                return httpFailure(http.status());
            }
            if (cause instanceof SingleAttemptTaskTransport.InvalidResponse) {
                return ProviderRequestObservation.Failure.RESPONSE_PROTOCOL;
            }
        }
        return fallback == null ? ProviderRequestObservation.Failure.UNKNOWN : fallback;
    }

    static ProviderRequestObservation.Failure httpFailure(final int status) {
        return switch (status) {
            case 401, 403 -> ProviderRequestObservation.Failure.HTTP_AUTH;
            case 429 -> ProviderRequestObservation.Failure.HTTP_THROTTLED;
            default ->
                status >= 500 && status < 600
                        ? ProviderRequestObservation.Failure.HTTP_SERVER
                        : ProviderRequestObservation.Failure.HTTP_REJECTED;
        };
    }

    /** Pass ownership through the existing virtual chat/stream methods without changing their signatures. */
    public static Consumer<io.yupiik.ia.agent.core.llm.PauseEvent> carrying(
            final Request owner, final Consumer<io.yupiik.ia.agent.core.llm.PauseEvent> delegate) {
        return new Carrier(owner, delegate);
    }

    static Request owner(final Consumer<io.yupiik.ia.agent.core.llm.PauseEvent> pauses) {
        return pauses instanceof Carrier carrier ? carrier.owner() : null;
    }

    static Consumer<io.yupiik.ia.agent.core.llm.PauseEvent> delegate(
            final Consumer<io.yupiik.ia.agent.core.llm.PauseEvent> pauses) {
        return pauses instanceof Carrier carrier ? carrier.delegate() : pauses;
    }

    private record Carrier(Request owner, Consumer<io.yupiik.ia.agent.core.llm.PauseEvent> delegate)
            implements Consumer<io.yupiik.ia.agent.core.llm.PauseEvent> {
        @Override
        public void accept(final io.yupiik.ia.agent.core.llm.PauseEvent event) {
            if (delegate != null) {
                delegate.accept(event);
            }
        }
    }

    public static final class Request {
        private final EventSender emitter;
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
        private ProviderRequestObservation.Failure failure;

        private Request(
                final EventSender emitter,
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

        void failureStage(final ProviderRequestObservation.Failure stage) {
            failure = stage;
        }

        void usage(final Usage value) {
            if (value != null) {
                usage = value;
            }
        }

        void resolved(final String providerId, final String model) {
            this.providerId = providerId;
            this.model = model;
        }

        void attempt() {
            attempts.incrementAndGet();
        }

        public void waitRequested(final long millis) {
            waits.incrementAndGet();
            waitMillis.addAndGet(Math.max(0, millis));
        }

        public void waited(final long startedAt) {
            measuredWaitNanos.addAndGet(Math.max(0, System.nanoTime() - startedAt));
        }

        /** Explicit captured state, safe when the stream publisher calls back on another executor. */
        public Consumer<LlmStreamEvent> streamListener(final Consumer<LlmStreamEvent> delegate) {
            return streamListener(delegate, () -> {});
        }

        Consumer<LlmStreamEvent> streamListener(final Consumer<LlmStreamEvent> delegate, final Runnable output) {
            return event -> {
                if (event instanceof LlmStreamEvent.TextDelta text
                                && text.text() != null
                                && !text.text().isEmpty()
                        || event instanceof LlmStreamEvent.ReasoningDelta reasoning
                                && reasoning.text() != null
                                && !reasoning.text().isEmpty()
                        || event instanceof LlmStreamEvent.ToolCallDelta) {
                    Request.this.firstOutputNanos.compareAndSet(
                            -1, Math.max(0, System.nanoTime() - Request.this.startedAt));
                    output.run();
                }
                if (event instanceof LlmStreamEvent.End end && end.usage() != null) {
                    Request.this.usage = LlmWire.toUsage(end.usage());
                }
                if (delegate != null) {
                    delegate.accept(event);
                }
            };
        }

        public Consumer<PauseEvent> listener(final Consumer<PauseEvent> delegate) {
            return listener(delegate, () -> {});
        }

        Consumer<PauseEvent> listener(final Consumer<PauseEvent> delegate, final Runnable admitted) {
            return new LlmRequestObserver() {
                @Override
                public void onAttempt() {
                    Request.this.attempts.incrementAndGet();
                    admitted.run();
                }

                @Override
                public void onWait(final WaitKind kind, final long durationNanos) {
                    Request.this.measuredWaitNanos.addAndGet(Math.max(0, durationNanos));
                }

                @Override
                public void accept(final PauseEvent event) {
                    Request.this.waits.incrementAndGet();
                    Request.this.waitMillis.addAndGet(Math.max(0, event.waitMs()));
                    if (delegate != null) {
                        delegate.accept(event);
                    }
                }
            };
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
                            firstOutputNanos.get(),
                            outcome == ProviderRequestObservation.Outcome.FAILED ? failure : null));
        }
    }
}
