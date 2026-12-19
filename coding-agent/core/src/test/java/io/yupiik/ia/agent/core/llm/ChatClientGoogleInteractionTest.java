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

import static io.yupiik.llm.client.google.GoogleInteractionDialect.STEPS_KEY;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.yupiik.fusion.framework.handlebars.helper.HelperContext;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.ContextWindowCache;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
@FusionSupport(modules = ChatClientGoogleInteractionTest.Config.class)
class ChatClientGoogleInteractionTest {
    private static final String GOOGLE = "https://google.test/v1";
    private static final String OTHER_GOOGLE = "https://other-google.test/v1";
    private static final String MODEL = "gemini-test";
    private static final String COMPLETED = """
            {"id":"interaction-2","model":"gemini-test","status":"completed",
             "steps":[{"type":"model_output","content":[{"type":"text","text":"done"}]}]}
            """;

    @TempDir
    static Path storageHome;

    private static HttpClient metadataClient;

    @BeforeAll
    static void initializeTransportDelegate() {
        // ExtendedHttpClient needs a delegate for client metadata; the script handles all sends.
        metadataClient = HttpClient.newHttpClient();
    }

    @AfterAll
    static void closeTransportDelegate() {
        metadataClient.close();
    }

    @Test
    void authenticatesChatAndCatalogAndSendsNativeOptions(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        try (final var transport = new ScriptedTransport("""
                        {"models":[{"name":"models/gemini-test","displayName":"Test Gemini"}]}
                        """, COMPLETED);
                final var client = client(configuration, mapper, transport)) {
            final var catalog = client.models(ChatSettings.EMPTY.withProviderId("google"));
            assertEquals(List.of(MODEL), catalog.ids());
            assertEquals("Test Gemini", catalog.data().getFirst().others().get("displayName"));
            final var catalogRequest = transport.take("GET", GOOGLE + "/models");
            assertGoogleHeaders(catalogRequest);

            assertEquals(
                    "done",
                    client.chat(new ChatCompletionRequest(
                                    "$google/" + MODEL,
                                    List.of(Message.user("hello")),
                                    0.25,
                                    null,
                                    false,
                                    null,
                                    null,
                                    64,
                                    null,
                                    null))
                            .message()
                            .content());
            final var chatRequest = transport.take("POST", GOOGLE + "/interactions");
            assertGoogleHeaders(chatRequest);
            final var body = payload(mapper, chatRequest);
            assertEquals(MODEL, body.get("model"));
            assertEquals(Boolean.FALSE, body.get("store"));
            final var generation = (Map<?, ?>) body.get("generation_config");
            assertEquals("auto", generation.get("thinking_summaries"));
            assertEquals(0.25, ((Number) generation.get("temperature")).doubleValue());
            assertEquals(64, ((Number) generation.get("max_output_tokens")).intValue());
        }
    }

    @Test
    void replaysNativeToolStepsOnlyToTheirOriginalProvider(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        final var nativeSteps = """
                [{"type":"thought","signature":"opaque-google-signature"},
                 {"type":"function_call","id":"call-1","name":"lookup","arguments":{"city":"Paris"}}]
                """;
        try (final var transport = new ScriptedTransport("""
                        {"id":"interaction-1","model":"gemini-test","status":"requires_action","steps":%s}
                        """.formatted(nativeSteps), COMPLETED, COMPLETED);
                final var client = client(configuration, mapper, transport)) {
            final var user = Message.user("Look up Paris");
            final var assistant = client.chat(request("google", List.of(user))).message();
            transport.take("POST", GOOGLE + "/interactions");
            final var steps = (List<?>) mapper.fromString(Object.class, nativeSteps);
            assertEquals(steps, assistant.others().get(STEPS_KEY));
            final var call = assistant.toolCalls().getFirst();
            assertEquals("call-1", call.id());
            assertEquals("lookup", call.function().name());
            assertEquals(
                    Map.of("city", "Paris"),
                    mapper.fromString(Map.class, call.function().arguments()));

            // Give the replayed message the same producer identity as a persisted assistant turn.
            final var history = List.of(
                    user, Message.withIdentity(assistant, "google", MODEL, null), Message.tool(call.id(), "sunny"));
            assertEquals(
                    "done", client.chat(request("google", history)).message().content());
            final var replay = payload(mapper, transport.take("POST", GOOGLE + "/interactions"));
            final var input = (List<?>) replay.get("input");
            assertEquals(4, input.size());
            assertEquals(steps, input.subList(1, 3));
            final var result =
                    Map.of("type", "function_result", "call_id", call.id(), "name", "lookup", "result", "sunny");
            assertEquals(result, input.getLast());
            assertFalse(replay.containsKey("previous_interaction_id"));

            // Sharing the Google dialect and model does not authorize replay to another provider.
            assertEquals(
                    "done",
                    client.chat(request("other-google", history)).message().content());
            final var other = payload(mapper, transport.take("POST", OTHER_GOOGLE + "/interactions"));
            final var otherInput = (List<?>) other.get("input");
            assertEquals(3, otherInput.size());
            assertEquals(steps.getLast(), otherInput.get(1)); // reconstructed from the neutral tool call
            assertEquals(result, otherInput.getLast());
            assertFalse(mapper.toString(other).contains("opaque-google-signature"));
        }
    }

