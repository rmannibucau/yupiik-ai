/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundRoutes;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTool;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real HTTP -> attachment -> core loop -> task tool -> browser feedback -> management dispatch. */
// Normal execution should stay fast; allow scheduling slack for SAVE, RUN and cleanup under load.
@Timeout(120)
class BestieForegroundTaskFeedbackHttpTest {
    @TempDir
    private Path home;

    @TempDir
    private Path scratchRoot;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ownerAloneCanAnswerAndSaveNeverAuthorizesRun(final boolean confirmRun) throws Exception {
        final var clock = Clock.systemUTC();
        final var owner = new BestieManagement.Owner("fixture-owner");
        final var commands = new CopyOnWriteArrayList<BestieManagement.Command>();
        final var rounds = new AtomicInteger();
        final var lookups = new AtomicInteger();
        final var saveInput = Map.<String, Object>of("definition", Map.of("prompt", "Owner task"));
        final var runInput = Map.<String, Object>of("values", Map.of());
        final var scratch = Files.createDirectory(
                        scratchRoot.resolve("controller"),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                .toRealPath();
        try (final var support = new ArtifactTestSupport(home);
                final var bus = new SubagentDeliveryBus();
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var evidence = new TaskToolEvidence();
                final var credentials = new BestieAccessCapabilities(clock, Set.of("manage"));
                final var http = HttpClient.newBuilder()
                        .proxy(ProxySelector.of(null))
                        .version(HttpClient.Version.HTTP_1_1)
                        .build()) {
            final var mapper = support.mapper();
            // Same isolated core/session construction as BestieForegroundSessionsTest; no user config or transport.
            final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                 "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "llm":{"maxIterations":4},"pruning":{},"compression":{},"optimize":{},"todos":{},
                 "subagents":{"enabled":false},"permissions":{"allow":["bestie_tasks"]},
                 "memory":{"mode":"AUTO"},"skills":{"enabled":false,"exclusiveRoots":true,"roots":[]},
                 "httpClient":{},"tools":{"parallelReadonly":false},
                 "sandbox":{"enabled":true,"helper":{"executable":"never-launch"},"macOs":{"experimental":false},
                   "filesystem":{"allowRead":[],"allowWrite":[],"denyRead":[],"denyWrite":[]},
                   "network":{"allowedDomains":[]},"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                   "unix":{"socketBridges":[]}},
                 "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                   "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                """.formatted(home, home));
            final var providers = new ProviderManager(configuration, mapper);
            final var routes = new BestieForegroundRoutes(providers, mapper);
            final var settings = new ChatSettings("p", "m", null, null);
            final var destination = routes.destination(settings);
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "foreground",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            final var records = new KnowledgeRecords(support.journal(), mapper);
            final var knowledge = new BestieKnowledgeService(records);
            final var sources = new LearningSources(records, mapper);
            final var store = new FileSessionStore(configuration, mapper, clock);
            final var management = new BestieManagement(Map.of("tasks", new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner caller, final String target) {
                    return fail("Script does not request a management read");
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner caller, final BestieManagement.Command command) {
                    assertEquals(owner, caller);
                    commands.add(command);
                    return CompletableFuture.completedFuture(new BestieManagement.Result(
                            "recorded",
                            "Recorded without starting background work",
                            Map.of("request_id", command.requestId())));
                }
            }));
            final var tool = new BestieTaskTool(mapper, () -> management, () -> owner);
            try (final var adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
                    final var client = new ChatClient(configuration, mapper, providers, clock, null) {
                        @Override
                        public ChatResult chat(
                                final ChatCompletionRequest request,
                                final Consumer<PauseEvent> pauses,
                                final BooleanSupplier cancelled) {
                            return new ChatResult(stream(request, pauses, event -> {}, cancelled), new Usage(2, 3, 5));
                        }

                        @Override
                        public Message stream(
                                final ChatCompletionRequest request,
                                final Consumer<PauseEvent> pauses,
                                final Consumer<LlmStreamEvent> deltas,
                                final BooleanSupplier cancelled) {
                            assertEquals(settings, request.settings());
                            assertEquals(
                                    List.of("bestie_tasks"),
                                    request.tools().stream()
                                            .map(t -> t.function().name())
                                            .toList());
                            return switch (rounds.incrementAndGet()) {
                                case 1 -> call(mapper, "save", "save-receipt", "view-1", "row-1", saveInput);
                                case 2 -> {
                                    assertEquals(
                                            List.of(command(
                                                    BestieManagement.Action.SAVE,
                                                    "save-receipt",
                                                    "view-1",
                                                    "row-1",
                                                    saveInput)),
                                            commands);
                                    yield call(mapper, "run", "run-receipt", "view-2", "row-2", runInput);
                                }
                                case 3 -> Message.assistant("Task feedback complete.", List.of());
                                default -> throw new AssertionError("Unexpected model dispatch");
                            };
                        }
                    }) {
                final var emitter = new EventSender(new Emitter() {
                    @Override
                    public <T> void emit(final T event) {}
                });
                final var factory = new SessionRuntimeFactory(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        bus,
                        client,
                        ToolRegistry.isolated(List.of(tool)),
                        new ToolExecutionService(configuration, emitter, List.of()),
                        configuration,
                        null,
                        store,
                        null,
                        null,
                        providers,
                        null,
                        null,
                        null,
                        null,
                        mapper,
                        emitter,
                        clock,
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);
                final var sessions = new BestieForegroundSessions(
                        records,
                        knowledge,
                        sources,
                        adapter,
                        new BestieForegroundOwnership(home, support.journal(), mapper),
                        (id, generation, selected, access) -> factory.createForegroundManaged(
                                id,
                                client,
                                "",
                                List.of(tool),
                                List.of(tool),
                                new TaskSandboxPolicy(
                                        id,
                                        AgentMode.BUILD,
                                        selected.workdir(),
                                        selected.workdir(),
                                        scratch,
                                        Set.of(tool.name()),
                                        List.of(),
                                        List.of(),
                                        false),
                                access::checkActive,
                                evidence,
                                false),
                        store,
                        (id, generation) -> true,
                        clock,
                        routes,
                        new BestieExecutions());
                final var frontend = new BestieForegroundFrontend(
                        sessions,
                        new TurnRunner(
                                new MavenRepositoryKnowledgeService() {
                                    @Override
                                    public IndexRun currentIndex(final Path root) {
                                        return null;
                                    }
                                },
                                executor,
                                null),
                        store,
                        null,
                        null,
                        null);
                final var admission = new BestieForegroundFrontend.Admission(
                        new LearningSources.Setup("sessions", "1", policy, true, true),
                        new BestieForegroundSessions.Selection(
                                home.toRealPath(),
                                "project",
                                destination,
                                policy,
                                "",
                                Set.of(),
                                24000,
                                null,
                                settings,
                                null),
                        null);
                final var chat =
                        new BestieForegroundChat(new BestieForegroundReceipts(support.journal(), mapper), () -> {
                            lookups.incrementAndGet();
                            final var unusedTerminal = new BestieForegroundShell();
                            return new BestieForegroundChat.Runtime(
                                    frontend,
                                    input -> {
                                        if ("Reject this draft".equals(input.prompt())) {
                                            throw new IllegalArgumentException("Private admission detail");
                                        }
                                        return new BestieForegroundCommand.Entry(
                                                admission, unusedTerminal, unusedTerminal);
                                    },
                                    () -> {});
                        });
                final var endpoint = BestieForegroundEndpoints.embedded(chat, credentials, mapper);
                try (final var server = new BestieManagementHttpServer(
                        "127.0.0.1",
                        0,
                        management,
                        owner,
                        credentials,
                        resources(),
                        List.of(Endpoint.of(r -> r.path().startsWith("/api/bestie/foreground/"), endpoint::handle)),
                        mapper)) {
                    server.start();
                    final var origin = "http://127.0.0.1:" + server.port();
                    final var token = "Bearer " + credentials.pair(credentials.createPairing());
                    final var other = "Bearer " + credentials.pair(credentials.createPairing());
                    final var turnInput = input(mapper, "browser-turn", "Save then ask separately about RUN", null);
                    final var turn = http.sendAsync(
                            request(origin, "send", token, turnInput), HttpResponse.BodyHandlers.ofString());
                    try {
                        final var save = pending(http, mapper, origin, token, null, turn, rounds, lookups, commands);
                        final var saveId = (String) save.get("challengeId");
                        assertEquals(List.of("Confirm", "Cancel"), save.get("options"));
                        assertShown(
                                mapper,
                                save,
                                command(BestieManagement.Action.SAVE, "save-receipt", "view-1", "row-1", saveInput));
                        assertTrue(commands.isEmpty());
                        assertEquals(
                                Map.of("status", "unavailable"),
                                post(http, mapper, origin, "feedback", other, "{\"requestId\":\"browser-turn\"}", 200));
                        answer(http, mapper, origin, other, saveId, "Confirm", 409);
                        assertEquals(
                                saveId,
                                post(http, mapper, origin, "feedback", token, "{\"requestId\":\"browser-turn\"}", 200)
                                        .get("challengeId"));

                        // Both aliases and both side operations must be owner-fenced before touching the attachment.
                        final var sessionId = sources.all().getFirst().session();
                        for (final var target : List.of("request:browser-turn", sessionId)) {
                            assertEquals(
                                    "rejected",
                                    post(
                                                    http,
                                                    mapper,
                                                    origin,
                                                    "btw",
                                                    other,
                                                    input(
                                                            mapper,
                                                            "foreign-ask-" + target.replace(':', '-'),
                                                            "/btw status?",
                                                            target),
                                                    400)
                                            .get("status"));
                            assertEquals(
                                    "rejected",
                                    post(
                                                    http,
                                                    mapper,
                                                    origin,
                                                    "btw-cancel",
                                                    other,
                                                    input(
                                                            mapper,
                                                            "foreign-cancel-" + target.replace(':', '-'),
                                                            "/btw-cancel",
                                                            target),
                                                    400)
                                            .get("status"));
                        }
                        assertEquals(
                                "complete",
                                post(
                                                http,
                                                mapper,
                                                origin,
                                                "btw-cancel",
                                                token,
                                                input(mapper, "owner-cancel", "/btw-cancel", "request:browser-turn"),
                                                200)
                                        .get("status"));
                        assertTrue(commands.isEmpty());
                        assertEquals(1, rounds.get());
                        assertEquals(1, lookups.get(), "Side requests must not resolve another runtime");

                        answer(http, mapper, origin, token, saveId, "Confirm", 200);
                        answer(http, mapper, origin, token, saveId, "Confirm", 409);
                        final var run = pending(http, mapper, origin, token, saveId, turn, rounds, lookups, commands);
                        final var runId = (String) run.get("challengeId");
                        assertNotEquals(saveId, runId);
                        assertShown(
                                mapper,
                                run,
                                command(BestieManagement.Action.RUN, "run-receipt", "view-2", "row-2", runInput));
                        assertTrue(run.get("prompt").toString().contains("RUN may spend money"));
                        assertEquals(1, commands.size(), "SAVE must not dispatch RUN");
                        answer(http, mapper, origin, token, saveId, "Confirm", 409);
                        answer(http, mapper, origin, other, runId, "Confirm", 409);
                        answer(http, mapper, origin, token, runId, confirmRun ? "Confirm" : "Cancel", 200);
                        answer(http, mapper, origin, token, runId, "Confirm", 409);
                        final var result = turn.get(30, TimeUnit.SECONDS);
                        assertEquals(200, result.statusCode(), result.body());
                        final var json = object(mapper, result.body());
                        assertEquals("complete", json.get("status"), result.body());
                        assertEquals(List.of("Task feedback complete."), json.get("assistantTexts"));
                        final var expected = confirmRun
                                ? List.of(
                                        command(
                                                BestieManagement.Action.SAVE,
                                                "save-receipt",
                                                "view-1",
                                                "row-1",
                                                saveInput),
                                        command(
                                                BestieManagement.Action.RUN,
                                                "run-receipt",
                                                "view-2",
                                                "row-2",
                                                runInput))
                                : List.of(command(
                                        BestieManagement.Action.SAVE, "save-receipt", "view-1", "row-1", saveInput));
                        assertEquals(expected, commands, "Only the exact separately confirmed commands may mutate");
                        assertEquals(3, rounds.get());
                        assertEquals(1, lookups.get());
                        assertEquals(
                                Map.of("status", "unavailable"),
                                post(http, mapper, origin, "feedback", token, "{\"requestId\":\"browser-turn\"}", 200));
                        assertEquals(json, post(http, mapper, origin, "send", token, turnInput, 200));
                        assertEquals(3, rounds.get(), "Receipt retry must not replay model work or mutations");
                        assertEquals(expected, commands);

                        final var deniedInput = input(mapper, "denied-draft", "Reject this draft", null);
                        final var denied = post(http, mapper, origin, "send", token, deniedInput, 400);
                        assertEquals(
                                Map.of(
                                        "requestId", "denied-draft",
                                        "status", "rejected",
                                        "sessionId", "",
                                        "assistantTexts", List.of(),
                                        "rejectionReason", "admission-denied"),
                                denied);
                        assertEquals(denied, post(http, mapper, origin, "receipt", token, deniedInput, 400));
                        assertEquals(denied, post(http, mapper, origin, "send", token, deniedInput, 400));
                        assertEquals(2, lookups.get(), "Inspection and same-ID retry must not re-enter admission");
                        assertEquals(3, rounds.get(), "Admission rejection must not call the model");
                    } finally {
                        // Release a pending tool waiter even if an assertion fails before it can answer.
                        credentials.revoke(token);
                        turn.cancel(true);
                    }
                }
            }
        }
    }

    private Message call(
            final JsonMapper mapper,
            final String operation,
            final String receipt,
            final String view,
            final String row,
            final Map<String, Object> input) {
        return Message.assistant(
                "",
                List.of(new ToolCall(
                        receipt,
                        "function",
                        new ToolCall.FunctionCall(
                                "bestie_tasks",
                                mapper.toString(Map.of(
                                        "operation",
                                        operation,
                                        "page",
                                        "tasks",
                                        "target",
                                        "task1",
                                        "expected_revision",
                                        view,
                                        "target_revision",
                                        row,
                                        "request_id",
                                        receipt,
                                        "input",
                                        mapper.toString(input)))),
                        0)));
    }

    private BestieManagement.Command command(
            final BestieManagement.Action action,
            final String receipt,
            final String view,
            final String row,
            final Map<String, Object> input) {
        return new BestieManagement.Command("tasks", action, "task1", view, row, receipt, true, input);
    }

    private void assertShown(
            final JsonMapper mapper, final Map<?, ?> feedback, final BestieManagement.Command command) {
        final var prompt = (String) feedback.get("prompt");
        final var shown = object(mapper, prompt.substring(prompt.indexOf('\n') + 1));
        assertEquals(
                Map.of(
                        "page",
                        command.page(),
                        "action",
                        command.action().name(),
                        "target",
                        command.target(),
                        "expected_revision",
                        command.expectedRevision(),
                        "target_revision",
                        command.targetRevision(),
                        "request_id",
                        command.requestId(),
                        "consent",
                        true,
                        "input",
                        command.input()),
                shown);
    }

    private String input(final JsonMapper mapper, final String id, final String prompt, final String resume) {
        return "{\"requestId\":" + mapper.toString(id) + ",\"prompt\":" + mapper.toString(prompt)
                + ",\"send\":true,\"resume\":" + (resume == null ? "null" : mapper.toString(resume))
                + ",\"project\":\"project\",\"workingDir\":" + mapper.toString(home.toString())
                + ",\"provider\":\"p\",\"model\":\"m\",\"remember\":null,\"profile\":null}";
    }

    private HttpRequest request(final String origin, final String path, final String token, final String body) {
        return HttpRequest.newBuilder(URI.create(origin + "/api/bestie/foreground/" + path))
                .timeout(Duration.ofSeconds(30))
                .header("authorization", token)
                .header("origin", origin)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private Map<?, ?> post(
            final HttpClient http,
            final JsonMapper mapper,
            final String origin,
            final String path,
            final String token,
            final String body,
            final int status)
            throws Exception {
        final var response = http.send(request(origin, path, token, body), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), path + ": " + response.body());
        return object(mapper, response.body());
    }

    private Map<?, ?> object(final JsonMapper mapper, final String json) {
        return assertInstanceOf(Map.class, mapper.fromString(Object.class, json));
    }

    private void answer(
            final HttpClient http,
            final JsonMapper mapper,
            final String origin,
            final String token,
            final String id,
            final String value,
            final int status)
            throws Exception {
        assertEquals(
                Map.of("status", status == 200 ? "accepted" : "unavailable"),
                post(
                        http,
                        mapper,
                        origin,
                        "feedback-answer",
                        token,
                        mapper.toString(Map.of("requestId", "browser-turn", "challengeId", id, "answer", value)),
                        status));
    }

    private Map<?, ?> pending(
            final HttpClient http,
            final JsonMapper mapper,
            final String origin,
            final String token,
            final String previous,
            final CompletableFuture<HttpResponse<String>> turn,
            final AtomicInteger rounds,
            final AtomicInteger lookups,
            final List<BestieManagement.Command> commands)
            throws Exception {
        // A generous ceiling is not a target duration: return as soon as the challenge is published.
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        int polls = 0;
        String lastStatus = "not-polled";
        while (System.nanoTime() - deadline < 0) {
            if (turn.isDone()) {
                final var result = turn.get();
                return fail("Turn ended before publishing a new feedback challenge: HTTP " + result.statusCode() + " "
                        + result.body());
            }
            final Map<?, ?> feedback;
            final var poll = http.sendAsync(
                    request(origin, "feedback", token, "{\"requestId\":\"browser-turn\"}"),
                    HttpResponse.BodyHandlers.ofString());
            try {
                final var response = poll.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                assertEquals(200, response.statusCode());
                feedback = object(mapper, response.body());
            } finally {
                poll.cancel(true);
            }
            polls++;
            lastStatus = feedbackStatus(feedback.get("status"));
            if ("pending".equals(feedback.get("status"))
                    && !feedback.get("challengeId").equals(previous)) {
                return feedback;
            }
            Thread.sleep(5);
        }
        return fail("No new feedback challenge published through HTTP; phase="
                + (previous == null ? "first-save" : "next-run") + "; polls=" + polls + "; lastStatus=" + lastStatus
                + "; turn=" + turn.state() + "; rounds=" + rounds.get() + "; lookups=" + lookups.get()
                + "; commands=" + commands.size());
    }

    @Test
    void feedbackDiagnosticStatusNeverIncludesResponseText() {
        assertEquals("pending", feedbackStatus("pending"));
        assertEquals("unavailable", feedbackStatus("unavailable"));
        assertEquals("other", feedbackStatus(null));
        assertEquals("other", feedbackStatus("credential-or-peer-controlled-text"));
        assertEquals("other", feedbackStatus(Map.of("status", "pending")));
    }

    private static String feedbackStatus(final Object status) {
        if ("pending".equals(status)) {
            return "pending";
        }
        if ("unavailable".equals(status)) {
            return "unavailable";
        }
        return "other";
    }

    private BestieUiResources resources() {
        return new BestieUiResources(new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(final String name) {
                return switch (name) {
                    case "META-INF/bestie/ui/index.html", "META-INF/bestie/ui/viewer.html" ->
                        new ByteArrayInputStream(
                                "<!doctype html><title>Bestie</title>".getBytes(StandardCharsets.UTF_8));
                    default -> null;
                };
            }
        });
    }
}
