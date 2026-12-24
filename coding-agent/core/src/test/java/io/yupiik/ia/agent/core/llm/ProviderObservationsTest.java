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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.llm.client.LlmRequestObserver;
import io.yupiik.llm.client.PauseEvent;
import io.yupiik.llm.client.model.LlmStreamEvent.End;
import io.yupiik.llm.client.model.LlmStreamEvent.Start;
import io.yupiik.llm.client.model.LlmStreamEvent.TextDelta;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ProviderObservationsTest {
    private static final ChatCompletionRequest REQUEST = new ChatCompletionRequest(
                    "model", List.of(Message.user("private prompt")), null, null, null, null, null, null, null, null)
            .withSessionId("session");

    @Test
    void logicalMainOwnsAllAttemptsButNeverDuplicatesMainTokenUsage() throws Exception {
        final var events = new ArrayList<Object>();
        final var expected = new ChatResult(Message.assistant("private answer", null), new Usage(3, 2, 5));
        assertSame(
                expected,
                ProviderObservations.call(
                        new EventSender(events::add),
                        REQUEST,
                        "provider",
                        ProviderRequestObservation.Kind.MAIN,
                        () -> false,
                        observation -> {
                            final var listener = observation.listener(null);
                            CompletableFuture.runAsync(() -> {
                                        LlmRequestObserver.attempt(listener);
                                        listener.accept(new PauseEvent(1, "private raw error", 42));
                                        LlmRequestObserver.attempt(listener);
                                    })
                                    .join();
                            return expected;
                        }));
        assertEquals(2, events.size());
        final var started = (ProviderRequestObservation) events.getFirst();
        final var completed = (ProviderRequestObservation) events.getLast();
        assertEquals(started.requestId(), completed.requestId());
        assertEquals(2, completed.attempts());
        assertEquals(1, completed.waits());
        assertEquals(42, completed.requestedWaitMillis());
        assertEquals(ProviderRequestObservation.Outcome.SUCCESS, completed.outcome());
        assertNull(completed.usage());
        assertFalse(events.toString().contains("private"));
    }

    @Test
    void auxiliaryFragmentedUsageIsReplacedNotSummedAndCorrelatedToChildTurn() {
        final var events = new ArrayList<Object>();
        TurnObservation.run(new EventSender(events::add), "session", "child", false, turnOwner -> {
            try {
                ProviderObservations.call(
                        null,
                        REQUEST.withContext(new ChatCompletionRequest.Context(turnOwner.correlation(), null)),
                        "provider",
                        ProviderRequestObservation.Kind.AUXILIARY,
                        () -> false,
                        observation -> {
                            observation.resolved("resolved-provider", "resolved-model");
                            observation.usage(new Usage(3, 2, 5));
                            observation.usage(new Usage(3, 2, 5));
                            return Message.assistant("private answer", null);
                        });
                return null;
            } catch (final IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        final var turn = (TurnObservation) events.getFirst();
        final var completion = (ProviderRequestObservation) events.get(2);
        assertEquals(turn.turnId(), completion.turnId());
        assertEquals("session", completion.sessionId());
        assertEquals("child", completion.subagentId());
        assertEquals(new Usage(3, 2, 5), completion.usage());
        assertEquals("resolved-provider", completion.providerId());
        assertEquals("resolved-model", completion.model());
        assertTrue(completion.durationNanos() >= 0);
    }

    @Test
    void failedAndCancelledRequestsDoNotLeakRawErrorsAndOwnershipIsReleased() throws Exception {
        final var events = new ArrayList<Object>();
        final var failure = new IOException("private raw error");
        final var cancellation = new IOException("Cancelled");
        assertSame(
                cancellation,
                assertThrows(
                        IOException.class,
                        () -> ProviderObservations.call(
                                new EventSender(events::add),
                                REQUEST,
                                "provider",
                                ProviderRequestObservation.Kind.AUXILIARY,
                                () -> true,
                                observation -> {
                                    throw cancellation;
                                })));
        final var cancelled = (ProviderRequestObservation) events.getLast();
        assertEquals(ProviderRequestObservation.Outcome.CANCELLED, cancelled.outcome());
        assertFalse(events.toString().contains("private"));
        assertThrows(
                IOException.class,
                () -> ProviderObservations.call(
                        new EventSender(events::add),
                        REQUEST,
                        "provider",
                        ProviderRequestObservation.Kind.AUXILIARY,
                        () -> false,
                        observation -> {
                            throw failure;
                        }));
        final var failed = (ProviderRequestObservation) events.getLast();
        assertEquals(ProviderRequestObservation.Outcome.FAILED, failed.outcome());
        assertNotEquals(cancelled.requestId(), failed.requestId());
        assertEquals(4, events.size());
    }

    @Test
    void throwingObserverDoesNotChangeProviderResult() throws Exception {
        final var response = new ChatResult(Message.assistant("ok", null), Usage.EMPTY);
        assertSame(
                response,
                ProviderObservations.call(
                        new EventSender(new Emitter() {
                            @Override
                            public <T> void emit(final T event) {
                                throw new IllegalStateException();
                            }
                        }),
                        REQUEST,
                        "provider",
                        ProviderRequestObservation.Kind.AUXILIARY,
                        () -> false,
                        observation -> response));
    }

    @Test
    void nestedChildHasIndependentRequestAndUsageOwnership() throws Exception {
        final var events = new ArrayList<Object>();
        final var response = new ChatResult(Message.assistant("reply", null), new Usage(3, 2, 5));
        final var sender = new EventSender(events::add);
        ProviderObservations.call(
                sender, REQUEST, "provider", ProviderRequestObservation.Kind.MAIN, () -> false, observation -> {
                    TurnObservation.run(sender, "session", "child", false, turnOwner -> {
                        try {
                            ProviderObservations.call(
                                    sender,
                                    REQUEST.withContext(
                                            new ChatCompletionRequest.Context(turnOwner.correlation(), null)),
                                    "provider",
                                    ProviderRequestObservation.Kind.AUXILIARY,
                                    () -> false,
                                    child -> response);
                            return null;
                        } catch (final IOException | InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                    });
                    return response;
                });
        final var completed = events.stream()
                .filter(ProviderRequestObservation.class::isInstance)
                .map(ProviderRequestObservation.class::cast)
                .filter(event -> event.phase() == ProviderRequestObservation.Phase.COMPLETED)
                .toList();
        assertEquals(2, completed.size());
        assertEquals("child", completed.getFirst().subagentId());
        assertEquals(response.usage(), completed.getFirst().usage());
        assertNull(completed.getLast().subagentId());
        assertNull(completed.getLast().usage());
        assertNotEquals(completed.getFirst().requestId(), completed.getLast().requestId());
    }

    @Test
    void executorStreamCallbacksRetainUsageFirstOutputAndMeasuredWaits() throws Exception {
        final var events = new ArrayList<Object>();
        ProviderObservations.call(
                new EventSender(events::add),
                REQUEST,
                "provider",
                ProviderRequestObservation.Kind.AUXILIARY,
                () -> false,
                observation -> {
                    final var stream = observation.streamListener(null);
                    final var listener = (LlmRequestObserver) observation.listener(null);
                    CompletableFuture.runAsync(() -> {
                                stream.accept(new Start("private-id", "model", null));
                                listener.onWait(LlmRequestObserver.WaitKind.RETRY, 123_456);
                                stream.accept(new TextDelta("private output"));
                                stream.accept(new End("stop", new io.yupiik.llm.client.model.Usage(3L, 2L, 5L)));
                            })
                            .join();
                    return Message.assistant("private output", null);
                });
        final var completed = (ProviderRequestObservation) events.getLast();
        assertEquals(new Usage(3, 2, 5), completed.usage());
        assertEquals(123_456, completed.measuredWaitNanos());
        assertTrue(completed.firstOutputNanos() >= 0);
        assertTrue(completed.firstOutputNanos() <= completed.durationNanos());
        assertTrue(completed.occurredAt() != null);
        assertFalse(events.toString().contains("private"));
    }
}
