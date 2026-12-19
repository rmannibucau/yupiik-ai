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

import static io.yupiik.llm.client.google.GoogleCompletionsDialect.isGoogleOpenAIUrl;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.llm.client.LlmHttpFailureException;
import io.yupiik.llm.client.model.LlmMessage;
import io.yupiik.llm.client.model.LlmRequest;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.spi.ProviderSpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(5)
class GoogleCompletionsDialectTest {
    private static final String URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final String REJECTION = """
            {"error":{"code":400,"status":"INVALID_ARGUMENT",\
            "message":"Invalid JSON payload received. Unknown name \\"store\\": Cannot find field."}}
            """.strip();
    private static final String CHAT = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}
            """;
    private static final String SSE = """
            data: {"choices":[{"index":0,"delta":{"content":"hello"},"finish_reason":"stop"}]}

            data: [DONE]

            """;
    private static final LlmRequest REQUEST = LlmRequest.of("gemini", List.of(LlmMessage.user("hi")));

    private static RuntimeContainer container;
    private static Instance<JsonMapper> mapper;

    @BeforeAll
    static void start() {
        container = ConfiguringContainer.of().start();
        mapper = container.lookup(JsonMapper.class);
        // Initialize the JDK HTTP body handlers and SSE decoder once for the in-memory fixture.
        try (final var client = new ScriptedClient()) {
            client.add(200, "text/event-stream", SSE);
            events(dialect(client).stream(REQUEST, null));
        }
    }

    @AfterAll
    static void stop() {
        try {
            if (mapper != null) {
                mapper.close();
            }
        } finally {
            if (container != null) {
                container.close();
            }
        }
    }

    @Test
    void bufferedRetryRemovesTypedAndExtraStoreAndSharesCacheWithStreaming() {
        try (final var client = new ScriptedClient()) {
            client.add(400, "application/json", REJECTION);
            client.add(200, "application/json", CHAT);
            client.add(200, "text/event-stream", SSE);
            final var dialect = dialect(client);
            final var request = REQUEST.with(Map.of("store", false, "seed", 3));

            assertEquals(
                    "hello", dialect.chat(request).toCompletableFuture().join().text());
            assertEquals(
                    List.of(new LlmStreamEvent.TextDelta("hello"), new LlmStreamEvent.End("stop", null)),
                    events(dialect.stream(request, null)));
            assertEquals(3, client.bodies.size());
            assertEquals(Boolean.FALSE, client.bodies.getFirst().get("store"));
            assertFalse(client.bodies.get(1).containsKey("store"));
            assertFalse(client.bodies.get(2).containsKey("store"));
            final var firstWithoutStore = new LinkedHashMap<>(client.bodies.getFirst());
            firstWithoutStore.remove("store");
            assertEquals(firstWithoutStore, client.bodies.get(1));
            assertEquals(Boolean.FALSE, request.store());
            assertEquals(Boolean.FALSE, request.extensions().get("store"));
        }
    }

    @Test
    void streamingRetryRecognizesArrayEnvelopeAndCacheIsPerInstance() {
        try (final var client = new ScriptedClient()) {
            client.add(400, "application/json", "[" + REJECTION + "]");
            client.add(200, "text/event-stream", SSE);
            client.add(200, "application/json", CHAT);
            client.add(200, "application/json", CHAT);
            final var dialect = dialect(client);

            assertEquals(
                    new LlmStreamEvent.TextDelta("hello"),
                    events(dialect.stream(REQUEST, null)).getFirst());
            assertEquals(
                    "hello", dialect.chat(REQUEST).toCompletableFuture().join().text());
            assertEquals(
                    "hello",
                    dialect(client).chat(REQUEST).toCompletableFuture().join().text());
            assertEquals(4, client.bodies.size());
            assertEquals(Boolean.FALSE, client.bodies.getFirst().get("store"));
            assertFalse(client.bodies.get(1).containsKey("store"));
            assertFalse(client.bodies.get(2).containsKey("store"));
            assertEquals(Boolean.FALSE, client.bodies.get(3).get("store"));
        }
    }

    @Test
    void unrelatedFailuresDoNotRetryOrCache() {
        try (final var client = new ScriptedClient()) {
            final var wrongField = REJECTION.replace("store", "store_config");
            final var wrongReason = REJECTION.replace("Cannot find field.", "Expected a boolean.");
            client.add(400, "application/json", wrongField);
            client.add(400, "application/json", wrongReason);
            client.add(422, "application/json", REJECTION);
            client.add(200, "application/json", CHAT);
            final var dialect = dialect(client);

            assertFailure(dialect.chat(REQUEST), 400, wrongField);
            assertFailure(dialect.stream(REQUEST, null), 400, wrongReason);
            assertFailure(dialect.stream(REQUEST, null), 422, REJECTION);
            assertEquals(
                    "hello", dialect.chat(REQUEST).toCompletableFuture().join().text());
            assertEquals(4, client.bodies.size());
            assertTrue(client.bodies.stream().allMatch(body -> body.containsKey("store")));
        }
    }

    @Test
    void storeInExtrasAloneIsRetriedOnlyOnce() {
        try (final var client = new ScriptedClient()) {
            client.add(400, "application/json", REJECTION);
            client.add(400, "application/json", REJECTION);
            final var request = new LlmRequest(
                    "gemini",
                    REQUEST.messages(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Map.of("store", false));

            assertFailure(dialect(client).chat(request), 400, REJECTION);
            assertEquals(2, client.bodies.size());
            assertEquals(Boolean.FALSE, client.bodies.getFirst().get("store"));
            assertFalse(client.bodies.get(1).containsKey("store"));
        }
    }

    @Test
    void cancellationProbeSkipsRetryButKeepsClassifiedErrorAndLearnsCapability() {
        try (final var client = new ScriptedClient()) {
            final var rejected = client.defer();
            client.add(200, "application/json", CHAT);
            final var cancelled = new AtomicBoolean();
            final var dialect = dialect(client);
            final var pending = dialect.stream(REQUEST, cancelled::get);
            cancelled.set(true);
            rejected.complete(new WireResponse(400, "application/json", REJECTION));

            assertFailure(pending, 400, REJECTION);
            assertEquals(1, client.bodies.size());
            assertEquals(
                    "hello", dialect.chat(REQUEST).toCompletableFuture().join().text());
            assertFalse(client.bodies.get(1).containsKey("store"));
        }
    }

    @Test
    void cancellingReturnedFutureSkipsRetry() {
        try (final var client = new ScriptedClient()) {
            final var rejected = client.defer();
            final var pending = dialect(client).chat(REQUEST).toCompletableFuture();
            assertTrue(pending.cancel(false));
            rejected.complete(new WireResponse(400, "application/json", REJECTION));
            assertEquals(1, client.bodies.size());
        }
    }

    @Test
    void recognizesOnlyTheGeminiOpenAIEndpoint() {
        assertTrue(isGoogleOpenAIUrl(URL));
        assertTrue(isGoogleOpenAIUrl("https://generativelanguage.googleapis.com/v1/openai/"));
        assertFalse(isGoogleOpenAIUrl("https://generativelanguage.googleapis.com/v1beta/models"));
        assertFalse(isGoogleOpenAIUrl("https://generativelanguage.googleapis.com.example/v1beta/openai"));
        assertFalse(isGoogleOpenAIUrl("https://example.test/?url=" + URL));
        assertFalse(isGoogleOpenAIUrl("not a URL"));
    }

    private static GoogleCompletionsDialect dialect(final ScriptedClient client) {
        return new GoogleCompletionsDialect(mapper.instance(), client, ProviderSpec.of(URL, "test-key"));
    }

    private static void assertFailure(final CompletionStage<?> stage, final int status, final String body) {
        final var error = assertInstanceOf(
                LlmHttpFailureException.class,
                assertThrows(
                                CompletionException.class,
                                () -> stage.toCompletableFuture().join())
                        .getCause());
        assertEquals(status, error.status());
        assertEquals(body, error.body());
        assertEquals("7", error.retryAfterHeader());
    }

    private static List<LlmStreamEvent> events(final CompletionStage<Flow.Publisher<LlmStreamEvent>> stage) {
        final var result = new CompletableFuture<List<LlmStreamEvent>>();
        stage.toCompletableFuture().join().subscribe(new Flow.Subscriber<>() {
            private final List<LlmStreamEvent> events = new ArrayList<>();

            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final LlmStreamEvent item) {
                events.add(item);
            }

            @Override
            public void onError(final Throwable throwable) {
                result.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                result.complete(events);
            }
        });
        return result.orTimeout(2, TimeUnit.SECONDS).join();
    }

    private static final class ScriptedClient extends ExtendedHttpClient {
        private final ArrayDeque<CompletableFuture<WireResponse>> responses = new ArrayDeque<>();
        private final List<Map<?, ?>> bodies = new ArrayList<>();

        private ScriptedClient() {
            super(new ExtendedHttpClientConfiguration());
        }

        private CompletableFuture<WireResponse> defer() {
            final var response = new CompletableFuture<WireResponse>();
            responses.add(response);
            return response;
        }

        private void add(final int status, final String contentType, final String body) {
            defer().complete(new WireResponse(status, contentType, body));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                private final HttpResponse.BodySubscriber<byte[]> collector =
                        HttpResponse.BodySubscribers.ofByteArray();

                @Override
                public void onSubscribe(final Flow.Subscription subscription) {
                    collector.onSubscribe(subscription);
                }

                @Override
                public void onNext(final ByteBuffer buffer) {
                    collector.onNext(List.of(buffer));
                }

                @Override
                public void onError(final Throwable throwable) {
                    collector.onError(throwable);
                }

                @Override
                public void onComplete() {
                    collector.onComplete();
                    bodies.add(mapper.instance()
                            .fromBytes(
                                    Map.class,
                                    collector.getBody().toCompletableFuture().join()));
                }
            });

            return responses.remove().thenCompose(wire -> {
                final var subscriber = handler.apply(wire);
                subscriber.onSubscribe(new Flow.Subscription() {
                    private boolean done;

                    @Override
                    public void request(final long count) {
                        if (!done) {
                            done = true;
                            subscriber.onNext(
                                    List.of(ByteBuffer.wrap(wire.body().getBytes(UTF_8))));
                            subscriber.onComplete();
                        }
                    }

                    @Override
                    public void cancel() {
                        done = true;
                    }
                });
                return subscriber.getBody().thenApply(body -> new Response<>(request, wire, body));
            });
        }
    }

    private record WireResponse(int statusCode, String contentType, String body) implements HttpResponse.ResponseInfo {
        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(
                    Map.of("content-type", List.of(contentType), "retry-after", List.of("7")), (name, value) -> true);
        }

        @Override
        public HttpClient.Version version() {
            return HTTP_1_1;
        }
    }

    private record Response<T>(HttpRequest request, WireResponse wire, T body) implements HttpResponse<T> {
        @Override
        public int statusCode() {
            return wire.statusCode();
        }

        @Override
        public HttpHeaders headers() {
            return wire.headers();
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
            return wire.version();
        }
    }
}
