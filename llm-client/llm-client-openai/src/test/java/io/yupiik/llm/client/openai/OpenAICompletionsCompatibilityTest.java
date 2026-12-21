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
package io.yupiik.llm.client.openai;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.LlmEmptyToolCallsException;
import io.yupiik.llm.client.LlmProtocolException;
import io.yupiik.llm.client.model.LlmMessage;
import io.yupiik.llm.client.model.LlmRequest;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.LlmToolCall;
import io.yupiik.llm.client.spi.ProviderSpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises response-wire compatibility without changing the configured request-wire dialect. */
@ExtendWith(TestJsonMapper.class)
@Timeout(5)
class OpenAICompletionsCompatibilityTest {
    private static final String PATH = "/api/chat/completions";
    private static final String SECRET = "synthetic-private-payload";
    private HttpServer server;
    private ExecutorService executor;
    private HttpClient delegate;
    private ExtendedHttpClient client;
    private JsonMapper mapper;
    private final AtomicInteger requestCount = new AtomicInteger();

    @BeforeEach
    void start(final JsonMapper jsonMapper) throws IOException {
        mapper = jsonMapper;
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        delegate = HttpClient.newBuilder().build();
        client = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(delegate));
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
        if (delegate != null) {
            delegate.shutdownNow();
        }
        if (client != null) {
            client.close();
        }
        if (delegate != null) {
            delegate.close();
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(Framing.class)
    void responsesTextOnCompletionsEndpoint(final Framing framing) throws Exception {
        serve(textResponse(framing, "hello"));
        final var events = collect(dialect(), request("m"));
        assertEquals("hello", text(events));
        final var end = onlyEnd(events);
        assertEquals("stop", end.finishReason());
        assertNotNull(end.usage());
        assertEquals(7L, end.usage().prompt());
        assertEquals(3L, end.usage().completion());
        assertEquals(10L, end.usage().total());
    }

    @ParameterizedTest
    @ValueSource(strings = {"response.completed", "response.incomplete"})
    void emptyCompletionsWrappersDoNotSelectProtocolOrOverrideResponsesTerminal(final String terminal)
            throws Exception {
        final var framing = Framing.NAMED_TYPED;
        serve(chunk(Map.of("role", "assistant", "content", ""), null)
                + chunk(Map.of("content", ""), null)
                + lifecycle(framing)
                + event(framing, "response.output_text.delta", Map.of("output_index", 0, "delta", "answer"))
                + terminal(framing, terminal)
                + chunk(Map.of(), "tool_calls")
                + data(Map.of(
                        "id",
                        "wrapper",
                        "choices",
                        List.of(),
                        "usage",
                        Map.of("prompt_tokens", 900, "completion_tokens", 99, "total_tokens", 999)))
                + "data: [DONE]\n\n");
        final var events = collect(dialect(), request("m"));
        assertEquals("answer", text(events));
        final var end = onlyEnd(events);
        assertEquals("response.incomplete".equals(terminal) ? "length" : "stop", end.finishReason());
        assertEquals(10L, end.usage().total());
    }

    @ParameterizedTest
    @EnumSource(Framing.class)
    void parallelCallsUseOutputIndexAndCanonicalCallIdWithoutRepeatingDoneArguments(final Framing framing)
            throws Exception {
        serve(parallelCalls(framing));
        assertParallelCalls(collect(dialect(), request("m")));
    }

    @Test
    void toolResultNextPostKeepsCompletionsMessagesAndAuthorization() throws Exception {
        final var bodies = new CopyOnWriteArrayList<Map<?, ?>>();
        final var methods = new CopyOnWriteArrayList<String>();
        final var paths = new CopyOnWriteArrayList<String>();
        final var authorizations = new CopyOnWriteArrayList<String>();
        server.createContext(PATH, exchange -> {
            methods.add(exchange.getRequestMethod());
            paths.add(exchange.getRequestURI().getPath());
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            bodies.add(mapper.fromString(
                    Map.class, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            respond(
                    exchange,
                    bodies.size() == 1
                            ? parallelCalls(Framing.NAMED_TYPED)
                            : textResponse(Framing.DATA_ONLY, "Both results received."));
        });
        server.start();
        final var dialect = dialect();
        final var first = collect(dialect, request("m"));
        assertParallelCalls(first);
        final var calls = List.of(call(first, 1), call(first, 3));
        final var history = List.of(
                LlmMessage.user("Read both files."),
                LlmMessage.assistant("", calls),
                LlmMessage.tool(calls.get(0).id(), "first synthetic result"),
                LlmMessage.tool(calls.get(1).id(), "second synthetic result"));
        final var second = collect(dialect, request("m", history));
        assertEquals("Both results received.", text(second));
        assertEquals("stop", onlyEnd(second).finishReason());
        assertEquals(List.of("POST", "POST"), methods);
        assertEquals(List.of(PATH, PATH), paths);
        assertEquals(List.of("Bearer " + SECRET, "Bearer " + SECRET), authorizations);
        assertEquals(2, bodies.size());
        for (final var body : bodies) {
            assertFalse(body.containsKey("input"), "response detection must not switch request encoding");
            assertEquals(Boolean.TRUE, body.get("stream"));
            assertInstanceOf(List.class, body.get("messages"));
        }
        final var messages = assertInstanceOf(List.class, bodies.get(1).get("messages"));
        assertEquals(4, messages.size());
        final var assistant = assertInstanceOf(Map.class, messages.get(1));
        assertEquals("assistant", assistant.get("role"));
        final var wireCalls = assertInstanceOf(List.class, assistant.get("tool_calls"));
        assertEquals(2, wireCalls.size());
        for (var i = 0; i < calls.size(); i++) {
            final var wireCall = assertInstanceOf(Map.class, wireCalls.get(i));
            assertEquals(calls.get(i).id(), wireCall.get("id"));
            assertEquals("function", wireCall.get("type"));
            final var function = assertInstanceOf(Map.class, wireCall.get("function"));
            assertEquals(calls.get(i).function().name(), function.get("name"));
            assertEquals(calls.get(i).function().arguments(), function.get("arguments"));
            final var tool = assertInstanceOf(Map.class, messages.get(i + 2));
            assertEquals("tool", tool.get("role"));
            assertEquals(calls.get(i).id(), tool.get("tool_call_id"));
            assertEquals(i == 0 ? "first synthetic result" : "second synthetic result", tool.get("content"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mixedSubstantiveProtocolsFailInBothDirections(final boolean completionsFirst) throws Exception {
        final var completion = chunk(Map.of("content", "ordinary answer"), null);
        final var response = event(
                Framing.NAMED_TYPED,
                "response.output_text.delta",
                Map.of("output_index", 0, "delta", "incompatible answer"));
        serve((completionsFirst ? completion + response : response + completion)
                + terminal(Framing.NAMED_TYPED, "response.completed")
                + chunk(Map.of(), "stop") + "data: [DONE]\n\n");
        assertEquals(
                LlmProtocolException.class, assertProtocolFailure(dialect()).getClass());
        assertEquals(1, requestCount.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void conflictingSseAndBodyResponseEventNamesFail(final boolean afterSelection) throws Exception {
        serve((afterSelection ? lifecycle(Framing.NAMED_TYPED) : "")
                + "event: response.output_text.delta\n"
                + "data: {\"type\":\"response.completed\",\"delta\":\"" + SECRET + "\"}\n\n");
        assertProtocolFailure(dialect());
    }

    @Test
    void combinedSubstantiveEnvelopesInOneFrameFail() throws Exception {
        serve(data(Map.of(
                "type",
                "response.output_text.delta",
                "delta",
                "responses text",
                "choices",
                List.of(Map.of("index", 0, "delta", Map.of("content", "completion text"))))));
        assertProtocolFailure(dialect());
    }

    @Test
    void initialEmptyCompletionTerminalIsDeferredUntilResponsesSelection() throws Exception {
        serve(chunk(Map.of("role", "assistant"), "tool_calls") + textResponse(Framing.DATA_ONLY, "actual response"));
        final var events = collect(dialect(), request("m"));
        assertEquals("actual response", text(events));
        assertEquals("stop", onlyEnd(events).finishReason());
    }

    @Test
    void futureResponsesMetadataDoesNotInvalidateKnownResponsesOutput() throws Exception {
        serve(event(Framing.DATA_ONLY, "response.future_metadata", Map.of("value", SECRET))
                + textResponse(Framing.DATA_ONLY, "supported response"));
        final var events = collect(dialect(), request("m"));
        assertEquals("supported response", text(events));
        assertEquals("stop", onlyEnd(events).finishReason());
    }

    @Test
    void malformedJsonFailsWithoutExposingPayload() throws Exception {
        serve("data: {\"secret\":\"" + SECRET + "\",broken}\n\n");
        assertProtocolFailure(dialect());
    }

    @Test
    void toolCallsFinishWithoutToolDeltasIsNotAnEmptySuccess() throws Exception {
        serve(chunk(Map.of("role", "assistant", "content", ""), null) + chunk(Map.of(), "tool_calls")
                + "data: [DONE]\n\n");
        assertInstanceOf(LlmEmptyToolCallsException.class, assertProtocolFailure(dialect()));
        assertEquals(1, requestCount.get());
    }

    @Test
    void lostGatewayToolCallsWithUsageAreExplicitlyRecoverable() throws Exception {
        serve("""
                data: {"id":"chatcmpl-lost","object":"chat.completion.chunk","choices":[{"index":0,"finish_reason":"tool_calls","delta":{}}]}

                data: {"id":"chatcmpl-lost","object":"chat.completion.chunk","choices":[{"index":0,"delta":{}}],"usage":{"completion_tokens":22,"prompt_tokens":77,"total_tokens":99}}

                data: [DONE]

                """);
        assertInstanceOf(LlmEmptyToolCallsException.class, assertProtocolFailure(dialect()));
        assertEquals(1, requestCount.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"content", "reasoning_content", "reasoning"})
    void missingToolCallsAfterProvisionalOutputAreRecoverable(final String field) throws Exception {
        serve(chunk(Map.of(field, "provisional output"), null) + chunk(Map.of(), "tool_calls") + "data: [DONE]\n\n");
        final var probe = new Probe(false);
        subscribe(dialect(), request("m"), probe);
        final var failure = assertThrows(ExecutionException.class, () -> probe.done.get(2, TimeUnit.SECONDS));
        assertInstanceOf(LlmEmptyToolCallsException.class, failure.getCause());
        assertTrue(probe.events.stream()
                .anyMatch(event -> "content".equals(field)
                        ? event instanceof LlmStreamEvent.TextDelta
                        : event instanceof LlmStreamEvent.ReasoningDelta));
        assertTrue(toolDeltas(probe.events).isEmpty());
        assertEquals(1, requestCount.get(), "the dialect must not retry implicitly");
    }

    @ParameterizedTest
    @ValueSource(strings = {"content", "reasoning_content", "reasoning", ""})
    void unknownPayloadAlongsideMissingToolCallsIsNotRecoverable(final String field) throws Exception {
        serve(data(Map.of("unexpected", SECRET))
                + (field.isEmpty() ? "" : chunk(Map.of(field, "provisional output"), null))
                + chunk(Map.of(), "tool_calls") + "data: [DONE]\n\n");
        assertEquals(
                LlmProtocolException.class, assertProtocolFailure(dialect()).getClass());
        assertEquals(1, requestCount.get());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"index\":0,\"id\":\"call_partial\"}",
                "{\"index\":0,\"function\":{\"arguments\":\"{\"}}",
                "{\"index\":0,\"id\":\"call_full\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"}}"
            })
    void missingToolCallsForOneChoiceAfterAnotherChoiceDeliveredPayloadIsNotRecoverable(final String call)
            throws Exception {
        serve("data: {\"choices\":[{\"index\":1,\"delta\":{\"tool_calls\":[" + call + "]}}]}\n\n"
                + chunk(Map.of(), "tool_calls") + "data: [DONE]\n\n");
        assertEquals(
                LlmProtocolException.class, assertProtocolFailure(dialect()).getClass());
        assertEquals(1, requestCount.get());
    }

    @Test
    void responsesLifecycleAlongsideProvisionalCompletionIsNotRecoverable() throws Exception {
        serve(lifecycle(Framing.DATA_ONLY) + chunk(Map.of("content", "provisional output"), null)
                + chunk(Map.of(), "tool_calls") + "data: [DONE]\n\n");
        assertEquals(
                LlmProtocolException.class, assertProtocolFailure(dialect()).getClass());
        assertEquals(1, requestCount.get());
    }

    @Test
    void validCompletionToolCallsRemainASingleSuccessfulRequest() throws Exception {
        serve(chunk(
                        Map.of(
                                "tool_calls",
                                List.of(Map.of(
                                        "index",
                                        0,
                                        "id",
                                        "call_valid",
                                        "function",
                                        Map.of("name", "read_file", "arguments", "{}")))),
                        null)
                + chunk(Map.of(), "tool_calls") + "data: [DONE]\n\n");
        final var events = collect(dialect(), request("m"));
        assertEquals("call_valid", call(events, 0).id());
        assertEquals("tool_calls", onlyEnd(events).finishReason());
        assertEquals(1, requestCount.get());
    }

    @Test
    void cancellationAfterMissingToolCallFinishDoesNotTurnInvalidOutputIntoSuccess() throws Exception {
        serve(chunk(Map.of("content", "provisional output"), null) + chunk(Map.of(), "tool_calls")
                + "data: [DONE]\n\n");
        final var cancelled = new AtomicBoolean();
        final var probe = new Probe(false);
        final var publisher = dialect().stream(request("m"), cancelled::get)
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                probe.onSubscribe(subscription);
            }

            @Override
            public void onNext(final LlmStreamEvent event) {
                probe.onNext(event);
                if (event instanceof LlmStreamEvent.End) {
                    cancelled.set(true);
                }
            }

            @Override
            public void onError(final Throwable failure) {
                probe.onError(failure);
            }

            @Override
            public void onComplete() {
                probe.onComplete();
            }
        });
        final var failure = assertThrows(ExecutionException.class, () -> probe.done.get(2, TimeUnit.SECONDS));
        assertInstanceOf(LlmEmptyToolCallsException.class, failure.getCause());
        assertTrue(cancelled.get(), "the cancellation must happen after the invalid terminal frame was decoded");
        assertEquals(1, requestCount.get());
    }

    @Test
    void unknownEnvelopeIsNotAnEmptySuccess() throws Exception {
        serve(data(Map.of("unexpected", Map.of("payload", SECRET))) + "data: [DONE]\n\n");
        assertProtocolFailure(dialect());
    }

    @Test
    void legitimateEmptyCompletionsStopIsAllowed() throws Exception {
        serve(chunk(Map.of("role", "assistant", "content", ""), null) + chunk(Map.of(), "stop") + "data: [DONE]\n\n");
        final var events = collect(dialect(), request("m"));
        assertEquals("", text(events));
        assertEquals("stop", onlyEnd(events).finishReason());
        assertTrue(toolDeltas(events).isEmpty());
        assertEquals(1, requestCount.get());
    }

    @Test
    void nestedResponseTypeInsideOrdinaryCompletionsContentIsNotProtocolDetection() throws Exception {
        final var content = "Example: {\"type\":\"response.output_text.delta\","
                + "\"response\":{\"type\":\"response.completed\"}}";
        serve(chunk(Map.of("role", "assistant", "content", content), null) + chunk(Map.of(), "stop")
                + "data: [DONE]\n\n");
        final var events = collect(dialect(), request("m"));
        assertEquals(content, text(events));
        assertEquals("stop", onlyEnd(events).finishReason());
    }

    @Test
    @ResourceLock("java.util.logging")
    void warnsOncePerDialectWithoutLoggingPayloadOrCredentials() throws Exception {
        serve(parallelCalls(Framing.NAMED_TYPED));
        final var records = new CopyOnWriteArrayList<LogRecord>();
        final var logger = Logger.getLogger(OpenAICompletionsDialect.class.getName());
        final var handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    records.add(record);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(handler);
        try {
            final var dialect = dialect();
            assertParallelCalls(collect(dialect, request("m")));
            assertEquals(1, records.size(), "one warning, not one warning per Responses frame");
            assertParallelCalls(collect(dialect, request("m")));
            assertEquals(1, records.size(), "subsequent streams on the same dialect must not repeat the warning");
            assertParallelCalls(collect(dialect(), request("m")));
            assertEquals(2, records.size(), "a separate dialect instance emits its own warning");
            for (final var record : records) {
                assertFalse(record.getMessage().contains(SECRET));
                assertFalse(record.getMessage().contains("call_first"));
                assertFalse(record.getMessage().contains("fc_first"));
                assertFalse(record.getMessage().contains("first.json"));
                assertFalse(record.getMessage().contains("Bearer"));
                assertNull(record.getThrown(), "exceptions can leak payload in their messages");
                if (record.getParameters() != null) {
                    for (final var parameter : record.getParameters()) {
                        assertFalse(String.valueOf(parameter).contains(SECRET));
                        assertFalse(String.valueOf(parameter).contains("first.json"));
                    }
                }
            }
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    void concurrentStreamsKeepProtocolSelectionAndArgumentBookkeepingIsolated() throws Exception {
        final var releaseA = new CountDownLatch(1);
        server.createContext(PATH, exchange -> {
            final var body = mapper.fromString(
                    Map.class, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if ("a".equals(body.get("model"))) {
                try (exchange) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    write(
                            exchange,
                            lifecycle(Framing.NAMED_TYPED)
                                    + item(Framing.NAMED_TYPED, "added", 1, "first", "")
                                    + arguments(Framing.NAMED_TYPED, "delta", 1, "first", "{\"a\":1}"));
                    await(releaseA);
                    write(
                            exchange,
                            arguments(Framing.NAMED_TYPED, "done", 1, "first", "{\"a\":1}")
                                    + item(Framing.NAMED_TYPED, "done", 1, "first", "{\"a\":1}")
                                    + terminal(Framing.NAMED_TYPED, "response.completed"));
                }
            } else if ("b".equals(body.get("model"))) {
                // Same item/call ids and output_index as A, but B has no incremental arguments.
                respond(
                        exchange,
                        lifecycle(Framing.DATA_ONLY)
                                + item(Framing.DATA_ONLY, "added", 1, "first", "")
                                + arguments(Framing.DATA_ONLY, "done", 1, "first", "{\"b\":2}")
                                + item(Framing.DATA_ONLY, "done", 1, "first", "{\"b\":2}")
                                + terminal(Framing.DATA_ONLY, "response.completed"));
            } else {
                respond(
                        exchange,
                        chunk(Map.of("content", "independent completion"), null) + chunk(Map.of(), "stop")
                                + "data: [DONE]\n\n");
            }
        });
        server.start();
        final var dialect = dialect();
        final var a = new Probe(false);
        subscribe(dialect, request("a"), a);
        try {
            assertTrue(a.substantive.await(2, TimeUnit.SECONDS));
            final var b = collect(dialect, request("b"));
            assertEquals("{\"b\":2}", call(b, 1).function().arguments());
            assertEquals("independent completion", text(collect(dialect, request("c"))));
        } finally {
            releaseA.countDown();
        }
        final var eventsA = a.done.get(2, TimeUnit.SECONDS);
        assertEquals("{\"a\":1}", call(eventsA, 1).function().arguments());
        assertEquals("stop", onlyEnd(eventsA).finishReason());
    }

    @Test
    void cancellingCompatibilityStreamDoesNotPoisonNextStream() throws Exception {
        final var release = new CountDownLatch(1);
        final var served = new CountDownLatch(1);
        final var requests = new AtomicInteger();
        server.createContext(PATH, exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (requests.getAndIncrement() == 0) {
                try (exchange) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    write(
                            exchange,
                            lifecycle(Framing.NAMED_TYPED)
                                    + event(
                                            Framing.NAMED_TYPED,
                                            "response.output_text.delta",
                                            Map.of("output_index", 0, "delta", "cancel here")));
                    await(release);
                    write(exchange, terminal(Framing.NAMED_TYPED, "response.completed"));
                } catch (final IOException expectedAfterCancellation) {
                    // A cancelled HTTP body may already have closed the server-side connection.
                } finally {
                    served.countDown();
                }
            } else {
                respond(exchange, textResponse(Framing.MESSAGE, "next answer"));
            }
        });
        server.start();
        final var dialect = dialect();
        final var cancelled = new Probe(true);
        subscribe(dialect, request("m"), cancelled);
        try {
            assertEquals("cancel here", text(cancelled.done.get(2, TimeUnit.SECONDS)));
        } finally {
            release.countDown();
        }
        assertTrue(served.await(2, TimeUnit.SECONDS));
        final var next = collect(dialect, request("m"));
        assertEquals("next answer", text(next));
        assertEquals("stop", onlyEnd(next).finishReason());
        assertEquals(0, cancelled.terminalCallbacks.get(), "cancel must not become completion or error");
        assertTrue(cancelled.events.stream().noneMatch(LlmStreamEvent.End.class::isInstance));
    }

    private OpenAICompletionsDialect dialect() {
        return new OpenAICompletionsDialect(
                mapper,
                client,
                ProviderSpec.of("http://localhost:" + server.getAddress().getPort() + PATH, SECRET));
    }

    private static LlmRequest request(final String model) {
        return request(model, List.of(LlmMessage.user(SECRET)));
    }

    private static LlmRequest request(final String model, final List<LlmMessage> messages) {
        return new LlmRequest(model, messages, null, null, 64, null, null, null, null, null, true, false, Map.of());
    }

    private void serve(final String body) {
        server.createContext(PATH, exchange -> {
            requestCount.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            respond(exchange, body);
        });
        server.start();
    }

    private static void respond(final HttpExchange exchange, final String body) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            write(exchange, body);
        }
    }

    private static void write(final HttpExchange exchange, final String body) throws IOException {
        exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }

    private static void await(final CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) {
                throw new IOException("test did not release server stream");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private static List<LlmStreamEvent> collect(final OpenAICompletionsDialect dialect, final LlmRequest request)
            throws Exception {
        final var probe = new Probe(false);
        subscribe(dialect, request, probe);
        return probe.done.get(2, TimeUnit.SECONDS);
    }

    private static void subscribe(final OpenAICompletionsDialect dialect, final LlmRequest request, final Probe probe) {
        dialect.stream(request, () -> false).whenComplete((publisher, failure) -> {
            if (failure != null) {
                probe.done.completeExceptionally(failure);
            } else {
                publisher.subscribe(probe);
            }
        });
    }

    private static LlmProtocolException assertProtocolFailure(final OpenAICompletionsDialect dialect) {
        final var failure = assertThrows(ExecutionException.class, () -> collect(dialect, request("m")));
        var cause = failure.getCause();
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return assertInstanceOf(LlmProtocolException.class, cause);
    }

    private static String text(final List<LlmStreamEvent> events) {
        return events.stream()
                .filter(LlmStreamEvent.TextDelta.class::isInstance)
                .map(LlmStreamEvent.TextDelta.class::cast)
                .map(LlmStreamEvent.TextDelta::text)
                .collect(joining());
    }

    private static LlmStreamEvent.End onlyEnd(final List<LlmStreamEvent> events) {
        final var ends = events.stream()
                .filter(LlmStreamEvent.End.class::isInstance)
                .map(LlmStreamEvent.End.class::cast)
                .toList();
        assertEquals(1, ends.size(), "exactly one real terminal event must be emitted: " + events);
        return ends.getFirst();
    }

    private static List<LlmStreamEvent.ToolCallDelta> toolDeltas(final List<LlmStreamEvent> events) {
        return events.stream()
                .filter(LlmStreamEvent.ToolCallDelta.class::isInstance)
                .map(LlmStreamEvent.ToolCallDelta.class::cast)
                .toList();
    }

    private static LlmToolCall call(final List<LlmStreamEvent> events, final int index) {
        final var deltas = toolDeltas(events).stream()
                .filter(delta -> delta.index() == index)
                .toList();
        assertFalse(deltas.isEmpty());
        final var id = deltas.stream()
                .map(LlmStreamEvent.ToolCallDelta::id)
                .filter(value -> value != null && !value.isEmpty())
                .findFirst()
                .orElseThrow();
        final var name = deltas.stream()
                .map(LlmStreamEvent.ToolCallDelta::name)
                .filter(value -> value != null && !value.isEmpty())
                .findFirst()
                .orElseThrow();
        assertTrue(deltas.stream().allMatch(delta -> id.equals(delta.id())), "canonical call_id on every delta");
        final var args = deltas.stream()
                .map(LlmStreamEvent.ToolCallDelta::arguments)
                .filter(value -> value != null)
                .collect(joining());
        return LlmToolCall.of(id, name, args);
    }

    private static void assertParallelCalls(final List<LlmStreamEvent> events) {
        assertEquals(
                List.of(1, 3),
                toolDeltas(events).stream()
                        .map(LlmStreamEvent.ToolCallDelta::index)
                        .distinct()
                        .sorted()
                        .toList());
        final var first = call(events, 1);
        final var second = call(events, 3);
        assertEquals("call_first", first.id());
        assertEquals("call_second", second.id());
        assertEquals("read_first", first.function().name());
        assertEquals("read_second", second.function().name());
        assertEquals(
                "{\"path\":\"first.json\",\"note\":\"" + SECRET + "\"}",
                first.function().arguments());
        assertEquals("{\"path\":\"second.json\"}", second.function().arguments());
        assertEquals("stop", onlyEnd(events).finishReason());
        assertTrue(toolDeltas(events).stream().noneMatch(delta -> delta.id().startsWith("fc_")));
    }

    // Synthetic public-wire shapes only; no captured payload, provider logs, or real credentials.
    private String parallelCalls(final Framing framing) {
        final var first = "{\"path\":\"first.json\",\"note\":\"" + SECRET + "\"}";
        final var second = "{\"path\":\"second.json\"}";
        return lifecycle(framing)
                + item(framing, "added", 1, "first", "")
                + item(framing, "added", 3, "second", "")
                + arguments(framing, "delta", 1, "first", "{\"path\":")
                + arguments(framing, "delta", 3, "second", second)
                + arguments(framing, "delta", 1, "first", "\"first.json\",\"note\":\"" + SECRET + "\"}")
                + arguments(framing, "done", 3, "second", second)
                + item(framing, "done", 3, "second", second)
                + arguments(framing, "done", 1, "first", first)
                + item(framing, "done", 1, "first", first)
                + terminal(framing, "response.completed");
    }

    private String item(
            final Framing framing, final String suffix, final int index, final String key, final String arguments) {
        return event(
                framing,
                "response.output_item." + suffix,
                Map.of(
                        "output_index",
                        index,
                        "item",
                        Map.of(
                                "type",
                                "function_call",
                                "id",
                                "fc_" + key,
                                "call_id",
                                "call_" + key,
                                "name",
                                "read_" + key,
                                "arguments",
                                arguments)));
    }

    private String arguments(
            final Framing framing, final String suffix, final int index, final String key, final String value) {
        return event(
                framing,
                "response.function_call_arguments." + suffix,
                Map.of(
                        "output_index",
                        index,
                        "item_id",
                        "fc_" + key,
                        "delta".equals(suffix) ? "delta" : "arguments",
                        value));
    }

    private String textResponse(final Framing framing, final String text) {
        return lifecycle(framing)
                + event(
                        framing,
                        "response.output_item.added",
                        Map.of(
                                "output_index",
                                0,
                                "item",
                                Map.of(
                                        "id",
                                        "msg_synthetic",
                                        "type",
                                        "message",
                                        "role",
                                        "assistant",
                                        "content",
                                        List.of())))
                + event(
                        framing,
                        "response.output_text.delta",
                        Map.of("item_id", "msg_synthetic", "output_index", 0, "content_index", 0, "delta", text))
                + event(
                        framing,
                        "response.output_item.done",
                        Map.of(
                                "output_index",
                                0,
                                "item",
                                Map.of(
                                        "id",
                                        "msg_synthetic",
                                        "type",
                                        "message",
                                        "role",
                                        "assistant",
                                        "content",
                                        List.of(Map.of("type", "output_text", "text", text)))))
                + terminal(framing, "response.completed");
    }

    private String lifecycle(final Framing framing) {
        return event(
                        framing,
                        "response.created",
                        Map.of(
                                "response",
                                Map.of(
                                        "id",
                                        "resp_synthetic",
                                        "model",
                                        "m",
                                        "status",
                                        "in_progress",
                                        "output",
                                        List.of())))
                + event(
                        framing,
                        "response.in_progress",
                        Map.of("response", Map.of("id", "resp_synthetic", "model", "m", "status", "in_progress")));
    }

    private String terminal(final Framing framing, final String type) {
        final var response = new LinkedHashMap<String, Object>();
        response.put("id", "resp_synthetic");
        response.put("model", "m");
        response.put("status", "response.incomplete".equals(type) ? "incomplete" : "completed");
        response.put("output", List.of());
        response.put("usage", Map.of("input_tokens", 7, "output_tokens", 3, "total_tokens", 10));
        if ("response.incomplete".equals(type)) {
            response.put("incomplete_details", Map.of("reason", "max_output_tokens"));
        }
        return event(framing, type, Map.of("response", response));
    }

    private String event(final Framing framing, final String type, final Map<String, Object> values) {
        final var body = new LinkedHashMap<>(values);
        if (framing != Framing.NAMED_ONLY) {
            body.put("type", type);
        }
        final var header =
                switch (framing) {
                    case NAMED_ONLY, NAMED_TYPED -> "event: " + type + "\n";
                    case MESSAGE -> "event: message\n";
                    case DATA_ONLY -> "";
                };
        return header + data(body);
    }

    private String chunk(final Map<String, Object> delta, final String finishReason) {
        final var choice = new LinkedHashMap<String, Object>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);
        return data(Map.of(
                "id",
                "completion_synthetic",
                "object",
                "chat.completion.chunk",
                "model",
                "m",
                "choices",
                List.of(choice)));
    }

    private String data(final Map<String, Object> body) {
        return "data: " + mapper.toString(body) + "\n\n";
    }

    private enum Framing {
        NAMED_ONLY,
        NAMED_TYPED,
        DATA_ONLY,
        MESSAGE
    }

    /** Keeps actual onError/onComplete distinct from provider End events, including cancellation. */
    private static final class Probe implements Flow.Subscriber<LlmStreamEvent> {
        private final List<LlmStreamEvent> events = new CopyOnWriteArrayList<>();
        private final CompletableFuture<List<LlmStreamEvent>> done = new CompletableFuture<>();
        private final CountDownLatch substantive = new CountDownLatch(1);
        private final AtomicInteger terminalCallbacks = new AtomicInteger();
        private final boolean cancelOnText;
        private Flow.Subscription subscription;

        private Probe(final boolean cancelOnText) {
            this.cancelOnText = cancelOnText;
        }

        @Override
        public void onSubscribe(final Flow.Subscription value) {
            subscription = value;
            value.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final LlmStreamEvent item) {
            events.add(item);
            if (item instanceof LlmStreamEvent.ToolCallDelta delta
                    && delta.arguments() != null
                    && !delta.arguments().isEmpty()) {
                substantive.countDown();
            }
            if (cancelOnText && item instanceof LlmStreamEvent.TextDelta) {
                subscription.cancel();
                done.complete(new ArrayList<>(events));
            }
        }

        @Override
        public void onError(final Throwable failure) {
            terminalCallbacks.incrementAndGet();
            done.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            terminalCallbacks.incrementAndGet();
            done.complete(new ArrayList<>(events));
        }
    }
}
