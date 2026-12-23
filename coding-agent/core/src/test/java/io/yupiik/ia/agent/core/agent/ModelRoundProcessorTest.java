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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.MidStreamFailureException;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.llm.client.LlmEmptyToolCallsException;
import io.yupiik.llm.client.LlmHttpFailureException;
import io.yupiik.llm.client.LlmProtocolException;
import io.yupiik.llm.client.LlmToolCallPairingException;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ModelRoundProcessor}'s stream retry policy, in particular that a deterministic
 * tool-pairing 400 (Azure/litellm "tool_calls must be followed by tool messages") short-circuits the generic
 * retry budget immediately instead of blindly re-sending the same broken history up to the max attempts.
 */
class ModelRoundProcessorTest {

    @Nested
    @FusionSupport(modules = CancellationModule.class)
    class Cancellation {
        @Test
        void flagCancellationDuringBackoffStopsWithoutAnotherAttempt(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var cancelled = new AtomicBoolean();
            final var sleeping = new CountDownLatch(1);
            final var clientCalls = new AtomicInteger();
            final var chatClient = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancellation)
                        throws IOException {
                    clientCalls.incrementAndGet();
                    throw new IOException("transport failure");
                }
            };
            // The second clock read is inside the sleep loop, after the initial flag check.
            final var reads = new AtomicInteger();
            final var clock = new PrecisionDurationMarkerProvider() {
                @Override
                public long now() {
                    if (reads.incrementAndGet() >= 2) {
                        sleeping.countDown();
                    }
                    return System.nanoTime();
                }
            };
            final var observer = new RecordingObserver();
            final var processor = new ModelRoundProcessor(chatClient, configuration, clock);
            final var pauses = new ArrayList<PauseEvent>();
            final var result = CompletableFuture.supplyAsync(() -> assertThrows(
                    IOException.class,
                    () -> processor.stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                            new Usage[] {Usage.EMPTY},
                            cancelled::get,
                            pauses::add,
                            delta -> {},
                            observer)));
            try {
                assertTrue(sleeping.await(5, TimeUnit.SECONDS));
                assertFalse(result.isDone());
                cancelled.set(true);
                assertEquals("Cancelled", result.get(2, TimeUnit.SECONDS).getMessage());
                assertEquals(1, clientCalls.get());
                assertEquals(30000, observer.pausedMs);
                assertEquals(
                        List.of(PauseEvent.Pause.RETRY, PauseEvent.Pause.CLEAR),
                        pauses.stream().map(PauseEvent::kind).toList());
                assertEquals(30000, pauses.getFirst().durationMs());
            } finally {
                cancelled.set(true);
            }
        }
    }

    private static final String PAIRING_BODY =
            "{\"detail\":\"litellm.BadRequestError: AzureException BadRequestError - An assistant message with "
                    + "'tool_calls' must be followed by tool messages responding to each 'tool_call_id'. The "
                    + "following tool_call_ids did not have response messages: call_1.\"}";

    private static final String OTHER_400_BODY = "{\"error\":{\"message\":\"invalid api key\"}}";

    /** Captures every observer callback so the test can assert exactly what the processor fired. */
    private static final class RecordingObserver implements ModelRoundProcessor.Observer {
        final List<String> calls = new ArrayList<>();
        long pausedMs;
        Throwable retryCause;
        Runnable onReset = () -> {};
        BooleanSupplier repairPermit = () -> true;

        @Override
        public void begin() {
            calls.add("begin");
        }

        @Override
        public void resetText() {
            calls.add("resetText");
            onReset.run();
        }

        @Override
        public void retrying(final String message, final Throwable cause) {
            calls.add("retrying");
            retryCause = cause;
        }

        @Override
        public void malformedToolArguments() {
            calls.add("malformedToolArguments");
        }

        @Override
        public void toolCallPairingRejected() {
            calls.add("toolCallPairingRejected");
        }

        @Override
        public void paused(final long millis) {
            calls.add("paused");
            pausedMs += millis;
        }

        @Override
        public boolean claimToolOutputRepair() {
            return repairPermit.getAsBoolean();
        }
    }

    @Nested
    @FusionSupport(modules = RetryModule.class)
    class Retries {
        @Test
        void turnRepairBudgetIsSharedAcrossModelRounds(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var requests = new AtomicInteger();
            final var inspections = new AtomicInteger();
            final var original = new ChatCompletionRequest(
                    "m", List.of(Message.tool("orphan", "done")), null, null, null, null, "auto", null, null, null);
            final var corrected =
                    new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null);
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    requests.incrementAndGet();
                    if (request == original) {
                        throw new LlmToolCallPairingException();
                    }
                    return Message.assistant("done", null);
                }

                @Override
                public ChatCompletionRequest repairRejectedToolOutputs(final ChatCompletionRequest request) {
                    inspections.incrementAndGet();
                    return corrected;
                }
            };
            final var claimed = new AtomicBoolean();
            final var observer = new RecordingObserver();
            observer.repairPermit = () -> !claimed.getAndSet(true);
            final var processor = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
            assertEquals(
                    "done",
                    processor.stream(
                                    original,
                                    new Usage[] {Usage.EMPTY},
                                    () -> false,
                                    pause -> {},
                                    delta -> {},
                                    observer)
                            .content());
            assertThrows(
                    LlmToolCallPairingException.class,
                    () -> processor.stream(
                            original, new Usage[] {Usage.EMPTY}, () -> false, pause -> {}, delta -> {}, observer));
            assertEquals(3, requests.get());
            assertEquals(1, inspections.get(), "a later round must not inspect or repair again in the same turn");
        }

        @Test
        void successfulRoundDoesNotInspectInputForRepair(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var calls = new AtomicInteger();
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    calls.incrementAndGet();
                    return Message.assistant("done", null);
                }

                @Override
                public ChatCompletionRequest repairRejectedToolOutputs(final ChatCompletionRequest request) {
                    throw new AssertionError("Successful requests must not inspect history for repair");
                }
            };
            final var observer = new RecordingObserver();
            final var result = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider())
                    .stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                            new Usage[] {Usage.EMPTY},
                            () -> false,
                            pause -> {},
                            delta -> {},
                            observer);
            assertEquals("done", result.content());
            assertEquals(1, calls.get());
            assertEquals(List.of("begin"), observer.calls);
        }

        @Test
        void missingCallResendsOnlyCorrectedInputAndDiscardsProvisionalOutput(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var request = new ChatCompletionRequest(
                    "m",
                    List.of(Message.tool("orphan", "already executed", false)),
                    null,
                    null,
                    null,
                    null,
                    "auto",
                    null,
                    null,
                    null);
            final var corrected =
                    new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null);
            for (final var correctable : List.of(false, true)) {
                final var requests = new ArrayList<ChatCompletionRequest>();
                final var inspections = new AtomicInteger();
                final var client = new ChatClient() {
                    @Override
                    public Message stream(
                            final ChatCompletionRequest sent,
                            final Consumer<PauseEvent> pauses,
                            final Consumer<LlmStreamEvent> deltas,
                            final BooleanSupplier cancelled) {
                        requests.add(sent);
                        if (requests.size() == 1) {
                            deltas.accept(new LlmStreamEvent.TextDelta("discard me"));
                            deltas.accept(new LlmStreamEvent.ReasoningDelta("discard thinking"));
                            throw new LlmToolCallPairingException();
                        }
                        deltas.accept(new LlmStreamEvent.TextDelta("recovered"));
                        return Message.assistant("recovered", null);
                    }

                    @Override
                    public ChatCompletionRequest repairRejectedToolOutputs(final ChatCompletionRequest sent) {
                        inspections.incrementAndGet();
                        assertSame(request, sent);
                        return correctable ? corrected : sent;
                    }
                };
                final var observer = new RecordingObserver();
                final var deltas = new ArrayList<LlmStreamEvent>();
                observer.onReset = deltas::clear;
                final var processor =
                        new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
                if (correctable) {
                    assertEquals(
                            "recovered",
                            processor.stream(
                                            request,
                                            new Usage[] {Usage.EMPTY},
                                            () -> false,
                                            pause -> {},
                                            deltas::add,
                                            observer)
                                    .content());
                    assertEquals(List.of(request, corrected), requests);
                    assertEquals(List.of(new LlmStreamEvent.TextDelta("recovered")), deltas);
                } else {
                    assertThrows(
                            LlmToolCallPairingException.class,
                            () -> processor.stream(
                                    request,
                                    new Usage[] {Usage.EMPTY},
                                    () -> false,
                                    pause -> {},
                                    deltas::add,
                                    observer));
                    assertEquals(List.of(request), requests);
                    assertTrue(deltas.isEmpty());
                }
                assertEquals(1, inspections.get());
                assertEquals(0, observer.pausedMs);
            }
        }

        @Test
        void missingCallAfterCorrectiveResendStopsWithoutAnotherInspection(
                @Fusion final CodingAgentConfiguration configuration) {
            final var requests = new ArrayList<ChatCompletionRequest>();
            final var inspections = new AtomicInteger();
            final var corrected =
                    new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null);
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled)
                        throws IOException {
                    requests.add(request);
                    final var failure = new LlmHttpFailureException(
                            400, "No tool call found for function call output with call_id call_missing", null);
                    if (requests.size() == 1) {
                        throw failure;
                    }
                    throw new IOException("wrapped request rejection", failure);
                }

                @Override
                public ChatCompletionRequest repairRejectedToolOutputs(final ChatCompletionRequest request) {
                    inspections.incrementAndGet();
                    return corrected;
                }
            };
            final var observer = new RecordingObserver();
            final var processor = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
            assertThrows(
                    LlmToolCallPairingException.class,
                    () -> processor.stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                            new Usage[] {Usage.EMPTY},
                            () -> false,
                            pause -> {},
                            delta -> {},
                            observer));
            assertEquals(2, requests.size());
            assertSame(corrected, requests.get(1));
            assertEquals(1, inspections.get());
            assertEquals(0, observer.pausedMs);
        }

        @Test
        void emptyToolCallStreamRetriesSameRequestWithoutForwardingFakeOutput(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            for (final var wrapped : List.of(false, true)) {
                final var requests = new ArrayList<ChatCompletionRequest>();
                final var client = new ChatClient() {
                    @Override
                    public Message stream(
                            final ChatCompletionRequest request,
                            final Consumer<PauseEvent> pauseListener,
                            final Consumer<LlmStreamEvent> onDelta,
                            final BooleanSupplier cancelled)
                            throws IOException {
                        requests.add(request);
                        if (requests.size() < 3) {
                            final var empty = new LlmEmptyToolCallsException();
                            if (wrapped) {
                                throw new IOException("wrapper", empty);
                            }
                            throw empty;
                        }
                        onDelta.accept(new LlmStreamEvent.TextDelta("recovered"));
                        return Message.assistant("recovered", null);
                    }
                };
                final var observer = new RecordingObserver();
                final var deltas = new ArrayList<LlmStreamEvent>();
                final var request =
                        new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null);
                final var result = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider())
                        .stream(request, new Usage[] {Usage.EMPTY}, () -> false, pause -> {}, deltas::add, observer);
                assertEquals("recovered", result.content());
                assertEquals(3, requests.size());
                requests.forEach(sent -> assertSame(request, sent));
                assertEquals(List.of(new LlmStreamEvent.TextDelta("recovered")), deltas);
                assertEquals(
                        2, observer.calls.stream().filter("retrying"::equals).count());
            }
        }

        @Test
        void emptyToolCallStreamFailsAfterExistingRetryBudget(@Fusion final CodingAgentConfiguration configuration) {
            final var calls = new AtomicInteger();
            final var empty = new LlmEmptyToolCallsException();
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancelled) {
                    calls.incrementAndGet();
                    throw empty;
                }
            };
            final var observer = new RecordingObserver();
            final var processor = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
            assertSame(
                    empty,
                    assertThrows(
                            LlmEmptyToolCallsException.class,
                            () -> processor.stream(
                                    new ChatCompletionRequest(
                                            "m", List.of(), null, null, null, null, "auto", null, null, null),
                                    new Usage[] {Usage.EMPTY},
                                    () -> false,
                                    pause -> {},
                                    delta -> {},
                                    observer)));
            assertEquals(3, calls.get());
            assertEquals(2, observer.calls.stream().filter("retrying"::equals).count());
        }

        @Test
        void cancellationStopsEmptyToolCallRecovery(@Fusion final CodingAgentConfiguration configuration) {
            final var calls = new AtomicInteger();
            final var cancelled = new AtomicBoolean();
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancellation) {
                    calls.incrementAndGet();
                    cancelled.set(true);
                    throw new LlmEmptyToolCallsException();
                }
            };
            final var processor = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
            final var failure = assertThrows(
                    IOException.class,
                    () -> processor.stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                            new Usage[] {Usage.EMPTY},
                            cancelled::get,
                            pause -> {},
                            delta -> {},
                            new RecordingObserver()));
            assertEquals("Cancelled", failure.getMessage());
            assertEquals(1, calls.get());
        }

        @Test
        void protocolFailureShortCircuitsDirectAndWrappedFailures(
                @Fusion final CodingAgentConfiguration configuration) {
            final var protocol = new LlmProtocolException("Mixed response protocols");
            for (final var wrapped : List.of(false, true)) {
                final var clientCalls = new AtomicInteger();
                final var client = new ChatClient() {
                    @Override
                    public Message stream(
                            final ChatCompletionRequest request,
                            final Consumer<PauseEvent> pauseListener,
                            final Consumer<LlmStreamEvent> onDelta,
                            final BooleanSupplier cancelled)
                            throws IOException {
                        clientCalls.incrementAndGet();
                        if (wrapped) {
                            throw new MidStreamFailureException(
                                    "partial stream", new IOException("wrapper", protocol), "partial", null);
                        }
                        throw protocol;
                    }
                };
                final var observer = new RecordingObserver();
                final var processor =
                        new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
                assertSame(
                        protocol,
                        assertThrows(
                                LlmProtocolException.class,
                                () -> processor.stream(
                                        new ChatCompletionRequest(
                                                "m", List.of(), null, null, null, null, "auto", null, null, null),
                                        new Usage[] {Usage.EMPTY},
                                        () -> false,
                                        pause -> {},
                                        delta -> {},
                                        observer)));
                assertEquals(1, clientCalls.get());
                assertEquals(List.of("begin", "resetText"), observer.calls);
                assertEquals(0, observer.pausedMs);
            }
        }

        @Test
        void successfulInternalRetriesRemainOneStreamInvocation(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            final var clientCalls = new AtomicInteger();
            final var chatClient = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancelled)
                        throws IOException {
                    if (clientCalls.incrementAndGet() < 3) {
                        throw new IOException("transient failure");
                    }
                    return Message.assistant("done", null);
                }
            };
            final var clockReads = new AtomicInteger();
            final var clock = new PrecisionDurationMarkerProvider() {
                @Override
                public long now() {
                    return TimeUnit.SECONDS.toNanos(clockReads.incrementAndGet());
                }
            };
            final var observer = new RecordingObserver();
            final var processor = new ModelRoundProcessor(chatClient, configuration, clock);
            final var result = processor.stream(
                    new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                    new Usage[] {Usage.EMPTY},
                    () -> false,
                    pause -> {},
                    delta -> {},
                    observer);

            assertEquals("done", result.content());
            assertEquals(3, clientCalls.get());
            assertEquals(1, observer.calls.stream().filter("begin"::equals).count());
            assertEquals(2, observer.calls.stream().filter("resetText"::equals).count());
            assertEquals(2, observer.calls.stream().filter("retrying"::equals).count());
        }

        @Test
        void pairing400ShortCircuitsOnFirstAttemptAndFiresRejectedCallback(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var clientCalls = new AtomicInteger();
            final var chatClient = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest r,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancelled)
                        throws IOException {
                    clientCalls.incrementAndGet();
                    throw new LlmHttpFailureException(400, PAIRING_BODY, null);
                }
            };
            final var processor =
                    new ModelRoundProcessor(chatClient, configuration, new PrecisionDurationMarkerProvider());
            final var observer = new RecordingObserver();

            assertThrows(
                    LlmHttpFailureException.class,
                    () -> processor.stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                            new Usage[] {Usage.EMPTY},
                            () -> false,
                            pause -> {},
                            delta -> {},
                            observer));

            // the pairing 400 must surface as-is so the caller (AgentLoop) can repair the history first.
            assertEquals(1, clientCalls.get(), "the broken history must not be re-sent (no retry storm)");
            assertTrue(
                    observer.calls.contains("toolCallPairingRejected"), "observer must be told about the pairing 400");
            assertTrue(
                    observer.calls.contains("begin") && observer.calls.contains("toolCallPairingRejected"),
                    "begin + rejection fired: " + observer.calls);
            assertTrue(
                    !observer.calls.contains("retrying") && !observer.calls.contains("paused"),
                    "no generic retry/backoff may run for a deterministic pairing 400: " + observer.calls);
            assertEquals(0, observer.pausedMs, "no backoff sleep may run");
        }

        @Test
        void wrappedPairingRejectionIsUnwrappedWithoutResending(@Fusion final CodingAgentConfiguration configuration) {
            for (final var body : List.of(PAIRING_BODY, "No tool output found for function call call_1")) {
                final var calls = new AtomicInteger();
                final var rejection = new LlmHttpFailureException(400, body, null);
                final var client = new ChatClient() {
                    @Override
                    public Message stream(
                            final ChatCompletionRequest request,
                            final Consumer<PauseEvent> pauses,
                            final Consumer<LlmStreamEvent> deltas,
                            final BooleanSupplier cancelled)
                            throws IOException {
                        calls.incrementAndGet();
                        throw new IOException("transport wrapper", rejection);
                    }
                };
                final var observer = new RecordingObserver();
                final var processor =
                        new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
                assertSame(
                        rejection,
                        assertThrows(
                                LlmHttpFailureException.class,
                                () -> processor.stream(
                                        new ChatCompletionRequest(
                                                "m", List.of(), null, null, null, null, "auto", null, null, null),
                                        new Usage[] {Usage.EMPTY},
                                        () -> false,
                                        pause -> {},
                                        delta -> {},
                                        observer)));
                assertEquals(1, calls.get());
                assertEquals(List.of("begin", "toolCallPairingRejected"), observer.calls);
            }
        }

        @Test
        void responsesMissingToolOutput400ShortCircuitsOnFirstAttempt(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            // OpenAI Responses backends reject an unanswered function call with a distinct signature:
            // "No tool output found for function call <id>". Like the Azure/litellm wording, it is a
            // deterministic broken-history rejection, so it must short-circuit the generic retry budget and
            // fire the pairing-rejected callback so the caller repairs the history before retrying once.
            final var clientCalls = new AtomicInteger();
            final var chatClient = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest r,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancelled)
                        throws IOException {
                    clientCalls.incrementAndGet();
                    throw new LlmHttpFailureException(
                            400, "{\"error\":{\"message\":\"No tool output found for function call call_1.\"}}", null);
                }
            };
            final var processor =
                    new ModelRoundProcessor(chatClient, configuration, new PrecisionDurationMarkerProvider());
            final var observer = new RecordingObserver();

            assertThrows(
                    LlmHttpFailureException.class,
                    () -> processor.stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                            new Usage[] {Usage.EMPTY},
                            () -> false,
                            pause -> {},
                            delta -> {},
                            observer));

            assertEquals(1, clientCalls.get(), "the broken history must not be re-sent (no retry storm)");
            assertTrue(
                    observer.calls.contains("toolCallPairingRejected"), "observer must be told about the pairing 400");
            assertTrue(
                    !observer.calls.contains("retrying") && !observer.calls.contains("paused"),
                    "no generic retry/backoff may run for a deterministic pairing 400: " + observer.calls);
            assertEquals(0, observer.pausedMs, "no backoff sleep may run");
        }

        @Test
        void nonPairing400StillRetriesPerBudget(@Fusion final CodingAgentConfiguration configuration) {
            final var clientCalls = new AtomicInteger();
            final var chatClient = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest r,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancelled)
                        throws IOException {
                    clientCalls.incrementAndGet();
                    throw new LlmHttpFailureException(400, OTHER_400_BODY, null);
                }
            };
            // streamRetriesMaxAttempts=2 -> maxAttempts=3: a non-pairing 400 is a generic failure and must be
            // retried the full budget (nothing here can know it is deterministic, and status 400 is not retryable
            // so the resilience layer is not involved; the round processor still applies its own budget).
            final var processor =
                    new ModelRoundProcessor(chatClient, configuration, new PrecisionDurationMarkerProvider());
            final var observer = new RecordingObserver();

            assertThrows(
                    LlmHttpFailureException.class,
                    () -> processor.stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, "auto", null, null, null),
                            new Usage[] {Usage.EMPTY},
                            () -> false,
                            pause -> {},
                            delta -> {},
                            observer));

            assertEquals(3, clientCalls.get(), "a generic 400 keeps the normal retry budget");
            assertFalse(
                    observer.calls.contains("toolCallPairingRejected"),
                    "a non-pairing 400 must NOT fire the pairing callback: " + observer.calls);
            assertEquals(2, observer.calls.stream().filter("retrying"::equals).count(), "two retries for three calls");
            assertEquals(
                    2, observer.calls.stream().filter("paused"::equals).count(), "two backoffs for the two retries");
        }
    }

    @Nested
    @FusionSupport(modules = NoRetryModule.class)
    class NoRetries {
        @Test
        void emptyToolCallRecoveryRespectsDisabledRetries(@Fusion final CodingAgentConfiguration configuration) {
            final var calls = new AtomicInteger();
            final var empty = new LlmEmptyToolCallsException();
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauseListener,
                        final Consumer<LlmStreamEvent> onDelta,
                        final BooleanSupplier cancelled) {
                    calls.incrementAndGet();
                    throw empty;
                }
            };
            final var observer = new RecordingObserver();
            final var processor = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
            assertSame(
                    empty,
                    assertThrows(
                            LlmEmptyToolCallsException.class,
                            () -> processor.stream(
                                    new ChatCompletionRequest(
                                            "m", List.of(), null, null, null, null, "auto", null, null, null),
                                    new Usage[] {Usage.EMPTY},
                                    () -> false,
                                    pause -> {},
                                    delta -> {},
                                    observer)));
            assertEquals(1, calls.get());
            assertEquals(List.of("begin", "resetText"), observer.calls);
        }
    }

    public static class NoRetryModule extends ConfigurationTestModule {
        public NoRetryModule() {
            super(Map.of("yca.llm.streamRetriesMaxAttempts", "0"));
        }
    }

    public static class CancellationModule extends ConfigurationTestModule {
        public CancellationModule() {
            super(Map.of(
                    "yca.llm.streamRetriesMaxAttempts", "2",
                    "yca.llm.retriesBaseDelayMs", "30000",
                    "yca.llm.retryAfterMaxWaitMs", "30000"));
        }
    }

    public static class RetryModule extends ConfigurationTestModule {
        public RetryModule() {
            super(Map.of(
                    "yca.llm.streamRetriesMaxAttempts", "2",
                    "yca.llm.retriesBaseDelayMs", "1",
                    "yca.llm.retryAfterMaxWaitMs", "10"));
        }
    }
}