    private static ChatCompletionRequest request(final String provider, final List<Message> history) {
        return new ChatCompletionRequest(
                "$" + provider + "/" + MODEL, history, null, null, false, null, null, null, null, null);
    }

    @Test
    void sizesForegroundAndRoutedBackgroundFromGoogleCatalog(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        try (final var transport = new ScriptedTransport("""
                        {"models":[{"name":"models/gemini-sizing","inputTokenLimit":1048576,"outputTokenLimit":65536}]}
                        """, """
                        {"models":[{"name":"models/gemini-sizing","inputTokenLimit":262144,"outputTokenLimit":8192}]}
                        """);
                final var client = client(configuration, mapper, transport)) {
            final var clock = Clock.systemUTC();
            final var tracker = new UsageTracker(
                    new ProviderManager(configuration, mapper),
                    client,
                    new ContextWindowCache(configuration, mapper, clock),
                    clock);
            tracker.attach(new ChatSettings("google", "models/gemini-sizing", null, null));
            assertEquals(1_048_576, tracker.usableWindow());
            assertEquals(65_536, tracker.declaredOutputTokensTokenCount().value());
            assertEquals(262_144, tracker.usableWindowForModel("$other-google/models/gemini-sizing"));
            transport.take("GET", GOOGLE + "/models");
            transport.take("GET", OTHER_GOOGLE + "/models");
        }
    }

    @Test
    void capsExplicitGoogleOutputButDoesNotRequestTheCatalogLimitByDefault(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        try (final var transport = new ScriptedTransport("""
                        {"models":[{"name":"models/gemini-test","inputTokenLimit":1048576,"outputTokenLimit":65536}]}
                        """, COMPLETED, COMPLETED);
                final var client = client(configuration, mapper, transport)) {
            client.chat(new ChatCompletionRequest(
                    "$google/models/" + MODEL,
                    List.of(Message.user("hello")),
                    null,
                    null,
                    false,
                    null,
                    null,
                    100_000,
                    null,
                    null));
            transport.take("GET", GOOGLE + "/models");
            final var capped = (Map<?, ?>) payload(mapper, transport.take("POST", GOOGLE + "/interactions"))
                    .get("generation_config");
            assertEquals(65_536, ((Number) capped.get("max_output_tokens")).intValue());
            client.chat(request("google", List.of(Message.user("hello"))));
            final var defaultGeneration = (Map<?, ?>) payload(mapper, transport.take("POST", GOOGLE + "/interactions"))
                    .get("generation_config");
            assertFalse(defaultGeneration.containsKey("max_output_tokens"));
        }
    }

    @Test
    void sendsNativeThinkingLevelOnlyWhenAVariantIsSelected(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        try (final var transport = new ScriptedTransport(COMPLETED, COMPLETED);
                final var client = client(configuration, mapper, transport)) {
            final var settings = new ChatSettings("google", "models/gemini-3.5-flash-lite", null, null);
            final var request = new ChatCompletionRequest(
                    null, List.of(Message.user("hello")), null, null, false, null, null, null, null, null);

            client.chat(request.withSettings(settings.withVariant("minimal")));
            final var selected = payload(mapper, transport.take("POST", GOOGLE + "/interactions"));
            assertEquals("gemini-3.5-flash-lite", selected.get("model"));
            assertEquals("minimal", ((Map<?, ?>) selected.get("generation_config")).get("thinking_level"));
            assertFalse(selected.containsKey("reasoning_effort"));

            client.chat(request.withSettings(settings));
            final var defaults = payload(mapper, transport.take("POST", GOOGLE + "/interactions"));
            assertFalse(((Map<?, ?>) defaults.get("generation_config")).containsKey("thinking_level"));
        }
    }

