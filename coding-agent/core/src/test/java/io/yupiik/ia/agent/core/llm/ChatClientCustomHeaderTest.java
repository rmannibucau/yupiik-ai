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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.handlebars.helper.HelperContext;
import io.yupiik.fusion.framework.handlebars.helper.SafeString;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.NativeProviderConfiguration;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import io.yupiik.ia.agent.core.security.VaultService;
import io.yupiik.ia.agent.core.wiring.HttpClientProducer;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.codex.CodexNotAuthenticatedException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that user-registered {@link CustomDynamicHeaderTemplateHelper} beans are injected after
 * the built-in dynamic-header helpers and participate in rendering a provider's
 * {@code dynamicHeaders}. The helper is passed through the full CDI-style constructor, together with
 * the real {@link ExecTemplateHelper}/{@link CodexAuthTemplateHelper}, so the built-ins stay
 * available next to the custom one.
 */
@ExtendWith(TestJsonMapper.class)
class ChatClientCustomHeaderTest {

    private HttpServer server;
    private CodingAgentConfiguration configuration;
    private ChatClient client;
    private ExtendedHttpClient http;
    private String secret = "first<&";
    private HttpClient delegate;
    private final CopyOnWriteArrayList<Map<String, List<String>>> seenHeaders = new CopyOnWriteArrayList<>();

    @TempDir
    static Path tempDir;

    @BeforeEach
    void start(
            final JsonMapper mapper,
            @Fusion final CodingAgentConfiguration configuration,
            @Fusion final HttpServer server)
            throws IOException {
        if (configuration.httpClient().debug()) {
            http = new HttpClientProducer().httpClient(configuration, new NativeProviderConfiguration(null, null));
        } else {
            delegate = HttpClient.newBuilder().build();
            http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(delegate));
        }
        this.server = server;
        this.configuration = configuration;
        server.createContext("/v1/chat/completions", exchange -> {
            seenHeaders.add(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            respond(
                    exchange,
                    200,
                    "{\"id\":\"c1\",\"model\":\"test-model\",\"choices\":[{\"index\":0,"
                            + "\"message\":{\"role\":\"assistant\",\"content\":\"hello\"},"
                            + "\"finish_reason\":\"stop\"}]}",
                    "application/json");
        });
        server.createContext(
                "/v1/models",
                exchange -> respond(
                        exchange, 200, "{\"data\":[{\"id\":\"test-model\",\"owned_by\":\"x\"}]}", "application/json"));
        server.start();
        client = chatClient(mapper);
    }

