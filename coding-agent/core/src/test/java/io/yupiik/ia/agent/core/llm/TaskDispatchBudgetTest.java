/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionTitleGenerator;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
@FusionSupport(modules = ConfigurationTestModule.class)
class TaskDispatchBudgetTest {
    private HttpServer server;
    private ExtendedHttpClient http;
    private ChatClient ordinary;
    private ChatClient task;
    private JsonMapper mapper;
    private ProviderManager manager;
    private ProviderConfiguration provider;
    private final List<ProviderRequestObservation> observations = new CopyOnWriteArrayList<>();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final List<Map<?, ?>> bodies = new CopyOnWriteArrayList<>();
    private final Budget budget = new Budget();
    private int status = 200;
    private String usage = ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}";
    private String response;
    private boolean dropReply;
    private boolean chunked;
    private int transientFailures;
    private String ownerHeader;

    @BeforeEach
    void start(final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        this.mapper = mapper;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            ownerHeader = exchange.getRequestHeaders().getFirst("X-Owner-Test");
            events.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            bodies.add(mapper.fromString(
                    Map.class, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            if (dropReply) {
                exchange.close();
                return;
            }
            final var text = response != null
                    ? response
                    : "{\"id\":\"c1\",\"model\":\"test\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]"
                            + usage + "}";
            final var bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.getResponseHeaders().set("location", "/unexpected");
            exchange.sendResponseHeaders(bodies.size() <= transientFailures ? 503 : status, chunked ? 0 : bytes.length);
            try (final var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        provider = provider("completions", "/chat/completions", "");
        manager = new ProviderManager(configuration, mapper) {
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
        ordinary = new ChatClient(
                configuration,
                mapper,
                manager,
                Clock.systemUTC(),
                http,
                null,
                null,
                null,
                new ExecTemplateHelper(),
                null,
                List.of(),
                null,
                new EventSender(new Emitter() {
                    @Override
                    public <T> void emit(final T event) {
                        if (event instanceof ProviderRequestObservation observation) {
                            observations.add(observation);
                        }
                    }
                }));
        task = ordinary.forTask(budget);
    }

    @Test
    void taskSessionDoesNotDispatchItsConfiguredCodexTitleModel() throws Exception {
        provider =
                provider("codex", "/codex/responses", ",\"backgroundModelOverrides\":{\"title\":{\"name\":\"tiny\"}}");
        final var settings = new ChatSettings("local", "test", null, null);
        assertEquals("$local/tiny", manager.resolvedTitle(settings));
        final var store = new InMemorySessionStore(Clock.systemUTC());
        final var id = store.create();
        store.append(id, SessionEntry.of(1, "user", "Fallback title", null, null));
        try (final var client = ordinary.forTask(new Budget() {
                    @Override
                    public boolean sharedDialect() {
                        return true;
                    }

                    @Override
                    public String reserve(
                            final ChatCompletionRequest request,
                            final ProviderConfiguration route,
                            final ApiFlavor flavor) {
                        events.add("reserve " + flavor + " " + request.model());
                        throw new IllegalStateException("Task route denied");
                    }
                });
                final var executor = Executors.newSingleThreadExecutor();
                final var generator = new SessionTitleGenerator(client, manager, store, executor, e -> fail())) {
            generator.generate(id, "Fallback title", settings, Path.of(".").toAbsolutePath());
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(List.of(), observations);
            assertEquals(List.of(), events);
            assertEquals("Fallback title", store.summary(id));
        }
    }

    @Test
    void typedTaskDefaultsStayOnRouteAndWithinDispatchBounds() throws Exception {
        for (final var sharedDialect : List.of(false, true)) {
            for (final var configured : List.of(3, 70, 0, -1)) {
                provider = provider(
                        "completions",
                        "/chat/completions",
                        ",\"tuning\":{\"reasoningEffort\":\"high\",\"outputTokens\":" + configured + "}");
                try (final var client = ordinary.forTask(new Budget() {
                    @Override
                    public boolean sharedDialect() {
                        return sharedDialect;
                    }
                })) {
                    for (final var requested : new Integer[] {null, 2, 100}) {
                        events.clear();
                        bodies.clear();
                        assertEquals(
                                "ok", client.chat(request(requested)).message().content());
                        final var body = bodies.getFirst();
                        final var expected =
                                Math.min(7, requested != null ? requested : configured > 0 ? configured : 7);
                        assertEquals(expected, ((Number) body.get("max_tokens")).intValue());
                        assertEquals("high", body.get("reasoning_effort"));
                        assertEquals("test", body.get("model"));
                        assertFalse(Boolean.TRUE.equals(body.get("stream")));
                        assertEquals(List.of("reserve", "POST /chat/completions", "settle"), events);
                    }
                    events.clear();
                    bodies.clear();
                    assertThrows(IllegalArgumentException.class, () -> client.chat(request(0)));
                    assertThrows(IllegalArgumentException.class, () -> client.chat(request(-1)));
                    assertTrue(events.isEmpty());
                }
            }
        }
    }

    @Test
    void taskResponsesApplyTypedReasoningFormatWithoutChangingUsage() throws Exception {
        provider = provider(
                "completions",
                "/chat/completions",
                ",\"tuning\":{\"reasoningFormat\":\"DEEPSEEK_R1\",\"inBandToolCalls\":\"DISABLED\"}");
        response =
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"private reasoning responseanswer\"},\"finish_reason\":\"stop\"}]"
                        + usage + "}";
        for (final var sharedDialect : List.of(false, true)) {
            try (final var client = ordinary.forTask(new Budget() {
                @Override
                public boolean sharedDialect() {
                    return sharedDialect;
                }
            })) {
                assertEquals("answer", client.chat(request(null)).message().content());
            }
        }
    }

    @Test
    void ownerExecHeaderDoesNotDisableQualifiedSettlement() throws Exception {
        provider = provider(
                "completions",
                "/chat/completions",
                ",\"dynamicHeaders\":{\"X-Owner-Test\":\"{{exec '/usr/bin/printf' 'owner-configured'}}\"}");
        final var hard = new Budget() {
            @Override
            public boolean sharedDialect() {
                return true;
            }
        };
        try (final var shared = ordinary.forTask(hard)) {
            assertEquals("ok", shared.chat(request(null)).message().content());
        }
        assertEquals("owner-configured", ownerHeader);
        assertEquals(List.of("reserve", "POST /chat/completions", "settle"), events);
    }

    @Test
    void sharedReservationDenialSurvivesRevocationWithoutSending() {
        final var stopped = new AtomicBoolean();
        final var denial = new TaskDispatchBudget.ReservationDenied("Worker permission denied: budget-exhausted");
        final Budget sharedBudget = new Budget() {
            @Override
            public boolean sharedDialect() {
                return true;
            }
        };
        sharedBudget.onReserve = () -> {
            stopped.set(true);
            throw denial;
        };
        try (final var shared = ordinary.forTask(sharedBudget)) {
            assertSame(
                    denial,
                    assertThrows(
                            TaskDispatchBudget.ReservationDenied.class,
                            () -> shared.chat(request(null), stopped::get)));
        }
        assertEquals(List.of("reserve"), events);
    }

    @Test
    void sharedCancellationAfterSuccessfulReservationStillPreventsSending() {
        final var stopped = new AtomicBoolean();
        final Budget sharedBudget = new Budget() {
            @Override
            public boolean sharedDialect() {
                return true;
            }
        };
        sharedBudget.onReserve = () -> stopped.set(true);
        try (final var shared = ordinary.forTask(sharedBudget)) {
            assertEquals(
                    "Cancelled",
                    assertThrows(IOException.class, () -> shared.chat(request(null), stopped::get))
                            .getMessage());
        }
        assertEquals(List.of("reserve"), events);
    }

    @Test
    void sharedTaskDistinguishesProviderRejectionWithoutPublishingItsBody() {
        status = 403;
        response = "private provider rejection";
        final var records = new ArrayList<Object>();
        final var request = request(null);
        try (final var shared = ordinary.forTask(new Budget() {
            @Override
            public boolean sharedDialect() {
                return true;
            }
        })) {
            assertThrows(
                    IOException.class,
                    () -> ProviderObservations.call(
                            new EventSender(records::add),
                            request,
                            "test",
                            ProviderRequestObservation.Kind.MAIN,
                            () -> false,
                            observation -> shared.chat(
                                    request, ProviderObservations.carrying(observation, null), () -> false)));
        }
        final var completed = (ProviderRequestObservation) records.getLast();
        assertEquals(ProviderRequestObservation.Outcome.FAILED, completed.outcome());
        assertEquals(ProviderRequestObservation.Failure.HTTP_AUTH, completed.failure());
        assertEquals(1, completed.attempts());
        assertFalse(completed.toString().contains(response));
        assertEquals(List.of("reserve", "POST /chat/completions"), events);
    }

    @Test
    void sharedCodexDecodesChunkedEventsAfterOneReservation() throws Exception {
        provider = provider(
                "auto",
                "/codex/responses",
                ",\"tuning\":{\"reasoningEffort\":\"high\",\"outputTokens\":3},"
                        + "\"dynamicHeaders\":{\"X-Owner-Test\":\"{{exec '/usr/bin/printf' 'owner-configured'}}\"}");
        chunked = true;
        response = "event: response.output_text.delta\n"
                + "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\",\"output_index\":0}\n\n"
                + "event: response.completed\n"
                + "data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":2,\"output_tokens\":1}}}\n\n";
        try (final var shared = ordinary.forTask(new Budget() {
            @Override
            public boolean sharedDialect() {
                return true;
            }

            @Override
            public String reserve(
                    final ChatCompletionRequest request, final ProviderConfiguration route, final ApiFlavor flavor) {
                assertEquals(ApiFlavor.CODEX, flavor);
                assertEquals(provider, route);
                events.add("reserve");
                return "codex";
            }

            @Override
            public void observeUsage(final String operation, final Usage usage) {
                assertEquals("codex", operation);
                assertEquals(2L, usage.promptTokens());
                assertEquals(1L, usage.completionTokens());
                events.add("observe");
            }
        })) {
            assertEquals("ok", shared.chat(request(null)).message().content());
        }
        assertEquals(List.of("reserve", "POST /codex/responses", "observe"), events);
        assertEquals("high", ((Map<?, ?>) bodies.getFirst().get("reasoning")).get("effort"));
        assertEquals("test", bodies.getFirst().get("model"));
        assertEquals("owner-configured", ownerHeader);
    }

    @Test
    void ordinaryAgentRoundRetainsStreamingOverrideAndCancellation() throws Exception {
        final var request = request(null);
        final BooleanSupplier cancelled = () -> true;
        final Consumer<LlmStreamEvent> deltas = event -> fail("Unexpected delta");
        try (final var client = new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest supplied,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> listener,
                    final BooleanSupplier cancellation) {
                assertSame(request, supplied);
                assertSame(cancelled, cancellation);
                assertSame(deltas, listener);
                return Message.assistant("stream override", List.of());
            }
        }) {
            final var result = client.modelRound(request, null, deltas, cancelled);
            assertEquals("stream override", result.message().content());
            assertNull(result.usage(), "Ordinary usage remains owned by streaming events");
            assertTrue(events.isEmpty());
        }
    }

    @Test
    void runtimeMessageAnnotationsAreStrippedBeforeReservationAndWireEncoding() throws Exception {
        final var messages = List.of(
                new Message("user", "state", null, null, null, Map.of("volatileTail", true)),
                new Message(
                        "assistant",
                        "prior reply",
                        null,
                        null,
                        null,
                        Map.of(
                                Message.IDENTITY_KEY,
                                Map.of("agent", "worker"),
                                LlmWire.THINKING_KEY,
                                "private thinking",
                                LlmWire.REASONING_ITEMS_KEY,
                                List.of(Map.of("id", "local")))),
                Message.user("continue"));
        task.modelRound(toolRequest(messages, null, null), null, event -> fail("Buffered round"), () -> false);
        assertEquals(List.of("reserve", "POST /chat/completions", "settle"), events);
        final var encoded = (List<?>) bodies.getFirst().get("messages");
        assertEquals(3, encoded.size());
        for (final var message : encoded) {
            assertEquals(Set.of("role", "content"), ((Map<?, ?>) message).keySet());
        }
    }

    @Test
    void agentRoundUsesOneBoundedCompletionAndReportsItsOriginalUsage() throws Exception {
        final var deltas = new CopyOnWriteArrayList<LlmStreamEvent>();
        final var result = task.modelRound(request(null), null, deltas::add, () -> false);
        assertEquals("ok", result.message().content());
        assertEquals(List.of("reserve", "POST /chat/completions", "settle"), events);
        assertEquals(1, bodies.size());
        assertEquals(false, bodies.getFirst().get("stream"));
        assertEquals(7, ((Number) bodies.getFirst().get("max_tokens")).intValue());
        assertTrue(deltas.isEmpty(), "A buffered completion must not invent provider streaming events");
        assertEquals(3, result.usage().promptTokens());
        assertEquals(2, result.usage().completionTokens());
    }

    @Test
    void mandatoryTaskCannotRestoreOrdinaryClientCapabilities() {
        assertThrows(IllegalStateException.class, () -> task.forDedicatedClient(http));
        assertThrows(IllegalStateException.class, () -> task.forPrivateClient(http));
        assertThrows(IllegalStateException.class, () -> task.forForegroundClient(http));
        assertEquals(List.of(), events);
    }

    @AfterEach
    void stop() {
        if (task != null) {
            task.close();
        }
        if (ordinary != null) {
            ordinary.close();
        }
        if (http != null) {
            http.close();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void reservesBeforeTransmissionAndSettlesOriginalUsage() throws Exception {
        assertEquals("ok", task.chat(request(null)).message().content());
        assertEquals(List.of("reserve", "POST /chat/completions", "settle"), events);
        assertEquals(3L, budget.settled.promptTokens());
        assertEquals(2L, budget.settled.completionTokens());
        assertEquals(7, ((Number) bodies.getFirst().get("max_tokens")).intValue());
        assertEquals(false, bodies.getFirst().get("stream"));
        assertTrue(task.models().data().isEmpty());
        assertEquals(1, bodies.size());
    }

    @Test
    void retriesThroughFreshReservationsAndDecodesChunkedResponse() throws Exception {
        transientFailures = 2;
        chunked = true;
        assertEquals("ok", task.chat(request(null)).message().content());
        assertEquals(
                List.of(
                        "reserve",
                        "POST /chat/completions",
                        "reserve",
                        "POST /chat/completions",
                        "reserve",
                        "POST /chat/completions",
                        "settle"),
                events);
    }

    @Test
    void retryDeniedByBudgetNeverSendsSecondPost() {
        transientFailures = 1;
        budget.onReserve = () -> budget.deny = true;
        assertThrows(IllegalArgumentException.class, () -> task.chat(request(null)));
        assertEquals(List.of("reserve", "POST /chat/completions", "reserve"), events);
        assertNull(budget.settled);
    }

    @Test
    void preservesSmallerExplicitCapAndClampsLargerCap() throws Exception {
        task.chat(request(4));
        task.chat(request(99));
        assertEquals(
                List.of(4, 7),
                bodies.stream()
                        .map(it -> ((Number) it.get("max_tokens")).intValue())
                        .toList());
    }

    @Test
    void functionCallAndResultRoundTripReservesEveryRequest() throws Exception {
        response = """
                {"id":"c1","model":"test","choices":[{"index":0,"message":{"role":"assistant",
                "content":null,"tool_calls":[{"id":"call1","type":"function","function":{
                "name":"read","arguments":"{\"path\":\"README.adoc\"}"}}]},"finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
                """;
        // JSON text blocks still need JSON escaping inside the arguments string.
        response = response.replace("{\"path\":\"README.adoc\"}", "{\\\"path\\\":\\\"README.adoc\\\"}");
        final var tools = List.of(Tool.function("read", "Read a file", Map.of("type", "object")));
        final var first = task.chat(toolRequest(List.of(Message.user("read the file")), tools, "auto"));
        assertEquals("call1", first.message().toolCalls().getFirst().id());
        assertNull(first.message().content());
        response = null;
        assertEquals(
                "ok",
                task.chat(toolRequest(
                                List.of(
                                        Message.user("read the file"),
                                        first.message(),
                                        Message.tool("call1", "contents", true)),
                                tools,
                                "auto"))
                        .message()
                        .content());
        assertEquals(
                List.of("reserve", "POST /chat/completions", "settle", "reserve", "POST /chat/completions", "settle"),
                events);
        assertEquals("auto", bodies.getFirst().get("tool_choice"));
        final var history = (List<?>) bodies.get(1).get("messages");
        final var result = (Map<?, ?>) history.get(2);
        assertEquals("tool", result.get("role"));
        assertEquals("call1", result.get("tool_call_id"));
        assertFalse(result.containsKey("is_error"));
        assertEquals(1, ((List<?>) bodies.getFirst().get("tools")).size());
    }

    @Test
    void malformedToolHistoryAndDefinitionsNeverReserveOrTransmit() {
        final var call = new ToolCall("call1", "function", new ToolCall.FunctionCall("read", "{}"), null);
        final var assistant = Message.assistant(null, List.of(call));
        for (final var messages : List.of(
                List.of(Message.tool("call1", "unknown")),
                List.of(assistant),
                List.of(assistant, Message.user("skip result")),
                List.of(assistant, Message.tool("wrong", "result")),
                List.of(assistant, Message.tool("call1", "result"), Message.tool("call1", "duplicate")),
                List.of(Message.assistant(null, List.of(call, call)), Message.tool("call1", "result")),
                List.of(new Message("user", "text", null, null, null, Map.of("store", true))))) {
            assertThrows(IllegalArgumentException.class, () -> task.chat(toolRequest(messages, null, null)));
        }
        final var tool = Tool.function("read", "read", Map.of("type", "object"));
        assertThrows(
                IllegalArgumentException.class,
                () -> task.chat(toolRequest(List.of(Message.user("hi")), List.of(tool, tool), "auto")));
        assertThrows(
                IllegalArgumentException.class,
                () -> task.chat(toolRequest(
                        List.of(Message.user("hi")), List.of(new Tool("custom", tool.function())), "auto")));
        assertThrows(
                IllegalArgumentException.class,
                () -> task.chat(toolRequest(List.of(Message.user("hi")), List.of(tool), "custom")));
        assertThrows(
                IllegalArgumentException.class,
                () -> task.chat(toolRequest(List.of(Message.user("hi")), null, "required")));
        assertTrue(events.isEmpty());
    }

    @Test
    void schemaAndToolResultsCountTowardsInputByteBound() {
        budget.input = 400;
        final var tool = Tool.function("read", "x".repeat(1000), Map.of("type", "object"));
        assertThrows(
                IllegalArgumentException.class,
                () -> task.chat(toolRequest(List.of(Message.user("hi")), List.of(tool), "auto")));
        final var call = new ToolCall("call1", "function", new ToolCall.FunctionCall("read", "{}"), null);
        assertThrows(
                IllegalArgumentException.class,
                () -> task.chat(toolRequest(
                        List.of(
                                Message.user("hi"),
                                Message.assistant(null, List.of(call)),
                                Message.tool("call1", "x".repeat(1000))),
                        null,
                        null)));
        assertTrue(events.isEmpty());
    }

    @Test
    void reservationCannotChangeSizeCheckedWireBodyThroughCallerAliases() throws Exception {
        final var schema = new LinkedHashMap<String, Object>(Map.of("type", "object", "description", "original"));
        final var messages = new ArrayList<>(List.of(Message.user("original")));
        final var tools = new ArrayList<>(List.of(Tool.function("read", "read", schema)));
        budget.onReserve = () -> {
            schema.put("description", "changed".repeat(10000));
            messages.set(0, Message.user("changed"));
            tools.clear();
        };
        task.chat(toolRequest(messages, tools, "auto"));
        assertEquals("original", ((Map<?, ?>) ((List<?>) bodies.getFirst().get("messages")).getFirst()).get("content"));
        final var function =
                (Map<?, ?>) ((Map<?, ?>) ((List<?>) bodies.getFirst().get("tools")).getFirst()).get("function");
        assertEquals("original", ((Map<?, ?>) function.get("parameters")).get("description"));
        assertEquals(List.of("reserve", "POST /chat/completions", "settle"), events);
    }

    @Test
    void missingPartialNegativeInconsistentOrExcessUsageRetainsReservation() throws Exception {
        for (final var value : List.of(
                "",
                ",\"usage\":{}",
                ",\"usage\":{\"prompt_tokens\":3}",
                ",\"usage\":{\"prompt_tokens\":-1,\"completion_tokens\":2,\"total_tokens\":1}",
                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":8}",
                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":9,\"total_tokens\":12}",
                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5,\"prompt_tokens_details\":{\"cached_tokens\":1}}",
                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5,\"completion_tokens_details\":{\"reasoning_tokens\":1}}")) {
            final int start = events.size();
            usage = value;
            task.chat(request(null));
            assertEquals(List.of("reserve", "POST /chat/completions"), events.subList(start, events.size()), value);
            assertNull(budget.settled, value);
        }
    }

    @Test
    void sharedDialectOnlyPassesRecognizedCompleteUsageBreakdowns() throws Exception {
        final var breakdowns = new ArrayList<Usage>();
        try (final var client = ordinary.forTask(new Budget() {
            @Override
            public boolean sharedDialect() {
                return true;
            }

            @Override
            public void settleDetailedUsage(final String operation, final Usage usage) {
                assertEquals("operation", operation);
                breakdowns.add(usage);
            }
        })) {
            for (final var extra : List.of(
                    "\"prompt_tokens_details\":{\"cached_tokens\":1},\"completion_tokens_details\":{\"reasoning_tokens\":1}",
                    "\"prompt_tokens_details\":{\"cached_tokens\":1,\"unknown_tokens\":1}",
                    "\"completion_tokens_details\":{\"reasoning_tokens\":-1}")) {
                usage = ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5," + extra + "}";
                client.chat(request(null));
            }
        }
        assertEquals(List.of(new Usage(3L, 2L, 5L, 1L, null, 1L, null)), breakdowns);
    }

    @Test
    void errorsNeverRetryFallbackRepairOrRelease() throws Exception {
        for (final var code : List.of(400, 404, 307)) {
            status = code;
            response = "{\"error\":{\"message\":\"invalid_encrypted_content malformed tool arguments\"}}";
            assertThrows(Exception.class, () -> task.chat(request(null)));
        }
        status = 200;
        response = "not json";
        assertThrows(Exception.class, () -> task.chat(request(null)));
        assertEquals(4, bodies.size());
        assertEquals(8, events.size());
        assertNull(budget.settled);
    }

    @Test
    void acceptedRequestWithLostReplyRetainsReservation() {
        dropReply = true;
        budget.onReserve = () -> budget.deny = true;
        assertThrows(Exception.class, () -> task.chat(request(null)));
        assertEquals(List.of("reserve", "POST /chat/completions"), events.subList(0, 2));
        assertEquals(1, bodies.size());
        assertNull(budget.settled);
    }

    @Test
    void unsupportedTransportHeadersAreDeniedBeforeReservation() {
        provider = provider("completions", "/chat/completions", ",\"headers\":{\"Accept-Encoding\":\"gzip\"}");
        assertThrows(IllegalArgumentException.class, () -> task.chat(request(null)));
        assertTrue(events.isEmpty());
        assertTrue(bodies.isEmpty());
    }

    @Test
    void denialAndOversizeNeverTransmit() {
        budget.deny = true;
        assertThrows(IllegalArgumentException.class, () -> task.chat(request(null)));
        assertEquals(List.of("reserve"), events);
        budget.deny = false;
        budget.input = 1;
        assertThrows(IllegalArgumentException.class, () -> task.chat(request(null)));
        assertTrue(bodies.isEmpty());
        assertEquals(List.of("reserve"), events);
    }

    @Test
    void unsupportedEntryPointsAndRoutesNeverBypassBudget() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> task.stream(request(null), event -> {}));
        assertThrows(IllegalArgumentException.class, () -> task.chatStructured(request(null), "schema", Map.of()));
        assertThrows(IllegalStateException.class, () -> task.forTask(new Budget()));
        for (final var api : List.of("auto", "responses", "anthropic", "codex", "opencode-free")) {
            provider = provider(api, "/chat/completions", "");
            assertThrows(IllegalArgumentException.class, () -> task.chat(request(null)));
        }
        provider = provider("completions", "/responses", "");
        assertThrows(IllegalArgumentException.class, () -> task.chat(request(null)));
        provider = provider(
                "completions", "/chat/completions", ",\"providerSpecificOptions\":\"{\\\"max_tokens\\\":999}\"");
        assertThrows(IllegalArgumentException.class, () -> task.chat(request(null)));
        assertTrue(events.isEmpty());
    }

    @Test
    void cancellationBeforeDispatchDoesNotReserveOrSend() {
        assertThrows(Exception.class, () -> task.chat(request(null), () -> true));
        assertTrue(events.isEmpty());
        assertNull(budget.settled);
    }

    private ProviderConfiguration provider(final String api, final String path, final String extras) {
        return mapper.fromString(
                ProviderConfiguration.class,
                "{\"id\":\"local\",\"model\":\"test\",\"api\":\""
                        + api.toUpperCase(Locale.ROOT).replace('-', '_')
                        + "\",\"timeoutSeconds\":5,\"baseUrl\":\"http://127.0.0.1:"
                        + server.getAddress().getPort() + path + "\"" + extras + "}");
    }

    private ChatCompletionRequest request(final Integer cap) {
        return new ChatCompletionRequest(
                "test", List.of(Message.user("hello")), null, null, false, null, null, cap, null, null);
    }

    private ChatCompletionRequest toolRequest(
            final List<Message> messages, final List<Tool> tools, final String choice) {
        return new ChatCompletionRequest("test", messages, null, null, false, tools, choice, null, null, null);
    }

    private class Budget implements TaskDispatchBudget {
        private long input = 4096;
        private boolean deny;
        private Usage settled;
        private Runnable onReserve = () -> {};

        @Override
        public long inputLimit() {
            return input;
        }

        @Override
        public int outputLimit() {
            return 7;
        }

        @Override
        public String reserve(
                final ChatCompletionRequest request, final ProviderConfiguration route, final ApiFlavor flavor) {
            events.add("reserve");
            assertEquals(provider, route);
            assertEquals(ApiFlavor.COMPLETIONS, flavor);
            assertTrue(request.maxTokens() <= outputLimit());
            if (deny) {
                throw new IllegalArgumentException("denied");
            }
            onReserve.run();
            return "operation";
        }

        @Override
        public void settle(final String operation, final Usage usage) {
            assertEquals("operation", operation);
            events.add("settle");
            settled = usage;
        }
    }
}