    private static void assertGoogleHeaders(final HttpRequest request) {
        assertEquals(List.of("existing-api-key"), request.headers().allValues("x-goog-api-key"));
        assertEquals(List.of(), request.headers().allValues("authorization"));
        assertEquals(List.of("static-value"), request.headers().allValues("x-static"));
        assertEquals(List.of("rendered-value"), request.headers().allValues("x-dynamic"));
    }

    private static ChatClient client(
            final CodingAgentConfiguration configuration, final JsonMapper mapper, final ScriptedTransport transport) {
        return new ChatClient(
                configuration,
                mapper,
                new ProviderManager(configuration, mapper),
                Clock.systemUTC(),
                transport,
                new ToolCallArgumentsRepairer(mapper),
                null,
                null,
                null,
                null,
                List.of(new CustomDynamicHeaderTemplateHelper() {
                    @Override
                    public String name() {
                        return "testHeader";
                    }

                    @Override
                    public Object apply(final HelperContext context) {
                        return "rendered-" + context.args().getFirst();
                    }
                }),
                null,
                null);
    }

    private static Map<?, ?> payload(final JsonMapper mapper, final HttpRequest request) {
        final var collector = HttpResponse.BodySubscribers.ofByteArray();
        return mapper.fromBytes(
                Map.class,
                readBody(request.bodyPublisher().orElseThrow(), collector)
                        .toCompletableFuture()
                        .join());
    }

    private static <T> CompletionStage<T> readBody(
            final HttpRequest.BodyPublisher publisher, final HttpResponse.BodySubscriber<T> subscriber) {
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                subscriber.onSubscribe(subscription);
            }

            @Override
            public void onNext(final ByteBuffer item) {
                subscriber.onNext(List.of(item));
            }

            @Override
            public void onError(final Throwable error) {
                subscriber.onError(error);
            }

            @Override
            public void onComplete() {
                subscriber.onComplete();
            }
        });
        return subscriber.getBody();
    }

    public static class Config extends ConfigurationTestModule {
        public Config() {
            super(Map.ofEntries(
                    Map.entry("yca.storageHome", storageHome.toString()),
                    Map.entry("yca.llm.retriesMaxAttempts", "1"),
                    Map.entry("yca.provider.providers.length", "2"),
                    Map.entry("yca.provider.providers.0.id", "google"),
                    Map.entry("yca.provider.providers.0.api", "google-interaction"),
                    Map.entry("yca.provider.providers.0.baseUrl", GOOGLE),
                    Map.entry("yca.provider.providers.0.apiKey", "existing-api-key"),
                    Map.entry("yca.provider.providers.0.model", MODEL),
                    Map.entry("yca.provider.providers.0.headers", "x-static: static-value\nx-dynamic: overridden"),
                    Map.entry("yca.provider.providers.0.dynamicHeaders", "x-dynamic: {{testHeader \"value\"}}"),
                    Map.entry(
                            "yca.provider.providers.0.providerSpecificOptions",
                            "{\"generation_config\":{\"thinking_summaries\":\"auto\"}}"),
                    Map.entry("yca.provider.providers.1.id", "other-google"),
                    Map.entry("yca.provider.providers.1.api", "google-interaction"),
                    Map.entry("yca.provider.providers.1.baseUrl", OTHER_GOOGLE),
                    Map.entry("yca.provider.providers.1.model", MODEL)));
        }
    }

    private static final class ScriptedTransport extends ExtendedHttpClient {
        private final ArrayDeque<String> responses;
        private final ArrayDeque<HttpRequest> requests = new ArrayDeque<>();

        private ScriptedTransport(final String... responses) {
            super(new ExtendedHttpClientConfiguration().setDelegate(metadataClient));
            this.responses = new ArrayDeque<>(List.of(responses));
        }

        private HttpRequest take(final String method, final String uri) {
            final var request = requests.remove();
            assertEquals(method, request.method());
            assertEquals(URI.create(uri), request.uri());
            return request;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            requests.add(request);
            final var response = new JsonResponse<>(request, responses.remove());
            return readBody(HttpRequest.BodyPublishers.ofString(response.body(), UTF_8), handler.apply(response))
                    .<HttpResponse<T>>thenApply(value -> new JsonResponse<>(request, value))
                    .toCompletableFuture();
        }
    }

    private record JsonResponse<T>(HttpRequest request, T body) implements HttpResponse<T>, HttpResponse.ResponseInfo {
        @Override
        public int statusCode() {
            return 200;
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of("content-type", List.of("application/json")), (name, value) -> true);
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
