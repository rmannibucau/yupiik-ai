/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Only a synthetic loopback server. Its test contract is NOT a qualification of generic providers. */
class QualifiedProviderLearnerTest {
    @TempDir
    private Path temporary;

    private RuntimeContainer container;
    private Instance<JsonMapper> mapperHandle;
    private JsonMapper mapper;
    private HttpServer server;
    private ExtendedHttpClient http;
    private ChatClient borrowed;
    private ProviderConfiguration provider;
    private KnowledgePolicy.Destination destination;
    private final ChatSettings selection = new ChatSettings("local", "literal", null, null);
    private final List<String> events = new CopyOnWriteArrayList<>();
    private byte[] qualifiedBody;
    private byte[] receivedBody;
    private String receivedHeader;
    private String receivedDynamicHeader;
    private boolean sharedClosed;
    private int taskClosed;
    private int status = 200;
    private String usage = ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}";
    private String finishReason = "stop";
    private String response;
    private long inputBound = 6000;
    private long outputBound = 7;
    private LearningRouteQualification.Settlement settlement =
            LearningRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL;

    @BeforeEach
    void setup() throws Exception {
        container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> bean.type() == CodingAgentConfiguration.class
                                || bean.type() instanceof ParameterizedType type && type.getRawType() == JsonCodec.class
                                || bean.type() == JsonMapper.class
                                || bean.type() == Configuration.class
                                || bean.type() == RuntimeContainer.class
                                || bean.type() == EventSender.class
                                || bean instanceof ProvidedInstanceBean<?>;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .register(
                        new ProvidedInstanceBean<>(
                                DefaultScoped.class, Configuration.class, () -> key -> Optional.empty()) {
                            @Override
                            public int priority() {
                                return 2000;
                            }
                        })
                .start();
        mapperHandle = container.lookup(JsonMapper.class);
        mapper = mapperHandle.instance();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            events.add("send");
            receivedBody = exchange.getRequestBody().readAllBytes();
            receivedHeader = exchange.getRequestHeaders().getFirst("X-Reviewed");
            receivedDynamicHeader = exchange.getRequestHeaders().getFirst("X-Owner");
            final var text = response != null
                    ? response
                    : "{\"id\":\"one\",\"model\":\"literal\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"candidates\\\":[],\\\"reason\\\":\\\"none\\\"}\"},\"finish_reason\":\""
                            + finishReason + "\"}]" + usage + "}";
            final var bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.getResponseHeaders().set("location", "/chat/completions");
            exchange.sendResponseHeaders(status, bytes.length);
            try (final var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        provider = mapper.fromString(
                ProviderConfiguration.class,
                "{\"id\":\"local\",\"model\":\"literal\",\"api\":\"COMPLETIONS\",\"contextWindow\":16000,\"outputTokens\":8192,"
                        + "\"headers\":{\"X-Reviewed\":\"original\"},\"dynamicHeaders\":{\"X-Owner\":\"synthetic\"},\"timeoutSeconds\":5,\"baseUrl\":\"http://127.0.0.1:"
                        + server.getAddress().getPort() + "/chat/completions\"}");
        destination = BestieWorkerSessionFactory.knowledgeDestination(
                "local", BestieLearningSettings.fingerprint(provider, mapper), "literal");
        try (final var config = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = config.instance();
            final var providers = new ProviderManager(configuration, mapper) {
                @Override
                public ProviderConfiguration defaultProvider() {
                    return provider;
                }

                @Override
                public List<ProviderConfiguration> providers() {
                    return List.of(provider);
                }
            };
            http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration());
            borrowed = new ChatClient(configuration, mapper, providers, Clock.systemUTC(), http) {
                @Override
                public ChatClient forTask(final TaskDispatchBudget budget) {
                    final var actual = super.forTask(budget);
                    return new ChatClient() {
                        @Override
                        public ChatResult chat(final ChatCompletionRequest request)
                                throws IOException, InterruptedException {
                            return actual.chat(request);
                        }

                        @Override
                        public void close() {
                            taskClosed++;
                            actual.close();
                        }
                    };
                }

                @Override
                public void close() {
                    sharedClosed = true;
                    super.close();
                }
            };
        }
    }

    @AfterEach
    void close() {
        if (borrowed != null) {
            borrowed.close();
        }
        if (http != null) {
            http.close();
        }
        if (server != null) {
            server.stop(0);
        }
        if (mapperHandle != null) {
            mapperHandle.close();
        }
        if (container != null) {
            container.close();
        }
    }

    private ExistingProviderLearner adapter() {
        return new ExistingProviderLearner(
                borrowed,
                selection,
                destination,
                mapper,
                (route, model, flavor, body) -> {
                    events.add("qualify");
                    assertEquals(provider, route);
                    assertEquals("literal", model);
                    qualifiedBody = body.clone();
                    Arrays.fill(body, (byte) 'x'); // Cannot mutate the actual payload.
                    return new LearningRouteQualification.Bounds(
                            "synthetic-loopback-contract-v1", inputBound, outputBound, settlement);
                },
                Clock.systemUTC());
    }

    private BestieLearningService.Request request() {
        return new BestieLearningService.Request(
                "Instructions", "quote: \" slash: \\\n", "[]", null, List.of(), destination, 7, null, null, 0);
    }

    @Test
    void exactWireOutputAndSettlementAndClientOwnership() throws Exception {
        final var result = adapter().extract(request(), () -> events.add("reserve"));
        assertEquals(List.of("qualify", "reserve", "send"), events);
        assertArrayEquals(qualifiedBody, receivedBody);
        assertEquals("synthetic", receivedDynamicHeader);
        final var body = mapper.fromString(Map.class, new String(receivedBody, StandardCharsets.UTF_8));
        assertEquals("literal", body.get("model"));
        assertEquals(7, ((Number) body.get("max_tokens")).intValue());
        assertEquals(false, body.get("stream"));
        assertFalse(body.containsKey("tools"));
        assertEquals(
                List.of(
                        Map.of("role", "system", "content", "Instructions"),
                        Map.of(
                                "role",
                                "user",
                                "content",
                                "Evidence:\n" + request().evidence() + "\nCatalog context:\n[]")),
                body.get("messages"));
        assertEquals(3, result.inputTokens());
        assertEquals(2, result.outputTokens());
        assertEquals(1, taskClosed);
        assertFalse(sharedClosed);
        // A second invocation needs a fresh reservation; closing the task never poisons the source.
        adapter().extract(request(), () -> events.add("reserve"));
        assertEquals(2, taskClosed);
        assertFalse(sharedClosed);
    }

    @Test
    void mutableConfiguredHeadersCannotChangeTheQualifiedDispatch() throws Exception {
        adapter().extract(request(), () -> provider.headers().put("X-Reviewed", "changed"));
        assertEquals("original", receivedHeader);
        assertEquals("changed", provider.headers().get("X-Reviewed"));
        assertThrows(Exception.class, () -> adapter().extract(request(), () -> fail("Changed route cannot reuse pin")));
        assertEquals(1, events.stream().filter("send"::equals).count());
    }

    @Test
    void absentQualificationNeverConstructsTaskOrReserves() {
        assertThrows(
                IllegalStateException.class,
                () -> new ExistingProviderLearner(borrowed, selection, destination, mapper, null, Clock.systemUTC())
                        .extract(request(), () -> fail("No qualification")));
        assertTrue(events.isEmpty());
        assertEquals(0, taskClosed);
    }

    @Test
    void unsupportedOutputAndOversizeRequestsNeverQualifyReserveOrSend() {
        for (final var cap : List.of(-1, 0, 8193, Integer.MAX_VALUE)) {
            final var request = new BestieLearningService.Request(
                    "instructions", "evidence", "[]", null, List.of(), destination, cap, null, null, 0);
            if (cap <= 0) {
                assertThrows(
                        IllegalArgumentException.class, () -> adapter().extract(request, () -> fail("Invalid output")));
            } else {
                final var failure =
                        assertThrows(IOException.class, () -> adapter().extract(request, () -> fail("Invalid output")));
                assertEquals("Learning output exceeds provider capacity", failure.getMessage());
            }
        }
        final var oversize = new BestieLearningService.Request(
                "instructions", "x".repeat(32768), "[]", null, List.of(), destination, 7, null, null, 0);
        assertThrows(Exception.class, () -> adapter().extract(oversize, () -> fail("Invalid input")));
        assertTrue(events.isEmpty());
        assertNull(receivedBody);
        assertEquals(3, taskClosed);
        assertFalse(sharedClosed);
    }

    @Test
    void absentOrThrowingRuntimeProofCannotReserveOrSend() {
        for (final LearningRouteQualification proof : List.<LearningRouteQualification>of(
                (route, model, flavor, body) -> null, (route, model, flavor, body) -> {
                    throw new IllegalStateException("No exact tokenizer/server contract");
                })) {
            final var adapter =
                    new ExistingProviderLearner(borrowed, selection, destination, mapper, proof, Clock.systemUTC());
            assertThrows(
                    Exception.class, () -> adapter.extract(request(), () -> fail("No independently qualified bound")));
        }
        assertNull(receivedBody);
        assertEquals(2, taskClosed);
    }

    @Test
    void qualificationAndLiveAdmissionFailuresNeverSend() {
        inputBound = 6001;
        assertThrows(Exception.class, () -> adapter().extract(request(), () -> fail("Oversize")));
        inputBound = 6000;
        outputBound = 8;
        assertThrows(Exception.class, () -> adapter().extract(request(), () -> fail("Oversize")));
        outputBound = 7;
        assertThrows(
                Exception.class,
                () -> adapter().extract(request(), () -> {
                    events.add("denied");
                    throw new IllegalStateException("consent/disclosure/price changed");
                }));
        assertEquals(List.of("qualify", "qualify", "qualify", "denied"), events);
        assertNull(receivedBody);
        assertEquals(3, taskClosed);
        assertFalse(sharedClosed);
    }

    @Test
    void changedPinnedConfigurationNeverCallsQualifierOrReserves() {
        provider = mapper.fromString(
                ProviderConfiguration.class, mapper.toString(provider).replace("\"synthetic\"", "\"changed\""));
        assertThrows(Exception.class, () -> adapter().extract(request(), () -> fail("Changed pin")));
        assertTrue(events.isEmpty());
        assertNull(receivedBody);
    }

    @Test
    void missingPartialAdditionalFractionalInconsistentOrOutOfBoundUsageCannotRefund() throws Exception {
        for (final var counters : List.of(
                "",
                ",\"usage\":{}",
                ",\"usage\":{\"prompt_tokens\":3}",
                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":6}",
                ",\"usage\":{\"prompt_tokens\":3.5,\"completion_tokens\":2,\"total_tokens\":5.5}",
                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5,\"extra_bill\":1}",
                ",\"usage\":{\"prompt_tokens\":6001,\"completion_tokens\":2,\"total_tokens\":6003}",
                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":8,\"total_tokens\":11}")) {
            usage = counters;
            final var result = adapter().extract(request(), () -> events.add("reserve"));
            assertEquals(-1, result.inputTokens(), counters);
            assertEquals(-1, result.outputTokens(), counters);
        }
        assertEquals(8, events.stream().filter("reserve"::equals).count());
    }

    @Test
    void independentBillingContractCanRetainDebtEvenWithCompleteUsage() throws Exception {
        settlement = LearningRouteQualification.Settlement.RETAIN_MAXIMUM_DEBT;
        final var result = adapter().extract(request(), () -> events.add("reserve"));
        assertEquals(-1, result.inputTokens());
        assertEquals(-1, result.outputTokens());
    }

    @Test
    void incompleteCompletionCannotRefundEvenWithConsistentUsage() throws Exception {
        finishReason = "length";
        final var learner = ledger();
        assertEquals(1, learner.tick().calls());
        final var attempt = learner.attempts().values().iterator().next();
        assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
        assertEquals(6007, attempt.chargedTokens());
        assertEquals(12014, attempt.chargedMicros());
    }

    private BestieLearningService ledger() throws Exception {
        final var now = Instant.parse("2026-11-28T12:00:00Z");
        final var clock = Clock.fixed(now, ZoneOffset.UTC);
        final var records =
                new KnowledgeRecords(new BestieJournal(temporary.toRealPath().resolve("journal")), mapper);
        final var sources = new LearningSources(records, mapper);
        final var knowledge = new BestieKnowledgeService(records);
        final var root = Files.createDirectory(temporary.resolve("sessions")).toRealPath();
        final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "owner",
                "1",
                List.of(destination),
                true,
                true,
                now.plus(Duration.ofDays(1)).toEpochMilli())));
        sources.registerRealSession(
                KnowledgeRecords.transaction(),
                records.revision(),
                new LearningSources.Setup("root", "auth", policy, true, false),
                root,
                "session",
                "project",
                LearningSources.Purpose.FOREGROUND,
                new LearningSources.Exposure(List.of(), List.of(), "session", "turn", false));
        final var session = root.resolve("session.jsonl");
        Files.writeString(
                session, mapper.toString(SessionEntry.of(0, "user", "Use focused tests.", null, null)) + "\n");
        Files.setLastModifiedTime(session, FileTime.from(now.minus(Duration.ofHours(1))));
        final var authorization = new BestieLearningService.Authorization(
                "auth", true, BestieKnowledgeService.Mode.REVIEW, destination, 32, 1000000, 1000000, 2, 32, 7, null, 0);
        return new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.toRealPath().resolve("learner.lock"),
                () -> authorization,
                adapter());
    }

    @Test
    void successfulValidatedPublicationRefundsOnlyQualifiedUsageAndDoesNotRepeat() throws Exception {
        final var learner = ledger();
        assertEquals(1, learner.tick().calls());
        final var attempt = learner.attempts().values().iterator().next();
        assertEquals(BestieLearningService.AttemptState.KNOWN, attempt.state());
        assertEquals(5, attempt.chargedTokens());
        assertEquals(10, attempt.chargedMicros());
        assertEquals(0, learner.tick().calls());
        assertEquals(1, events.stream().filter("send"::equals).count());
    }

    @Test
    void invalidExtractionRetainsDebtAndExplicitRetryAddsAnotherReservation() throws Exception {
        response = mapper.toString(Map.of(
                "id",
                "bad",
                "model",
                "literal",
                "choices",
                List.of(Map.of(
                        "index",
                        0,
                        "message",
                        Map.of("role", "assistant", "content", "not-json"),
                        "finish_reason",
                        "stop")),
                "usage",
                Map.of("prompt_tokens", 3, "completion_tokens", 2, "total_tokens", 5)));
        final var learner = ledger();
        assertEquals(1, learner.tick().calls());
        final var first = learner.attempts().values().iterator().next();
        assertEquals(BestieLearningService.AttemptState.UNCERTAIN, first.state());
        assertEquals(6007, first.chargedTokens());
        assertEquals(12014, first.chargedMicros());
        assertEquals(0, learner.tick().calls());
        // A trusted human retry is separate from usage reconciliation and cannot refund the old bill.
        // Use the same durable journal revision to grant exactly the observed previous attempt.
        final var records =
                new KnowledgeRecords(new BestieJournal(temporary.toRealPath().resolve("journal")), mapper);
        learner.authorizeRetry(
                KnowledgeRecords.transaction(),
                records.revision(),
                first.assessmentKey(),
                "human-approved-retry",
                List.of(first.id()));
        assertEquals(1, learner.tick().calls());
        assertEquals(2, learner.attempts().size());
        assertEquals(
                12014,
                learner.attempts().values().stream()
                        .mapToLong(BestieLearningService.Attempt::chargedTokens)
                        .sum());
        assertTrue(learner.attempts().values().stream()
                .allMatch(a -> a.state() == BestieLearningService.AttemptState.UNCERTAIN));
        assertEquals(2, events.stream().filter("send"::equals).count());
    }

    @Test
    void errorsRedirectsAndMalformedOutputDoNotRetryOrFallbackAndAlwaysCloseTask() {
        for (final var code : List.of(400, 429, 500, 503, 307, 200)) {
            status = code;
            response = code == 200 ? "not-json" : "{\"error\":{\"message\":\"retry elsewhere\"}}";
            assertThrows(Exception.class, () -> adapter().extract(request(), () -> events.add("reserve")));
        }
        assertEquals(6, events.stream().filter("send"::equals).count());
        assertEquals(6, events.stream().filter("reserve"::equals).count());
        assertEquals(6, taskClosed);
        assertFalse(sharedClosed);
    }
}
