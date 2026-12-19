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
package io.yupiik.llm.client.google;

import static io.yupiik.llm.client.google.GoogleInteractionDialect.STEPS_KEY;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.llm.client.model.LlmMessage;
import io.yupiik.llm.client.model.LlmModel;
import io.yupiik.llm.client.model.LlmRequest;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.LlmTool;
import io.yupiik.llm.client.spi.ProviderSpec;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GoogleInteractionDialectTest {
    private static final String ENDPOINT = "https://google.invalid/v1/interactions";

    private final JsonMapperImpl mapper = new JsonMapperImpl(List.of(), key -> Optional.empty());
    private final FakeHttpClient client = new FakeHttpClient();
    private final GoogleInteractionDialect dialect = new GoogleInteractionDialect(
            mapper, client, new ProviderSpec(ENDPOINT, "google-key", null, Map.of("service_tier", "standard"), null));

    @AfterEach
    void close() {
        try (mapper;
                client) {
            // Fixtures own both resources.
        }
    }

    @Test
    void bufferedToolRoundTripReplaysProviderStepsWithoutDuplicatingTextOrCalls() {
        final var response = """
                {"id":"interaction-1","model":"gemini-test","created":"2026-01-02T03:04:05Z",
                 "status":"requires_action","steps":[
                   {"type":"thought","signature":"opaque","future_field":{"keep":true}},
                   {"type":"model_output","content":[{"type":"text","text":"Checking"}]},
                   {"type":"function_call","id":"call-1","name":"lookup","arguments":{"key":"A"}}
                 ], "usage":{"total_input_tokens":30,"total_output_tokens":4,"total_tokens":39,
                              "total_cached_tokens":10,"total_thought_tokens":5}}
                """;
        client.enqueue("application/json", response);
        final var user = LlmMessage.user("Look up A");
        final var schema = Map.of("type", "object", "properties", Map.of("key", Map.of("type", "string")));
        final var request = new LlmRequest(
                "models/gemini-test",
                List.of(LlmMessage.system("Be concise"), user),
                0.1,
                0.8,
                100,
                List.of("done"),
                List.of(LlmTool.of("lookup", "Looks up a key", schema)),
                "required",
                null,
                "low",
                false,
                true,
                Map.of("store", true, "previous_interaction_id", "unused", "generation_config", Map.of("seed", 3)));
        final var completion = dialect.chat(request).toCompletableFuture().join();
        final var sent = client.requests.getFirst();
        final var wire = parse(sent.body());
        assertEquals(ENDPOINT, sent.request().uri().toString());
        assertEquals("POST", sent.request().method());
        assertGoogleKey(sent.request());
        assertEquals("gemini-test", wire.get("model"));
        assertEquals("Be concise", wire.get("system_instruction"));
        assertEquals(false, wire.get("store"));
        assertEquals(false, wire.get("stream"));
        assertFalse(wire.containsKey("previous_interaction_id"));
        assertEquals("standard", wire.get("service_tier"));
        assertEquals(parse("""
                {"temperature":0.1,"top_p":0.8,"max_output_tokens":100,"stop_sequences":["done"],
                 "tool_choice":"any","thinking_level":"low","thinking_summaries":"auto","seed":3}
                """), wire.get("generation_config"));
        assertEquals(
                List.of(Map.of(
                        "type", "function", "name", "lookup", "description", "Looks up a key", "parameters", schema)),
                wire.get("tools"));
        assertEquals(List.of(Map.of("type", "user_input", "content", List.of(text("Look up A")))), wire.get("input"));
        assertEquals("interaction-1", completion.id());
        assertEquals("Checking", completion.text());
        assertEquals("tool_calls", completion.first().finishReason());
        assertEquals(30, completion.usage().contextInput());
        assertEquals(10, completion.usage().cacheRead());
        assertEquals(5, completion.usage().reasoning());
        final var assistant = completion.first().message();
        final var call = assistant.toolCalls().getFirst();
        assertEquals("call-1", call.id());
        assertEquals(Map.of("key", "A"), parse(call.function().arguments()));
        assertEquals(parse(response).get("steps"), assistant.extensions().get(STEPS_KEY));

        client.enqueue("application/json", """
                {"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"Found it"}]}]}
                """);
        final var toolResult = new LlmMessage("tool", "missing", null, null, call.id(), Map.of("is_error", true));
        final var next = dialect.chat(LlmRequest.of("gemini-test", List.of(user, assistant, toolResult)))
                .toCompletableFuture()
                .join();
        final var secondWire = parse(client.requests.getLast().body());
        final var expected = new ArrayList<Object>((List<?>) wire.get("input"));
        expected.addAll((List<?>) assistant.extensions().get(STEPS_KEY));
        expected.add(Map.of(
                "type",
                "function_result",
                "call_id",
                call.id(),
                "name",
                "lookup",
                "is_error",
                true,
                "result",
                "missing"));
        assertEquals(expected, secondWire.get("input"));
        assertEquals("Found it", next.text());
        assertEquals("stop", next.first().finishReason());
    }

    @Test
    void streamingReconstructsSignaturesTextAndBothArgumentFormsBeforeEnd() {
        client.enqueue("text/event-stream", """
                event: interaction.created
                data: {"interaction":{"id":"i","model":"gemini-test"}}

                data: {"event_type":"step.start","index":0,"step":{"type":"thought"}}

                data: {"event_type":"step.delta","index":0,"delta":{"type":"thought_summary","content":{"type":"text","text":"Summary"}}}

                data: {"event_type":"step.delta","index":0,"delta":{"type":"thought_signature","signature":"opaque"}}

                data: {"event_type":"step.stop","index":0}

                data: {"event_type":"step.start","index":1,"step":{"type":"model_output"}}

                data: {"event_type":"step.delta","index":1,"delta":{"type":"text","text":"Got "}}

                data: {"event_type":"step.delta","index":1,"delta":{"type":"text","text":"it"}}

                data: {"event_type":"step.stop","index":1}

                data: {"event_type":"step.start","index":2,"step":{"type":"function_call","id":"c1","name":"lookup","arguments":{}}}

                data: {"event_type":"step.start","index":3,"step":{"type":"function_call","id":"c2","name":"ping","arguments":{}}}

                data: {"event_type":"step.delta","index":2,"delta":{"type":"arguments_delta","arguments":"{\\"key\\":"}}

                data: {"event_type":"step.stop","index":3}

                data: {"event_type":"step.delta","index":2,"delta":{"type":"arguments_delta","arguments":"\\"A\\"}"}}

                data: {"event_type":"step.stop","index":2}

                data: {"event_type":"interaction.completed","interaction":{"status":"requires_action","usage":{"total_tokens":42}}}

                event: done
                data: [DONE]

                """);
        final var events = collect();
        assertEquals(true, parse(client.requests.getFirst().body()).get("stream"));
        assertGoogleKey(client.requests.getFirst().request());
        assertEquals(new LlmStreamEvent.Start("i", "gemini-test", null), events.getFirst());
        assertEquals(
                List.of(
                        new LlmStreamEvent.ReasoningDelta("Summary"),
                        new LlmStreamEvent.TextDelta("Got "),
                        new LlmStreamEvent.TextDelta("it")),
                events.subList(1, 4));
        assertEquals(
                List.of(
                        new LlmStreamEvent.ToolCallDelta(2, "c1", "lookup", null),
                        new LlmStreamEvent.ToolCallDelta(3, "c2", "ping", null),
                        new LlmStreamEvent.ToolCallDelta(2, "c1", "lookup", "{\"key\":"),
                        new LlmStreamEvent.ToolCallDelta(3, "c2", "ping", "{}"),
                        new LlmStreamEvent.ToolCallDelta(2, "c1", "lookup", "\"A\"}")),
                events.subList(4, 9));
        final var replay = assertInstanceOf(LlmStreamEvent.Replay.class, events.get(9));
        assertEquals(STEPS_KEY, replay.key());
        final var expected = List.of(
                Map.of("type", "thought", "signature", "opaque", "summary", List.of(text("Summary"))),
                Map.of("type", "model_output", "content", List.of(text("Got it"))),
                Map.of("type", "function_call", "id", "c1", "name", "lookup", "arguments", Map.of("key", "A")),
                Map.of("type", "function_call", "id", "c2", "name", "ping", "arguments", Map.of()));
        assertEquals(expected, replay.value());
        final var end = assertInstanceOf(LlmStreamEvent.End.class, events.getLast());
        assertEquals(11, events.size());
        assertEquals("tool_calls", end.finishReason());
        assertEquals(42, end.usage().total());

        final var assistant =
                new LlmMessage("assistant", "Got it", null, null, null, Map.of(replay.key(), replay.value()));
        final var followUp = LlmRequest.of(
                "gemini-test", List.of(assistant, LlmMessage.tool("c1", "found"), LlmMessage.tool("c2", "pong")));
        final var input = assertInstanceOf(
                List.class,
                mapper.fromBytes(Map.class, dialect.requestPayload(followUp)).get("input"));
        assertEquals(expected, input.subList(0, 4));
        assertEquals(
                Map.of("type", "function_result", "call_id", "c1", "name", "lookup", "result", "found"), input.get(4));
        assertEquals(
                Map.of("type", "function_result", "call_id", "c2", "name", "ping", "result", "pong"), input.get(5));
    }

    @Test
    void truncatedStreamDoesNotEmitReplay() {
        client.enqueue("text/event-stream", """
                data: {"event_type":"step.start","index":0,"step":{"type":"thought","signature":"opaque"}}

                data: {"event_type":"step.stop","index":0}

                """);
        final var events = collect();
        assertEquals(1, events.size());
        final var end = assertInstanceOf(LlmStreamEvent.End.class, events.getFirst());
        assertEquals("error", end.finishReason());
        assertTrue(end.errorMessage().contains("before completion"));
    }

    @Test
    void modelsUseNativeEndpointCredentialsAndEncodedPageTokens() {
        client.enqueue("application/json", """
                {"models":[{"name":"models/gemini-one","displayName":"One","inputTokenLimit":8192}],"nextPageToken":"a+/="}
                """);
        client.enqueue("application/json", """
                {"models":[{"name":"models/gemini-two"}]}
                """);
        final var models = dialect.models().toCompletableFuture().join().data();
        assertEquals(
                List.of("gemini-one", "gemini-two"),
                models.stream().map(LlmModel::id).toList());
        assertEquals("One", models.getFirst().others().get("displayName"));
        assertEquals(
                List.of("https://google.invalid/v1/models", "https://google.invalid/v1/models?pageToken=a%2B%2F%3D"),
                client.requests.stream()
                        .map(seen -> seen.request().uri().toString())
                        .toList());
        client.requests.forEach(seen -> {
            assertGoogleKey(seen.request());
            assertEquals("GET", seen.request().method());
        });
    }

    private Map<?, ?> parse(final String json) {
        return mapper.fromString(Map.class, json);
    }

    private static Map<String, String> text(final String value) {
        return Map.of("type", "text", "text", value);
    }

    private static void assertGoogleKey(final HttpRequest request) {
        assertEquals(List.of("google-key"), request.headers().allValues("x-goog-api-key"));
        assertTrue(request.headers().allValues("authorization").isEmpty());
    }

    private List<LlmStreamEvent> collect() {
        final var events = new ArrayList<LlmStreamEvent>();
        final var result = new CompletableFuture<List<LlmStreamEvent>>();
        dialect.stream(LlmRequest.of("gemini-test", List.of(LlmMessage.user("Look up A"))), () -> false)
                .toCompletableFuture()
                .join()
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(final Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(final LlmStreamEvent event) {
                        events.add(event);
                    }

                    @Override
                    public void onError(final Throwable failure) {
                        result.completeExceptionally(failure);
                    }

                    @Override
                    public void onComplete() {
                        result.complete(events);
                    }
                });
        return result.join();
    }

    private static final class FakeHttpClient extends ExtendedHttpClient {
        private final ArrayDeque<Reply> replies = new ArrayDeque<>();
        private final List<Sent> requests = new ArrayList<>();

        private FakeHttpClient() {
            super(new ExtendedHttpClientConfiguration());
        }

        private void enqueue(final String contentType, final String body) {
            replies.add(new Reply(contentType, body));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            final var sent = new ByteArrayOutputStream();
            request.bodyPublisher()
                    .ifPresent(publisher -> publisher.subscribe(new Flow.Subscriber<>() {
                        @Override
                        public void onSubscribe(final Flow.Subscription subscription) {
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(final ByteBuffer buffer) {
                            final var bytes = new byte[buffer.remaining()];
                            buffer.get(bytes);
                            sent.writeBytes(bytes);
                        }

                        @Override
                        public void onError(final Throwable failure) {
                            throw new AssertionError(failure);
                        }

                        @Override
                        public void onComplete() {
                            // Body is now captured in sent.
                        }
                    }));
            requests.add(new Sent(request, sent.toString(UTF_8)));
            final var reply = replies.remove();
            final var headers = HttpHeaders.of(Map.of("content-type", List.of(reply.contentType())), (k, v) -> true);
            final var brokenIntoChunks = reply.body().getBytes(UTF_8);
            final var chunks = List.of(
                    ByteBuffer.wrap(brokenIntoChunks, 0, brokenIntoChunks.length / 2),
                    ByteBuffer.wrap(
                            brokenIntoChunks,
                            brokenIntoChunks.length / 2,
                            brokenIntoChunks.length - brokenIntoChunks.length / 2));
            final var body = handler.apply(new ReplyInfo(200, headers, Version.HTTP_1_1));
            body.onSubscribe(new Flow.Subscription() {
                private boolean complete;

                @Override
                public void request(final long count) {
                    if (!complete) {
                        complete = true;
                        body.onNext(chunks);
                        body.onComplete();
                    }
                }

                @Override
                public void cancel() {
                    complete = true;
                }
            });
            return body.getBody()
                    .<HttpResponse<T>>thenApply(value -> new Response<>(request, headers, value))
                    .toCompletableFuture();
        }
    }

    private record Reply(String contentType, String body) {}

    private record Sent(HttpRequest request, String body) {}

    private record ReplyInfo(int statusCode, HttpHeaders headers, HttpClient.Version version)
            implements HttpResponse.ResponseInfo {}

    private record Response<T>(HttpRequest request, HttpHeaders headers, T body) implements HttpResponse<T> {
        @Override
        public int statusCode() {
            return 200;
        }

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
