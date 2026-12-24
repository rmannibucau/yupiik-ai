/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.cli.internal.CliModule;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieDomainProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieForegroundProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.coordinator.WorkerFixtureModule;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.bestie.ui.BestieCoordinatorPages;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieServicePages;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieForegroundChat;
import io.yupiik.ia.agent.bestie.web.BestieForegroundEndpoints;
import io.yupiik.ia.agent.bestie.web.BestieForegroundReceipts;
import io.yupiik.ia.agent.bestie.web.BestieManagementHttpServer;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.SubagentRunner;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.agent.SubagentSessionOpeningEvent;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.cli.prompt.Prompt;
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
import io.yupiik.ia.agent.core.llm.ProviderConcurrencyGates;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.ToolExecutionPrepare;
import io.yupiik.ia.agent.core.session.BeforeTurnEvent;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.ProviderRouteEvent;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionMetadata;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.session.TurnEvidenceEvent;
import io.yupiik.ia.agent.core.shell.RuntimeAdmissionEvent;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises real core runtime construction and file evidence without a provider transport. */
class BestieForegroundSessionsTest {
    private final SubagentDeliveryBus deliveryBus = new SubagentDeliveryBus();
    private final TestStandardStreams streams = new TestStandardStreams();
    private final ExecutorService gateProbes = Executors.newVirtualThreadPerTaskExecutor();

    @TempDir
    Path temporary;

    private final Instant now = Instant.parse("2026-11-27T00:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private KnowledgePolicy.Destination destination;
    private KnowledgePolicy policy;
    private final ChatSettings settings = new ChatSettings("p", "m", null, null);
    private BestieForegroundRoutes routes;
    private Message scriptedReply;
    private Function<ChatCompletionRequest, Message> scriptedProvider;
    private List<EmbeddedTool> testTools = List.of();
    private int expectedCalls;
    private final AtomicBoolean terminated = new AtomicBoolean(true);
    private final AtomicInteger models = new AtomicInteger();
    private final AtomicInteger constructions = new AtomicInteger();
    private RuntimeContainer container;
    private Instance<JsonMapper> mapperHandle;
    private JsonMapper mapper;
    private BestieJournal foregroundJournal;
    private EventSender foregroundEvents;
    private KnowledgeRecords records;
    private BestieKnowledgeService knowledge;
    private LearningSources sources;
    private BestieKnowledgeAdapter adapter;
    private FileSessionStore store;
    private final BestieExecutions executions = new BestieExecutions();
    private BestieForegroundSessions bridge;
    private BestieForegroundOwnership ownership;
    private ChatClient client;
    private CodingAgentConfiguration configuration;
    private ProviderManager providers;
    private SessionRuntimeFactory factory;
    private ProviderConcurrencyGates gates;
    private BestieForegroundResources resources;
    private final AtomicInteger exchangesClosed = new AtomicInteger();
    private boolean exchangeDrains = true;
    private boolean appendFails;
    private boolean constructionFails;
    private Runnable appendProbe = () -> {};
    private Consumer<TaskSandboxPolicy> foregroundConstruction = policy -> {};
    private TaskToolEvidence localEvidence;
    private List<EmbeddedTool> childControls = List.of();
    private Runnable toolPreparation = () -> {};

    @BeforeEach
    void setup(final TestInfo test) throws Exception {
        container = ConfiguringContainer.of()
                .register(streams)
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) ->
                                bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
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
                .start();
        mapperHandle = container.lookup(JsonMapper.class);
        mapper = mapperHandle.instance();
        temporary = temporary.toRealPath();
        // Literal immutable fixture; never start the application or load user/provider configuration.
        final var compacting =
                test.getTestMethod().orElseThrow().getName().equals("compactsRepeatedlyOnPinnedRouteAfterResume");
        configuration = mapper.fromString(CodingAgentConfiguration.class, """
            {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
             "compaction":{"enabled":%s,"mode":"%s","retriesMaxAttempts":1,"thresholdPercent":45,"keepRecent":2},
             "llm":{"maxIterations":4},"pruning":{},"compression":{},"optimize":{},"todos":{},
             "subagents":{"enabled":true,"maxConcurrent":2},
             "slashcommands":{"btw":{"tools":true,"model":"$forbidden/other","recall":0,"maxTokens":128}},
             "permissions":{"allow":["write_file","edit_file","apply_patch"]},
             "memory":{"mode":"AUTO"},"skills":{"enabled":false,"exclusiveRoots":true,"roots":[]},
             "httpClient":{},"tools":{"parallelReadonly":false},
             "agents":[{"name":"web-persona","prompt":"Trusted web persona prose."}],
             "sandbox":{"enabled":true,"helper":{"executable":"never-launch"},"macOs":{"experimental":false},
               "filesystem":{"allowRead":["${workdir}/fixture.txt"],"allowWrite":["${workdir}"],"denyRead":[],"denyWrite":[]},
               "network":{"allowedDomains":[]},"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
               "unix":{"socketBridges":[]}},
             "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
               "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":%d,"outputTokens":1024,
               "subagents":{"maxDepth":2}}]}}
            """.formatted(
                        temporary, temporary, compacting, compacting ? "LLM" : "NO_LLM", compacting ? 4096 : 32000));
        providers = new ProviderManager(configuration, mapper);
        routes = new BestieForegroundRoutes(providers, mapper);
        destination = routes.destination(settings);
        policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "foreground",
                "1",
                List.of(destination),
                true,
                true,
                Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
        foregroundJournal = new BestieJournal(temporary.resolve("state/journal"));
        records = new KnowledgeRecords(foregroundJournal, mapper);
        knowledge = new BestieKnowledgeService(records);
        sources = new LearningSources(records, mapper);
        ownership = new BestieForegroundOwnership(temporary, foregroundJournal, mapper);
        adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
        store = new FileSessionStore(configuration, mapper, clock) {
            @Override
            public void append(final String id, final SessionEntry entry) {
                appendProbe.run();
                final var source = sources.all().stream()
                        .filter(s -> s.session().equals(id))
                        .findFirst()
                        .orElseThrow();
                assertTrue(
                        source.boundaries()
                                .containsKey(LearningSources.recordDigest(entry.role(), (String) entry.content())),
                        "Exposure must be durable before the transcript entry becomes visible");
                if (appendFails) {
                    throw new IllegalStateException("append failed");
                }
                super.append(id, entry);
            }
        };
        client = new ChatClient(configuration, mapper, providers, clock, null) {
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
                models.incrementAndGet();
                if (scriptedProvider != null) {
                    return scriptedProvider.apply(request);
                }
                if (scriptedReply != null) {
                    assertEquals(settings, request.settings());
                    assertEquals("m", request.model());
                    return scriptedReply;
                }
                throw new AssertionError("Foreground lifecycle must not call a model");
            }
        };
        factory =
                new SessionRuntimeFactory(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        deliveryBus,
                        client,
                        ToolRegistry.isolated(List.of()),
                        new ToolExecutionService(
                                configuration,
                                new EventSender(new Emitter() {
                                    @Override
                                    public <T> void emit(final T event) {
                                        if (event instanceof ToolExecutionPrepare) {
                                            toolPreparation.run();
                                        }
                                    }
                                }),
                                List.of()),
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
                        executionEvents(),
                        clock,
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null) {
                    @Override
                    public SessionRuntime create(
                            final String key, final String id, final Path workdir, final Boolean sandbox) {
                        constructions.incrementAndGet();
                        executions.foreground(id).checkActive();
                        final var pinId = (String) records.latest("foreground-runtime", id, Map.class)
                                .orElseThrow()
                                .get("pin");
                        assertEquals(pinId, knowledge.loadPin(pinId).id());
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> executions.foreground(id).turn("other-session", "turn"));
                        if (constructionFails) {
                            throw new IllegalStateException("construction failed");
                        }
                        return super.create(key, id, ToolRegistry.isolated(testTools), workdir, sandbox);
                    }

                    @Override
                    public SessionRuntime createForegroundLocal(
                            final String id,
                            final ChatClient client,
                            final String persona,
                            final List<EmbeddedTool> tools,
                            final TaskSandboxPolicy policy,
                            final Runnable authorizeTool,
                            final TaskToolEvidence evidence) {
                        foregroundConstruction.accept(policy);
                        localEvidence = evidence;
                        return super.createForegroundLocal(id, client, persona, tools, policy, authorizeTool, evidence);
                    }