    @AfterEach
    void stop() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.removeContext("/v1/chat/completions");
            server.removeContext("/v1/models");
            server.stop(0);
        }
        if (http != null) {
            http.close();
        }
        if (delegate != null) {
            delegate.shutdownNow();
            delegate.close();
        }
    }

    @Nested
    @FusionSupport(modules = ClientModule.class)
    class DedicatedClientWiring {
        @Test
        void dedicatedClientRetainsHelpersAndBorrowsTransport() throws Exception {
            final var request = new ChatCompletionRequest(
                    "test-model", List.of(Message.user("hi")), null, null, null, null, null, null, null, null);
            try (final var dedicated = client.forDedicatedClient(http)) {
                assertEquals("hello", dedicated.chat(request).message().content());
            }
            assertFalse(delegate.isTerminated(), "closing a dedicated client must not close its borrowed transport");
            assertEquals("hello", client.chat(request).message().content());
            assertEquals(2, seenHeaders.size());
            for (final var headers : seenHeaders) {
                assertEquals("static-value", headers.get("x-static").get(0));
                assertEquals("hello-arg", headers.get("x-custom").get(0));
                assertEquals(
                        "Bearer custom-auth-arg", headers.get("authorization").get(0));
            }
        }
    }

    @Nested
    @FusionSupport(modules = ClientModule.class)
    class CustomHelpersWithoutBuiltIns {
        @Test
        void customHelpersDoNotRequireAmbientBuiltInHelpers(final JsonMapper mapper) throws Exception {
            try (final var isolated = new ChatClient(
                    configuration,
                    mapper,
                    new ProviderManager(configuration, mapper),
                    Clock.systemUTC(),
                    http,
                    new ToolCallArgumentsRepairer(mapper),
                    null,
                    null,
                    null,
                    null,
                    List.of(new CustomAuthTemplateHelper(), new CustomAuthHeaderOverride()),
                    null,
                    null)) {
                assertEquals(
                        "hello",
                        isolated.chat(new ChatCompletionRequest(
                                        "test-model",
                                        List.of(Message.user("hi")),
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null))
                                .message()
                                .content());
                assertEquals(
                        "static-value", seenHeaders.getFirst().get("x-static").getFirst());
                assertEquals("hello-arg", seenHeaders.getFirst().get("x-custom").getFirst());
            }
        }
    }

    @Nested
    @FusionSupport(modules = ClientModule.class)
    class CustomHeaderHelperIsInjectedAndRendersIntoDynamicHeaders {
        @Test
        void customHeaderHelperIsInjectedAndRendersIntoDynamicHeaders(final JsonMapper mapper) throws Exception {
            final var result = client.chat(new ChatCompletionRequest(
                    "test-model", List.of(Message.user("hi")), null, null, null, null, null, null, null, null));
            assertEquals("hello", result.message().content());
            assertEquals(1, seenHeaders.size(), "exactly one chat request is expected");
            final var headers = seenHeaders.get(0);
            // the static header and the custom dynamic header must both reach the wire
            assertEquals("static-value", headers.get("x-static").get(0));
            assertEquals("hello-arg", headers.get("x-custom").get(0));
            // a dynamic header overrides the default API-key authorization
            assertEquals(1, headers.get("authorization").size());
            assertEquals("Bearer custom-auth-arg", headers.get("authorization").get(0));
        }
    }

    /**
     * A missing Codex session must surface as a {@link CodexNotAuthenticatedException} - not a wrapped
     * {@link IllegalArgumentException} - so the caller (TurnRunner) can trigger the interactive login
     * flow and open the browser. The {@code authorization} dynamic header here resolves through
     * {@code {{codexAgentAssertion "codex"}}}, which throws when no auth file exists in the (empty)
     * storage home.
     */
    @Nested
    @FusionSupport(modules = CodexModule.class)
    class MissingCodexSessionSurfacesAsCodexNotAuthenticated {
        @Test
        void foregroundRetainsBuiltInCodexAuthentication() {
            final var codexClient = client.forForegroundClient(http);
            try (codexClient) {
                final var thrown = assertThrows(
                        CodexNotAuthenticatedException.class,
                        () -> codexClient.chat(new ChatCompletionRequest(
                                "test-model",
                                List.of(Message.user("hi")),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null)));
                assertEquals("codex", thrown.provider());
            }
        }
    }

    private ChatClient chatClient(final JsonMapper mapper) {
        return new ChatClient(
                configuration,
                mapper,
                new ProviderManager(configuration, mapper),
                Clock.systemUTC(),
                http,
                new ToolCallArgumentsRepairer(mapper),
                null,
                null,
                new ExecTemplateHelper(),
                new CodexAuthTemplateHelper(mapper, http, configuration),
                List.of(
                        new CustomAuthTemplateHelper(),
                        new CustomAuthHeaderOverride(),
                        new VaultTemplateHelper(new VaultService(
                                new SensitiveDataVault() {
                                    @Override
                                    public byte[] read(final String key) {
                                        assertEquals("provider-secrets/demo", key);
                                        return secret.getBytes(StandardCharsets.UTF_8);
                                    }

                                    @Override
                                    public void write(final String key, final byte[] value) {
                                        throw new UnsupportedOperationException();
                                    }

                                    @Override
                                    public boolean delete(final String key) {
                                        throw new UnsupportedOperationException();
                                    }
                                },
                                new SecretRegistry(null, List.of(), null, List.of()),
                                key -> Optional.empty()))),
                null,
                null);
    }

    @Nested
    @FusionSupport(modules = VaultCurlModule.class)
    class VaultCurl {
        @Test
        void followsSameOriginRedirectAndMasksVaultHeadersInCurl() throws Exception {
            final var original = "/v1/chat/completions";
            server.removeContext(original);
            server.createContext(original, exchange -> redirect(exchange, "/redirected"));
            server.createContext("/redirected", exchange -> {
                seenHeaders.add(exchange.getRequestHeaders());
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("x-echo", secret);
                respond(
                        exchange,
                        200,
                        "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hello\"},"
                                + "\"finish_reason\":\"stop\"}]}",
                        "application/json");
            });
            final var records = new CopyOnWriteArrayList<String>();
            final var logger = Logger.getLogger("yca.http");
            final var handler = new Handler() {
                @Override
                public void publish(final LogRecord record) {
                    records.add(record.getMessage());
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            };
            logger.addHandler(handler);
            try {
                assertEquals("hello", client.chat(request()).message().content());
            } finally {
                logger.removeHandler(handler);
            }
            assertEquals(
                    "Bearer " + secret,
                    seenHeaders.getFirst().get("authorization").getFirst());
            assertEquals(
                    "prefix " + secret, seenHeaders.getFirst().get("x-vault").getFirst());
            final var logged = String.join("\n", records).toLowerCase(Locale.ROOT);
            Assertions.assertTrue(logged.contains("x-vault: ******"), logged);
            Assertions.assertTrue(logged.contains("authorization: ******"), logged);
            Assertions.assertTrue(logged.contains("x-static: static-value"), logged);
            assertFalse(logged.contains(secret.toLowerCase(Locale.ROOT)));
            assertFalse(logged.contains("x-echo"));
        }
    }

    @Nested
    @FusionSupport(modules = VaultRedirectModule.class)
    class VaultRedirect {
        @Test
        void doesNotContactAnotherOrigin() throws Exception {
            final var other = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            final var hits = new AtomicInteger();
            other.createContext("/", exchange -> {
                hits.incrementAndGet();
                exchange.close();
            });
            other.start();
            try {
                final var original = "/v1/chat/completions";
                server.removeContext(original);
                server.createContext(
                        original,
                        exchange -> redirect(
                                exchange,
                                "http://localhost:" + other.getAddress().getPort() + "/"));
                assertThrows(IOException.class, () -> client.chat(request()));
                assertEquals(0, hits.get());
            } finally {
                other.stop(0);
            }
        }
    }

    private ChatCompletionRequest request() {
        return new ChatCompletionRequest(
                "test-model", List.of(Message.user("hi")), null, null, null, null, null, null, null, null);
    }

    private void redirect(final HttpExchange exchange, final String location) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("location", location);
            exchange.sendResponseHeaders(307, -1);
        }
    }

    @Nested
    @FusionSupport(modules = VaultModule.class)
    class VaultHeaders {
        @Test
        void resolvesBothReferencesAgainOnEachRequest() throws Exception {
            final var request = new ChatCompletionRequest(
                    "test-model", List.of(Message.user("hi")), null, null, null, null, null, null, null, null);
            client.chat(request);
            secret = "second";
            client.chat(request);
            assertEquals(
                    "Bearer first<&", seenHeaders.get(0).get("authorization").getFirst());
            assertEquals("prefix first<&", seenHeaders.get(0).get("x-vault").getFirst());
            assertEquals(
                    "Bearer second", seenHeaders.get(1).get("authorization").getFirst());
            assertEquals("prefix second", seenHeaders.get(1).get("x-vault").getFirst());
            try (final var restricted = client.forPrivateClient(http)) {
                assertThrows(IllegalArgumentException.class, () -> restricted.chat(request));
            }
        }
    }

    private static void respond(
            final HttpExchange exchange, final int status, final String body, final String contentType) {
        try {
            final var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            try (final var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A sample user helper: returns a value derived from its single argument, wrapped in {@link SafeString}. */
    private static final class CustomAuthTemplateHelper implements CustomDynamicHeaderTemplateHelper {
        @Override
        public String name() {
            return "myHeader";
        }

        @Override
        public Object apply(final HelperContext context) {
            final var arg = context.args().isEmpty()
                    ? "none"
                    : String.valueOf(context.args().get(0));
            return new SafeString("hello-" + arg);
        }
    }

    /** A helper overriding the default API-key authorization header. */
    private static final class CustomAuthHeaderOverride implements CustomDynamicHeaderTemplateHelper {
        @Override
        public String name() {
            return "myAuth";
        }

        @Override
        public Object apply(final HelperContext context) {
            final var arg = context.args().isEmpty()
                    ? "none"
                    : String.valueOf(context.args().get(0));
            return new SafeString("custom-auth-" + arg);
        }
    }

    public static class ClientModule extends ConfigurationTestModule {
        private final HttpServer server;

        public ClientModule() throws IOException {
            this(HttpServer.create(new InetSocketAddress("localhost", 0), 0));
        }

        private ClientModule(final HttpServer server) {
            this(server, false);
        }

        private ClientModule(final HttpServer server, final boolean vault) {
            super(values(server, vault));
            this.server = server;
        }

        @Override
        public Stream<FusionBean<?>> beans() {
            return Stream.concat(
                    super.beans(),
                    Stream.of(new ProvidedInstanceBean<>(DefaultScoped.class, HttpServer.class, () -> server)));
        }

        private static Map<String, String> values(final HttpServer server, final boolean vault) {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", tempDir.toString());
            entries.put("yca.provider.providers.length", "1");
            entries.put("yca.provider.providers.0.id", "default");
            entries.put(
                    "yca.provider.providers.0.baseUrl",
                    "http://localhost:" + server.getAddress().getPort() + "/v1");
            entries.put("yca.provider.providers.0.apiKey", vault ? "vault:demo" : "test-key");
            entries.put("yca.httpClient.debug", Boolean.toString(vault));
            entries.put("yca.provider.providers.0.model", "test-model");
            entries.put("yca.provider.providers.0.api", "completions");
            entries.put("yca.provider.providers.0.contextWindow", "128000");
            entries.put("yca.provider.providers.0.timeoutSeconds", "5");
            entries.put(
                    "yca.provider.providers.0.dynamicHeaders",
                    vault
                            ? "x-vault: prefix {{vault \"demo\"}}"
                            : "x-custom: {{myHeader \"arg\"}}\nauthorization: Bearer {{myAuth \"arg\"}}");
            entries.put("yca.provider.providers.0.headers", "x-static: static-value");
            entries.put("yca.llm.retriesMaxAttempts", "1");
            entries.put("yca.llm.retriesBaseDelayMs", "1");
            entries.put("yca.llm.rateLimitRequestsPerMinute", "0");
            entries.put("yca.llm.maxConcurrent", "1");
            return entries;
        }
    }

    public static class VaultModule extends ClientModule {
        public VaultModule() throws IOException {
            super(HttpServer.create(new InetSocketAddress("localhost", 0), 0), true);
        }
    }

    public static class VaultCurlModule extends VaultModule {
        public VaultCurlModule() throws IOException {}
    }

    public static class VaultRedirectModule extends VaultModule {
        public VaultRedirectModule() throws IOException {}
    }

    public static class CodexModule extends ConfigurationTestModule {
        private final HttpServer server;

        public CodexModule() throws IOException {
            this(HttpServer.create(new InetSocketAddress("localhost", 0), 0));
        }

        private CodexModule(final HttpServer server) {
            super(values(server));
            this.server = server;
        }

        @Override
        public Stream<FusionBean<?>> beans() {
            return Stream.concat(
                    super.beans(),
                    Stream.of(new ProvidedInstanceBean<>(DefaultScoped.class, HttpServer.class, () -> server)));
        }

        private static Map<String, String> values(final HttpServer server) {
            final var entries = new HashMap<String, String>();
            entries.put("yca.storageHome", tempDir.toString());
            entries.put("yca.provider.providers.length", "1");
            entries.put("yca.provider.providers.0.id", "default");
            entries.put(
                    "yca.provider.providers.0.baseUrl",
                    "http://localhost:" + server.getAddress().getPort() + "/v1");
            entries.put("yca.provider.providers.0.apiKey", "test-key");
            entries.put("yca.provider.providers.0.model", "test-model");
            entries.put("yca.provider.providers.0.api", "completions");
            entries.put("yca.provider.providers.0.contextWindow", "128000");
            entries.put("yca.provider.providers.0.timeoutSeconds", "5");
            entries.put("yca.provider.providers.0.dynamicHeaders", "authorization: {{codexAgentAssertion \"codex\"}}");
            entries.put("yca.provider.providers.0.headers", "x-static: static-value");
            entries.put("yca.llm.retriesMaxAttempts", "1");
            entries.put("yca.llm.retriesBaseDelayMs", "1");
            entries.put("yca.llm.rateLimitRequestsPerMinute", "0");
            entries.put("yca.llm.maxConcurrent", "1");
            return entries;
        }
    }
}
