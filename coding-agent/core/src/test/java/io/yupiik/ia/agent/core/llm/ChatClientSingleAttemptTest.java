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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.DialectNotSupportedException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
@FusionSupport(modules = ChatClientSingleAttemptTest.RetryModule.class)
class ChatClientSingleAttemptTest {
    private HttpServer server;
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void serverErrorMakesOneRequestDespiteConfiguredRetries(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        respond(500, "{\"error\":{\"message\":\"temporary failure\"}}");
        assertEquals(3, configuration.llm().retriesMaxAttempts());
        try (final var delegate = HttpClient.newHttpClient();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(delegate));
                final var client = client(mapper, configuration, http, ApiFlavor.COMPLETIONS)) {
            final var failure = assertThrows(IOException.class, () -> client.chat(request(Map.of())));
            assertTrue(failure.getMessage().contains("500"), failure::getMessage);
            assertEquals(
                    List.of("/v1/chat/completions"),
                    paths.stream().filter(p -> !p.endsWith("/models")).toList());
        }
    }

    @Test
    void unsupportedAutoRouteDoesNotFallBackToCompletions(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        respond(404, "not found");
        try (final var delegate = HttpClient.newHttpClient();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(delegate));
                final var client = client(mapper, configuration, http, ApiFlavor.AUTO)) {
            assertThrows(DialectNotSupportedException.class, () -> client.chat(request(Map.of())));
            assertEquals(
                    List.of("/v1/responses"),
                    paths.stream().filter(p -> !p.endsWith("/models")).toList(),
                    "AUTO must not send a fallback request");
        }
    }

    @Test
    void retryMarkerIsStrippedWithoutDroppingProviderExtras(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        respond(200, """
                {"id":"c1","model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}
                """);
        final var request = request(Map.of("seed", 42));
        try (final var delegate = HttpClient.newHttpClient();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(delegate));
                final var client = client(mapper, configuration, http, ApiFlavor.COMPLETIONS)) {
            assertEquals("hello", client.chat(request).message().content());
            assertEquals(
                    List.of("/v1/chat/completions"),
                    paths.stream().filter(p -> !p.endsWith("/models")).toList());
            final var body = bodies.getLast();
            final var payload = mapper.fromString(Map.class, body);
            assertFalse(body.contains("_yca_retry_mode"), body);
            assertFalse(body.contains("SINGLE_ATTEMPT"), body);
            assertEquals(42, ((Number) payload.get("seed")).intValue());
            assertEquals("test-model", payload.get("model"));
            assertEquals(List.of(Map.of("role", "user", "content", "hi")), payload.get("messages"));
            assertEquals(RetryMode.SINGLE_ATTEMPT, request.others().get("_yca_retry_mode"));
        }
    }

    private void respond(final int status, final String response) {
        server.createContext("/", exchange -> {
            try (exchange) {
                paths.add(exchange.getRequestURI().getPath());
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                final var bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }

    private ChatClient client(
            final JsonMapper mapper,
            final CodingAgentConfiguration configuration,
            final ExtendedHttpClient http,
            final ApiFlavor flavor) {
        final var provider = mapper.fromString(
                ProviderConfiguration.class,
                "{\"id\":\"local\",\"model\":\"test-model\",\"api\":\"" + flavor.name()
                        + "\",\"timeoutSeconds\":5,\"baseUrl\":\"http://127.0.0.1:"
                        + server.getAddress().getPort() + "/v1"
                        + (flavor == ApiFlavor.COMPLETIONS ? "/chat/completions" : "/responses") + "\"}");
        final var manager = new ProviderManager(configuration, mapper) {
            @Override
            public ProviderConfiguration defaultProvider() {
                return provider;
            }

            @Override
            public List<ProviderConfiguration> providers() {
                return List.of(provider);
            }
        };
        return new ChatClient(configuration, mapper, manager, Clock.systemUTC(), http);
    }

    private ChatCompletionRequest request(final Map<String, Object> extras) {
        return new ChatCompletionRequest(
                        "test-model", List.of(Message.user("hi")), null, null, false, null, null, null, null, extras)
                .withRetryMode(RetryMode.SINGLE_ATTEMPT);
    }

    public static class RetryModule extends ConfigurationTestModule {
        public RetryModule() {
            super(Map.of(
                    "yca.llm.retriesMaxAttempts", "3",
                    "yca.llm.retriesBaseDelayMs", "1",
                    "yca.llm.rateLimitRequestsPerMinute", "0",
                    "yca.llm.maxConcurrent", "1"));
        }
    }
}