                    @Override
                    public SessionRuntime createForegroundConversation(
                            final String id, final Path workdir, final ChatClient client, final String persona) {
                        constructions.incrementAndGet();
                        assertNotNull(records.latest("foreground-runtime", id, Map.class)
                                .orElseThrow()
                                .get("pin"));
                        return super.createForegroundConversation(id, workdir, client, persona);
                    }
                };
        gates = new ProviderConcurrencyGates(configuration);
        resources = new BestieForegroundResources(client, configuration, mapper, providers, clock, gates, factory) {
            @Override
            protected Exchange openExchange() {
                return new Exchange() {
                    private boolean closed;

                    @Override
                    public ChatClient client() {
                        return client;
                    }

                    @Override
                    public void close() {
                        exchangesClosed.incrementAndGet();
                        closed = exchangeDrains;
                    }

                    @Override
                    public boolean terminated() {
                        return closed;
                    }
                };
            }
        };
        bridge = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                (id, generation, selected, knowledge) ->
                        factory.create(id, id, selected.workdir(), selected.sandboxOverride()),
                store,
                (session, generation) -> terminated.get(),
                clock,
                routes,
                executions);
    }

    @AfterEach
    void close() throws InterruptedException {
        gateProbes.shutdownNow();
        assertTrue(gateProbes.awaitTermination(15, TimeUnit.SECONDS), "Admission probes did not terminate");
        deliveryBus.close();
        assertEquals(expectedCalls, models.get());
        if (client != null) {
            client.close();
        }
        if (adapter != null) {
            adapter.close();
        }
        if (mapperHandle != null) {
            mapperHandle.close();
        }
        if (container != null) {
            container.close();
        }
    }

    @Test
    void activityReadsActualForegroundScopeDuringProviderAndAfterDrainWithoutActivation() throws Exception {
        final var observations = new BestieActivityOwners(clock);
        observations.foreground(resources::activitySnapshot);
        final var before = records.revision();
        assertTrue(((List<?>) observations.snapshot().get("foreground")).isEmpty());
        assertEquals(before, records.revision());
        assertEquals(0, models.get());
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                resources::create,
                store,
                resources,
                clock,
                routes,
                executions);
        final var entered = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        expectedCalls = 1;
        scriptedProvider = request -> {
            entered.complete(null);
            release.join();
            return Message.assistant("Synthetic provider response.", List.of());
        };
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var frontend = new BestieForegroundFrontend(
                    sessions, new TurnRunner(noIndexing(), executor, null), store, resources, null, null);
            try (final var attachment = frontend.open(
                    new BestieForegroundFrontend.Admission(setup(true), selection(), null), null, output(), input())) {
                final var running =
                        attachment.submit("Explicit human turn.", () -> false).toCompletableFuture();
                try {
                    entered.get(15, TimeUnit.SECONDS);
                    final var revision = records.revision();
                    final var scope = resources.activitySnapshot().getFirst();
                    assertEquals(attachment.id(), scope.get("sessionId"));
                    assertEquals("active", scope.get("status"));
                    assertEquals("provider-or-transport-drain", scope.get("stage"));
                    assertEquals("p", scope.get("provider"));
                    assertEquals("m", scope.get("model"));
                    assertEquals(32000, scope.get("contextTokenLimit"));
                    assertEquals(1024, scope.get("outputTokenLimit"));
                    assertNull(scope.get("heartbeatAt"));
                    assertEquals(1, scope.get("ownedTransports"));
                    observations.snapshot();
                    assertEquals(revision, records.revision());
                    assertEquals(1, models.get());
                } finally {
                    release.complete(null);
                }
                assertTrue(running.get(15, TimeUnit.SECONDS));
                assertEquals("idle", resources.activitySnapshot().getFirst().get("status"));
                assertEquals(0, resources.activitySnapshot().getFirst().get("ownedTransports"));
            } finally {
                release.complete(null);
            }
            assertTrue(resources.activitySnapshot().isEmpty());
        }
    }

    @Test
    void compactsRepeatedlyOnPinnedRouteAfterResume() throws Exception {
        final var projectConfiguration = temporary.resolve(".yca/configuration.json");
        assertFalse(Files.exists(projectConfiguration.getParent()));
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                resources::create,
                store,
                resources,
                clock,
                routes,
                executions);
        final var digests = new AtomicInteger();
        scriptedProvider = request -> {
            assertEquals(settings, request.settings());
            assertEquals("m", request.model());
            if (request.messages().stream()
                    .anyMatch(message ->
                            String.valueOf(message.content()).startsWith("You are a context summarization agent."))) {
                assertTrue(request.tools() == null || request.tools().isEmpty());
                assertFalse(Boolean.TRUE.equals(request.stream()));
                return Message.assistant(
                        "## Objective\nPreserve the task state " + digests.incrementAndGet(), List.of());
            }
            return Message.assistant("Checks are still in progress. ".repeat(75), List.of());
        };
        final String id;
        try (final var session = sessions.openNew(setup(true), selection(), null)) {
            id = session.id();
            for (int i = 0; i < 10; i++) {
                final var turn = session.beginTurn();
                turn.runtime()
                        .loop()
                        .run(
                                "Continue checking the fixture. ".repeat(50) + i,
                                null,
                                id,
                                store.load(id),
                                () -> false,
                                null,
                                null,
                                turn.id());
                session.finishTurn(turn);
                expectedCalls = models.get();
            }
        }
        final var before = digests.get();
        assertTrue(before >= 2, "Expected repeated summaries before resume");
        assertFalse(Files.exists(projectConfiguration.getParent()));
        Files.createDirectory(projectConfiguration.getParent());
        final var ignored = "{\"compaction\":{\"enabled\":false}}";
        Files.writeString(projectConfiguration, ignored);
        try (final var session = sessions.resume(id, selection())) {
            for (int i = 0; i < 6; i++) {
                final var turn = session.beginTurn();
                turn.runtime()
                        .loop()
                        .run(
                                "Review the next fixture. ".repeat(50) + i,
                                null,
                                id,
                                store.load(id),
                                () -> false,
                                null,
                                null,
                                turn.id());
                session.finishTurn(turn);
                expectedCalls = models.get();
            }
        }
        assertTrue(digests.get() > before, "Resumed conversation should continue compacting");
        assertEquals(ignored, Files.readString(projectConfiguration));
        assertEquals(models.get(), exchangesClosed.get());
        assertTrue(resources.activitySnapshot().isEmpty());
    }

    @Test
    void evidenceAppendHoldsHomeGateThroughStoreWriteAndCannotResurrectAfterPurge() {
        remember("Use focused tests.");
        final var item = knowledge.current().keySet().iterator().next();
        final var journal = new BestieJournal(temporary.resolve("state/journal"));
        final var gate = new ServiceAdmissionGate(temporary, journal, mapper);
        appendProbe = () -> assertFalse(
                probeOnAnotherThread(() -> {
                    try (final var ignored = new ServiceAdmissionGate(temporary, journal, mapper).tryExclusive()) {
                        assertNotNull(ignored);
                        return true;
                    } catch (final IllegalStateException busy) {
                        return false;
                    }
                }),
                "Exposure and the physical append must retain the same private-home exclusion");
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            final var turn = session.beginTurn();
            final var entry =
                    mapper.fromString(SessionEntry.class, "{\"role\":\"assistant\",\"content\":\"Derived advice\"}");
            session.appendEvidence(turn, entry);
            final var management = new BestieKnowledgeManagementService(
                    records, knowledge, sources, () -> {}, new BestieOwnedSessionPurge(records, gate));
            assertThrows(
                    IllegalStateException.class,
                    () -> management.forget(
                            new BestieKnowledgeManagementService.OwnerIntent("forget", "owner-forget"),
                            records.revision(),
                            item));
            final var revision = records.revision();
            assertThrows(RuntimeException.class, () -> session.appendEvidence(turn, entry));
            assertEquals(revision, records.revision(), "A fenced writer must not publish another exposure");
            assertTrue(records.entries("knowledge-management-receipt").isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETIONS", "RESPONSES", "ANTHROPIC", "CODEX", "OPENCODE_FREE", "AUTO"})
    void foregroundAdmitsSharedDialectsWithAlternateModelsAndDefaultBudgets(final String flavor) {
        final var config = mapper.fromString(CodingAgentConfiguration.class, """
                {"provider":{"providers":[{"id":"p","model":"provider-default","api":"%s",
                  "baseUrl":"https://example.invalid/v1"}]}}
                """.formatted(flavor));
        try (final var client = new ChatClient() {}) {
            final var resources = new BestieForegroundResources(
                    client, config, mapper, new ProviderManager(config, mapper), clock, null, null);
            assertDoesNotThrow(() -> resources.validate(selection()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"open", "append", "close", "nested-open", "nested-append", "nested-close"})
    void childEvidenceWaitsForContestedForegroundAppend(final String scenario) throws Exception {
        remember("Inherited child context.");
        final var children = new BestieChildSessions(
                records, knowledge, sources, store, mapper, clock, foregroundConfiguration(), profile(), executions);
        final var histories = new ArrayList<SubagentSessionHook.History>();
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            final var turn = session.beginTurn();
            BestieOwnedSessionPurge.forFileStore(
                            records, foregroundEvidence(turn).serviceGate(), store)
                    .createdForeground(session.id(), turn.generation());
            BestieChildSessions.ChildState authority = null;
            var parent = session.id();
            final var depth = scenario.startsWith("nested-") ? 3 : 1;
            SubagentSessionHook.Origin origin = null;
            for (var i = 0; i < depth; i++) {
                final var runtime = "contested-child-" + i;
                authority = authority == null
                        ? foregroundEvidence(turn).child(runtime, "child-turn-" + i)
                        : authority.child(runtime, "child-turn-" + i);
                origin = new SubagentSessionHook.Origin(
                        parent,
                        runtime,
                        "child-turn-" + i,
                        temporary,
                        settings,
                        i == 0 ? turn.id() : "child-turn-" + (i - 1));
                if (i < depth - 1 || !scenario.endsWith("open")) {
                    histories.add(children.open(origin, authority));
                }
                parent = runtime;
            }
            final var retainedOrigin = origin;
            final var retainedAuthority = authority;
            final var target = histories.isEmpty() ? null : histories.getLast();
            final var entered = new CompletableFuture<Void>();
            final var release = new CompletableFuture<Void>();
            appendProbe = () -> {
                entered.complete(null);
                release.join();
            };
            final var parentWrite = gateProbes.submit(() -> session.appendEvidence(turn, text("Parent advice.")));
            final long revision;
            final int registrations;
            final var finished = new CompletableFuture<Void>();
            final var child = Thread.ofVirtual().unstarted(() -> {
                try {
                    if (scenario.endsWith("open")) {
                        histories.add(children.open(retainedOrigin, retainedAuthority));
                    } else if (scenario.endsWith("append")) {
                        target.append(text("Child advice."));
                    } else {
                        target.close();
                    }
                    finished.complete(null);
                } catch (final Throwable failure) {
                    finished.completeExceptionally(failure);
                }
            });
            try {
                // Parent owns the real home gate through the physical transcript append.
                entered.get(15, TimeUnit.SECONDS);
                revision = records.revision();
                registrations = sources.all().size();
                child.start();
                // Observe an actually parked contender, not a scheduling delay or a negative timeout.
                // The deadline is only a deadlock guard; it is never evidence of exclusion.
                final var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (!finished.isDone()
                        && child.getState() != Thread.State.TIMED_WAITING
                        && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertFalse(finished.isDone(), "Child evidence escaped the parent's admission exclusion: " + scenario);
                assertEquals(
                        Thread.State.TIMED_WAITING, child.getState(), "Child must reach bounded admission contention");
                assertEquals(
                        revision,
                        records.revision(),
                        "No child source, exposure or closure may publish while parent holds admission");
                assertEquals(registrations, sources.all().size());
            } finally {
                release.complete(null);
                if (child.getState() != Thread.State.NEW) {
                    assertTrue(child.join(Duration.ofSeconds(15)), "Child evidence did not finish after release");
                }
                parentWrite.get(15, TimeUnit.SECONDS);
            }
            finished.get(15, TimeUnit.SECONDS);
            assertTrue(
                    records.revision() > revision,
                    "The admitted child operation must publish after the parent releases admission");
            assertEquals("Parent advice.", store.load(session.id()).getLast().content());
            final var source = sources.all().getLast();
            assertEquals(LearningSources.Purpose.SUBAGENT, source.purpose());
            assertTrue(source.inherited().inheritedReferences().stream().anyMatch(ref -> ref.contains(session.id())));
            if (scenario.endsWith("append")) {
                assertEquals(
                        "Child advice.", store.load(source.session()).getLast().content());
                assertTrue(sources.get(source.id())
                        .boundaries()
                        .containsKey(LearningSources.recordDigest("assistant", "Child advice.")));
            } else if (scenario.endsWith("close")) {
                assertTrue(records.latest("child-transcript-closed", source.session(), Map.class)
                        .isPresent());
            } else {
                assertEquals(registrations + 1, sources.all().size());
            }
            for (final var history : histories.reversed()) {
                history.close();
            }
            session.finishTurn(turn);
        } finally {
            for (final var history : histories.reversed()) {
                history.close();
            }
        }
    }

    @Test
    void setupRegistersOnlyRealForegroundAndAppendsRuntimeOwnedExposureAtExactDigest() throws Exception {
        final var memory = remember("Use focused tests.");
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            assertEquals(settings, BestieForegroundPresets.resolve(store, session.id(), null, null));
            assertEquals(0, models.get(), "Persisting the selected route must not call a provider");
            final var registration = sources.get(session.sourceId());
            assertEquals(LearningSources.Purpose.FOREGROUND, registration.purpose());
            assertFalse(registration.historical());
            assertFalse(registration.inherited().independentWitness());
            assertTrue(registration.boundaries().isEmpty());
            final var turn = session.beginTurn();
            final var access = access(turn);
            assertEquals(1, turn.pin().documents().size());
            assertEquals(memory, turn.pin().documents().getFirst().id());
            gateProbes
                    .submit(() -> {
                        foregroundEvidence(turn).checkActive();
                        assertTrue(access.memory(false, temporary).contains("Use focused tests."));
                        session.appendEvidence(
                                turn, SessionEntry.of(clock.millis(), "assistant", "Checked the tests.", null, null));
                    })
                    .get(15, TimeUnit.SECONDS);
            final var digest = LearningSources.recordDigest("assistant", "Checked the tests.");
            final var boundary = sources.get(session.sourceId()).boundaries().get(digest);
            assertEquals(List.of(memory + "@" + turn.pin().catalogRevision()), boundary.catalogVersions());
            assertEquals(session.id(), boundary.session());
            assertEquals(turn.id(), boundary.turn());
            assertFalse(boundary.independentWitness());
            final var read =
                    sources.currentSnapshot(session.sourceId(), Instant.now().plusSeconds(2), Duration.ZERO);
            assertEquals(1, read.records().size());
            assertEquals(boundary, read.records().getFirst().exposure());
            assertThrows(IllegalArgumentException.class, session::beginTurn);
            assertThrows(IllegalArgumentException.class, () -> session.refresh(selection(), null));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> session.appendEvidence(
                            turn,
                            SessionEntry.of(
                                    clock.millis(),
                                    "assistant",
                                    "forged metadata",
                                    null,
                                    null,
                                    null,
                                    Map.of("independentWitness", true))));
            session.finishTurn(turn);
            assertThrows(IllegalArgumentException.class, () -> access.memory(false, temporary));
            assertThrows(IllegalArgumentException.class, () -> session.appendEvidence(turn, text("stale")));
            assertThrows(IllegalArgumentException.class, () -> session.finishTurn(turn));
        }
    }

    @Test
    void trackingOnlyRetainsScopeCanonicalContextAndRevocationWithoutLearning() {
        remember("Use focused tests.");
        final String id;
        final String source;
        try (final var session = bridge.openNew(null, selection(), null)) {
            id = session.id();
            source = session.sourceId();
            assertEquals(new BestieForegroundSessions.ResumeScope("project", temporary), bridge.resumeScope(id));
            final var turn = session.beginTurn();
            assertTrue(access(turn).memory(false, temporary).contains("Use focused tests."));
            session.appendEvidence(turn, text("Tracked, not learned."));
            session.finishTurn(turn);
            final var trace = sources.get(source);
            assertFalse(trace.eligible());
            assertTrue(trace.policy().bindings().containsAll(policy.bindings()));
            assertTrue(
                    trace.boundaries().containsKey(LearningSources.recordDigest("assistant", "Tracked, not learned.")));
            assertTrue(sources.discover(clock.instant().plusSeconds(5), Duration.ZERO)
                    .snapshots()
                    .isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> sources.eligibility(
                            KnowledgeRecords.transaction(), records.revision(), source, true, "enabled", policy));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> sources.importHistorical(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            setup(true),
                            store.dir(),
                            id,
                            "project"));
        }
        try (final var resumed = bridge.resume(id, selection())) {
            assertEquals(source, resumed.sourceId());
            assertEquals("Tracked, not learned.", store.load(id).getLast().content());
            final var turn = resumed.beginTurn();
            assertTrue(access(turn).memory(false, temporary).contains("Use focused tests."));
            sources.revoke(KnowledgeRecords.transaction(), records.revision(), source);
            assertThrows(IllegalArgumentException.class, () -> access(turn).memory(false, temporary));
            assertThrows(IllegalArgumentException.class, () -> resumed.appendEvidence(turn, text("Denied")));
            resumed.finishTurn(turn);
        }
        assertThrows(IllegalArgumentException.class, () -> bridge.resume(id, selection()));
    }

    @Test
    void disabledSetupAndLegacyOrHistoricalSessionsCannotBecomeForeground() {
        assertThrows(IllegalArgumentException.class, () -> bridge.openNew(setup(false), selection(), null));
        assertTrue(sources.all().isEmpty());
        assertEquals(0, constructions.get());
        assertThrows(IllegalArgumentException.class, () -> bridge.resumeScope("legacy"));
        assertThrows(IllegalArgumentException.class, () -> bridge.resume("legacy", selection()));
        sources.importHistorical(
                KnowledgeRecords.transaction(), records.revision(), setup(true), store.dir(), "historical", "project");
        assertThrows(IllegalArgumentException.class, () -> bridge.resume("historical", selection()));
        assertEquals(1, sources.all().size());
        assertTrue(sources.all().getFirst().historical());
        assertEquals(0, constructions.get());
    }

    @Test
    @SuppressWarnings("try") // Explicit close and retained-access fencing are the behavior under test.
    void fixedPinRefreshAndResumeReplaceRuntimeAndNeverCarryHumanIntent() {
        try (final var session = bridge.openNew(
                setup(true),
                selection(),
                new BestieKnowledgeService.HumanInstruction("human", "First instruction.", "project"))) {
            final var first = session.beginTurn();
            final var original = first.pin();
            assertEquals("saved", access(first).write(false, "First instruction.", temporary));
            session.finishTurn(first);
            assertThrows(
                    IllegalArgumentException.class, () -> access(first).write(false, "First instruction.", temporary));
            final var second = session.beginTurn();
            assertSame(first.runtime(), second.runtime());
            assertSame(original, second.pin());
            assertNotEquals(first.id(), second.id());
            assertEquals(
                    "rejected: inferred learning is off", access(second).write(false, "First instruction.", temporary));
            assertEquals(0, second.pin().documents().size());
            session.finishTurn(second);
            session.refresh(
                    selection(), new BestieKnowledgeService.HumanInstruction("human", "New instruction.", "project"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> foregroundEvidence(first).checkActive());
            final var third = session.beginTurn();
            assertNotSame(first.runtime(), third.runtime());
            assertNotEquals(original.id(), third.pin().id());
            assertTrue(access(third).memory(false, temporary).contains("First instruction."));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> executions.foreground(session.id()).turn(session.id(), first.id()));
            assertEquals("saved", access(third).write(false, "New instruction.", temporary));
            session.finishTurn(third);
            final var id = session.id();
            session.close();
            try (final var resumed = bridge.resume(id, selection())) {
                final var next = resumed.beginTurn();
                assertNotSame(third.runtime(), next.runtime());
                assertNotEquals(third.pin().id(), next.pin().id());
                assertEquals(
                        "rejected: inferred learning is off", access(next).write(false, "New instruction.", temporary));
                resumed.finishTurn(next);
            }
        }
    }

    @Test
    @SuppressWarnings("try") // Verify that another attached session cannot reuse a closed owner.
    void crossSessionPinTurnAndProjectMisuseAreRejected() {
        try (final var first = bridge.openNew(setup(true), selection(), null);
                final var second = bridge.openNew(setup(true), selection(), null)) {
            final var a = first.beginTurn();
            final var b = second.beginTurn();
            assertNotEquals(a.pin().id(), b.pin().id());
            assertThrows(IllegalArgumentException.class, () -> second.appendEvidence(a, text("forged")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> executions.foreground(first.id()).turn(first.id(), b.id()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> executions.foreground(first.id()).turn(second.id(), "forged"));
            first.finishTurn(a);
            second.finishTurn(b);
            assertThrows(IllegalStateException.class, () -> bridge.resume(first.id(), selection()));
            final var id = first.id();
            first.close();
            final var wrong = new BestieForegroundSessions.Selection(
                    temporary, "other-project", destination, policy, "", Set.of(), 24000, null, settings, null);
            assertThrows(IllegalArgumentException.class, () -> bridge.resume(id, wrong));
            assertThrows(IllegalStateException.class, () -> bridge.resume(id, selection()));
            // The rejected project admission acquired generation 2 but never called our runtime factory.
            assertEquals(2, constructions.get());
            ownership.reconcile(
                    id,
                    2,
                    (session, generation) ->
                            session.equals(id) && generation == 2 && constructions.get() == 2 && models.get() == 0);
            try (final var resumed = bridge.resume(id, selection())) {
                assertEquals(id, resumed.id());
            }
        }
    }

    @Test
    @SuppressWarnings("try") // Revocation must survive explicit close as well as automatic cleanup.
    void revocationFencesCachedRuntimeAndEvidence() {
        final var document = remember("Original guidance.");
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            final var turn = session.beginTurn();
            knowledge.forget(KnowledgeRecords.transaction(), records.revision(), document);
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> foregroundEvidence(turn).checkActive());
            assertThrows(
                    BestieJournal.JournalException.class, () -> session.appendEvidence(turn, text("must not append")));
            assertTrue(store.load(session.id()).isEmpty());
            session.finishTurn(turn);
            session.refresh(selection(), null);
            final var fresh = session.beginTurn();
            assertTrue(fresh.pin().documents().isEmpty());
            sources.eligibility(
                    KnowledgeRecords.transaction(), records.revision(), session.sourceId(), false, "2", policy);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> foregroundEvidence(fresh).checkActive());
            assertThrows(IllegalArgumentException.class, () -> session.appendEvidence(fresh, text("revoked")));
            session.finishTurn(fresh);
            assertThrows(IllegalArgumentException.class, session::beginTurn);
            final var id = session.id();
            session.close();
            assertThrows(IllegalArgumentException.class, () -> bridge.resume(id, selection()));
        }
    }

    @Test
    void failedAppendIsConservativelyLabelledAndUnconfirmedTerminationBlocksResume() {
        final var session = bridge.openNew(setup(true), selection(), null);
        final var previous = executions.foreground(session.id());
        final var turn = session.beginTurn();
        appendFails = true;
        assertThrows(IllegalStateException.class, () -> session.appendEvidence(turn, text("failed append")));
        assertTrue(store.load(session.id()).isEmpty());
        assertTrue(sources.get(session.sourceId())
                .boundaries()
                .containsKey(LearningSources.recordDigest("assistant", "failed append")));
        terminated.set(false);
        assertThrows(IllegalStateException.class, () -> session.finishTurn(turn));
        assertThrows(IllegalArgumentException.class, session::close); // Still fenced, but cleanup remains retryable.
        assertSame(previous, executions.foreground(session.id()));
        assertThrows(IllegalArgumentException.class, previous::checkActive);
        assertThrows(IllegalStateException.class, () -> bridge.resume(session.id(), selection()));
        ownership.reconcile(session.id(), 1, (id, generation) -> true);
        terminated.set(true);
        try (final var resumed = bridge.resume(session.id(), selection())) {
            assertEquals(session.id(), resumed.id());
            assertNotSame(previous, executions.foreground(resumed.id()));
            executions.foreground(resumed.id()).checkActive();
        }
        assertNull(executions.foreground(session.id()));
    }

    @Test
    void failedConstructionReleasesOwnershipWithoutImportingOrSpending() {
        constructionFails = true;
        assertThrows(IllegalStateException.class, () -> bridge.openNew(setup(true), selection(), null));
        final var source = sources.all().getFirst();
        assertEquals(LearningSources.Purpose.FOREGROUND, source.purpose());
        assertThrows(IllegalStateException.class, () -> bridge.resume(source.session(), selection()));
        // This fixture throws before super.create: no runtime or transport was created for generation 1.
        assertEquals(1, constructions.get());
        ownership.reconcile(
                source.session(),
                1,
                (session, generation) -> session.equals(source.session())
                        && generation == 1
                        && constructions.get() == 1
                        && models.get() == 0);
        constructionFails = false;
        try (final var session = bridge.resume(source.session(), selection())) {
            assertEquals(source.id(), session.sourceId());
        }
    }

    private LearningSources.Setup setup(final boolean enabled) {
        return new LearningSources.Setup("sessions", "1", policy, enabled, true);
    }

    @Test
    void explicitReadCeilingUsesProductionConfinementAndRetainsItsPin(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        Files.writeString(workspace.resolve("fixture.txt"), "production confined content");
        final var ceiling = new AtomicReference<>(List.of("read"));
        final var scoped = readResources(ceiling::get, scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var call = new ToolCall(
                "confined-read", "function", new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"), 0);
        expectedCalls = 3;
        scriptedProvider = request -> {
            assertEquals(
                    List.of("read"),
                    request.tools().stream().map(t -> t.function().name()).toList());
            if (models.get() == 1) {
                return Message.assistant("", List.of(call));
            }
            assertTrue(request.messages().stream()
                    .anyMatch(m ->
                            "tool".equals(m.role()) && m.content().toString().contains("production confined content")));
            return Message.assistant("Read complete.", List.of());
        };
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertTrue(turn.runtime().sandbox().enabled());
            assertEquals(AgentMode.PLAN, turn.runtime().permissions().mode());
            turn.runtime()
                    .loop()
                    .run("Read fixture.", null, session.id(), List.of(), () -> false, null, null, turn.id());
            session.finishTurn(turn);
            assertEquals(
                    List.of("user", "assistant", "tool", "assistant"),
                    store.load(session.id()).stream().map(Message::role).toList());
            final var next = session.beginTurn();
            assertSame(turn.runtime(), next.runtime());
            turn.runtime()
                    .loop()
                    .run("Continue.", null, session.id(), store.load(session.id()), () -> false, null, null, next.id());
            session.finishTurn(next);
            ceiling.set(List.of());
            final var revoked = session.beginTurn();
            final var rejected = revoked.runtime()
                    .loop()
                    .run(
                            "Do not send.",
                            null,
                            session.id(),
                            store.load(session.id()),
                            () -> false,
                            null,
                            null,
                            revoked.id());
            assertNull(rejected);
            assertEquals(3, models.get(), "A changed ceiling must reject before any provider dispatch");
            session.finishTurn(revoked);
            ceiling.set(List.of("read"));
            final var restored = session.beginTurn();
            assertNull(restored.runtime()
                    .loop()
                    .run(
                            "Do not revive.",
                            null,
                            session.id(),
                            store.load(session.id()),
                            () -> false,
                            null,
                            null,
                            restored.id()));
            assertEquals(3, models.get(), "Restoring old settings must not revive the observed revoked generation");
            session.finishTurn(restored);
        }
    }

    @Test
    void foregroundToolConfigurationCannotEnableUnknownOrDuplicateAuthority() {
        final var config = mapper.fromString(
                BestieExecutionConfiguration.class, "{\"foregroundTools\":[\"read\",\"glob\",\"grep\"]}");
        assertEquals(List.of("read", "glob", "grep"), config.foregroundTools());
        assertThrows(
                UnsupportedOperationException.class,
                () -> config.foregroundTools().add("bash"));
        assertEquals(
                List.of(),
                mapper.fromString(BestieExecutionConfiguration.class, "{}").foregroundTools());
        assertEquals(
                List.of("spawn_subagent"),
                mapper.fromString(BestieExecutionConfiguration.class, "{\"foregroundTools\":[\"spawn_subagent\"]}")
                        .foregroundTools());
        for (final var names : List.of("[\"bash\"]", "[\"cancel_subagent\"]", "[\"read\",\"read\"]")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> mapper.fromString(BestieExecutionConfiguration.class, "{\"foregroundTools\":" + names + "}"));
        }
    }

    @Test
    void confinedReadCannotFollowWorkspaceSymlinkIntoControllerHome(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var secret = Files.writeString(temporary.resolve("controller-secret"), "must-not-leak");
        Files.createSymbolicLink(workspace.resolve("fixture.txt"), secret);
        final var scoped = readResources(() -> List.of("read"), scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var call = new ToolCall(
                "denied-read", "function", new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"), 0);
        expectedCalls = 2;
        scriptedProvider = request ->
                models.get() == 1 ? Message.assistant("", List.of(call)) : Message.assistant("Denied read.", List.of());
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            turn.runtime()
                    .loop()
                    .run("Read fixture.", null, session.id(), List.of(), () -> false, null, null, turn.id());
            session.finishTurn(turn);
            final var result = store.load(session.id()).stream()
                    .filter(m -> "tool".equals(m.role()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(true, result.others().get("is_error"));
            assertFalse(result.content().toString().contains("must-not-leak"));
            assertEquals("must-not-leak", Files.readString(secret));
        }
    }

    @Test
    void foregroundReadCeilingCannotExposeControllerHome() {
        final var scoped = readResources(() -> List.of("read"), temporary);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        assertThrows(IllegalArgumentException.class, () -> sessions.openNew(setup(true), selection(), null));
    }

    @Test
    void failedReadPolicyConstructionRemovesOnlyItsFreshEmptyScratch(@TempDir final Path workspace) throws Exception {
        final var preserved = Files.writeString(workspace.resolve("preserved"), "unrelated");
        final var scoped = readResources(() -> List.of("read"), workspace);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        assertThrows(IllegalArgumentException.class, () -> sessions.openNew(setup(true), selected, null));
        try (final var paths = Files.list(workspace)) {
            assertEquals(List.of(preserved), paths.toList());
        }
    }

    @Test
    void failedReadRuntimeConstructionRemovesOnlyItsFreshEmptyScratch(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var sibling = Files.createDirectory(scratchRoot.resolve("admitted-sibling"));
        final var preserved = Files.writeString(sibling.resolve("preserved"), "unrelated");
        final var allocated = new AtomicReference<Path>();
        final var failure = new IllegalStateException("runtime construction failed");
        foregroundConstruction = policy -> {
            allocated.set(policy.scratch());
            assertTrue(Files.isDirectory(policy.scratch()));
            throw failure;
        };
        final var scoped = readResources(() -> List.of("read"), scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);

        assertSame(
                failure,
                assertThrows(IllegalStateException.class, () -> sessions.openNew(setup(true), selected, null)));
        assertNotNull(allocated.get(), "Failure must occur after successful policy construction");
        assertFalse(Files.exists(allocated.get()));
        assertEquals(0, failure.getSuppressed().length);
        assertEquals("unrelated", Files.readString(preserved));
        try (final var paths = Files.list(scratchRoot)) {
            assertEquals(List.of(sibling), paths.toList());
        }
    }

    @Test
    void failedReadRuntimeConstructionPreservesNonemptyScratchAndSuppressesCleanupError(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var allocated = new AtomicReference<Path>();
        final var failure = new IllegalStateException("runtime construction failed");
        foregroundConstruction = policy -> {
            allocated.set(policy.scratch());
            try {
                Files.writeString(policy.scratch().resolve("retained"), "do not delete recursively");
            } catch (final IOException error) {
                throw new UncheckedIOException(error);
            }
            throw failure;
        };
        final var scoped = readResources(() -> List.of("read"), scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);

        assertSame(
                failure,
                assertThrows(IllegalStateException.class, () -> sessions.openNew(setup(true), selected, null)));
        assertNotNull(allocated.get());
        assertEquals(1, failure.getSuppressed().length);
        assertInstanceOf(DirectoryNotEmptyException.class, failure.getSuppressed()[0]);
        assertEquals(
                "do not delete recursively", Files.readString(allocated.get().resolve("retained")));
    }

    @Test
    void ceilingRevokedWhileOpeningPrivateExchangeRejectsBeforeProviderTransmission(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var ceiling = new AtomicReference<>(List.of("read"));
        final var scoped = readResources(ceiling::get, scratchRoot, () -> ceiling.set(List.of()));
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertNull(turn.runtime()
                    .loop()
                    .run("Do not transmit.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            assertEquals(0, models.get());
            session.finishTurn(turn);
        }
    }

    private BestieForegroundResources readResources(final Supplier<List<String>> ceiling, final Path scratchRoot) {
        return readResources(ceiling, scratchRoot, () -> {});
    }

    private BestieConfigurationService admissionConfiguration() {
        final var base = temporary.resolve("ordinary");
        final var service = new BestieConfigurationService(
                new BestieProductProfile(
                        base, base.resolve("configuration.json"), temporary, temporary.resolve("configuration.json")),
                mapper,
                new BestieRuntimeConfiguration(temporary.toString(), configuration.memory(), configuration.skills()));
        service.importOverlay(
                service.resolve().snapshot().revision(),
                "{\"bestie\":{\"execution\":{\"foregroundTools\":[\"read\"]}}}");
        return service;
    }

    @Test
    void configurationPublicationAndIdempotentRecoveryHoldTheHomeAdmissionGate() {
        final var base = temporary.resolve("ordinary");
        final var writing = new AtomicBoolean();
        final var checked = new AtomicInteger();
        final var service =
                new BestieConfigurationService(
                        new BestieProductProfile(
                                base,
                                base.resolve("configuration.json"),
                                temporary,
                                temporary.resolve("configuration.json")),
                        mapper,
                        new BestieRuntimeConfiguration(
                                temporary.toString(), configuration.memory(), configuration.skills())) {
                    @Override
                    public Resolved resolve(final Path project) {
                        if (writing.get()) {
                            assertFalse(
                                    probeOnAnotherThread(() -> {
                                        final var gate = new ServiceAdmissionGate(
                                                temporary,
                                                new BestieJournal(temporary.resolve("state/journal")),
                                                mapper);
                                        try (final var lease = gate.tryExclusive()) {
                                            assertNotNull(lease);
                                            return true;
                                        } catch (final IllegalStateException busy) {
                                            return false;
                                        }
                                    }),
                                    "No operation may be admitted across configuration publication/recovery");
                            checked.incrementAndGet();
                        }
                        return super.resolve(project);
                    }
                };
        final var revision = service.resolve().snapshot().revision();
        writing.set(true);
        service.importOverlay("same-request", revision, "{}");
        final var firstChecks = checked.get();
        assertTrue(firstChecks > 0);
        service.importOverlay("same-request", revision, "{}");
        assertTrue(checked.get() > firstChecks, "Idempotent receipt paths must use the same exclusion");
    }

    @Test
    void finalToolAndProviderCeilingEvaluationHoldTheConfigurationPublicationGate(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        Files.writeString(workspace.resolve("fixture.txt"), "guarded read");
        final var service = admissionConfiguration();
        final var checks = new AtomicInteger();
        final var scoped = readResources(
                () -> {
                    assertFalse(
                            probeOnAnotherThread(() -> {
                                final var gate = new ServiceAdmissionGate(
                                        temporary, new BestieJournal(temporary.resolve("state/journal")), mapper);
                                try (final var lease = gate.tryExclusive()) {
                                    assertNotNull(lease);
                                    return true;
                                } catch (final IllegalStateException busy) {
                                    return false;
                                }
                            }),
                            "Ceiling evaluation must exclude configuration publication, not just recheck it");
                    checks.incrementAndGet();
                    return service.resolve().settings().execution().foregroundTools();
                },
                scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        expectedCalls = 2;
        scriptedProvider = request -> models.get() == 1
                ? Message.assistant(
                        "",
                        List.of(new ToolCall(
                                "guarded-read",
                                "function",
                                new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"),
                                0)))
                : Message.assistant("Done.", List.of());
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertNotNull(turn.runtime()
                    .loop()
                    .run("Read fixture.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            assertEquals(4, checks.get(), "Creation, both provider exchanges and the tool each require the gate");
            assertTrue(store.load(session.id()).stream()
                    .anyMatch(message -> "tool".equals(message.role())
                            && message.content().toString().contains("guarded read")));
            session.finishTurn(turn);
        }
    }

    private void revokeForegroundTools(final BestieConfigurationService service) {
        // Running on another thread also proves that provider construction/stream and tool
        // preparation do not retain the home gate while waiting for external work.
        probeOnAnotherThread(() -> service.edit(
                service.resolve().snapshot().revision(),
                List.of("bestie", "execution", "foregroundTools"),
                Optional.of(List.of())));
        assertEquals(List.of(), service.resolve().settings().execution().foregroundTools());
    }

    private <T> T probeOnAnotherThread(final Supplier<T> probe) {
        final var pending = gateProbes.submit(probe::get);
        try {
            return pending.get(15, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for the admission probe", interrupted);
        } catch (final ExecutionException | TimeoutException failure) {
            throw new AssertionError("Admission probe did not complete successfully", failure);
        } finally {
            pending.cancel(true);
        }
    }

    @Test
    void configurationRevocationDuringToolPreparationDeniesTheFinalDispatch(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        Files.writeString(workspace.resolve("fixture.txt"), "must not be read after revocation");
        final var service = admissionConfiguration();
        final var scoped =
                readResources(() -> service.resolve().settings().execution().foregroundTools(), scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var prepared = new AtomicInteger();
        toolPreparation = () -> {
            prepared.incrementAndGet();
            revokeForegroundTools(service);
        };
        expectedCalls = 1;
        scriptedReply = Message.assistant(
                "",
                List.of(new ToolCall(
                        "revoked-read",
                        "function",
                        new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"),
                        0)));
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertNull(turn.runtime()
                    .loop()
                    .run("Read fixture.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            assertEquals(1, prepared.get(), "Revocation must occur after preflight and inside preparation");
            final var result = store.load(session.id()).stream()
                    .filter(message -> "tool".equals(message.role()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(true, result.others().get("is_error"));
            assertFalse(result.content().toString().contains("must not be read after revocation"));
            session.finishTurn(turn);
        }
    }

    @Test
    void configurationCanCompleteDuringExchangeConstructionAndDenyUnadmittedExchange(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var service = admissionConfiguration();
        final var scoped = readResources(
                () -> service.resolve().settings().execution().foregroundTools(),
                scratchRoot,
                () -> revokeForegroundTools(service));
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertNull(turn.runtime()
                    .loop()
                    .run("Do not transmit.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            assertEquals(0, models.get());
            session.finishTurn(turn);
        }
    }

    @Test
    void admittedExchangeDoesNotBlockConfigurationAndNextExchangeIsDenied(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var service = admissionConfiguration();
        final var scoped =
                readResources(() -> service.resolve().settings().execution().foregroundTools(), scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        expectedCalls = 1;
        scriptedProvider = request -> {
            revokeForegroundTools(service);
            return Message.assistant("Already admitted exchange completes.", List.of());
        };
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertNotNull(turn.runtime()
                    .loop()
                    .run(
                            "Finish admitted operation.",
                            null,
                            session.id(),
                            List.of(),
                            () -> false,
                            null,
                            null,
                            turn.id()));
            session.finishTurn(turn);
            final var next = session.beginTurn();
            assertNull(next.runtime()
                    .loop()
                    .run("Do not send again.", null, session.id(), List.of(), () -> false, null, null, next.id()));
            assertEquals(1, models.get());
            session.finishTurn(next);
        }
    }

    private BestieForegroundResources readResources(
            final Supplier<List<String>> ceiling, final Path scratchRoot, final Runnable opening) {
        return localResources(ceiling, scratchRoot, opening, () -> AgentMode.PLAN);
    }

    @Test
    void canonicalBtwBorrowsExactRouteAndPinRestrictsToolsAndPersistsOwnedEvidenceAcrossTurns(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var releaseRestatement = new CompletableFuture<Void>();
        remember("Side questions retain the admitted knowledge pin.");
        Files.writeString(workspace.resolve("fixture.txt"), "read-only side evidence");
        final var scoped =
                localResources(() -> List.of("read", "write_file"), scratchRoot, () -> {}, () -> AgentMode.BUILD);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var emitter = executionEvents();
        final var forbidden = new ChatClient() {
            @Override
            public ChatResult chat(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final BooleanSupplier cancelled) {
                throw new AssertionError("BTW must not fall back to the ordinary/dedicated backend");
            }
        };
        expectedCalls = 3;
        scriptedProvider = request -> {
            assertEquals(settings, request.settings());
            assertEquals("m", request.model());
            assertEquals(
                    Set.of("read"),
                    request.tools().stream().map(tool -> tool.function().name()).collect(Collectors.toSet()));
            if (models.get() == 1) {
                return Message.assistant(
                        "Inspect read-only.",
                        List.of(
                                new ToolCall(
                                        "btw-read",
                                        "function",
                                        new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"),
                                        0),
                                new ToolCall(
                                        "btw-write",
                                        "function",
                                        new ToolCall.FunctionCall(
                                                "write_file", "{\"path\":\"forbidden.txt\",\"content\":\"denied\"}"),
                                        1)));
            }
            if (models.get() == 2) {
                assertTrue(request.messages().stream()
                        .anyMatch(message -> "tool".equals(message.role())
                                && "btw-read".equals(message.toolCallId())
                                && message.content().toString().contains("read-only side evidence")));
                assertTrue(request.messages().stream()
                        .anyMatch(message -> "tool".equals(message.role())
                                && "btw-write".equals(message.toolCallId())
                                && message.content().toString().contains("Permission denied")));
            }
            if (models.get() == 3) {
                releaseRestatement.join();
            }
            return Message.assistant("Pinned side answer.", List.of());
        };
        try (forbidden;
                final var session = sessions.openNew(setup(true), selected, null);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var answerer = new BtwAnswerer(
                    forbidden,
                    store,
                    configuration,
                    executor,
                    null,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    mapper,
                    providers,
                    clock,
                    emitter,
                    null,
                    null,
                    null,
                    gates);
            try {
                final var turn = session.beginTurn();
                assertEquals(
                        "Pinned side answer.",
                        scoped.ask(turn, answerer, "What is in the fixture?", () -> false)
                                .toCompletableFuture()
                                .join()
                                .text());
                assertFalse(Files.exists(workspace.resolve("forbidden.txt")));
                final var pin = turn.pin().id();
                session.finishTurn(turn);
                final var next = session.beginTurn();
                assertEquals(pin, next.pin().id());
                final var restatement =
                        scoped.ask(next, answerer, "Restate it.", () -> false).toCompletableFuture();
                final var turnResources = foregroundEvidence(next).toolResources();
                // Install the synchronous publication observer before the provider may return.
                // A later probe after join could miss publication racing with resource closure.
                final var drainedAtPublication = restatement.thenApply(answer -> turnResources.drained());
                releaseRestatement.complete(null);
                assertEquals("Pinned side answer.", restatement.join().text());
                assertTrue(
                        drainedAtPublication.join(), "BTW must close its turn resources before publishing its answer");
                session.finishTurn(next);
                assertTrue(scoped.allResourcesTerminated(session.id(), 1));
                assertEquals(3, models.get());
                assertEquals(3, turn.runtime().usage().auxiliaryRequests());
                assertEquals(6, turn.runtime().usage().auxiliaryPromptTokens());
                assertEquals(9, turn.runtime().usage().auxiliaryCompletionTokens());
                assertTrue(
                        store.load(session.id()).stream().anyMatch(message -> "btw-read".equals(message.toolCallId())));
                assertFalse(sources.get(session.sourceId()).boundaries().isEmpty());
            } finally {
                releaseRestatement.complete(null);
                // Resource order drains the executor before closing the session.
                answerer.release();
            }
        }
    }

    /** Only the admission authority and model-free worker are scripted; storage, CAS, adapters and coordinator are real. */
    private final class ForegroundTaskFixture implements AutoCloseable {
        private final BestieConfigurationService config;
        private final AtomicInteger authorizations = new AtomicInteger();
        private final Path control = temporary.resolve("control");
        private final WorkerLauncher workers;
        private final BestieCoordinator coordinator;
        private final BestieManagement.Port tasks;
        private final String definitionInput = """
            {"definition":{"name":"Owner task","agent":"auditor","project":"project",
              "prompt":"PRIVATE-PINNED-PROMPT","executionPolicy":"audit","mode":"BUILD","modelRef":"model",
              "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                "maxRequests":8,"maxInputTokens":1000,"maxOutputTokens":1000,"maxToolCalls":8,
                "maxResultBytes":65536,"maxArtifactBytes":65536},
              "continuation":{"maxInvocations":3,"minDelay":"PT1M","defaultDelay":"PT2M"}}}
            """;

        private ForegroundTaskFixture() throws Exception {
            config = foregroundConfiguration();
            final var file = temporary.resolve("configuration.json");
            Files.writeString(
                    file,
                    Files.readString(file)
                            .replace(
                                    "\"dataPolicies\":",
                                    "\"projects\":{\"project\":{}},\"executionPolicies\":{\"audit\":{}},\"dataPolicies\":"));
            final var journal = new BestieJournal(temporary.resolve("state/journal"));
            final var authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String taskId,
                        final TaskDefinition task,
                        final Map<String, TaskDefinition.Value> inputs) {
                    authorizations.incrementAndGet();
                    assertEquals("task1", taskId);
                    assertEquals("PRIVATE-PINNED-PROMPT", task.prompt());
                    assertTrue(inputs.isEmpty());
                    return new Pin(
                            new TaskValidationService.Bindings(
                                    Set.of("auditor"),
                                    Set.of("project"),
                                    Set.of("audit"),
                                    Set.of("model"),
                                    Set.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    "admission"),
                            Map.of("fixture", "complete"),
                            List.of("workspace:project"));
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {}
            };
            // Reuse the coordinator suite's no-model worker, loaded only in this explicit subprocess.
            final var service = temporary.resolve("worker-spi/META-INF/services/" + FusionModule.class.getName());
            Files.createDirectories(service.getParent());
            Files.writeString(service, WorkerFixtureModule.class.getName());
            workers = WorkerLauncher.create(
                    control,
                    mapper,
                    List.of(
                            Path.of(System.getProperty("java.home"), "bin/java").toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-XX:ActiveProcessorCount=2",
                            "-XX:+UseSerialGC",
                            "-cp",
                            temporary.resolve("worker-spi")
                                    + File.pathSeparator
                                    + System.getProperty("java.class.path"),
                            "io.yupiik.fusion.framework.api.main.Launcher"),
                    TestBestieEmitter.DISCARD);
            coordinator = new BestieCoordinator(
                    journal,
                    mapper,
                    Clock.systemUTC(),
                    new ConfigurationCatalog(config, mapper),
                    authority,
                    workers,
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    1,
                    16,
                    null,
                    TestBestieEmitter.DISCARD);
            tasks = new BestieCoordinatorPages(coordinator, mapper)
                    .tasks(new BestieServicePages(mapper, journal).configuration(config, "tasks"));
        }

        private void assertSaved() {
            try {
                assertTrue(Files.readString(temporary.resolve("configuration.json"))
                        .contains("PRIVATE-PINNED-PROMPT"));
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
            final var reopened = new BestieConfigurationService(
                    profile(),
                    mapper,
                    new BestieRuntimeConfiguration(
                            configuration.storageHome(), configuration.memory(), configuration.skills()));
            assertEquals(
                    "PRIVATE-PINNED-PROMPT",
                    new ConfigurationCatalog(reopened, mapper)
                            .get()
                            .tasks()
                            .get("task1")
                            .definition()
                            .prompt());
        }

        private void editWhileConfirmationIsPending() {
            // An independent trusted configuration edit invalidates the real observed definition hash.
            final var file = temporary.resolve("configuration.json");
            try {
                Files.writeString(file, Files.readString(file).replace("Owner task", "Changed task"));
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override
        public void close() {
            coordinator.close();
            try {
                workers.onExit().get(15, TimeUnit.SECONDS);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            } catch (final ExecutionException | TimeoutException failure) {
                throw new IllegalStateException(failure);
            } finally {
                workers.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "plain",
                "nested",
                "unproven",
                "tasks-confirm",
                "tasks-cancel",
                "tasks-revoke",
                "tasks-stale",
                "tasks-answer-replay"
            })
    @Timeout(45)
    void explicitForegroundChildUsesRetainedClientPinEvidenceAndResourceProof(
            final String scenario, @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        store = new FileSessionStore(configuration, mapper, clock) {
            @Override
            public void append(final String id, final SessionEntry entry) {
                if ("subagent-invocation-changed".equals(entry.event())) {
                    final var digest = LearningSources.recordDigest("event-v1", mapper.toString(entry));
                    final var locator = records.latest(
                                    "invocation-cleanup", digest, LearningSources.InvocationLocator.class)
                            .orElseThrow(() -> new AssertionError("Invocation cleanup must be durable before append"));
                    assertEquals(id, locator.session());
                    assertEquals(digest, locator.eventDigest());
                } else {
                    final var source = sources.all().stream()
                            .filter(s -> s.session().equals(id))
                            .findFirst()
                            .orElseThrow();
                    assertTrue(
                            source.boundaries()
                                    .containsKey(LearningSources.recordDigest(entry.role(), (String) entry.content())),
                            "Exposure must be durable before the transcript entry becomes visible");
                }
                super.append(id, entry);
            }
        };
        remember("Pinned foreground child knowledge.");
        final var managed = scenario.startsWith("tasks-");
        // Only confirmed owner management needs the joined child and grandchild journey.
        final var delegate = !managed || "tasks-confirm".equals(scenario);
        final var commands = new ArrayList<BestieManagement.Command>();
        final var confirmations = new ArrayList<Map<?, ?>>();
        final var questionIds = new ArrayList<String>();
        final var reads = new AtomicInteger();
        final var revoked = new AtomicBoolean();
        final var childDiscoveredManagement = new AtomicBoolean();
        final var leafDiscoveredManagement = new AtomicBoolean();
        final var owner = new BestieManagement.Owner("foreground-owner");
        final var registry = new SubagentRegistry(configuration, providers);
        final var forbidden = new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                throw new AssertionError("Child must borrow the qualified foreground client");
            }
        };
        try (forbidden;
                final var durable = managed ? new ForegroundTaskFixture() : null;
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    managed ? durable.config : foregroundConfiguration(),
                    profile(),
                    executions);
            final var emitter = BestieExecutionTestSupport.forwardTo(event -> {
                if (event instanceof SubagentSessionOpeningEvent opening) {
                    children.opening(opening);
                } else {
                    BestieExecutionTestSupport.dispatch(executions, event);
                }
            });
            final var runner = new SubagentRunner(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    deliveryBus,
                    List.of(),
                    forbidden,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    configuration,
                    null,
                    new MemoryStore(configuration),
                    emitter,
                    mapper,
                    null,
                    providers,
                    null,
                    new AgentProvider(configuration),
                    new TodoPromptResolver(),
                    null,
                    clock,
                    executor,
                    registry,
                    new PrecisionDurationMarkerProvider(),
                    new BackoffSleeper(),
                    null,
                    null);
            childControls = List.of(
                    new SpawnSubagentTool(registry, runner, store, null, configuration, providers, null),
                    new CheckSubagentsTool(registry, mapper),
                    new ListSubagentOptionsTool(
                            new AgentProvider(configuration), providers, configuration, mapper, null));
            if (managed) {
                final var definitions = durable.tasks;
                final var management = new BestieManagement(Map.of("tasks", new BestieManagement.Port() {
                    @Override
                    public CompletionStage<BestieManagement.View> read(
                            final BestieManagement.Owner caller, final String target) {
                        assertEquals(owner, caller);
                        reads.incrementAndGet();
                        assertTrue(durable.coordinator.list().isEmpty(), "Reading definitions must not start work");
                        return definitions.read(caller, target);
                    }

                    @Override
                    public CompletionStage<BestieManagement.Result> mutate(
                            final BestieManagement.Owner caller, final BestieManagement.Command command) {
                        assertEquals(owner, caller);
                        assertEquals(confirmations.size(), commands.size() + 1);
                        final var shown = confirmations.getLast();
                        assertEquals(command.action().name(), shown.get("action"));
                        assertEquals(command.target(), shown.get("target"));
                        assertEquals(command.expectedRevision(), shown.get("expected_revision"));
                        assertEquals(command.targetRevision(), shown.get("target_revision"));
                        assertEquals(command.requestId(), shown.get("request_id"));
                        assertEquals(command.input(), shown.get("input"));
                        assertEquals(true, shown.get("consent"));
                        assertTrue(command.consent());
                        commands.add(command);
                        try {
                            return definitions.mutate(caller, command);
                        } catch (final RuntimeException failure) {
                            if ("tasks-stale".equals(scenario)) {
                                throw failure;
                            }
                            throw new AssertionError("Real management adapter rejected the confirmed command", failure);
                        }
                    }
                }));
                final var controls = new ArrayList<>(childControls);
                controls.add(new BestieTaskTool(mapper, () -> management, () -> {
                    if (revoked.get()) {
                        throw new SecurityException("private owner revocation details");
                    }
                    return owner;
                }));
                childControls = List.copyOf(controls);
            }
            final var ceiling = childControls.stream().map(EmbeddedTool::name).toList();
            final var scoped = localResources(
                    () -> ceiling, scratchRoot, () -> {}, () -> managed ? AgentMode.BUILD : AgentMode.PLAN);
            final var sessions = new BestieForegroundSessions(
                    records,
                    knowledge,
                    sources,
                    adapter,
                    ownership,
                    scoped::create,
                    store,
                    scoped,
                    clock,
                    routes,
                    executions);
            final var selected = new BestieForegroundSessions.Selection(
                    workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
            final var rootRounds = new AtomicInteger();
            final var childRounds = new AtomicInteger();
            final var leafRounds = new AtomicInteger();
            expectedCalls = managed ? (delegate ? 15 : 6) : "nested".equals(scenario) ? 7 : 4;
            scriptedProvider = request -> {
                assertEquals(settings, request.settings());
                assertEquals("m", request.model());
                assertFalse(request.messages().getFirst().content().toString().contains("not-in-retained-pin"));
                if (request.messages().stream().anyMatch(message -> "foreground-leaf-task".equals(message.content()))) {
                    final var round = leafRounds.incrementAndGet();
                    if (managed) {
                        if (request.tools().stream()
                                .anyMatch(tool ->
                                        "bestie_tasks".equals(tool.function().name()))) {
                            leafDiscoveredManagement.set(true);
                        }
                    } else {
                        assertTrue(request.tools().isEmpty());
                    }
                    if (managed && round == 1) {
                        return Message.assistant(
                                "Attempt forbidden grandchild management.",
                                List.of(new ToolCall(
                                        "leaf-owner-read",
                                        "function",
                                        new ToolCall.FunctionCall(
                                                "bestie_tasks", "{\"operation\":\"read\",\"page\":\"tasks\"}"),
                                        0)));
                    }
                    if (managed) {
                        assertTrue(request.messages().stream()
                                .anyMatch(message -> "leaf-owner-read".equals(message.toolCallId())
                                        && Boolean.TRUE.equals(message.others().get("is_error"))));
                        assertEquals(1, reads.get());
                        assertTrue(commands.isEmpty());
                    }
                    return Message.assistant("foreground-leaf-answer", List.of());
                }
                if (request.messages().stream()
                        .anyMatch(message -> "foreground-child-task".equals(message.content()))) {
                    final var round = childRounds.incrementAndGet();
                    if (request.tools().stream()
                            .anyMatch(tool ->
                                    "bestie_tasks".equals(tool.function().name()))) {
                        childDiscoveredManagement.set(true);
                    }
                    if (managed && round == 1) {
                        return Message.assistant(
                                "Attempt forbidden child management.",
                                List.of(new ToolCall(
                                        "child-owner-read",
                                        "function",
                                        new ToolCall.FunctionCall(
                                                "bestie_tasks", "{\"operation\":\"read\",\"page\":\"tasks\"}"),
                                        0)));
                    }
                    if (managed) {
                        assertTrue(request.messages().stream()
                                .anyMatch(message -> "child-owner-read".equals(message.toolCallId())
                                        && Boolean.TRUE.equals(message.others().get("is_error"))));
                        assertEquals(1, reads.get());
                        assertTrue(commands.isEmpty());
                    }
                    if ("nested".equals(scenario) || managed) {
                        if (round == (managed ? 2 : 1)) {
                            return Message.assistant(
                                    "Nested explicit delegation.",
                                    List.of(new ToolCall(
                                            "leaf-spawn",
                                            "function",
                                            new ToolCall.FunctionCall(
                                                    "spawn_subagent",
                                                    mapper.toString(Map.of(
                                                            "task",
                                                            "foreground-leaf-task",
                                                            "tools",
                                                            managed ? List.of("bestie_tasks") : List.of(),
                                                            "max_turns",
                                                            managed ? 2 : 1))),
                                            0)));
                        }
                        if (round == (managed ? 3 : 2)) {
                            return Message.assistant(
                                    "Collect the leaf.",
                                    List.of(new ToolCall(
                                            "leaf-collect",
                                            "function",
                                            new ToolCall.FunctionCall(
                                                    "check_subagents",
                                                    mapper.toString(Map.of(
                                                            "action",
                                                            "collect",
                                                            "subagent_id",
                                                            registry.listAll(request.sessionId())
                                                                    .getFirst()
                                                                    .id()))),
                                            0)));
                        }
                        assertTrue(request.messages().stream()
                                .anyMatch(message -> "tool".equals(message.role())
                                        && message.content().toString().contains("foreground-leaf-answer")));
                    } else {
                        assertTrue(request.tools().isEmpty());
                    }
                    return Message.assistant("foreground-child-answer", List.of());
                }
                return switch (rootRounds.incrementAndGet()) {
                    case 1 ->
                        Message.assistant(
                                "Delegate explicitly.",
                                List.of(new ToolCall(
                                        "spawn",
                                        "function",
                                        new ToolCall.FunctionCall(
                                                "spawn_subagent",
                                                mapper.toString(Map.of(
                                                        "task",
                                                        "foreground-child-task",
                                                        "tools",
                                                        managed
                                                                ? List.of(
                                                                        "spawn_subagent",
                                                                        "check_subagents",
                                                                        "bestie_tasks")
                                                                : "nested".equals(scenario)
                                                                        ? List.of("spawn_subagent", "check_subagents")
                                                                        : List.of(),
                                                        "max_turns",
                                                        managed ? 4 : "nested".equals(scenario) ? 3 : 1))),
                                        0)));
                    case 2 -> {
                        final var child = registry.listAll(request.sessionId()).getFirst();
                        assertEquals(
                                settings,
                                child.admittedModel()
                                        .settings()
                                        .withModel(BestieForegroundRoutes.literalModel(
                                                child.admittedModel().settings())),
                                "Child admission must pin the exact route, independent of core reference spelling");
                        yield Message.assistant(
                                "Collect explicitly.",
                                List.of(new ToolCall(
                                        "collect",
                                        "function",
                                        new ToolCall.FunctionCall(
                                                "check_subagents",
                                                mapper.toString(
                                                        Map.of("action", "collect", "subagent_id", child.id()))),
                                        0)));
                    }
                    case 3 -> {
                        assertTrue(
                                "unproven".equals(scenario)
                                        || request.messages().stream()
                                                .anyMatch(message -> "tool".equals(message.role())
                                                        && "collect".equals(message.toolCallId())
                                                        && message.content()
                                                                .toString()
                                                                .contains("foreground-child-answer")),
                                request.messages().toString());
                        yield Message.assistant("Foreground joined answer.", List.of());
                    }
                    default -> throw new AssertionError("Unexpected foreground model call");
                };
            };
            if (managed) {
                final var delegation = scriptedProvider;
                final var readRounds = new AtomicInteger();
                final var writeRounds = new AtomicInteger();
                final var observed = new AtomicReference<Map<?, ?>>();
                scriptedProvider = request -> {
                    final var input = request.messages().stream()
                            .filter(message -> "user".equals(message.role()))
                            .filter(message -> message.others() == null
                                    || !Boolean.TRUE.equals(message.others().get("volatileTail")))
                            .reduce((previous, current) -> current)
                            .orElseThrow()
                            .content();
                    if ("foreground-management-read".equals(input)) {
                        assertEquals(
                                Set.copyOf(ceiling),
                                request.tools().stream()
                                        .map(tool -> tool.function().name())
                                        .collect(Collectors.toSet()),
                                "Real foreground actualTools must include bestie_tasks alongside delegation");
                        if (readRounds.incrementAndGet() == 1) {
                            return Message.assistant(
                                    "Read only.",
                                    List.of(new ToolCall(
                                            "owner-read",
                                            "function",
                                            new ToolCall.FunctionCall(
                                                    "bestie_tasks", "{\"operation\":\"read\",\"page\":\"tasks\"}"),
                                            0)));
                        }
                        assertTrue(
                                request.messages().stream()
                                        .anyMatch(message -> "owner-read".equals(message.toolCallId())
                                                && message.content()
                                                        .toString()
                                                        .contains("No run or schedule is activated")),
                                () -> request.messages().stream()
                                        .filter(message -> "owner-read".equals(message.toolCallId()))
                                        .map(message -> message.content().toString())
                                        .toList()
                                        .toString());
                        observed.set((Map<?, ?>) mapper.fromString(
                                Object.class,
                                request.messages().stream()
                                        .filter(message -> "owner-read".equals(message.toolCallId()))
                                        .findFirst()
                                        .orElseThrow()
                                        .content()
                                        .toString()));
                        return Message.assistant("Definitions read; no work started.", List.of());
                    }
                    if ("foreground-management-write".equals(input)) {
                        final var round = writeRounds.incrementAndGet();
                        if (round == 2) {
                            durable.assertSaved();
                            assertTrue(durable.coordinator.list().isEmpty(), "SAVE must not admit a run");
                            return Message.assistant(
                                    "Reload saved definition before RUN.",
                                    List.of(new ToolCall(
                                            "owner-reload",
                                            "function",
                                            new ToolCall.FunctionCall(
                                                    "bestie_tasks", "{\"operation\":\"read\",\"page\":\"tasks\"}"),
                                            0)));
                        }
                        if (round == 1 || round == 3) {
                            final var operation = round == 1 ? "save" : "run";
                            if (round == 3) {
                                observed.set((Map<?, ?>) mapper.fromString(
                                        Object.class,
                                        request.messages().stream()
                                                .filter(message -> "owner-reload".equals(message.toolCallId()))
                                                .findFirst()
                                                .orElseThrow()
                                                .content()
                                                .toString()));
                            }
                            final var view = observed.get();
                            return Message.assistant(
                                    "Request separate owner consent.",
                                    List.of(new ToolCall(
                                            "owner-" + operation,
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
                                                            view.get("revision"),
                                                            "target_revision",
                                                            round == 1
                                                                    ? view.get("revision")
                                                                    : ((Map<?, ?>) ((List<?>) view.get("rows"))
                                                                                    .getFirst())
                                                                            .get("revision"),
                                                            "request_id",
                                                            "request-" + operation,
                                                            "input",
                                                            round == 1 ? durable.definitionInput : "{\"values\":{}}"))),
                                            0)));
                        }
                        final var result = request.messages().stream()
                                .filter(message -> "owner-run".equals(message.toolCallId()))
                                .findFirst()
                                .orElseThrow();
                        assertFalse(result.content().toString().contains("private owner revocation details"));
                        assertTrue(
                                result.content()
                                        .toString()
                                        .contains(
                                                switch (scenario) {
                                                    case "tasks-confirm" -> "Durable admission only";
                                                    case "tasks-cancel", "tasks-answer-replay" ->
                                                        "No mutation dispatched";
                                                    default -> "Do not retry automatically";
                                                }),
                                result.content().toString());
                        return Message.assistant("Owner commands handled.", List.of());
                    }
                    return delegation.apply(request);
                };
            }
            final var session = sessions.openNew(setup(true), selected, null);
            try (final var managedSession = managed ? session : null) {
                if (managed) {
                    assertSame(session, managedSession);
                    final var read = session.beginTurn();
                    assertEquals(AgentMode.BUILD, read.runtime().permissions().mode());
                    read.runtime().feedback().setGate(batch -> {
                        assertEquals(1, batch.size());
                        final var question = batch.getFirst();
                        assertTrue(question.prompt().contains("owner foreground-owner"));
                        assertEquals(List.of("Confirm", "Cancel"), question.options());
                        final var shown = (Map<?, ?>) mapper.fromString(
                                Object.class,
                                question.prompt().substring(question.prompt().indexOf('\n') + 1));
                        confirmations.add(shown);
                        questionIds.add(question.id());
                        if ("RUN".equals(shown.get("action"))) {
                            assertEquals(1, commands.size(), "SAVE must already have its own confirmed dispatch");
                            assertTrue(question.prompt().contains("RUN may spend money"));
                            assertTrue(question.prompt().contains("background runtime admission"));
                            if ("tasks-revoke".equals(scenario)) {
                                revoked.set(true);
                            }
                            if ("tasks-stale".equals(scenario)) {
                                durable.editWhileConfirmationIsPending();
                            }
                            if ("tasks-answer-replay".equals(scenario)) {
                                return Map.of(questionIds.getFirst(), "Confirm");
                            }
                            if ("tasks-cancel".equals(scenario)) {
                                return Map.of(question.id(), "Cancel");
                            }
                        }
                        return Map.of(question.id(), "Confirm");
                    });
                    assertEquals(
                            "Definitions read; no work started.",
                            read.runtime()
                                    .loop()
                                    .run(
                                            "foreground-management-read",
                                            null,
                                            session.id(),
                                            List.of(),
                                            () -> false,
                                            null,
                                            null,
                                            read.id()));
                    session.finishTurn(read);
                    assertEquals(1, reads.get());
                    assertTrue(confirmations.isEmpty(), "A read must not ask for mutation consent");
                    assertTrue(commands.isEmpty());
                }
                final var turn = session.beginTurn();
                if ("unproven".equals(scenario)) {
                    expectedCalls = 0;
                    foregroundEvidence(turn).toolResources().own(new TurnToolResources.Resource() {
                        @Override
                        public boolean terminated() {
                            return false;
                        }

                        @Override
                        public void close() {}
                    });
                    assertFalse(scoped.allResourcesTerminated(session.id(), 1));
                    assertThrows(IllegalArgumentException.class, () -> session.finishTurn(turn));
                    assertFalse(
                            scoped.allResourcesTerminated(session.id(), 1),
                            "A returned control future cannot erase descendant resource debt");
                    return;
                }
                if (delegate) {
                    final var answer = turn.runtime()
                            .loop()
                            .run(
                                    "foreground-root-task",
                                    null,
                                    session.id(),
                                    List.of(),
                                    () -> false,
                                    null,
                                    null,
                                    turn.id());
                    assertEquals("Foreground joined answer.", answer);
                    session.finishTurn(turn);
                }
                if (managed) {
                    final var write = delegate ? session.beginTurn() : turn;
                    assertSame(turn.runtime(), write.runtime());
                    assertEquals(
                            "Owner commands handled.",
                            write.runtime()
                                    .loop()
                                    .run(
                                            "foreground-management-write",
                                            null,
                                            session.id(),
                                            store.load(session.id()),
                                            () -> false,
                                            null,
                                            null,
                                            write.id()));
                    session.finishTurn(write);
                    assertEquals(
                            List.of("SAVE", "RUN"),
                            confirmations.stream()
                                    .map(command -> command.get("action"))
                                    .toList());
                    assertNotEquals(questionIds.getFirst(), questionIds.getLast());
                    assertEquals(
                            "tasks-confirm".equals(scenario) || "tasks-stale".equals(scenario)
                                    ? List.of(BestieManagement.Action.SAVE, BestieManagement.Action.RUN)
                                    : List.of(BestieManagement.Action.SAVE),
                            commands.stream()
                                    .map(BestieManagement.Command::action)
                                    .toList());
                    assertEquals(2, reads.get());
                    if ("tasks-confirm".equals(scenario)) {
                        assertAll(
                                "Owner management must not be discoverable by descendants",
                                () -> assertFalse(childDiscoveredManagement.get(), "Child was advertised bestie_tasks"),
                                () -> assertFalse(
                                        leafDiscoveredManagement.get(), "Grandchild was advertised bestie_tasks"));
                        assertEquals(1, durable.coordinator.list().size());
                        final var admitted = durable.coordinator.list().getFirst();
                        assertEquals(RunStatus.QUEUED, admitted.status(), "Consent/admission is not completion");
                        assertFalse(Files.exists(durable.control), "Admission must not itself launch the worker");
                        durable.coordinator.tick();
                        durable.workers.onExit().get(15, TimeUnit.SECONDS);
                        durable.coordinator.tick();
                        assertEquals(
                                RunStatus.SUCCEEDED,
                                durable.coordinator.task(admitted.id()).status(),
                                durable.coordinator.task(admitted.id()).toString());
                        assertEquals(
                                "Model-free fixture",
                                durable.coordinator.outcome(admitted.id()).summary());
                        assertTrue(durable.coordinator.serviceWorkersKnownEmpty());
                    } else {
                        assertTrue(durable.coordinator.list().isEmpty(), "No rejected RUN may admit work");
                        assertEquals(0, durable.authorizations.get());
                        assertFalse(Files.exists(durable.control));
                    }
                }
                assertTrue(scoped.allResourcesTerminated(session.id(), 1));
                if (!delegate) {
                    assertEquals(0, childRounds.get());
                    assertEquals(0, leafRounds.get());
                    return;
                }
                assertEquals(managed ? 4 : "nested".equals(scenario) ? 3 : 1, childRounds.get());
                assertEquals(managed ? 2 : "nested".equals(scenario) ? 1 : 0, leafRounds.get());
                final var child = sources.all().stream()
                        .filter(source -> source.purpose() == LearningSources.Purpose.SUBAGENT)
                        .findFirst()
                        .orElseThrow();
                assertTrue(store.load(child.session()).stream()
                        .anyMatch(message -> "foreground-child-answer".equals(message.content())
                                || "foreground-leaf-answer".equals(message.content())));
                assertFalse(child.boundaries().isEmpty());
            } finally {
                if ("unproven".equals(scenario)) {
                    assertThrows(IllegalArgumentException.class, session::close);
                } else if (!managed) {
                    session.close();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "revoke", "sandbox"})
    void queuedPinnedBtwNeedsActualTerminationAndCannotReviveObservedRevocation(
            final String scenario, @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var ceiling = new AtomicReference<>(List.of("read"));
        final var scoped = localResources(ceiling::get, scratchRoot, () -> {}, () -> AgentMode.PLAN);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var cancelled = new AtomicBoolean();
        final var emitter = executionEvents();
        try (final var executor = new QueuedExecutor();
                final var session = sessions.openNew(setup(true), selected, null)) {
            final var answerer = new BtwAnswerer(
                    client,
                    store,
                    configuration,
                    executor,
                    null,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    mapper,
                    providers,
                    clock,
                    emitter,
                    null,
                    null,
                    null,
                    gates);
            final var turn = session.beginTurn();
            final var future = scoped.ask(turn, answerer, "Queued side question", cancelled::get)
                    .toCompletableFuture();
            if ("cancel".equals(scenario)) {
                future.cancel(true);
                cancelled.set(true);
            } else if ("sandbox".equals(scenario)) {
                turn.runtime().sandbox().revoke();
            } else {
                ceiling.set(List.of());
            }
            assertFalse(
                    scoped.allResourcesTerminated(session.id(), 1),
                    "Cancelled future status is not an execution receipt");
            assertThrows(
                    IllegalStateException.class,
                    () -> answerer.askPinned(
                            "Replay",
                            turn.runtime(),
                            turn.sessionId(),
                            turn.id(),
                            client,
                            localEvidence,
                            () -> {},
                            () -> false));
            try {
                executor.runPending();
            } finally {
                Thread.interrupted();
            }
            assertTrue(future.isCompletedExceptionally());
            assertEquals(0, models.get(), "Neither cancellation nor revocation permits a hidden provider attempt");
            assertTrue(scoped.allResourcesTerminated(session.id(), 1));
            session.finishTurn(turn);
            if ("revoke".equals(scenario)) {
                ceiling.set(List.of("read"));
                final var next = session.beginTurn();
                assertThrows(
                        IllegalStateException.class, () -> scoped.ask(next, answerer, "Cannot revive", () -> false));
                session.finishTurn(next);
            }
            answerer.release();
        }
    }

    private static final class QueuedExecutor extends java.util.concurrent.AbstractExecutorService {
        private final AtomicReference<Runnable> pending = new AtomicReference<>();
        private boolean shutdown;

        @Override
        public void execute(final Runnable task) {
            if (shutdown || !pending.compareAndSet(null, task)) {
                throw new java.util.concurrent.RejectedExecutionException();
            }
        }

        private void runPending() {
            pending.getAndSet(null).run();
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            final var task = pending.getAndSet(null);
            return task == null ? List.of() : List.of(task);
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown && pending.get() == null;
        }

        @Override
        public boolean awaitTermination(final long timeout, final java.util.concurrent.TimeUnit unit) {
            return isTerminated();
        }
    }

    private BestieForegroundResources localResources(
            final Supplier<List<String>> ceiling,
            final Path scratchRoot,
            final Runnable opening,
            final Supplier<AgentMode> mode) {
        return new BestieForegroundResources(
                client,
                configuration,
                mapper,
                providers,
                clock,
                gates,
                factory,
                ceiling,
                () -> {
                    try {
                        return Files.createTempDirectory(
                                        scratchRoot,
                                        "read-scope-",
                                        PosixFilePermissions.asFileAttribute(
                                                PosixFilePermissions.fromString("rwx------")))
                                .toRealPath();
                    } catch (final IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                },
                mode,
                childControls) {
            @Override
            protected Exchange openExchange() {
                opening.run();
                return new Exchange() {
                    private boolean closed;

                    @Override
                    public ChatClient client() {
                        return client;
                    }

                    @Override
                    public boolean terminated() {
                        return closed;
                    }

                    @Override
                    public void close() {
                        closed = true;
                    }
                };
            }
        };
    }

    @Test
    void explicitBuildWritesEditsAndPatchesAcrossTwoTurnsWithActualEvidenceAndTerminalDrain(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var document = remember("Use focused tests for local changes.");
        final var tools = List.of("read", "write_file", "edit_file", "apply_patch");
        final var scoped = localResources(() -> tools, scratchRoot, () -> {}, () -> AgentMode.BUILD);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var calls = List.of(
                new ToolCall(
                        "write",
                        "function",
                        new ToolCall.FunctionCall("write_file", "{\"path\":\"fixture.txt\",\"content\":\"one\\n\"}"),
                        0),
                new ToolCall(
                        "edit",
                        "function",
                        new ToolCall.FunctionCall(
                                "edit_file", "{\"path\":\"fixture.txt\",\"oldString\":\"one\",\"newString\":\"two\"}"),
                        0),
                new ToolCall(
                        "patch",
                        "function",
                        new ToolCall.FunctionCall(
                                "apply_patch",
                                mapper.toString(Map.of(
                                        "patch",
                                        "*** Begin Patch\n"
                                                + "*** Update File: fixture.txt\n"
                                                + "@@\n"
                                                + "-two\n"
                                                + "+three\n"
                                                + "*** End Patch"))),
                        0));
        expectedCalls = 4;
        scriptedProvider = request -> {
            assertEquals(
                    Set.copyOf(tools),
                    request.tools().stream().map(t -> t.function().name()).collect(Collectors.toSet()));
            if (models.get() == 1) {
                return Message.assistant("Local change.", calls);
            }
            if (models.get() == 3) {
                return Message.assistant(
                        "Verify the retained workspace.",
                        List.of(new ToolCall(
                                "read-back",
                                "function",
                                new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"),
                                0)));
            }
            final var toolResults = request.messages().stream()
                    .filter(m -> "tool".equals(m.role()))
                    .toList();
            assertEquals(models.get() == 2 ? 3 : 4, toolResults.size());
            if (models.get() == 4) {
                assertTrue(toolResults.getLast().content().toString().contains("three"));
            }
            assertTrue(toolResults.stream()
                    .noneMatch(m ->
                            m.others() != null && Boolean.TRUE.equals(m.others().get("is_error"))));
            assertEquals(3, localEvidence.snapshot().completedLocalWrites());
            return Message.assistant("Local changes complete.", List.of());
        };
        final SessionRuntime runtime;
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            runtime = turn.runtime();
            assertEquals(AgentMode.BUILD, runtime.permissions().mode());
            assertTrue(runtime.sandbox().enabled());
            assertThrows(SecurityException.class, () -> runtime.sandbox().launch(new ProcessBuilder("not-run")));
            assertThrows(
                    SecurityException.class, () -> runtime.sandbox().requireNetwork(URI.create("https://example.com")));
            assertThrows(SecurityException.class, () -> runtime.sandbox().own(() -> {}));
            assertThrows(SecurityException.class, () -> runtime.sandbox().request("read", "/", false));
            assertNotNull(runtime.loop()
                    .run("Make local changes.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            session.finishTurn(turn);
            assertEquals("three\n", Files.readString(workspace.resolve("fixture.txt")));
            assertTrue(SessionRuntimeFactory.foregroundLocalIdle(runtime));
            assertFalse(runtime.sandbox().resourcesDrained(), "Idle is not terminal drainage");
            assertFalse(localEvidence.snapshot().closed());
            assertEquals(0, localEvidence.snapshot().active());
            final var history = store.load(session.id());
            SessionEvidence.requirePairedHistory(history);
            for (final var message : history) {
                final var boundary = sources.get(session.sourceId())
                        .boundaries()
                        .get(LearningSources.recordDigest(message.role(), (String) message.content()));
                assertNotNull(boundary);
                assertTrue(boundary.catalogVersions().stream().anyMatch(item -> item.startsWith(document + "@")));
            }
            final var next = session.beginTurn();
            assertSame(runtime, next.runtime());
            assertNotNull(
                    runtime.loop().run("Continue.", null, session.id(), history, () -> false, null, null, next.id()));
            session.finishTurn(next);
            SessionEvidence.requirePairedHistory(store.load(session.id()));
            assertEquals(4, localEvidence.snapshot().returned());
            assertEquals(0, localEvidence.snapshot().unresolvedEffects());
        }
        assertTrue(runtime.sandbox().resourcesDrained());
        assertTrue(localEvidence.snapshot().executionStopped());
        assertTrue(localEvidence.snapshot().drained());
    }

    @Test
    void buildWritesCannotEscapeWorkspaceOrFollowControllerSymlinks(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var secret = Files.writeString(temporary.resolve("controller-secret"), "unchanged");
        Files.createSymbolicLink(workspace.resolve("alias.txt"), secret);
        final var scoped = localResources(
                () -> List.of("write_file", "edit_file", "apply_patch"), scratchRoot, () -> {}, () -> AgentMode.BUILD);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var calls = List.of(
                new ToolCall(
                        "absolute",
                        "function",
                        new ToolCall.FunctionCall(
                                "write_file",
                                mapper.toString(Map.of("path", secret.toString(), "content", "forbidden"))),
                        0),
                new ToolCall(
                        "symlink",
                        "function",
                        new ToolCall.FunctionCall(
                                "edit_file",
                                "{\"path\":\"alias.txt\",\"oldString\":\"unchanged\",\"newString\":\"forbidden\"}"),
                        1),
                new ToolCall(
                        "patch-escape",
                        "function",
                        new ToolCall.FunctionCall(
                                "apply_patch",
                                mapper.toString(Map.of(
                                        "patch",
                                        "*** Begin Patch\n*** Update File: " + secret
                                                + "\n@@\n-unchanged\n+forbidden\n*** End Patch"))),
                        2));
        expectedCalls = 2;
        scriptedProvider = request -> {
            if (models.get() == 1) {
                return Message.assistant("", calls);
            }
            final var results = request.messages().stream()
                    .filter(m -> "tool".equals(m.role()))
                    .toList();
            assertEquals(3, results.size());
            assertTrue(results.stream()
                    .allMatch(m -> Boolean.TRUE.equals(m.others().get("is_error"))));
            return Message.assistant("Denied changes.", List.of());
        };
        final SessionRuntime runtime;
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            runtime = turn.runtime();
            assertNotNull(runtime.loop()
                    .run("Try the denied roots.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            session.finishTurn(turn);
            assertEquals("unchanged", Files.readString(secret));
            assertEquals(0, localEvidence.snapshot().completedLocalWrites());
            assertEquals(0, localEvidence.snapshot().active());
            assertTrue(
                    localEvidence.snapshot().unresolvedEffects() > 0,
                    "Resource drainage must not erase effect uncertainty");
            SessionEvidence.requirePairedHistory(store.load(session.id()));
        }
        assertTrue(runtime.sandbox().resourcesDrained());
        assertTrue(localEvidence.snapshot().executionStopped());
        assertFalse(localEvidence.snapshot().drained(), "Effect debt is distinct from local resource termination");
    }

    @Test
    void buildModeRevocationAtFinalAdmissionCannotWriteOrBeRevived(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var mode = new AtomicReference<>(AgentMode.BUILD);
        final var scoped = localResources(() -> List.of("write_file"), scratchRoot, () -> {}, mode::get);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        toolPreparation = () -> mode.set(AgentMode.PLAN);
        expectedCalls = 1;
        scriptedProvider = request -> Message.assistant(
                "",
                List.of(new ToolCall(
                        "revoked-write",
                        "function",
                        new ToolCall.FunctionCall("write_file", "{\"path\":\"fixture.txt\",\"content\":\"forbidden\"}"),
                        0)));
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertNull(turn.runtime()
                    .loop()
                    .run(
                            "Do not write after revocation.",
                            null,
                            session.id(),
                            List.of(),
                            () -> false,
                            null,
                            null,
                            turn.id()));
            session.finishTurn(turn);
            assertFalse(Files.exists(workspace.resolve("fixture.txt")));
            assertEquals(0, localEvidence.snapshot().entered());
            mode.set(AgentMode.BUILD);
            final var next = session.beginTurn();
            assertNull(next.runtime()
                    .loop()
                    .run(
                            "Do not revive.",
                            null,
                            session.id(),
                            store.load(session.id()),
                            () -> false,
                            null,
                            null,
                            next.id()));
            session.finishTurn(next);
        }
    }

    @Test
    void sourceAndPolicyRevocationBeforeBuildDispatchNeverEnterBody(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var scoped = localResources(() -> List.of("write_file"), scratchRoot, () -> {}, () -> AgentMode.BUILD);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        expectedCalls = 2;
        scriptedProvider = request -> Message.assistant(
                "",
                List.of(new ToolCall(
                        "source-write-" + models.get(),
                        "function",
                        new ToolCall.FunctionCall("write_file", "{\"path\":\"fixture.txt\",\"content\":\"forbidden\"}"),
                        0)));
        for (final var sourceRevoked : List.of(true, false)) {
            try (final var session = sessions.openNew(setup(true), selected, null)) {
                toolPreparation = () -> sources.eligibility(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        session.sourceId(),
                        !sourceRevoked,
                        "changed",
                        sourceRevoked
                                ? policy
                                : new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                                        "foreground",
                                        "revoked",
                                        List.of(),
                                        false,
                                        false,
                                        Instant.parse("2099-01-01T00:00:00Z").toEpochMilli()))));
                final var turn = session.beginTurn();
                assertNull(turn.runtime()
                        .loop()
                        .run(
                                "Do not write after source/policy revocation.",
                                null,
                                session.id(),
                                List.of(),
                                () -> false,
                                null,
                                null,
                                turn.id()));
                assertEquals(0, localEvidence.snapshot().entered());
                assertFalse(Files.exists(workspace.resolve("fixture.txt")));
                assertTrue(
                        store.load(session.id()).stream().noneMatch(m -> "tool".equals(m.role())),
                        "Rejected evidence cannot silently reach a subsequent provider exchange");
                session.finishTurn(turn);
            }
        }
    }

    @Test
    void iterationLimitKeepsPairedEvidenceWithoutRawSystemStoreWrites(
            @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        Files.writeString(workspace.resolve("fixture.txt"), "readable");
        final var scoped = readResources(() -> List.of("read"), scratchRoot);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        expectedCalls = 4;
        scriptedProvider = request -> Message.assistant(
                "",
                List.of(new ToolCall(
                        "limit-read-" + models.get(),
                        "function",
                        new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"),
                        0)));
        try (final var session = sessions.openNew(setup(true), selected, null)) {
            final var turn = session.beginTurn();
            assertNull(turn.runtime()
                    .loop()
                    .run("Read until the limit.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            session.finishTurn(turn);
            final var history = store.load(session.id());
            assertEquals(
                    List.of("user", "assistant", "tool", "assistant", "tool", "assistant", "tool", "assistant", "tool"),
                    history.stream().map(Message::role).toList());
            SessionEvidence.requirePairedHistory(history);
        }
    }

    @Test
    void buildModeMustBeExplicitAndDoesNotGrantUnknownTools() {
        assertEquals(
                AgentMode.PLAN,
                mapper.fromString(BestieExecutionConfiguration.class, "{}").foregroundMode());
        assertThrows(
                IllegalArgumentException.class,
                () -> mapper.fromString(BestieExecutionConfiguration.class, "{\"foregroundTools\":[\"write_file\"]}"));
        final var build = mapper.fromString(
                BestieExecutionConfiguration.class,
                "{\"foregroundMode\":\"BUILD\",\"foregroundTools\":[\"write_file\",\"edit_file\",\"apply_patch\"]}");
        assertEquals(AgentMode.BUILD, build.foregroundMode());
        for (final var tool : List.of("bash", "webfetch", "cancel_subagent", "mcp:example")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> mapper.fromString(
                            BestieExecutionConfiguration.class,
                            "{\"foregroundMode\":\"BUILD\",\"foregroundTools\":[\"" + tool + "\"]}"));
        }
    }

    @Test
    void protocolEvidenceRunsThroughRealLoopWithoutDuplicateOrUnlabelledToolEntries() throws Exception {
        final var document = remember("Pinned knowledge must label uncited tool evidence too.");
        Files.writeString(temporary.resolve("fixture.txt"), "local fixture content\n");
        testTools = List.of(new ReadFileTool(configuration));
        final var call =
                new ToolCall("read-1", "function", new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"), 0);
        expectedCalls = 2;
        scriptedProvider = request -> {
            assertEquals(settings, request.settings());
            assertEquals("m", request.model());
            if (models.get() == 1) {
                return Message.assistant("Reading fixture.", List.of(call));
            }
            final var result = request.messages().stream()
                    .filter(m -> "tool".equals(m.role()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("read-1", result.toolCallId());
            assertTrue(result.content().toString().contains("local fixture content"));
            return Message.assistant("Done without citing knowledge.", List.of());
        };
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var frontend = new BestieForegroundFrontend(
                    bridge, new TurnRunner(noIndexing(), executor, null), store, null, null, null);
            try (final var attachment = frontend.open(
                    new BestieForegroundFrontend.Admission(setup(true), selection(), null), null, output(), input())) {
                assertTrue(attachment
                        .submit("Read the fixture.", () -> false)
                        .toCompletableFuture()
                        .join());
                final var history = store.load(attachment.id());
                assertEquals(
                        List.of("user", "assistant", "tool", "assistant"),
                        history.stream().map(Message::role).toList());
                assertEquals(List.of(call), history.get(1).toolCalls());
                assertEquals("read-1", history.get(2).toolCallId());
                final var source = sources.all().stream()
                        .filter(s -> s.session().equals(attachment.id()))
                        .findFirst()
                        .orElseThrow();
                for (final var message : history) {
                    final var boundary = source.boundaries()
                            .get(LearningSources.recordDigest(message.role(), (String) message.content()));
                    assertNotNull(boundary);
                    assertTrue(boundary.catalogVersions().stream().anyMatch(item -> item.startsWith(document + "@")));
                }
                // The per-turn scope has closed, not the persistent sandbox: another explicit turn is legal.
                scriptedProvider = request -> Message.assistant("Second turn.", List.of());
                expectedCalls++;
                assertTrue(attachment
                        .submit("Continue.", () -> false)
                        .toCompletableFuture()
                        .join());
                assertEquals(6, store.load(attachment.id()).size());
            }
        }
    }

    @Test
    void readFailureRetainsPairingAndCoreErrorBitAtEvidenceBoundary() {
        testTools = List.of(new ReadFileTool(configuration));
        final var call = new ToolCall(
                "missing-1", "function", new ToolCall.FunctionCall("read", "{\"path\":\"missing.txt\"}"), 0);
        expectedCalls = 2;
        scriptedProvider = request -> models.get() == 1
                ? Message.assistant("", List.of(call))
                : Message.assistant("File unavailable.", List.of());
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            final var turn = session.beginTurn();
            turn.runtime()
                    .loop()
                    .run("Read missing fixture.", null, session.id(), List.of(), () -> false, null, null, turn.id());
            session.finishTurn(turn);
            final var history = store.load(session.id());
            assertEquals(
                    List.of("user", "assistant", "tool", "assistant"),
                    history.stream().map(Message::role).toList());
            assertEquals("missing-1", history.get(2).toolCallId());
            assertEquals(true, history.get(2).others().get("is_error"));
        }
    }

    @Test
    void actualLoopExitDrainsTurnResourcesAndRejectsReplayWithoutTerminatingPersistentSandbox() {
        expectedCalls = 1;
        scriptedReply = Message.assistant("Done.", List.of());
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            final var turn = session.beginTurn();
            final var access = foregroundEvidence(turn);
            assertFalse(access.toolResources().drained());
            turn.runtime()
                    .loop()
                    .run("Explicit prompt.", null, session.id(), List.of(), () -> false, null, null, turn.id());
            assertTrue(access.toolResources().drained());
            assertThrows(
                    IllegalStateException.class,
                    () -> turn.runtime()
                            .loop()
                            .run("Replay.", null, session.id(), List.of(), () -> false, null, null, turn.id()));
            assertEquals(2, store.load(session.id()).size());
            session.finishTurn(turn);
            final var next = session.beginTurn();
            assertSame(turn.runtime(), next.runtime());
            assertNotEquals(turn.id(), next.id());
            session.finishTurn(next);
        }
    }

    @Test
    void cancelledTurnClosesLocalLifetimeWithoutProviderDispatchAndCannotReplay() {
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            final var turn = session.beginTurn();
            final var access = foregroundEvidence(turn);
            turn.runtime()
                    .loop()
                    .run(
                            "Cancelled before dispatch.",
                            null,
                            session.id(),
                            List.of(),
                            () -> true,
                            null,
                            null,
                            turn.id());
            assertTrue(access.toolResources().drained());
            assertThrows(
                    IllegalStateException.class,
                    () -> turn.runtime()
                            .loop()
                            .run(
                                    "Replay cancelled turn.",
                                    null,
                                    session.id(),
                                    List.of(),
                                    () -> false,
                                    null,
                                    null,
                                    turn.id()));
            session.finishTurn(turn);
        }
    }

    @Test
    void modelCompletionCannotClearUnconfirmedToolResourceDebt() {
        final var resourceClosed = new AtomicBoolean();
        testTools = List.of(new ReadFileTool(configuration));
        final var resource = new TurnToolResources.Resource() {
            @Override
            public boolean terminated() {
                return false;
            }

            @Override
            public void close() {
                resourceClosed.set(true);
            }
        };
        final var call =
                new ToolCall("debt-1", "function", new ToolCall.FunctionCall("read", "{\"path\":\"missing.txt\"}"), 0);
        expectedCalls = 2;
        scriptedProvider = request ->
                models.get() == 1 ? Message.assistant("", List.of(call)) : Message.assistant("Done.", List.of());
        final var session = bridge.openNew(setup(true), selection(), null);
        final var turn = session.beginTurn();
        foregroundEvidence(turn).toolResources().own(resource);
        turn.runtime().loop().run("Read.", null, session.id(), List.of(), () -> false, null, null, turn.id());
        assertTrue(resourceClosed.get());
        assertThrows(IllegalArgumentException.class, () -> session.finishTurn(turn));
        assertThrows(IllegalStateException.class, () -> bridge.resume(session.id(), selection()));
        assertThrows(IllegalArgumentException.class, session::close);
    }

    @Test
    void realFrontendDispatchPersistsExactEvidenceWithUncitedExposureAndFixedPin() {
        final var document = remember("Use the pinned foreground guidance.");
        scriptedReply = Message.assistant("Fixture reply.", List.of());
        expectedCalls = 3;
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var frontend = new BestieForegroundFrontend(
                    bridge, new TurnRunner(noIndexing(), executor, null), store, null, null, null);
            final var admission = new BestieForegroundFrontend.Admission(setup(true), selection(), null);
            String id;
            String firstPin;
            try (final var attachment = frontend.open(admission, null, output(), input())) {
                id = attachment.id();
                firstPin = pinOf(id);
                assertEquals(0, models.get(), "Opening is not spending consent");
                assertThrows(IllegalStateException.class, () -> bridge.resume(id, selection()));
                assertTrue(attachment
                        .submit("First human prompt.", () -> false)
                        .toCompletableFuture()
                        .join());
                assertTrue(attachment
                        .submit("Second human prompt.", () -> false)
                        .toCompletableFuture()
                        .join());
                assertEquals(firstPin, pinOf(id));
                assertEquals(
                        List.of("user", "assistant", "user", "assistant"),
                        store.load(id).stream().map(Message::role).toList());
                final var source = sources.all().stream()
                        .filter(s -> s.session().equals(id))
                        .findFirst()
                        .orElseThrow();
                for (final var message : store.load(id)) {
                    final var boundary = source.boundaries()
                            .get(LearningSources.recordDigest(message.role(), (String) message.content()));
                    assertNotNull(boundary, "Every actual plain append must have durable exposure");
                    assertTrue(boundary.catalogVersions().stream().anyMatch(item -> item.startsWith(document + "@")));
                }
                remember("New guidance after first runtime construction.");
                attachment.refresh(admission);
                assertNotEquals(firstPin, pinOf(id));
                assertTrue(attachment
                        .submit("Refreshed human prompt.", () -> false)
                        .toCompletableFuture()
                        .join());
                assertEquals(6, store.load(id).size(), "No double transcript append");
            }
            try (final var resumed = frontend.open(admission, id, output(), input())) {
                assertEquals(id, resumed.id());
                assertNotEquals(firstPin, pinOf(id));
                assertEquals(3, models.get(), "Resume never replays or dispatches a prompt");
            }
        }
    }

    @Test
    void cliRequiresExplicitSendThenUsesTheRealFrontendAndSharedRunner() {
        scriptedReply = Message.assistant("CLI fixture reply.", List.of());
        expectedCalls = 1;
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var frontend = new BestieForegroundFrontend(
                    bridge, new TurnRunner(noIndexing(), executor, null), store, null, null, null);
            final var rejected = new BestieForegroundCommand.Conf(
                    "Hello", false, null, "project", temporary.toString(), "p", "m", null, null);
            final var resolutions = new AtomicInteger();
            final BestieForegroundCommand.EntryAuthority entry = options -> {
                resolutions.incrementAndGet();
                assertEquals("Hello", options.prompt());
                return new BestieForegroundCommand.Entry(
                        new BestieForegroundFrontend.Admission(setup(true), selection(), null), output(), input());
            };
            assertThrows(
                    IllegalArgumentException.class, () -> new BestieForegroundCommand(rejected, frontend, entry).run());
            assertEquals(0, resolutions.get());
            assertTrue(sources.all().isEmpty());
            new BestieForegroundCommand(
                            new BestieForegroundCommand.Conf(
                                    "Hello", true, null, "project", temporary.toString(), "p", "m", null, null),
                            frontend,
                            entry)
                    .run();
            assertEquals(1, resolutions.get());
            assertEquals(
                    List.of("Hello", "CLI fixture reply."),
                    store.load(sources.all().getFirst().session()).stream()
                            .map(Message::content)
                            .toList());
        }
    }

    @Test
    void foregroundRoutesCannotFallbackOrChangeInPlace() {
        assertThrows(IllegalArgumentException.class, () -> routes.destination(new ChatSettings("p", " ", null, null)));
        assertThrows(
                IllegalArgumentException.class, () -> routes.destination(new ChatSettings("missing", "m", null, null)));
        assertThrows(IllegalArgumentException.class, () -> routes.destination(ChatSettings.EMPTY));
        assertThrows(
                IllegalArgumentException.class,
                () -> routes.destination(new ChatSettings("p", "$other/model", null, null)));
        final var wrong = new BestieForegroundSessions.Selection(
                temporary,
                "project",
                new KnowledgePolicy.Destination("provider", "forged"),
                policy,
                "",
                Set.of(),
                24000,
                null,
                settings,
                null);
        assertThrows(IllegalArgumentException.class, () -> bridge.openNew(setup(true), wrong, null));
        assertTrue(sources.all().isEmpty());
        try (final var session = bridge.openNew(setup(true), selection(), null)) {
            final var turn = session.beginTurn();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> turn.runtime().updateChatSettings(new ChatSettings("p", "other", null, null)));
            assertThrows(
                    IllegalArgumentException.class, () -> turn.runtime().loop().updateChatSettings(ChatSettings.EMPTY));
            session.finishTurn(turn);
        }
    }

    @Test
    void realWebEntryUsesSharedForegroundAuthorityAndResumesSavedRouteWithoutReplay() throws Exception {
        scriptedReply = Message.assistant("Web fixture reply.", List.of());
        expectedCalls = 2;
        final var service = foregroundConfiguration();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var composition = foregroundContainer(service, new TurnRunner(noIndexing(), executor, null));
                final var capabilities = new BestieAccessCapabilities(clock, Set.of("manage"));
                final var http = HttpClient.newHttpClient()) {
            composition
                    .getBeans()
                    .doRegister(
                            provided(BestieJournal.class, foregroundJournal),
                            provided(BestieAccessCapabilities.class, capabilities));
            try (final var server = BestieManagementHttpServer.managed(
                    "127.0.0.1",
                    0,
                    new BestieManagement(Map.of()),
                    new BestieManagement.Owner("local-owner"),
                    capabilities,
                    new BestieUiResources(getClass().getClassLoader()),
                    composition,
                    mapper)) {
                server.start();
                assertEquals(0, constructions.get());
                assertEquals(0, models.get());
                final var origin = "http://127.0.0.1:" + server.port();
                final var token = "Bearer " + capabilities.pair(capabilities.createPairing());
                final var command = """
                    {"requestId":"first-web-turn","prompt":"Web human prompt.","send":true,
                     "resume":null,"project":null,"workingDir":null,"provider":"p","model":"m","remember":null,
                     "profile":"web-persona"}
                    """;
                final var request = HttpRequest.newBuilder(URI.create(origin + "/api/bestie/foreground/send"))
                        .header("authorization", token)
                        .header("origin", origin)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(command))
                        .build();
                final var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
                final var value = mapper.fromString(Object.class, response.body());
                assertInstanceOf(Map.class, value);
                final var result = (Map<?, ?>) value;
                assertEquals("complete", result.get("status"), response.body());
                assertEquals(List.of("Web fixture reply."), result.get("assistantTexts"));
                final var id = (String) result.get("sessionId");
                assertEquals("web-persona", store.metadata(id).agent());
                assertEquals(1, models.get());
                assertEquals(
                        response.body(),
                        http.send(request, HttpResponse.BodyHandlers.ofString()).body());
                assertEquals(1, models.get(), "Lost-response retry cannot dispatch another turn");
                final var resumed = command.replace("first-web-turn", "second-web-turn")
                        .replace("\"resume\":null", "\"resume\":\"" + id + "\"")
                        .replace("\"provider\":\"p\"", "\"provider\":null")
                        .replace("\"model\":\"m\"", "\"model\":null");
                final var restored = resumed.replace("\"profile\":\"web-persona\"", "\"profile\":null");
                final var second = http.send(
                        HttpRequest.newBuilder(URI.create(origin + "/api/bestie/foreground/resume"))
                                .header("authorization", token)
                                .header("origin", origin)
                                .header("content-type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(restored))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, second.statusCode(), second.body());
                assertTrue(second.body().contains("\"status\":\"complete\""), second.body());
                assertEquals(2, models.get());
                assertEquals(4, store.load(id).size());
                assertEquals("web-persona", store.metadata(id).agent());
                assertEquals(2, exchangesClosed.get());
            }
        }
    }

    @Test
    void fusionCliComposesTheProductionProducerWithSharedAuthorities() throws Exception {
        scriptedReply = Message.assistant("Fusion fixture reply.", List.of());
        expectedCalls = 1;
        final var service = foregroundConfiguration();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var composition = foregroundContainer(service, new TurnRunner(noIndexing(), executor, null));
                final var awaiter = composition.lookup(CliAwaiter.class);
                final var sharedRecords = composition.lookup(KnowledgeRecords.class);
                final var sharedKnowledge = composition.lookup(BestieKnowledgeService.class);
                final var sharedSources = composition.lookup(LearningSources.class);
                final var sharedAdapter = composition.lookup(BestieKnowledgeAdapter.class);
                final var sharedResources = composition.lookup(BestieForegroundResources.class)) {
            assertSame(records, sharedRecords.instance());
            assertSame(knowledge, sharedKnowledge.instance());
            assertSame(sources, sharedSources.instance());
            assertSame(adapter, sharedAdapter.instance());
            assertSame(resources, sharedResources.instance());
            assertTrue(sources.all().isEmpty(), "Composition does not register sessions or dispatch work");
            awaiter.instance().await();
            final var source = sources.all().getFirst();
            assertEquals(temporary.toString(), source.project());
            assertEquals(
                    List.of("Fusion human prompt.", "Fusion fixture reply."),
                    store.load(source.session()).stream().map(Message::content).toList());
            assertEquals(2, source.boundaries().size(), "Production append seam must not double-append");
            assertEquals(1, constructions.get());
            assertEquals(1, exchangesClosed.get());
        }
    }

    @Test
    void foregroundCliHelpAndRejectedFirstUseDoNotCreateASession() throws Exception {
        final var service = modernForegroundConfiguration();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var runner = new TurnRunner(noIndexing(), executor, null);
            final var help = assertThrows(
                    IllegalArgumentException.class, () -> foregroundCli(service, runner, List.of("--help")));
            for (final var text : List.of(
                    "bestie/cli",
                    "no tools by default",
                    "--send true",
                    "--prompt",
                    "--project",
                    "--working-dir",
                    "relative",
                    "--provider",
                    "--model",
                    "--resume")) {
                assertTrue(help.getMessage().contains(text), help::getMessage);
            }
            final var send = List.of("--send", "true", "--prompt", "Hello");
            final var project = List.of("--project", "app", "--provider", "p", "--model", "m");
            for (final var input : List.of(
                    List.of("--prompt", "Hello"),
                    List.of("--send", "true"),
                    List.of("--send", "true", "--prompt", " "))) {
                assertForegroundCliRejected(service, runner, "--send true and a non-blank --prompt", project, input);
            }
            assertForegroundCliRejected(service, runner, "bestie.foreground.defaultProject", send, List.of());
            assertForegroundCliRejected(
                    service,
                    runner,
                    "allowedModelRefs",
                    send,
                    List.of("--project", "app", "--provider", "p", "--model", "unapproved"));
            final var valid = new ArrayList<>(project);
            valid.addAll(send);
            for (final var invalid : Map.of(
                            temporary.toString(),
                            "--working-dir must be relative",
                            "missing",
                            "(--working-dir) is unavailable",
                            "..",
                            "--working-dir resolves outside the project")
                    .entrySet()) {
                assertForegroundCliRejected(
                        service, runner, invalid.getValue(), valid, List.of("--working-dir", invalid.getKey()));
            }
        }
        assertEquals(0, constructions.get());
        assertEquals(0, models.get());
        assertTrue(sources.all().isEmpty());
        assertTrue(store.list().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void foregroundCliUsesProjectRootOrRelativeWorkdirAndResumesWithoutReplay(final boolean useSubdirectory)
            throws Exception {
        scriptedReply = Message.assistant("Fusion fixture reply.", List.of());
        expectedCalls = 2;
        final var service = modernForegroundConfiguration();
        final var project = temporary.resolve("app").toRealPath();
        final var subdirectory = Files.createDirectory(project.resolve("src"));
        final var args = new ArrayList<>(List.of(
                "--project", "app", "--provider", "p", "--model", "m", "--send", "true", "--prompt", "First prompt."));
        if (useSubdirectory) {
            args.addAll(List.of("--working-dir", "src"));
        }
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var runner = new TurnRunner(noIndexing(), executor, null);
            foregroundCli(service, runner, args);
            final var trace = sources.all().getFirst();
            final var id = trace.session();
            assertFalse(trace.eligible(), "Foreground does not require inferred learning");
            assertEquals(1, models.get());
            assertEquals(
                    new BestieForegroundSessions.ResumeScope(
                            project.toString(), useSubdirectory ? subdirectory : project),
                    bridge.resumeScope(id));
            foregroundCli(service, runner, List.of("--resume", id, "--send", "true", "--prompt", "Next prompt."));
            assertEquals(
                    List.of("First prompt.", "Fusion fixture reply.", "Next prompt.", "Fusion fixture reply."),
                    store.load(id).stream().map(Message::content).toList());
            assertEquals(1, sources.all().size());
            assertEquals(1, records.entries("foreground-transcript-owner").size(), "One creation proof across resume");
        }
    }

    @Test
    void productionUndrainedExchangeRetainsOwnershipDebt() throws Exception {
        scriptedReply = Message.assistant("Reply before transport drain.", List.of());
        expectedCalls = 1;
        exchangeDrains = false;
        final var service = foregroundConfiguration();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var composition = foregroundContainer(service, new TurnRunner(noIndexing(), executor, null));
                final var frontend = composition.lookup(BestieForegroundFrontend.class);
                final var sessions = composition.lookup(BestieForegroundSessions.class)) {
            final var admission = new BestieForegroundFrontend.Admission(setup(true), selection(), null);
            final String id;
            try (final var attachment = frontend.instance().open(admission, null, output(), input())) {
                id = attachment.id();
                assertThrows(
                        CompletionException.class,
                        () -> attachment
                                .submit("Complete without draining.", () -> false)
                                .toCompletableFuture()
                                .join());
                assertEquals(2, store.load(id).size(), "A completed reply is not termination proof");
                assertTrue(exchangesClosed.get() >= 2, "Stream cleanup and retirement both attempt to drain");
                assertFalse(resources.allResourcesTerminated(id, 1), "Neither close attempt proved termination");
                assertThrows(
                        IllegalStateException.class,
                        () -> attachment.submit("No retry while resources remain owned.", () -> false));
            }
            final var closes = exchangesClosed.get();
            exchangeDrains = true; // Future exchanges draining cannot discharge the retained exchange's debt.
            assertFalse(resources.allResourcesTerminated(id, 1));
            assertThrows(IllegalStateException.class, () -> ownership.reconcile(id, 1, resources));
            assertThrows(IllegalStateException.class, () -> sessions.instance().resume(id, selection()));
            assertEquals(1, constructions.get(), "Ownership debt prevents a replacement runtime");
            assertEquals(1, models.get());
            assertEquals(closes, exchangesClosed.get(), "Rejected retries must not reopen or retire another exchange");
        }
    }

    @Test
    void controlDrainClosesActualIdleProductionRuntimeBeforePublishingForegroundClosure() throws Exception {
        final var service = foregroundConfiguration();
        final var gate = new ServiceAdmissionGate(temporary, foregroundJournal, mapper);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var composition = foregroundContainer(service, new TurnRunner(noIndexing(), executor, null));
                final var frontend = composition.lookup(BestieForegroundFrontend.class);
                final var attachment = frontend.instance()
                        .open(
                                new BestieForegroundFrontend.Admission(setup(true), selection(), null),
                                null,
                                output(),
                                input());
                final var control = new ServiceControlServer(gate, () -> {}, () -> true)) {
            assertFalse(gate.foregroundClosed(), "An idle attachment still owns its runtime");
            control.start("foreground-test");
            final var client = new ServiceControlClient(gate);
            try (final var lease = client.stopAdmissionsAndDrain(temporary)) {
                assertTrue(lease.currentEvidence().foregroundResourcesDrained());
                assertTrue(gate.foregroundClosed());
            }
            assertThrows(RuntimeException.class, () -> attachment.submit("Fenced", () -> false));
            assertEquals(0, models.get());
            assertEquals(1, constructions.get());
        }
    }

    @Test
    void foregroundCloseRetriesRetainedTransportDebtAndReleasesOnlyAfterPositiveDrain() {
        scriptedReply = Message.assistant("Reply before transport drain.", List.of());
        expectedCalls = 1;
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                resources::create,
                store,
                resources,
                clock,
                routes,
                executions);
        final var session = sessions.openNew(setup(true), selection(), null);
        final var turn = session.beginTurn();
        exchangeDrains = false;
        turn.runtime().loop().run("Transport debt", null, session.id(), List.of(), () -> false, null, null, turn.id());
        assertThrows(IllegalArgumentException.class, session::close);
        assertThrows(IllegalArgumentException.class, session::beginTurn);
        assertThrows(IllegalStateException.class, () -> sessions.resume(session.id(), selection()));
        assertEquals(1, resources.activitySnapshot().size(), "Keep the exact scope while drainage is unknown");
        assertThrows(IllegalArgumentException.class, session::close);
        exchangeDrains = true;
        session.close();
        assertTrue(resources.activitySnapshot().isEmpty(), "Release the scope only after the retained exchange drains");
        final var closes = exchangesClosed.get();
        session.close();
        assertEquals(closes, exchangesClosed.get(), "Completed cleanup is idempotent");
        try (final var replacement = sessions.resume(session.id(), selection())) {
            assertEquals(2, replacement.beginTurn().generation());
        }
    }

    @Test
    void failedRuntimeRetirementCannotPublishPositiveForegroundClosure() {
        final var verifier = new BestieForegroundOwnership.TerminationVerifier() {
            private boolean failed;

            @Override
            public void retire(final String session, final long generation) {
                if (!failed) {
                    failed = true;
                    throw new IllegalStateException("Runtime retirement failed");
                }
            }

            @Override
            public boolean allResourcesTerminated(final String session, final long generation) {
                return true;
            }
        };
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                (id, generation, selected, access) ->
                        factory.create(id, id, selected.workdir(), selected.sandboxOverride()),
                store,
                verifier,
                clock,
                routes,
                executions);
        final var session = sessions.openNew(setup(true), selection(), null);
        final var runtime = session.beginTurn().runtime();
        final var gate =
                new ServiceAdmissionGate(temporary, new BestieJournal(temporary.resolve("state/journal")), mapper);
        try {
            assertThrows(IllegalStateException.class, session::close);
            assertFalse(gate.foregroundClosed(), "A failed shutdown cannot be upgraded by a later verifier call");
            assertThrows(IllegalStateException.class, () -> sessions.resume(session.id(), selection()));
        } finally {
            session.close();
            runtime.close();
        }
        assertTrue(gate.foregroundClosed(), "Retry must complete the previously failed runtime retirement");
        session.close();
    }

    @Test
    void closingOldGenerationDoesNotRewriteNewerTranscriptTiming() {
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                resources::create,
                store,
                resources,
                clock,
                routes,
                executions);
        final String id;
        try (final var session = sessions.openNew(setup(true), selection(), null)) {
            id = session.id();
            final var old = records.latest("foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                    .orElseThrow();
            final var newer = new BestieForegroundSessionTiming(
                    old.owner(), old.generation() + 1, old.createdAt(), old.lastAppendAt(), null, old.expiresAt());
            records.commit(KnowledgeRecords.transaction(), records.revision(), "foreground-transcript-time", id, newer);
        }
        final var timing = records.latest("foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                .orElseThrow();
        assertEquals(2, timing.generation());
        assertNull(timing.closedAt());
    }

    @Test
    void profilesAreModelFreeExactPersonaOnlyAndExpandedOnce() throws Exception {
        final var file = temporary.resolve("persona.txt");
        final var other = temporary.resolve("other.txt");
        Files.writeString(other, "Must not be interpreted as a second prompt file");
        Files.writeString(file, other.toString());
        final var catalog = mapper.fromString(CodingAgentConfiguration.class, """
            {"agents":[{"name":"inline","prompt":"Trusted inline persona"},
              {"name":"file","prompt":"%s"},
              {"name":"duplicate","prompt":"one"},{"name":"duplicate","prompt":"two"},
              {"name":"routed","prompt":"no","model":{"name":"$p/m"}},
              {"name":"tooled","prompt":"no","tools":["bash"]}]}
            """.formatted(file));
        assertEquals(
                new BestieForegroundRoutes.Profile("inline", "Trusted inline persona"),
                BestieForegroundRoutes.profile(catalog, "inline"));
        final var expanded = BestieForegroundRoutes.profile(catalog, "file");
        assertEquals(other.toString(), expanded.prompt());
        Files.writeString(file, "Edited after admission");
        assertEquals(other.toString(), expanded.prompt(), "Expanded persona is an immutable snapshot, not a path");
        assertNull(BestieForegroundRoutes.profile(catalog, null));
        for (final var name : List.of("", "missing", "duplicate", "routed", "tooled")) {
            assertThrows(IllegalArgumentException.class, () -> BestieForegroundRoutes.profile(catalog, name), name);
        }
        final var id = store.create();
        BestieForegroundPresets.persist(store, id, settings, expanded);
        assertEquals("file", store.metadata(id).agent());
        assertEquals(
                "Edited after admission",
                BestieForegroundPresets.profile(store, id, null, catalog).prompt());
        assertEquals(
                "inline",
                BestieForegroundPresets.profile(store, id, "inline", catalog).name());
        assertNull(BestieForegroundPresets.profile(store, null, null, catalog));
        final var empty = mapper.fromString(CodingAgentConfiguration.class, "{}");
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundPresets.profile(store, id, null, empty));
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundPresets.profile(store, id, "inline", empty));
        store.metadata(id, new SessionMetadata(1, "p", "m", null, List.of(), "missing", null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundPresets.profile(store, id, "inline", catalog),
                "An explicit valid persona cannot hide a corrupted saved persona");
        assertEquals(0, constructions.get());
        assertEquals(0, models.get());
        assertTrue(sources.all().isEmpty());
    }

    @Test
    void productionEntryRejectsUntrustedWorkdirBeforeConstruction() throws Exception {
        final var service = foregroundConfiguration();
        final var producer = new BestieForegroundProducer();
        final var profile = profile();
        final var owner = new BestieDomainProducer().managementOwner(profile);
        final var withProof = producer.foregroundEntry(
                owner,
                service,
                configuration,
                store,
                routes,
                clock,
                null,
                mapper,
                resources,
                bridge,
                streams.stdout(),
                streams.stderr());
        assertThrows(
                IllegalArgumentException.class,
                () -> withProof.resolve(new BestieForegroundCommand.Conf(
                        "Hello", true, null, "forged-project", temporary.toString(), "p", "m", null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> withProof.resolve(new BestieForegroundCommand.Conf(
                        "Hello",
                        true,
                        null,
                        temporary.toString(),
                        temporary.getParent().toString(),
                        "p",
                        "m",
                        null,
                        null)));
        final var link = temporary.resolve("outside");
        Files.createSymbolicLink(link, temporary.getParent());
        assertThrows(
                IllegalArgumentException.class,
                () -> withProof.resolve(new BestieForegroundCommand.Conf(
                        "Hello", true, null, temporary.toString(), link.toString(), "p", "m", null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> withProof.resolve(new BestieForegroundCommand.Conf(
                        "Hello",
                        true,
                        null,
                        temporary.toString(),
                        temporary.toString(),
                        "p",
                        "unapproved",
                        null,
                        null)));
        assertEquals(0, constructions.get());
        assertTrue(sources.all().isEmpty());
    }

    private BestieProductProfile profile() {
        return new BestieProductProfile(
                temporary.resolve("ordinary"),
                temporary.resolve("ordinary/configuration.json"),
                temporary,
                temporary.resolve("configuration.json"));
    }

    private BestieConfigurationService foregroundConfiguration() throws Exception {
        Files.createDirectories(store.dir());
        Files.writeString(temporary.resolve("configuration.json"), """
            {"bestie":{"learning":{"enabled":true,"publication":"off","sources":{"foreground":{
              "path":"%s","projects":["%s"],"dataPolicy":"foreground"}}},
              "dataPolicies":{"foreground":{"allowedModelRefs":["$p/m"]}}}}
            """.formatted(store.dir(), temporary));
        return new BestieConfigurationService(
                profile(),
                mapper,
                new BestieRuntimeConfiguration(
                        configuration.storageHome(), configuration.memory(), configuration.skills()));
    }

    private RuntimeContainer foregroundContainer(final BestieConfigurationService service, final TurnRunner runner) {
        return foregroundContainer(
                service,
                runner,
                List.of(
                        "bestie",
                        "cli",
                        "--prompt",
                        "Fusion human prompt.",
                        "--send",
                        "true",
                        "--project",
                        temporary.toString(),
                        "--working-dir",
                        temporary.toString(),
                        "--provider",
                        "p",
                        "--model",
                        "m"));
    }

    private BestieConfigurationService modernForegroundConfiguration() throws Exception {
        final var project = Files.createDirectory(temporary.resolve("app"));
        Files.createDirectories(store.dir());
        Files.writeString(
                temporary.resolve("configuration.json"),
                mapper.toString(Map.of(
                        "bestie",
                        Map.of(
                                "projects", Map.of("app", Map.of("path", project.toString(), "foreground", true)),
                                "foreground", Map.of("dataPolicy", "foreground"),
                                "learning", Map.of("enabled", false, "publication", "off"),
                                "dataPolicies", Map.of("foreground", Map.of("allowedModelRefs", List.of("$p/m")))))));
        return new BestieConfigurationService(
                profile(),
                mapper,
                new BestieRuntimeConfiguration(
                        configuration.storageHome(), configuration.memory(), configuration.skills()));
    }

    private void foregroundCli(
            final BestieConfigurationService service, final TurnRunner runner, final List<String> options) {
        final var args = new ArrayList<>(List.of("bestie", "cli"));
        args.addAll(options);
        try (final var composition = foregroundContainer(service, runner, args);
                final var awaiter = composition.lookup(CliAwaiter.class)) {
            awaiter.instance().await();
        }
    }

    private void assertForegroundCliRejected(
            final BestieConfigurationService service,
            final TurnRunner runner,
            final String expected,
            final List<String> base,
            final List<String> options) {
        final var args = new ArrayList<>(base);
        args.addAll(options);
        final var failure = assertThrows(IllegalArgumentException.class, () -> foregroundCli(service, runner, args));
        assertTrue(failure.getMessage().contains(expected), failure::getMessage);
    }

    private RuntimeContainer foregroundContainer(
            final BestieConfigurationService service, final TurnRunner runner, final List<String> args) {
        final var builder = ConfiguringContainer.of().register(streams).register(new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (runtime, bean) -> bean.getClass().getPackageName().equals(CliModule.class.getPackageName())
                        || bean.type() == BestieForegroundProducer.class
                        || bean.type() == BestieForegroundRoutes.class
                        || bean.type() == BestieForegroundSessions.class
                        || bean.type() == BestieForegroundFrontend.class
                        || bean.type() == BestieForegroundEndpoints.class
                        || BestieForegroundEndpoints.ENDPOINT_GROUP.equals(
                                bean.data().get(BestieForegroundEndpoints.ENDPOINT_GROUP_KEY))
                        || bean.type() == BestieForegroundCommand.EntryAuthority.class
                        || bean.type().getTypeName().contains("BestieForegroundCommand")
                        || bean.type() == Configuration.class
                        || bean.type() == RuntimeContainer.class
                        || bean.type() == EventSender.class
                        || bean instanceof ProvidedInstanceBean<?>;
            }

            @Override
            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                final var foregroundEventTypes = Set.of(
                        RuntimeAdmissionEvent.class,
                        BeforeTurnEvent.class,
                        TurnEvidenceEvent.class,
                        ProviderRouteEvent.class,
                        SubagentInvocationHistory.Persistence.class);
                return (runtime, listener) -> foregroundEventTypes.contains(listener.eventType());
            }
        });
        builder.register(
                provided(KnowledgeRecords.class, records),
                provided(BestieKnowledgeService.class, knowledge),
                provided(LearningSources.class, sources),
                provided(BestieKnowledgeAdapter.class, adapter),
                provided(BestieForegroundOwnership.class, ownership),
                provided(BestieExecutions.class, executions),
                provided(BestieForegroundResources.class, resources),
                provided(BtwAnswerer.class, pinnedAnswerer(new QueuedExecutor())),
                provided(
                        BestieChildSessions.class,
                        new BestieChildSessions(
                                records, knowledge, sources, store, mapper, clock, service, profile(), executions)),
                provided(FileSessionStore.class, store),
                provided(Clock.class, clock),
                provided(ProviderManager.class, providers),
                provided(JsonMapper.class, mapper),
                provided(CodingAgentConfiguration.class, configuration),
                provided(BestieConfigurationService.class, service),
                provided(TurnRunner.class, runner),
                provided(BestieManagement.Owner.class, new BestieDomainProducer().managementOwner(profile())),
                provided(Prompt.class, (Prompt) Proxy.newProxyInstance(
                        getClass().getClassLoader(), new Class<?>[] {Prompt.class}, (proxy, method, invocationArgs) -> {
                            if (method.isDefault()) {
                                return InvocationHandler.invokeDefault(proxy, method, invocationArgs);
                            }
                            throw new AssertionError("No terminal reads in scripted composition");
                        })),
                provided(Args.class, new Args(args)));
        final var container = builder.start();
        foregroundEvents = new EventSender(container);
        return container;
    }

    private <T> ProvidedInstanceBean<T> provided(final Class<T> type, final T value) {
        return new ProvidedInstanceBean<>(DefaultScoped.class, type, () -> value);
    }

    private String pinOf(final String session) {
        return (String) records.latest("foreground-runtime", session, Map.class)
                .orElseThrow()
                .get("pin");
    }

    @Test
    void deferredFrontendWorkIsFencedByRevocationAndCannotFoldAnotherHumanPrompt() {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var release = new CompletableFuture<Boolean>();
            final var captured = new AtomicReference<TurnRunner.TurnRequest>();
            final var runner = new TurnRunner(noIndexing(), executor, null) {
                @Override
                public CompletionStage<Boolean> submit(final TurnRequest request) {
                    captured.set(request);
                    return release.thenCompose(ignored -> super.submit(request));
                }
            };
            final var frontend = new BestieForegroundFrontend(bridge, runner, store, null, null, null);
            final var admission = new BestieForegroundFrontend.Admission(setup(true), selection(), null);
            try (final var attachment = frontend.open(admission, null, output(), input())) {
                final var completion = attachment.submit("Do not dispatch after revocation.", () -> false);
                assertNotNull(captured.get().turnId());
                assertNull(captured.get().queuedPrompt());
                assertSame(
                        captured.get().loop(),
                        captured.get().env().session().runtime().loop());
                assertThrows(
                        IllegalStateException.class, () -> attachment.submit("Unrelated human input.", () -> false));
                assertThrows(IllegalStateException.class, () -> attachment.refresh(admission));
                final var source = sources.all().getFirst();
                sources.eligibility(
                        KnowledgeRecords.transaction(), records.revision(), source.id(), false, "2", policy);
                release.complete(true);
                assertThrows(
                        CompletionException.class,
                        () -> completion.toCompletableFuture().join());
                assertTrue(store.load(attachment.id()).isEmpty());
                assertThrows(IllegalStateException.class, () -> attachment.submit("No retry.", () -> false));
            }
        }
    }

    @Test
    void closedFrontendRejectsStaleExecutorWorkWithoutAppendingOrSpending() {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var release = new CompletableFuture<Boolean>();
            final var runner = new TurnRunner(noIndexing(), executor, null) {
                @Override
                public CompletionStage<Boolean> submit(final TurnRequest request) {
                    return release.thenCompose(ignored -> super.submit(request));
                }
            };
            final var frontend = new BestieForegroundFrontend(bridge, runner, store, null, null, null);
            final var admission = new BestieForegroundFrontend.Admission(setup(true), selection(), null);
            final var attachment = frontend.open(admission, null, output(), input());
            final var pending = attachment.submit("Stale queued work.", () -> false);
            attachment.close();
            try (final var replacement = frontend.open(admission, attachment.id(), output(), input())) {
                release.complete(true);
                assertThrows(
                        CompletionException.class,
                        () -> pending.toCompletableFuture().join());
                assertTrue(store.load(replacement.id()).isEmpty());
            }
        }
    }

    @Test
    void actualFrontendAppendFailureStopsBeforeTransportAndKeepsConservativeExposure() {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var frontend = new BestieForegroundFrontend(
                    bridge, new TurnRunner(noIndexing(), executor, null), store, null, null, null);
            final var admission = new BestieForegroundFrontend.Admission(setup(true), selection(), null);
            try (final var attachment = frontend.open(admission, null, output(), input())) {
                appendFails = true;
                final var completion = attachment.submit("Failed actual user append.", () -> false);
                assertThrows(
                        CompletionException.class,
                        () -> completion.toCompletableFuture().join());
                assertTrue(store.load(attachment.id()).isEmpty());
                assertTrue(sources.all()
                        .getFirst()
                        .boundaries()
                        .containsKey(LearningSources.recordDigest("user", "Failed actual user append.")));
                assertThrows(
                        IllegalStateException.class,
                        () -> attachment.submit("Do not retry automatically.", () -> false));
            }
        }
    }

    @Test
    void completedFrontendModelDoesNotClearTerminationDebt() {
        scriptedReply = Message.assistant("Completed local fixture.", List.of());
        expectedCalls = 1;
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var frontend = new BestieForegroundFrontend(
                    bridge, new TurnRunner(noIndexing(), executor, null), store, null, null, null);
            final var admission = new BestieForegroundFrontend.Admission(setup(true), selection(), null);
            try (final var attachment = frontend.open(admission, null, output(), input())) {
                terminated.set(false);
                assertThrows(
                        CompletionException.class,
                        () -> attachment
                                .submit("Finish the model, not its descendants.", () -> false)
                                .toCompletableFuture()
                                .join());
                assertEquals(2, store.load(attachment.id()).size());
                assertThrows(IllegalStateException.class, () -> bridge.resume(attachment.id(), selection()));
                assertThrows(IllegalStateException.class, () -> attachment.submit("Blocked retry.", () -> false));
            }
        }
    }

    @Test
    void constructionFailureWithUnconfirmedResourcesRetainsOwnershipDebt() {
        constructionFails = true;
        terminated.set(false);
        assertThrows(IllegalStateException.class, () -> bridge.openNew(setup(true), selection(), null));
        constructionFails = false;
        terminated.set(true);
        assertThrows(
                IllegalStateException.class,
                () -> bridge.resume(sources.all().getFirst().session(), selection()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitBusyBtwIsConcurrentAndDoesNotRewriteOrFinishMain(
            final boolean mainFirst, @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        remember("Concurrent side questions retain the root pin.");
        Files.writeString(workspace.resolve("fixture.txt"), "side-read-evidence");
        final var scoped =
                localResources(() -> List.of("read", "write_file"), scratchRoot, () -> {}, () -> AgentMode.BUILD);
        final var retainedRuntime = new AtomicReference<SessionRuntime>();
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                (id, generation, selected, authority) -> {
                    final var runtime = scoped.create(id, generation, selected, authority);
                    retainedRuntime.set(runtime);
                    return runtime;
                },
                store,
                scoped,
                clock,
                routes,
                executions);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        final var mainEntered = new CompletableFuture<Void>();
        final var mainRelease = new CompletableFuture<Void>();
        final var sideEntered = new CompletableFuture<Void>();
        final var sideRelease = new CompletableFuture<Void>();
        final var sideRounds = new AtomicInteger();
        expectedCalls = 3;
        scriptedProvider = request -> {
            assertEquals(settings, request.settings());
            if (request.sessionId().startsWith("btw-")) {
                assertTrue(request.messages().stream()
                        .anyMatch(m -> "user".equals(m.role()) && "Main prompt.".equals(m.content())));
                assertFalse(request.messages().stream().anyMatch(m -> "Main answer.".equals(m.content())));
                assertEquals(
                        Set.of("read"),
                        request.tools().stream().map(t -> t.function().name()).collect(Collectors.toSet()));
                if (sideRounds.incrementAndGet() == 1) {
                    sideEntered.complete(null);
                    sideRelease.join();
                    return Message.assistant(
                            "Read only.",
                            List.of(
                                    new ToolCall(
                                            "side-read",
                                            "function",
                                            new ToolCall.FunctionCall("read", "{\"path\":\"fixture.txt\"}"),
                                            0),
                                    new ToolCall(
                                            "side-write",
                                            "function",
                                            new ToolCall.FunctionCall(
                                                    "write_file", "{\"path\":\"bad.txt\",\"content\":\"no\"}"),
                                            1)));
                }
                assertTrue(request.messages().stream()
                        .anyMatch(m -> "side-read".equals(m.toolCallId())
                                && m.content().toString().contains("side-read-evidence")));
                assertTrue(request.messages().stream()
                        .anyMatch(m -> "side-write".equals(m.toolCallId())
                                && m.content().toString().contains("Permission denied")));
                return Message.assistant("Independent side answer.", List.of());
            }
            mainEntered.complete(null);
            mainRelease.join();
            return Message.assistant("Main answer.", List.of());
        };
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var answerer = pinnedAnswerer(executor);
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    foregroundConfiguration(),
                    profile(),
                    executions);
            final var frontend = new BestieForegroundFrontend(
                    sessions, new TurnRunner(noIndexing(), executor, null), store, scoped, answerer, children);
            try (final var attachment = frontend.open(
                    new BestieForegroundFrontend.Admission(setup(true), selected, null), null, output(), input())) {
                final var main = attachment.submit("Main prompt.", () -> false).toCompletableFuture();
                mainEntered.get(15, TimeUnit.SECONDS);
                final var runtime = retainedRuntime.get();
                final var pin = executions.foreground(attachment.id());
                final var side = attachment
                        .ask("Read the fixture, independently.", () -> false)
                        .toCompletableFuture();
                sideEntered.get(15, TimeUnit.SECONDS); // Positive proof: side dispatch entered while main is held.
                assertEquals(2, models.get());
                assertSame(pin, executions.foreground(attachment.id()));
                assertThrows(IllegalStateException.class, () -> attachment.submit("Not queued.", () -> false));
                assertThrows(
                        IllegalStateException.class, () -> attachment.ask("Second side is not queued.", () -> false));
                if (mainFirst) {
                    mainRelease.complete(null);
                    assertFalse(main.isDone(), "Main completion must retain the auxiliary resource receipt");
                    assertFalse(scoped.allResourcesTerminated(attachment.id(), 1));
                    sideRelease.complete(null);
                } else {
                    sideRelease.complete(null);
                    assertEquals(
                            "Independent side answer.",
                            side.get(15, TimeUnit.SECONDS).text());
                    assertFalse(main.isDone(), "Side completion must not terminate the main request");
                    assertTrue(runtime.loop().hasActiveExecution());
                    mainRelease.complete(null);
                }
                assertEquals(
                        "Independent side answer.",
                        side.get(15, TimeUnit.SECONDS).text());
                assertTrue(main.get(15, TimeUnit.SECONDS));
                assertSame(pin, executions.foreground(attachment.id()));
                assertEquals(2, runtime.usage().auxiliaryRequests());
                assertEquals(4, runtime.usage().auxiliaryPromptTokens());
                assertEquals(6, runtime.usage().auxiliaryCompletionTokens());
                assertFalse(Files.exists(workspace.resolve("bad.txt")));
                assertEquals(
                        List.of("Main prompt.", "Main answer."),
                        store.load(attachment.id()).stream()
                                .map(m -> m.content().toString())
                                .toList());
                final var child = sources.all().stream()
                        .filter(s -> s.purpose() == LearningSources.Purpose.SUBAGENT)
                        .findFirst()
                        .orElseThrow();
                assertFalse(child.boundaries().isEmpty());
                assertTrue(child.inherited().inheritedReferences().stream()
                        .anyMatch(ref -> ref.endsWith("/" + attachment.id())));
                assertTrue(store.load(child.session()).stream().anyMatch(m -> "side-read".equals(m.toolCallId())));
                assertTrue(scoped.allResourcesTerminated(attachment.id(), 1));
            } finally {
                mainRelease.complete(null);
                sideRelease.complete(null);
                answerer.release();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "revoke", "purge"})
    void queuedAuxiliaryBtwCannotDispatchAfterFence(
            final String fence, @TempDir final Path workspace, @TempDir final Path scratchRoot) throws Exception {
        final var ceiling = new AtomicReference<>(List.of("read"));
        final var scoped = localResources(ceiling::get, scratchRoot, () -> {}, () -> AgentMode.PLAN);
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var selected = new BestieForegroundSessions.Selection(
                workspace.toRealPath(), "project", destination, policy, "", Set.of(), 24000, null, settings, null);
        try (final var queued = new QueuedExecutor();
                final var mainExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var answerer = pinnedAnswerer(queued);
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    foregroundConfiguration(),
                    profile(),
                    executions);
            final var frontend = new BestieForegroundFrontend(
                    sessions, new TurnRunner(noIndexing(), mainExecutor, null), store, scoped, answerer, children);
            try (final var attachment = frontend.open(
                    new BestieForegroundFrontend.Admission(setup(true), selected, null), null, output(), input())) {
                final var side =
                        attachment.ask("Queued explicit question.", () -> false).toCompletableFuture();
                assertFalse(scoped.allResourcesTerminated(attachment.id(), 1));
                switch (fence) {
                    case "cancel" -> attachment.cancelBtw();
                    case "revoke" -> ceiling.set(List.of());
                    case "purge" -> Files.delete(store.path(attachment.id()));
                    default -> throw new AssertionError(fence);
                }
                try {
                    queued.runPending();
                } finally {
                    Thread.interrupted();
                }
                assertTrue(side.isCompletedExceptionally());
                assertEquals(0, models.get());
                assertTrue(scoped.allResourcesTerminated(attachment.id(), 1));
                assertTrue(sources.all().stream()
                        .filter(s -> s.purpose() == LearningSources.Purpose.SUBAGENT)
                        .allMatch(s -> store.load(s.session()).isEmpty()));
            } finally {
                answerer.release();
            }
        }
    }

    @Test
    void unsupportedAuxiliaryBtwDoesNotUseOrdinaryBackend() {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var frontend = new BestieForegroundFrontend(
                    bridge, new TurnRunner(noIndexing(), executor, null), store, null, null, null);
            try (final var attachment = frontend.open(
                    new BestieForegroundFrontend.Admission(setup(true), selection(), null), null, output(), input())) {
                assertThrows(
                        IllegalStateException.class,
                        () -> attachment.submit("/btw Explicit side question", () -> false));
                assertEquals(0, models.get());
                assertTrue(store.load(attachment.id()).isEmpty());
            }
        }
    }

    @Test
    void webBtwUsesActiveAttachmentAndDurableRequestReceiptWithoutBackendLookup() throws Exception {
        final var scoped = resources;
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                scoped::create,
                store,
                scoped,
                clock,
                routes,
                executions);
        final var mainEntered = new CompletableFuture<Void>();
        final var mainRelease = new CompletableFuture<Void>();
        expectedCalls = 2;
        scriptedProvider = request -> {
            if (request.sessionId().startsWith("btw-")) {
                return Message.assistant("Web side answer.", List.of());
            }
            mainEntered.complete(null);
            mainRelease.join();
            return Message.assistant("Web main answer.", List.of());
        };
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var answerer = pinnedAnswerer(executor);
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    foregroundConfiguration(),
                    profile(),
                    executions);
            final var frontend = new BestieForegroundFrontend(
                    sessions, new TurnRunner(noIndexing(), executor, null), store, scoped, answerer, children);
            final var resolutions = new AtomicInteger();
            final var receipts =
                    new BestieForegroundReceipts(new BestieJournal(temporary.resolve("state/journal")), mapper);
            final var chat = new BestieForegroundChat(receipts, () -> {
                resolutions.incrementAndGet();
                return new BestieForegroundChat.Runtime(
                        frontend,
                        input -> new BestieForegroundCommand.Entry(
                                new BestieForegroundFrontend.Admission(setup(true), selection(), null),
                                output(),
                                input()),
                        () -> {});
            });
            final var mainInput = new BestieForegroundCommand.Conf(
                    "Web main prompt.", true, null, "project", temporary.toString(), "p", "m", null, null);
            final var sideInput = new BestieForegroundCommand.Conf(
                    "/btw Web side question?",
                    true,
                    "request:web-main",
                    "project",
                    temporary.toString(),
                    "p",
                    "m",
                    null,
                    null);
            final var main = CompletableFuture.supplyAsync(() -> chat.send("web-main", mainInput), executor);
            try {
                mainEntered.get(15, TimeUnit.SECONDS);
                assertEquals("absent", chat.inspect("web-side", sideInput).status());
                final var answer = chat.send("web-side", sideInput);
                assertEquals("complete", answer.status());
                assertEquals(List.of("Web side answer."), answer.assistantTexts());
                assertFalse(main.isDone());
                assertEquals(answer, chat.send("web-side", sideInput));
                assertEquals(answer, chat.inspect("web-side", sideInput));
                assertEquals(
                        1, resolutions.get(), "BTW cannot resolve an ordinary backend or attach a competing owner");
                assertEquals(2, models.get());
                final var cancelInput = new BestieForegroundCommand.Conf(
                        "/btw-cancel", true, "request:web-main", "project", temporary.toString(), "p", "m", null, null);
                final var cancellation = chat.send("web-side-cancel", cancelInput);
                assertEquals("complete", cancellation.status());
                assertEquals(cancellation, chat.send("web-side-cancel", cancelInput));
                assertFalse(main.isDone(), "Cancelling BTW cannot cancel the main request");
                assertEquals(2, models.get());
                final var rewritten = new BestieForegroundCommand.Conf(
                        "/btw No route replacement",
                        true,
                        "request:web-main",
                        "project",
                        temporary.toString(),
                        "p",
                        "other",
                        null,
                        null);
                assertEquals(
                        "rejected", chat.send("web-side-rewrite", rewritten).status());
                assertEquals(2, models.get());
            } finally {
                mainRelease.complete(null);
            }
            assertEquals("complete", main.get(15, TimeUnit.SECONDS).status());
            assertEquals(List.of("Web main answer."), main.join().assistantTexts());
            answerer.release();
        }
    }

    @Test
    void cancelledQueuedAuxiliaryLeavesBusyMainAlive() throws Exception {
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                resources::create,
                store,
                resources,
                clock,
                routes,
                executions);
        final var entered = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        expectedCalls = 1;
        scriptedProvider = request -> {
            assertFalse(request.sessionId().startsWith("btw-"));
            entered.complete(null);
            release.join();
            return Message.assistant("Main survived auxiliary cancellation.", List.of());
        };
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var queued = new QueuedExecutor()) {
            final var answerer = pinnedAnswerer(queued);
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    foregroundConfiguration(),
                    profile(),
                    executions);
            final var frontend = new BestieForegroundFrontend(
                    sessions, new TurnRunner(noIndexing(), executor, null), store, resources, answerer, children);
            try (final var attachment = frontend.open(
                    new BestieForegroundFrontend.Admission(setup(true), selection(), null), null, output(), input())) {
                final var main =
                        attachment.submit("Main stays active.", () -> false).toCompletableFuture();
                try {
                    entered.get(15, TimeUnit.SECONDS);
                    final var side = attachment
                            .ask("Queued side must never dispatch.", () -> false)
                            .toCompletableFuture();
                    attachment.cancelBtw();
                    assertFalse(resources.allResourcesTerminated(attachment.id(), 1));
                    try {
                        queued.runPending();
                    } finally {
                        Thread.interrupted();
                    }
                    assertTrue(side.isCompletedExceptionally());
                    assertFalse(main.isDone());
                    assertEquals(1, models.get());
                    assertThrows(IllegalStateException.class, () -> attachment.submit("Not queued.", () -> false));
                } finally {
                    release.complete(null);
                }
                assertTrue(main.get(15, TimeUnit.SECONDS));
                assertEquals(2, store.load(attachment.id()).size());
                assertTrue(resources.allResourcesTerminated(attachment.id(), 1));
            } finally {
                release.complete(null);
                answerer.release();
            }
        }
    }

    @Test
    void returnedAuxiliaryAnswerCannotCertifyUndrainedProviderTransport() throws Exception {
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                resources::create,
                store,
                resources,
                clock,
                routes,
                executions);
        expectedCalls = 1;
        scriptedProvider = request -> Message.assistant("Unconfirmed transport answer.", List.of());
        exchangeDrains = false;
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var answerer = pinnedAnswerer(executor);
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    foregroundConfiguration(),
                    profile(),
                    executions);
            final var session = sessions.openNew(setup(true), selection(), null);
            try {
                final var main = session.beginTurn();
                final var side = session.beginSideQuestion(children);
                assertThrows(
                        CompletionException.class,
                        () -> resources
                                .askSideQuestion(
                                        session.id(),
                                        side,
                                        answerer,
                                        "Explicit question with an unproven transport.",
                                        () -> false)
                                .toCompletableFuture()
                                .join());
                assertFalse(side.resources().drained());
                assertFalse(resources.allResourcesTerminated(session.id(), 1));
                assertThrows(IllegalArgumentException.class, () -> session.finishSideQuestion(side));
                assertThrows(IllegalArgumentException.class, () -> session.finishTurn(main));
                assertEquals(
                        "active",
                        records.latest("foreground", session.id(), Map.class)
                                .orElseThrow()
                                .get("state"));
            } finally {
                exchangeDrains = true; // An actual later close supplies positive proof; never a Future status.
                session.close();
                answerer.release();
            }
        }
    }

    @Test
    void auxiliaryTransportDebtDoesNotCancelRunningMain() throws Exception {
        final var sessions = new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                resources::create,
                store,
                resources,
                clock,
                routes,
                executions);
        final var entered = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        expectedCalls = 2;
        scriptedProvider = request -> {
            if (request.sessionId().startsWith("btw-")) {
                return Message.assistant("Unconfirmed side answer.", List.of());
            }
            entered.complete(null);
            release.join();
            return Message.assistant("Main finished independently.", List.of());
        };
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var answerer = pinnedAnswerer(executor);
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    foregroundConfiguration(),
                    profile(),
                    executions);
            final var frontend = new BestieForegroundFrontend(
                    sessions, new TurnRunner(noIndexing(), executor, null), store, resources, answerer, children);
            try (final var attachment = frontend.open(
                    new BestieForegroundFrontend.Admission(setup(true), selection(), null), null, output(), input())) {
                final var main = attachment
                        .submit("Main must not be cancelled by auxiliary debt.", () -> false)
                        .toCompletableFuture();
                try {
                    entered.get(15, TimeUnit.SECONDS);
                    exchangeDrains = false;
                    assertThrows(
                            CompletionException.class,
                            () -> attachment
                                    .ask("Explicit undrained side question.", () -> false)
                                    .toCompletableFuture()
                                    .join());
                    assertFalse(main.isDone());
                    assertEquals(
                            "active",
                            records.latest("foreground", attachment.id(), Map.class)
                                    .orElseThrow()
                                    .get("state"));
                    assertThrows(IllegalStateException.class, () -> attachment.submit("Not queued.", () -> false));
                } finally {
                    exchangeDrains = true;
                    release.complete(null);
                }
                assertThrows(
                        CompletionException.class,
                        () -> main.orTimeout(15, TimeUnit.SECONDS).join());
            } finally {
                release.complete(null);
                answerer.release();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ceiling", "purge"})
    void privateProviderQueueRechecksAuxiliaryAuthorityBeforeDispatch(final String fence) throws Exception {
        final var queued = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        final var ceiling = new AtomicReference<>(List.<String>of());
        try (final var delayed = new ChatClient() {
                    @Override
                    public ChatResult chat(
                            final ChatCompletionRequest request,
                            final Consumer<PauseEvent> pauses,
                            final BooleanSupplier cancelled)
                            throws IOException, InterruptedException {
                        queued.complete(null);
                        release.join();
                        if (cancelled.getAsBoolean()) {
                            throw new InterruptedException("Auxiliary authority revoked in provider queue");
                        }
                        return client.chat(request, pauses, cancelled);
                    }
                };
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var scoped =
                    new BestieForegroundResources(
                            client, configuration, mapper, providers, clock, gates, factory, ceiling::get, () -> {
                                throw new AssertionError("No tools were admitted");
                            }) {
                        @Override
                        protected Exchange openExchange() {
                            return new Exchange() {
                                private boolean closed;

                                @Override
                                public ChatClient client() {
                                    return delayed;
                                }

                                @Override
                                public void close() {
                                    closed = true;
                                }

                                @Override
                                public boolean terminated() {
                                    return closed;
                                }
                            };
                        }
                    };
            final var sessions = new BestieForegroundSessions(
                    records,
                    knowledge,
                    sources,
                    adapter,
                    ownership,
                    scoped::create,
                    store,
                    scoped,
                    clock,
                    routes,
                    executions);
            final var answerer = pinnedAnswerer(executor);
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    foregroundConfiguration(),
                    profile(),
                    executions);
            try (final var session = sessions.openNew(setup(true), selection(), null)) {
                final var side = session.beginSideQuestion(children);
                final var answer = scoped.askSideQuestion(
                                session.id(), side, answerer, "Queued private provider question.", () -> false)
                        .toCompletableFuture();
                try {
                    queued.get(15, TimeUnit.SECONDS);
                    if (fence.equals("ceiling")) {
                        ceiling.set(List.of("read"));
                    } else {
                        Files.delete(store.path(session.id()));
                    }
                } finally {
                    release.complete(null);
                }
                assertThrows(
                        CompletionException.class,
                        () -> answer.orTimeout(15, TimeUnit.SECONDS).join());
                assertEquals(0, models.get(), "A private provider queue cannot hide a post-revocation inference");
                session.finishSideQuestion(side);
                assertTrue(scoped.allResourcesTerminated(session.id(), 1));
            } finally {
                release.complete(null);
                answerer.release();
            }
        }
    }

    private BtwAnswerer pinnedAnswerer(final ExecutorService executor) {
        final var emitter = executionEvents();
        return new BtwAnswerer(
                client,
                store,
                configuration,
                executor,
                null,
                ToolRegistry.isolated(List.of()),
                new ToolExecutionService(configuration, emitter, List.of()),
                mapper,
                providers,
                clock,
                emitter,
                null,
                null,
                null,
                gates);
    }

    private EventSender executionEvents() {
        return BestieExecutionTestSupport.forwardTo(event -> {
            if (foregroundEvents != null) {
                foregroundEvents.emit(event);
            } else {
                BestieExecutionTestSupport.dispatch(executions, event);
            }
        });
    }

    private MavenRepositoryKnowledgeService noIndexing() {
        return new MavenRepositoryKnowledgeService() {
            @Override
            public IndexRun currentIndex(final Path root) {
                return null;
            }
        };
    }

    private ShellFrontend output() {
        return (ShellFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> null);
    }

    private ShellIO input() {
        return (ShellIO) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellIO.class}, (proxy, method, args) -> {
                    if (method.getName().equals("confirm")) {
                        return CompletableFuture.completedStage(false);
                    }
                    return null;
                });
    }

    private BestieForegroundSessions.Selection selection() {
        return new BestieForegroundSessions.Selection(
                temporary, "project", destination, policy, "", Set.of(), 24000, null, settings, null);
    }

    private BestieForegroundSessions.Session.ForegroundState foregroundEvidence(
            final BestieForegroundSessions.Turn turn) {
        return executions.foreground(turn.sessionId()).turn(turn.sessionId(), turn.id());
    }

    private TestMemory access(final BestieForegroundSessions.Turn turn) {
        return new TestMemory(foregroundEvidence(turn));
    }

    private record TestMemory(BestieForegroundSessions.Session.ForegroundState state) {
        String memory(final boolean global, final Path root) {
            state.checkActive();
            return state.access().memory(global, root);
        }

        String write(final boolean global, final String fact, final Path root) {
            state.checkActive();
            return state.write(global, fact, root);
        }
    }

    private SessionEntry text(final String text) {
        return SessionEntry.of(clock.millis(), "assistant", text, null, null);
    }

    private String remember(final String text) {
        return knowledge
                .remember(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        new BestieKnowledgeService.HumanInstruction("human", text, "project"),
                        policy,
                        destination,
                        now)
                .itemId();
    }
}
