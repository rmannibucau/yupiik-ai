/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import dev.tamboui.tui.event.KeyCode;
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
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieDomainProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieForegroundProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.bootstrap.BestieTuiProducer;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.cli.BestieTuiFrontend;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.cli.prompt.Prompt;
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
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.tui.TuiCommand;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises real core runtime construction and file evidence without a provider transport. */
@ResourceLock("io.yupiik-jul-handler")
// A script can perform several bounded UI operations; this is not a production turn deadline.
@Timeout(240)
class BestieTuiCommandTest {
    private final SubagentDeliveryBus deliveryBus = new SubagentDeliveryBus();
    private final BestieExecutions executions = new BestieExecutions();
    // The isolated containers disable discovered listeners; send Core events to the shared Bestie registry.
    private final EventSender events =
            BestieExecutionTestSupport.forwardTo(event -> BestieExecutionTestSupport.dispatch(executions, event));
    private final TestStandardStreams streams = new TestStandardStreams();

    @TempDir
    Path temporary;

    private final Instant now = Instant.parse("2026-11-27T00:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final ChatSettings settings = new ChatSettings("p", "m", null, null);
    private Message scriptedReply;
    private final List<ChatCompletionRequest> requests = new ArrayList<>();
    private int expectedCalls;
    private final AtomicInteger models = new AtomicInteger();
    private final AtomicInteger constructions = new AtomicInteger();
    private String constructedSession;
    private Path constructedWorkdir;
    private RuntimeContainer container;
    private Instance<JsonMapper> mapperHandle;
    private JsonMapper mapper;
    private KnowledgeRecords records;
    private BestieKnowledgeService knowledge;
    private LearningSources sources;
    private BestieKnowledgeAdapter adapter;
    private FileSessionStore store;
    private BestieForegroundOwnership ownership;
    private ChatClient client;
    private CodingAgentConfiguration configuration;
    private ProviderManager providers;
    private SessionRuntimeFactory factory;
    private ProviderConcurrencyGates gates;
    private BestieForegroundResources resources;
    private final AtomicInteger exchangesClosed = new AtomicInteger();
    private boolean exchangeDrains = true;
    private Consumer<BooleanSupplier> onModel = cancelled -> {};
    private boolean streamingReply;

    @BeforeEach
    void setup() throws Exception {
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
        Files.writeString(temporary.resolve("persona.txt"), "Expanded trusted file persona.");
        // Literal immutable fixture; never start the application or load user/provider configuration.
        configuration =
                mapper.fromString(CodingAgentConfiguration.class, """
                    {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                     "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                     "llm":{"maxIterations":2},"pruning":{},"compression":{},"optimize":{},"todos":{},
                     "memory":{"mode":"AUTO"},"skills":{"enabled":false,"exclusiveRoots":true,"roots":[]},
                     "httpClient":{},"tools":{"parallelReadonly":false},
                     "agents":[{"name":"persona","prompt":"Trusted persona: use concise prose."},
                       {"name":"file-persona","prompt":"%s/persona.txt"}],
                     "sandbox":{"enabled":true,"helper":{"executable":"never-launch"},"macOs":{"experimental":false},
                       "filesystem":{"allowRead":[],"allowWrite":[],"denyRead":[],"denyWrite":[]},
                       "network":{"allowedDomains":[]},"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                       "unix":{"socketBridges":[]}},
                     "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                       "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                    """.formatted(temporary, temporary, temporary));
        providers = new ProviderManager(configuration, mapper);
        final var journal = new BestieJournal(temporary.resolve("state/journal"));
        records = new KnowledgeRecords(journal, mapper);
        knowledge = new BestieKnowledgeService(records);
        sources = new LearningSources(records, mapper);
        ownership = new BestieForegroundOwnership(temporary, journal, mapper);
        adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
        store = new FileSessionStore(configuration, mapper, clock) {
            @Override
            public void append(final String id, final SessionEntry entry) {
                final var source = sources.all().stream()
                        .filter(s -> s.session().equals(id))
                        .findFirst()
                        .orElseThrow();
                assertTrue(
                        source.boundaries()
                                .containsKey(LearningSources.recordDigest(entry.role(), (String) entry.content())),
                        "Exposure must be durable before the transcript entry becomes visible");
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
                requests.add(request);
                assertTrue(
                        request.tools() == null || request.tools().isEmpty(),
                        "The conversation-only authority must not acquire tools or children");
                onModel.accept(cancelled);
                if (scriptedReply != null) {
                    assertEquals(settings, request.settings());
                    assertEquals("m", request.model());
                    if (streamingReply) {
                        deltas.accept(new LlmStreamEvent.TextDelta((String) scriptedReply.content()));
                    }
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
                        new ToolExecutionService(configuration, events, List.of()),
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
                        events,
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
                    public SessionRuntime createForegroundConversation(
                            final String id, final Path workdir, final ChatClient client, final String persona) {
                        constructedSession = id;
                        constructedWorkdir = workdir;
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
    }

    @AfterEach
    void close() {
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

    private BestieConfigurationService foregroundCatalog(final boolean allowCustom) throws Exception {
        Files.createDirectories(store.dir());
        Files.writeString(temporary.resolve("configuration.json"), """
            {"bestie":{
              "foreground":{"defaultProject":"primary","dataPolicy":"foreground","allowCustomProjectDir":%s},
              "dataPolicies":{"foreground":{"allowedModelRefs":["$p/m"]}},
              "projects":{"primary":{"path":"%s","foreground":true},
                          "alternate":{"path":"%s","foreground":true},
                          "task-only":{"path":"%s"}}}}
            """.formatted(
                        allowCustom,
                        Files.createDirectory(temporary.resolve("primary-project")),
                        Files.createDirectory(temporary.resolve("alternate-project")),
                        Files.createDirectory(temporary.resolve("task-project"))));
        return new BestieConfigurationService(
                profile(),
                mapper,
                new BestieRuntimeConfiguration(
                        configuration.storageHome(), configuration.memory(), configuration.skills()));
    }

    private <T> ProvidedInstanceBean<T> provided(final Class<T> type, final T value) {
        return new ProvidedInstanceBean<>(DefaultScoped.class, type, () -> value);
    }

    private MavenRepositoryKnowledgeService noIndexing() {
        return new MavenRepositoryKnowledgeService() {
            @Override
            public IndexRun currentIndex(final Path root) {
                return null;
            }
        };
    }

    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final AtomicInteger managementReads = new AtomicInteger();
    private Runnable beforeRead = () -> {};

    private RuntimeContainer terminalContainer(
            final BestieConfigurationService service, final TurnRunner runner, final String... extra) {
        final var arguments = new ArrayList<>(List.of("bestie", "tui"));
        arguments.addAll(List.of(extra));
        return ConfiguringContainer.of()
                .register(streams)
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) ->
                                bean.getClass().getPackageName().equals(CliModule.class.getPackageName())
                                        || bean.type() == BestieForegroundProducer.class
                                        || bean.type() == BestieForegroundRoutes.class
                                        || bean.type() == BestieForegroundSessions.class
                                        || bean.type() == BestieForegroundFrontend.class
                                        || bean.type() == BestieForegroundCommand.EntryAuthority.class
                                        || bean.type() == BestieTuiProducer.class
                                        || bean.type() == BestieTuiFrontend.class
                                        || bean.type().getTypeName().contains("BestieTuiCommand")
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
                        provided(BestieExecutions.class, executions),
                        provided(KnowledgeRecords.class, records),
                        provided(BestieKnowledgeService.class, knowledge),
                        provided(LearningSources.class, sources),
                        provided(BestieKnowledgeAdapter.class, adapter),
                        provided(BestieForegroundOwnership.class, ownership),
                        provided(BestieForegroundResources.class, resources),
                        provided(
                                BtwAnswerer.class,
                                new BtwAnswerer(
                                        client,
                                        store,
                                        configuration,
                                        commandExecutor,
                                        null,
                                        ToolRegistry.isolated(List.of()),
                                        new ToolExecutionService(configuration, events, List.of()),
                                        mapper,
                                        providers,
                                        clock,
                                        events,
                                        null,
                                        null,
                                        null,
                                        gates)),
                        provided(
                                BestieChildSessions.class,
                                new BestieChildSessions(
                                        records,
                                        knowledge,
                                        sources,
                                        store,
                                        mapper,
                                        clock,
                                        service,
                                        profile(),
                                        executions)),
                        provided(FileSessionStore.class, store),
                        provided(
                                BestieOwnedSessionPurge.class,
                                BestieOwnedSessionPurge.forFileStore(
                                        records,
                                        new ServiceAdmissionGate(
                                                temporary,
                                                new BestieJournal(temporary.resolve("state/journal")),
                                                mapper),
                                        store)),
                        provided(Clock.class, clock),
                        provided(ProviderManager.class, providers),
                        provided(JsonMapper.class, mapper),
                        provided(CodingAgentConfiguration.class, configuration),
                        provided(BestieConfigurationService.class, service),
                        provided(TurnRunner.class, runner),
                        provided(ExecutorService.class, commandExecutor),
                        provided(TuiCommand.class, terminalScreen),
                        provided(SecretRedactor.class, new SecretRedactor(null, null)),
                        provided(BestieManagement.Owner.class, new BestieDomainProducer().managementOwner(profile())),
                        provided(
                                BestieManagement.class,
                                new BestieManagement(Map.of("activity", new BestieManagement.Port() {
                                    @Override
                                    public CompletionStage<BestieManagement.View> read(
                                            final BestieManagement.Owner owner, final String target) {
                                        managementReads.incrementAndGet();
                                        assertEquals(0, models.get(), "Navigation must not send model input");
                                        return CompletableFuture.completedFuture(new BestieManagement.View(
                                                "activity",
                                                "1",
                                                "unknown",
                                                "Scripted management view",
                                                List.of(),
                                                List.of()));
                                    }

                                    @Override
                                    public CompletionStage<BestieManagement.Result> mutate(
                                            final BestieManagement.Owner owner,
                                            final BestieManagement.Command command) {
                                        throw new AssertionError("No implicit management mutation");
                                    }
                                }))),
                        provided(Prompt.class, (Prompt) prompt -> {
                            beforeRead.run();
                            return Optional.ofNullable(lines.pollFirst());
                        }),
                        provided(Args.class, new Args(arguments)))
                .start();
    }

    private ExecutorService commandExecutor;
    private TuiCommand terminalScreen;
    private int terminalWidth = 120;
    private String lastScreen;
    private TerminalScript terminalScript;

    @FunctionalInterface
    private interface TerminalScript {
        void run(BestieTerminalFixture terminal) throws Exception;
    }

    private void terminal(final BestieConfigurationService service, final String... arguments) {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            commandExecutor = executor;
            final var terminal = new BestieTerminalFixture(terminalWidth);
            terminalScreen = terminal.command(configuration, mapper, executor, clock);
            try (final var composition =
                            terminalContainer(service, new TurnRunner(noIndexing(), executor, null), arguments);
                    final var awaiter = composition.lookup(CliAwaiter.class)) {
                assertTrue(sources.all().isEmpty() || constructions.get() > 0);
                final var running =
                        CompletableFuture.runAsync(() -> awaiter.instance().await(), executor);
                Throwable inputFailure = null;
                try {
                    terminal.awaitReady(running);
                    assertTrue(terminal.screen().contains("Bestie"), terminal.screen());
                    assertTrue(terminal.screen().contains("conversation"), terminal.screen());
                    if (terminalScript != null) {
                        terminalScript.run(terminal);
                    } else {
                        while (!lines.isEmpty()) {
                            beforeRead.run();
                            final var input = lines.removeFirst();
                            if (input.startsWith("/management ")) {
                                final var navigation = terminal.inputAsync(input);
                                final var page = input.substring("/management ".length());
                                terminal.awaitScreen(Character.toUpperCase(page.charAt(0)) + page.substring(1));
                                terminal.awaitScreen("Refresh observation");
                                terminal.key(KeyCode.ESCAPE);
                                navigation.get(60, TimeUnit.SECONDS);
                                terminal.barrier();
                            } else {
                                terminal.input(input);
                            }
                        }
                    }
                } catch (final Exception | AssertionError failure) {
                    inputFailure = failure;
                    failure.addSuppressed(new IllegalStateException("Fixture " + temporary + ", models="
                            + models.get() + ", constructions=" + constructions.get() + "\n"
                            + terminal.diagnostics()));
                    throw failure;
                } finally {
                    lastScreen = terminal.screen();
                    terminal.quit();
                    try {
                        running.get(60, TimeUnit.SECONDS);
                    } catch (final Exception failure) {
                        if (inputFailure == null) {
                            throw failure;
                        }
                        inputFailure.addSuppressed(failure);
                    }
                }
            } catch (final Exception failure) {
                throw new IllegalStateException(failure);
            }
        }
    }

    @Test
    void busyFullScreenBtwUsesProductHookAndDoesNotQueueOrdinaryInput() throws Exception {
        scriptedReply = Message.assistant("Explicit side and main fixture answer.", List.of());
        expectedCalls = 2;
        final var mainEntered = new CompletableFuture<Void>();
        final var releaseMain = new CompletableFuture<Void>();
        final var sideEntered = new CompletableFuture<Void>();
        onModel = cancelled -> {
            if (models.get() == 1) {
                mainEntered.complete(null);
                releaseMain.join();
            } else {
                sideEntered.complete(null);
            }
        };
        terminalScript = terminal -> {
            final var main = terminal.inputAsync("Main foreground question.");
            try {
                mainEntered.get(60, TimeUnit.SECONDS);
                final var side = terminal.inputAsync("/btw Deliberate side question.");
                sideEntered.get(60, TimeUnit.SECONDS);
                side.get(60, TimeUnit.SECONDS);
                terminal.awaitScreen("Explicit side and main fixture answer.");
                assertFalse(main.isDone(), "The BTW overlay cannot finish the main operation");
                terminal.key(KeyCode.ESCAPE);
                terminal.barrier();
                assertEquals(2, models.get());
                final var root = sources.all().stream()
                        .filter(s -> s.purpose() == LearningSources.Purpose.FOREGROUND)
                        .findFirst()
                        .orElseThrow();
                assertEquals(1, store.load(root.session()).size(), "No BTW protocol may enter the root transcript");
            } finally {
                releaseMain.complete(null);
            }
            main.get(60, TimeUnit.SECONDS);
            terminal.barrier();
            terminal.input("/quit");
        };
        terminal(foregroundConfiguration());
        assertEquals(1, constructions.get());
        assertEquals(2, sources.all().size());
        assertEquals(2, exchangesClosed.get());
    }

    @Test
    void filePersonaIsExpandedBeforeRuntimeAndEditsCannotReplaceTheLiveSnapshot() throws Exception {
        scriptedReply = Message.assistant("File persona reply.", List.of());
        expectedCalls = 1;
        beforeRead = () -> {
            if (models.get() == 1) {
                try {
                    Files.writeString(temporary.resolve("persona.txt"), "Edited after runtime construction.");
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        };
        lines.addAll(List.of("/send First turn.", "/send Second turn.", "/quit"));
        final var service = foregroundConfiguration();
        final var failure = assertThrows(RuntimeException.class, () -> terminal(service, "--profile", "file-persona"));
        assertCause(failure, "Foreground settings changed; leave and reopen rather than replacing a live pin");
        assertEquals(1, constructions.get());
        assertEquals(1, requests.size(), "An edited persona cannot silently refresh the live pin or spend again");
        for (final var request : requests) {
            final var system = request.messages().stream()
                    .filter(message -> "system".equals(message.role()))
                    .map(message -> message.content().toString())
                    .findFirst()
                    .orElseThrow();
            assertTrue(system.contains("Expanded trusted file persona."));
            assertFalse(system.contains("Edited after runtime construction."));
        }
    }

    @Test
    void namedPersonaSurvivesResumeAndCannotChangeTheLivePinOrReplay() throws Exception {
        scriptedReply = Message.assistant("Persona reply.", List.of());
        expectedCalls = 3;
        final var service = foregroundConfiguration();
        lines.addAll(List.of("/send First human turn.", "/profile unknown", "/send Second human turn.", "/quit"));
        terminal(service, "--profile", "persona");
        final var id = sources.all().getFirst().session();
        assertEquals("persona", store.metadata(id).agent());
        assertEquals(1, constructions.get());
        assertEquals(2, models.get());
        lines.addAll(List.of("/send Resumed human turn.", "/quit"));
        terminal(service, "--resume", id);
        assertEquals(2, constructions.get());
        assertEquals("persona", store.metadata(id).agent());
        assertEquals(6, store.load(id).size(), "Resume must not replay persisted human turns");
        for (final var request : requests) {
            assertTrue(request.messages().stream()
                    .anyMatch(message -> "system".equals(message.role())
                            && message.content().toString().contains("Trusted persona: use concise prose.")));
            assertTrue(request.tools() == null || request.tools().isEmpty());
        }
    }

    @Test
    void closingTheFullScreenCancelsAnOpenManagementPickerWithoutBindingRuntime() throws Exception {
        terminalScript = terminal -> {
            final var menu = terminal.inputAsync("/manage");
            terminal.awaitScreen("Activity");
            terminal.quit();
            menu.get(60, TimeUnit.SECONDS);
        };
        terminal(foregroundConfiguration());
        assertTrue(sources.all().isEmpty());
        assertEquals(0, constructions.get());
    }

    @Test
    void firstSendPicksANonDefaultProjectAndTheLiveAndResumedChatKeepIt() throws Exception {
        final var service = foregroundCatalog(false);
        scriptedReply = Message.assistant("Registered project reply.", List.of());
        expectedCalls = 3;
        final var alternate = temporary.resolve("alternate-project").toRealPath();
        terminalScript = terminal -> {
            final var send = terminal.inputAsync("Explicit first prompt.");
            terminal.awaitScreen("Project for new chat");
            // Temporary paths and the default suffix can be clipped; row prefixes stay visible.
            terminal.awaitScreen("▸ primary - ");
            terminal.awaitScreen("  alternate - ");
            assertFalse(terminal.screen().contains("task-only - "));
            assertFalse(terminal.screen().contains("Custom absolute directory"));
            assertEquals(0, constructions.get());
            assertEquals(0, models.get());
            terminal.key(KeyCode.DOWN);
            terminal.awaitScreen("▸ alternate - ");
            terminal.key(KeyCode.ENTER);
            send.get(60, TimeUnit.SECONDS);
            terminal.barrier();
            assertEquals(alternate, constructedWorkdir);
            terminal.input("/project");
            assertEquals(1, models.get());
            terminal.input("Explicit second prompt.");
        };
        terminal(service, "--provider", "p", "--model", "m");
        final var saved = constructedSession;
        terminalScript = terminal -> {
            terminal.input("/project");
            assertEquals(2, models.get());
            terminal.input("Explicit resumed prompt.");
        };
        terminal(service, "--resume", saved);
        assertEquals(saved, constructedSession);
        assertEquals(alternate, constructedWorkdir);
    }

    @Test
    void customDirectoryIsExplicitAndCancellationAndRelativeInputNeverSend() throws Exception {
        final var service = foregroundCatalog(true);
        scriptedReply = Message.assistant("Custom project reply.", List.of());
        expectedCalls = 1;
        final var custom =
                Files.createDirectory(temporary.resolve("custom project")).toRealPath();
        terminalScript = terminal -> {
            final var cancelled = terminal.inputAsync("Must not send after cancellation.");
            terminal.awaitScreen("Project for new chat");
            terminal.key(KeyCode.ESCAPE);
            cancelled.get(60, TimeUnit.SECONDS);
            terminal.barrier();

            final var relative = terminal.inputAsync("Must not send for a relative directory.");
            chooseCustomProject(terminal);
            terminal.type("relative/directory");
            assertInstanceOf(ShellOutcome.Error.class, relative.get(60, TimeUnit.SECONDS));
            terminal.barrier();
            assertEquals(0, constructions.get());
            assertEquals(0, models.get());

            final var select = terminal.inputAsync("/project");
            chooseCustomProject(terminal);
            terminal.type(custom.toString());
            select.get(60, TimeUnit.SECONDS);
            terminal.barrier();
            assertEquals(0, constructions.get());
            assertEquals(0, models.get());
            terminal.input("Explicit custom-project prompt.");
        };
        terminal(service, "--provider", "p", "--model", "m");
        assertEquals(custom, constructedWorkdir);
    }

    @Test
    void explicitProjectBypassesThePicker() throws Exception {
        final var service = foregroundCatalog(false);
        scriptedReply = Message.assistant("Requested project reply.", List.of());
        expectedCalls = 1;
        lines.add("Explicit prompt with a startup project.");
        terminal(service, "--provider", "p", "--model", "m", "--project", "alternate");
        assertEquals(temporary.resolve("alternate-project").toRealPath(), constructedWorkdir);
    }

    private void chooseCustomProject(final BestieTerminalFixture terminal) throws Exception {
        terminal.awaitScreen("Custom absolute directory");
        terminal.key(KeyCode.DOWN);
        terminal.key(KeyCode.DOWN);
        terminal.key(KeyCode.ENTER);
        terminal.awaitScreen("Enter an absolute project directory");
        terminal.barrier();
    }

    @Test
    void narrowScreenNavigationAndUnavailableAgentProfileDoNotSpend() throws Exception {
        terminalWidth = 54;
        terminalScript = terminal -> {
            terminal.input("/status");
            terminal.input("/agent unqualified");
            terminal.input("/profile unqualified");
            final var menu = terminal.inputAsync("/manage");
            terminal.awaitScreen("Activity");
            terminal.key(KeyCode.ESCAPE);
            menu.get(60, TimeUnit.SECONDS);
            terminal.barrier();
            final var observation = terminal.inputAsync("/management activity");
            terminal.awaitScreen("Scripted management view");
            terminal.key(KeyCode.ESCAPE);
            observation.get(60, TimeUnit.SECONDS);
            assertTrue(sources.all().isEmpty());
            assertEquals(0, constructions.get());
            terminal.input("/quit");
        };
        terminal(foregroundConfiguration(), "--resume", "unknown-unopened-session");
        assertEquals(1, managementReads.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitRouteSelectionAndEnterUseTheCanonicalTurnWithoutDuplicateEcho(final boolean streaming)
            throws Exception {
        streamingReply = streaming;
        scriptedReply = Message.assistant("Unique foreground answer.", List.of());
        expectedCalls = 1;
        terminalScript = terminal -> {
            terminal.input("/provider p");
            terminal.input("/model m");
            assertEquals(0, constructions.get());
            terminal.input("Human-entered prompt.");
            terminal.awaitScreen("Unique foreground answer.");
            final var screen = terminal.screen();
            assertEquals(screen.indexOf("Unique foreground answer."), screen.lastIndexOf("Unique foreground answer."));
            terminal.input("/quit");
        };
        terminal(foregroundConfiguration());
        assertEquals(2, sources.all().getFirst().boundaries().size());
        assertEquals(
                List.of("Human-entered prompt.", "Unique foreground answer."),
                store.load(sources.all().getFirst().session()).stream()
                        .map(Message::content)
                        .toList());
    }

    @Test
    void escapeDuringProviderWorkWaitsForTheCanonicalDrain() throws Exception {
        scriptedReply = Message.assistant("Cancelled response.", List.of());
        expectedCalls = 1;
        final var entered = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        onModel = cancelled -> {
            entered.complete(null);
            release.join();
            assertTrue(cancelled.getAsBoolean());
        };
        terminalScript = terminal -> {
            final var send = terminal.inputAsync("/send Explicit cancellable input.");
            try {
                entered.get(60, TimeUnit.SECONDS);
                terminal.key(KeyCode.ESCAPE);
                terminal.barrier();
                assertFalse(send.isDone(), "UI cancellation is not transport drainage");
                assertEquals(0, exchangesClosed.get());
            } finally {
                release.complete(null);
            }
            send.get(60, TimeUnit.SECONDS);
            terminal.barrier();
            assertEquals(1, exchangesClosed.get());
            terminal.input("/quit");
        };
        terminal(foregroundConfiguration(), "--provider", "p", "--model", "m");
        assertEquals(1, constructions.get());
    }

    @Test
    void fixtureWaitsForTuiCompletionBeforeAdmittingTheNextInput() throws Exception {
        scriptedReply = Message.assistant("First response.", List.of());
        expectedCalls = 1;
        final var completing = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        final var entered = new CompletableFuture<Void>();
        final var finishModel = new CompletableFuture<Void>();
        onModel = cancelled -> {
            entered.complete(null);
            finishModel.join();
        };
        terminalScript = terminal -> {
            terminal.beforeCompletion(() -> {
                completing.complete(null);
                release.join();
            });
            final var send = terminal.inputAsync("Explicit input.");
            try {
                entered.get(60, TimeUnit.SECONDS);
                terminal.barrier(); // Ensure the TUI has registered its completion callback.
                finishModel.complete(null);
                completing.get(60, TimeUnit.SECONDS);
                terminal.barrier();
                assertFalse(send.isDone(), "A session result plus an input barrier is not TUI completion");
                terminal.type("Must not queue while TUI completion is pending.");
                terminal.awaitScreen("input was not queued or sent");
                assertEquals(1, models.get());
            } finally {
                finishModel.complete(null);
                release.complete(null);
            }
            send.get(60, TimeUnit.SECONDS);
            terminal.barrier();
            terminal.input("/status");
            terminal.input("/quit");
        };
        terminal(foregroundConfiguration(), "--provider", "p", "--model", "m");
        assertEquals(
                List.of("Explicit input.", "First response."),
                store.load(sources.all().getFirst().session()).stream()
                        .map(Message::content)
                        .toList());
        assertEquals(1, constructions.get());
        assertEquals(1, exchangesClosed.get());
    }

    @Test
    void busyInputIsRejectedWithoutQueueingAnotherHumanTurn() throws Exception {
        scriptedReply = Message.assistant("Only the admitted response.", List.of());
        expectedCalls = 1;
        final var entered = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        onModel = cancelled -> {
            entered.complete(null);
            release.join();
        };
        terminalScript = terminal -> {
            final var send = terminal.inputAsync("Admitted human input.");
            try {
                entered.get(60, TimeUnit.SECONDS);
                terminal.type("Must not become a queued prompt.");
                terminal.awaitScreen("input was not queued or sent");
                assertEquals(1, models.get());
                assertFalse(send.isDone());
            } finally {
                release.complete(null);
            }
            send.get(60, TimeUnit.SECONDS);
            terminal.barrier();
            terminal.input("/quit");
        };
        terminal(foregroundConfiguration(), "--provider", "p", "--model", "m");
        assertEquals(
                List.of("Admitted human input.", "Only the admitted response."),
                store.load(sources.all().getFirst().session()).stream()
                        .map(Message::content)
                        .toList());
        assertEquals(1, constructions.get());
        assertEquals(1, exchangesClosed.get());
    }

    @Test
    void livePinRejectsRouteResumeAndPermissionChangesWithoutDispatch() throws Exception {
        scriptedReply = Message.assistant("Pinned response.", List.of());
        expectedCalls = 2;
        terminalScript = terminal -> {
            terminal.input("First human input.");
            final var source = sources.all().getFirst();
            final var first = records.latest("foreground-runtime", source.session(), Map.class)
                    .orElseThrow()
                    .get("pin");
            for (final var command : List.of(
                    "/provider another",
                    "/model another",
                    "/resume another",
                    "/permissions yolo",
                    "/mode BUILD",
                    "/agent another",
                    "/profile another",
                    "/refresh")) {
                terminal.input(command);
                assertEquals(1, models.get(), command);
                assertEquals(1, constructions.get(), command);
                assertEquals(2, store.load(source.session()).size(), command);
            }
            terminal.input("Second explicit input.");
            assertEquals(
                    first,
                    records.latest("foreground-runtime", source.session(), Map.class)
                            .orElseThrow()
                            .get("pin"));
            terminal.input("/quit");
        };
        terminal(foregroundConfiguration(), "--provider", "p", "--model", "m");
        assertEquals(1, constructions.get());
        assertEquals(4, store.load(sources.all().getFirst().session()).size());
    }

    @Test
    void startupManagementUnsupportedCommandsAndQuitNeverBindOrDispatch() throws Exception {
        lines.addAll(List.of("/management activity", "/management settings", "/send", "/unknown", "/refresh", "/quit"));
        beforeRead = () -> {
            assertEquals(0, models.get());
            assertEquals(0, constructions.get());
            assertTrue(sources.all().isEmpty());
        };
        terminal(foregroundConfiguration());
        assertEquals(1, managementReads.get());
        assertEquals(0, exchangesClosed.get());
    }

    @Test
    void eofAndQuitWithResumeDoNotResolveUnknownSessionOrRoute() throws Exception {
        final var service = foregroundConfiguration();
        terminal(service, "--resume", "not-a-bridge-session");
        lines.add("/quit");
        terminal(service, "--provider", "unsupported", "--model", "unsupported");
        assertTrue(sources.all().isEmpty());
        assertEquals(0, constructions.get());
    }

    @Test
    void explicitSendUsesProductionAuthorityAndResumeUsesSavedExactRouteWithoutReplay() throws Exception {
        final var service = foregroundConfiguration();
        scriptedReply = Message.assistant("Terminal fixture reply.", List.of());
        expectedCalls = 2;
        lines.addAll(List.of("/management activity", "/send First human prompt.", "/quit"));
        terminal(service, "--provider", "p", "--model", "m");
        final var source = sources.all().getFirst();
        final var id = source.session();
        assertEquals(1, models.get());
        assertEquals(1, constructions.get());
        assertEquals(temporary.toString(), source.project());
        assertEquals(
                List.of("First human prompt.", "Terminal fixture reply."),
                store.load(id).stream().map(Message::content).toList());
        assertEquals(2, source.boundaries().size());
        lines.addAll(List.of("/send New human prompt only.", "/quit"));
        terminal(service, "--resume", id); // No provider/model flags: authority must resolve exact saved settings.
        assertFalse(
                lastScreen.contains("First human prompt."), "Resume must not replay historical input into the view");
        assertEquals(
                List.of(
                        "First human prompt.",
                        "Terminal fixture reply.",
                        "New human prompt only.",
                        "Terminal fixture reply."),
                store.load(id).stream().map(Message::content).toList());
        assertEquals(1, sources.all().size());
        assertEquals(2, constructions.get());
        assertEquals(2, exchangesClosed.get());
    }

    @Test
    void multipleHumanSendsKeepOneRuntimeAndOneCanonicalPin() throws Exception {
        final var service = foregroundConfiguration();
        scriptedReply = Message.assistant("Reply.", List.of());
        expectedCalls = 2;
        final var pin = new AtomicReference<String>();
        beforeRead = () -> {
            if (models.get() > 0) {
                final var id = sources.all().getFirst().session();
                final var actual = (String) records.latest("foreground-runtime", id, Map.class)
                        .orElseThrow()
                        .get("pin");
                if (pin.get() == null) {
                    pin.set(actual);
                } else {
                    assertEquals(pin.get(), actual);
                }
            }
        };
        lines.addAll(List.of("/send One.", "/send Two.", "/quit"));
        terminal(service, "--provider", "p", "--model", "m");
        assertNotNull(pin.get());
        assertEquals(1, constructions.get());
        assertEquals(2, exchangesClosed.get(), "Each turn drains its own transport without replacing the runtime");
    }

    @Test
    void undrainedFailureExitsWithoutRetryAndRetainsOwnershipDebt() throws Exception {
        final var service = foregroundConfiguration();
        scriptedReply = Message.assistant("Completed reply is not drainage.", List.of());
        expectedCalls = 1;
        exchangeDrains = false;
        lines.addAll(List.of("/send Human prompt.", "/send Must not retry.", "/quit"));
        assertThrows(RuntimeException.class, () -> terminal(service, "--provider", "p", "--model", "m"));
        final var id = sources.all().getFirst().session();
        assertEquals(2, store.load(id).size());
        assertEquals("/send Must not retry.", lines.peekFirst());
        assertEquals(2, exchangesClosed.get(), "Stream cleanup and retirement both attempt to drain");
        assertFalse(resources.allResourcesTerminated(id, 1));
        assertThrows(IllegalStateException.class, () -> ownership.reconcile(id, 1, resources));
        lines.clear();
        lines.add("/send New prompt must remain blocked.");
        assertThrows(RuntimeException.class, () -> terminal(service, "--resume", id));
        assertEquals(1, constructions.get());
        assertEquals(2, exchangesClosed.get(), "Rejected resume must not reopen or retire another exchange");
    }

    @Test
    void validButRevisedSetupCannotSilentlyRefreshTheLivePin() throws Exception {
        final var service = foregroundConfiguration();
        scriptedReply = Message.assistant("First reply.", List.of());
        expectedCalls = 1;
        lines.addAll(List.of("/send Allowed.", "/send No implicit refresh."));
        beforeRead = () -> {
            if (models.get() == 1) {
                try {
                    Files.writeString(temporary.resolve("configuration.json"), """
                        {"bestie":{"learning":{"enabled":true,"publication":"off","sources":{"foreground":{
                          "path":"%s","projects":["%s"],"dataPolicy":"foreground"}}},
                          "dataPolicies":{"foreground":{"allowedModelRefs":["$p/m","$p/unused"]}}}}
                        """.formatted(store.dir(), temporary));
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        };
        final var failure =
                assertThrows(RuntimeException.class, () -> terminal(service, "--provider", "p", "--model", "m"));
        assertCause(failure, "Foreground settings changed; leave and reopen rather than replacing a live pin");
        assertEquals(1, constructions.get());
        assertEquals(2, store.load(sources.all().getFirst().session()).size());
    }

    @Test
    void invalidRouteAndChangedSettingsFailClosedBeforeAnotherDispatch() throws Exception {
        final var service = foregroundConfiguration();
        lines.add("/send Invalid route.");
        assertThrows(RuntimeException.class, () -> terminal(service, "--provider", "p", "--model", "unsupported"));
        assertTrue(sources.all().isEmpty());
        assertEquals(0, constructions.get());
        scriptedReply = Message.assistant("First reply.", List.of());
        expectedCalls = 1;
        lines.addAll(List.of("/send Allowed.", "/send Must fail closed."));
        beforeRead = () -> {
            if (models.get() == 1) {
                try {
                    Files.writeString(
                            temporary.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":false}}}");
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        };
        assertThrows(RuntimeException.class, () -> terminal(service, "--provider", "p", "--model", "m"));
        assertEquals(1, constructions.get());
    }

    private void assertCause(final Throwable failure, final String message) {
        Throwable cause = failure;
        while (cause != null) {
            if (message.equals(cause.getMessage())) {
                return;
            }
            cause = cause.getCause();
        }
        fail("Expected authority rejection: " + message, failure);
    }
}
