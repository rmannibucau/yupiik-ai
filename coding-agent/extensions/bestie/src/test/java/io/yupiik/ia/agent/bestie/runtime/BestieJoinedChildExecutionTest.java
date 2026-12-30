/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.AgentModelResolver;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.SubagentRunner;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.agent.SubagentSessionOpeningEvent;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SubagentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.ThrowingConsumer;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Joined task/worker lifecycle. Dispatch, qualification and billing are synthetic and test-only. */
// Harness liveness only: allow child startup/drain and control cleanup, not longer task expiry or cancellation.
@Timeout(240)
class BestieJoinedChildExecutionTest {
    private static final String FIXTURE_INSTRUCTIONS = "Joined-child fixture instructions.\n";
    private static final String ANCESTOR_INSTRUCTIONS = "outside-joined-fixture ";
    private static final Pattern INSTRUCTION_FILE =
            Pattern.compile("<project-file name=\"AGENTS.md\" path=\"([^\"]*)\">");

    @TempDir
    Path root;

    @Test
    void rootSpawnsChildWithInheritedQualifiedDispatchPersistedSourceAndPositiveDrain() throws Exception {
        journey(Scenario.DIRECT);
    }

    @ParameterizedTest
    @EnumSource(
            value = Scenario.class,
            names = {"SUCCESS", "ROOT_EXHAUSTED", "CHILD_CEILING", "GRANDCHILD_CEILING", "CANCELLED", "CLOSURE_DEBT"})
    void productionWorkerJourney(final Scenario scenario) throws Exception {
        journey(scenario);
    }

    private enum Scenario {
        DIRECT,
        SUCCESS,
        ROOT_EXHAUSTED,
        CHILD_CEILING,
        GRANDCHILD_CEILING,
        CANCELLED,
        CLOSURE_DEBT
    }

    private void journey(final Scenario scenario) throws Exception {
        try (final var container = ConfiguringContainer.of()
                        .register(new FusionModule() {
                            @Override
                            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                return (runtime, bean) -> bean.type()
                                                .getTypeName()
                                                .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                        || bean.type() == JsonMapper.class
                                        || bean.type() == Configuration.class
                                        || bean.type() == RuntimeContainer.class
                                        || bean.type() == EventSender.class;
                            }

                            @Override
                            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                return (runtime, listener) -> false;
                            }
                        })
                        .start();
                final var mapperHandle = container.lookup(JsonMapper.class);
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var bus = new SubagentDeliveryBus()) {
            final var mapper = mapperHandle.instance();
            final var home = Files.createDirectory(root.resolve("home"));
            // Exercise the nearest-project boundary without depending on the machine's ancestor instructions.
            Files.writeString(root.resolve("AGENTS.md"), ANCESTOR_INSTRUCTIONS.repeat(2000));
            final var workspace = Files.createDirectory(root.resolve("workspace"));
            Files.writeString(workspace.resolve("AGENTS.md"), FIXTURE_INSTRUCTIONS);
            final var parsed = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":%s,"home":%s,"workingDir":%s,"mode":"BUILD",
                 "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "llm":{"maxIterations":4},"pruning":{},"compression":{},"optimize":{},"todos":{},
                 "memory":{"mode":"AUTO"},"skills":{"enabled":false},"httpClient":{},"tools":{"parallelReadonly":false},
                 "subagents":{"enabled":true,"maxConcurrent":2},
                 "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                   "baseUrl":"https://example.invalid/v1/chat/completions",
                   "contextWindow":32000,"outputTokens":1024,"maxConcurrent":4,"subagents":{"maxDepth":2}}]}}
                """.formatted(
                            mapper.toString(root.resolve("storage").toString()),
                            mapper.toString(home.toString()),
                            mapper.toString(workspace.toString())));
            final var configuration = new CodingAgentConfiguration(
                    parsed.storageHome(),
                    parsed.home(),
                    parsed.workingDir(),
                    parsed.projectDir(),
                    parsed.provider(),
                    parsed.model(),
                    parsed.llm(),
                    parsed.compaction(),
                    parsed.pruning(),
                    parsed.compression(),
                    parsed.memory(),
                    parsed.todos(),
                    parsed.optimize(),
                    parsed.permissions(),
                    parsed.sandbox(),
                    parsed.mcp(),
                    parsed.mavenRepositoryKnowledge(),
                    parsed.structuralCodeGraph(),
                    parsed.sessions(),
                    parsed.skills(),
                    parsed.agents(),
                    parsed.mode(),
                    parsed.httpClient(),
                    parsed.tools(),
                    new SubagentConfiguration(true, 4, 2, false, List.of(), List.of(), "", 1, 0),
                    parsed.schedulerThreads(),
                    parsed.metrics(),
                    parsed.maxLineLength(),
                    parsed.resumeAliases(),
                    parsed.slashcommands(),
                    parsed.prompt(),
                    parsed.labels(),
                    parsed.logging(),
                    parsed.hooks(),
                    parsed.notifications(),
                    parsed.secrets(),
                    parsed.view(),
                    parsed.vault(),
                    parsed.acp());
            final var clock = Clock.systemUTC();
            final var providers = new ProviderManager(configuration, mapper);
            final var provider = configuration.provider().providers().getFirst();
            final var settings = new ChatSettings("p", "m", null, null);
            final var journal = new BestieJournal(root.resolve("knowledge"));
            final var records = new KnowledgeRecords(journal, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            final var sources = new LearningSources(records, mapper);
            final var store = new FileSessionStore(configuration, mapper, clock);
            final var destination = BestieWorkerSessionFactory.knowledgeDestination("p", digest(mapper, provider), "m");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "joined-test",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            try (final var adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF)) {
                final var pin = knowledge.pin(
                        KnowledgeRecords.transaction(),
                        "joined-pin",
                        workspace.toString(),
                        "",
                        destination,
                        Set.of(),
                        24000,
                        clock.instant());
                final var bound = adapter.bind(pin, workspace, "admission", "invocation", policy, null);
                final var task =
                        mapper.fromString(TaskDefinition.class, """
                            {"agent":"worker","prompt":"root-only-task","mode":"BUILD","project":%s,"modelRef":"$p/m",
                             "restrictions":{"tools":["spawn_subagent","check_subagents"],"integrations":[],"credentials":[]},
                             "limits":{"maxModelRoundsPerInvocation":4,"maxToolCalls":20,"maxResultBytes":8192}}
                            """.formatted(mapper.toString(workspace.toString())));
                final var spec = new RunSpec(
                        "joined",
                        "1",
                        "1",
                        task,
                        Map.of(),
                        Map.of(),
                        List.of(),
                        clock.instant().toString(),
                        null,
                        "agent-task",
                        null);
                final var executions = new BestieExecutions();
                final var sessions = new BestieTaskSessions(
                        records,
                        knowledge,
                        sources,
                        store,
                        new ServiceAdmissionGate(root, journal, mapper),
                        mapper,
                        clock,
                        (run, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                        new SecretRedactor(
                                new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                                new SecretSessionModes()),
                        executions);
                Files.writeString(root.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":true}}}");
                final var childProfile = new BestieProductProfile(
                        root.resolve("ordinary"),
                        root.resolve("ordinary/configuration.json"),
                        root,
                        root.resolve("configuration.json"));
                final var childSessions = new BestieChildSessions(
                        records,
                        knowledge,
                        sources,
                        store,
                        mapper,
                        clock,
                        new BestieConfigurationService(
                                childProfile,
                                mapper,
                                new BestieRuntimeConfiguration(
                                        configuration.storageHome(), configuration.memory(), configuration.skills())),
                        childProfile,
                        executions);
                final var registry = new SubagentRegistry(configuration, providers);
                final var receipts = new Receipts();
                final var sandbox = mapper.fromString(SandboxConfiguration.class, """
                    {"enabled":true,"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                     "filesystem":{"allowRead":["/"],"allowWrite":["/"],"denyRead":[],"denyWrite":[]},
                     "network":{"allowedDomains":[]},"helper":{"executable":"never-launch"},
                     "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
                    """);
                final var names = List.of("spawn_subagent", "check_subagents");
                final var routePin = new WorkerSessionPin(
                        "p",
                        "m",
                        provider.baseUrl(),
                        "test",
                        "test",
                        "",
                        "",
                        workspace.toString(),
                        workspace.toString(),
                        sandbox,
                        List.of(),
                        List.of(),
                        names,
                        32000,
                        1024,
                        false);
                // The synthetic endpoint has no hidden context or charges. Its entire bill is exactly 1+1.
                // This is deliberately not a qualifier for any real provider or provider wire protocol.
                final WorkerRouteQualification qualifier = (actual, request, flavor, body) -> {
                    assertEquals(provider, actual);
                    assertEquals("m", request.model());
                    assertEquals(ApiFlavor.COMPLETIONS, flavor);
                    assertArrayEquals(syntheticBody(mapper, request), body);
                    return new WorkerRouteQualification.Bounds(
                            "test-only-in-process",
                            1,
                            1,
                            WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                };
                final var budget = new WorkerDispatchBudget(provider, routePin, receipts, () -> {}, qualifier);
                final var dispatch = new AtomicReference<TaskDispatchBudget>(budget);
                final var childEntered = new CountDownLatch(1);
                final var releaseChild = new CountDownLatch(1);
                final var historyFinished = new CountDownLatch(1);
                final var taskClientClosed = new AtomicBoolean();
                final var parentRounds = new AtomicInteger();
                final var childRounds = new AtomicInteger();
                final var grandchildRounds = new AtomicInteger();
                final var childResources = new AtomicReference<TurnToolResources>();
                final var childFile = new AtomicReference<FileChannel>();
                final var historyClosed = new AtomicBoolean();
                final var rootId = new AtomicReference<String>();
                final var childId = new AtomicReference<String>();
                final ChatClient client = new ChatClient(configuration, mapper, providers, clock, null) {
                    @Override
                    public ChatClient forTask(final TaskDispatchBudget value) {
                        assertTrue(dispatch.compareAndSet(budget, value), "one explicit task client");
                        return this;
                    }

                    @Override
                    public void close() {
                        taskClientClosed.set(true);
                    }

                    @Override
                    public Message stream(
                            final ChatCompletionRequest request,
                            final Consumer<PauseEvent> pauses,
                            final Consumer<LlmStreamEvent> deltas,
                            final BooleanSupplier cancelled) {
                        assertTrue(Set.of("m", "$p/m").contains(request.model()));
                        assertEquals("p", request.settings().providerId());
                        assertTrue(request.messages().stream()
                                .filter(message -> "system".equals(message.role()))
                                .noneMatch(
                                        message -> message.content().toString().contains(ANCESTOR_INSTRUCTIONS)));
                        for (final var message : request.messages()) {
                            if ("system".equals(message.role())) {
                                final var instructions = INSTRUCTION_FILE.matcher(
                                        message.content().toString());
                                while (instructions.find()) {
                                    assertTrue(
                                            workspace
                                                    .resolve("AGENTS.md")
                                                    .toString()
                                                    .equals(instructions.group(1)),
                                            "only fixture-owned instructions may enter the synthetic wire");
                                }
                            }
                        }
                        if (scenario == Scenario.DIRECT
                                || request.messages().stream()
                                        .anyMatch(message -> "child-only-task".equals(message.content())
                                                || "grandchild-only-task".equals(message.content()))) {
                            assertTrue(request.messages().stream()
                                    .anyMatch(message -> "system".equals(message.role())
                                            && message.content().toString().contains(FIXTURE_INSTRUCTIONS)));
                        }
                        if (scenario == Scenario.ROOT_EXHAUSTED
                                && parentRounds.get() == 1
                                && request.messages().stream()
                                        .noneMatch(message -> "child-only-task".equals(message.content()))) {
                            try {
                                assertTrue(childEntered.await(60, TimeUnit.SECONDS));
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                        final var attempt = new ChatCompletionRequest(
                                "m", request.messages(), null, false, request.tools(), null, 128, null, Map.of());
                        final var operation = dispatch.get()
                                .reserveWire(attempt, provider, ApiFlavor.COMPLETIONS, syntheticBody(mapper, attempt));
                        dispatch.get().settle(operation, new Usage(1L, 1L, 2L));
                        if (rootId.get() == null) {
                            rootId.set(sources.all().stream()
                                    .filter(source -> source.purpose() == LearningSources.Purpose.TASK)
                                    .findFirst()
                                    .orElseThrow()
                                    .session());
                        }
                        if (request.messages().stream()
                                .anyMatch(message -> "grandchild-only-task".equals(message.content()))) {
                            assertEquals(1, grandchildRounds.incrementAndGet());
                            return call(
                                    mapper,
                                    "too-deep",
                                    "spawn_subagent",
                                    Map.of(
                                            "task",
                                            "forbidden-great-grandchild",
                                            "tools",
                                            List.of("spawn_subagent"),
                                            "max_turns",
                                            1));
                        }
                        if (request.messages().stream()
                                .anyMatch(message -> "child-only-task".equals(message.content()))) {
                            final var round = childRounds.incrementAndGet();
                            if (scenario == Scenario.GRANDCHILD_CEILING && round == 2) {
                                final var grandchild =
                                        registry.listAll(childId.get()).getFirst();
                                try {
                                    final var result = grandchild.awaitResult();
                                    assertTrue(result.budgetExhausted(), result.error());
                                } catch (final InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException(interrupted);
                                }
                                return Message.assistant("child-result", List.of());
                            }
                            assertTrue(childFile.get().isOpen());
                            assertFalse(childResources.get().drained());
                            childEntered.countDown();
                            if (scenario == Scenario.CANCELLED) {
                                try {
                                    releaseChild.await();
                                } catch (final InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException(interrupted);
                                }
                            }
                            if (scenario == Scenario.CHILD_CEILING || scenario == Scenario.GRANDCHILD_CEILING) {
                                return call(
                                        mapper,
                                        "nested",
                                        "spawn_subagent",
                                        Map.of(
                                                "task",
                                                "grandchild-only-task",
                                                "tools",
                                                List.of("spawn_subagent"),
                                                "max_turns",
                                                1));
                            }
                            return Message.assistant("child-result", List.of());
                        }
                        return switch (parentRounds.incrementAndGet()) {
                            case 1 ->
                                call(
                                        mapper,
                                        "spawn",
                                        "spawn_subagent",
                                        Map.of(
                                                "task",
                                                "child-only-task",
                                                "model",
                                                "m",
                                                "tools",
                                                scenario == Scenario.GRANDCHILD_CEILING
                                                        ? List.of("spawn_subagent")
                                                        : List.of(),
                                                "max_turns",
                                                scenario == Scenario.GRANDCHILD_CEILING ? 2 : 1));
                            case 2 -> {
                                final var state = registry.listAll(rootId.get()).getFirst();
                                assertEquals(
                                        new ChatSettings("p", "$p/m", null, null),
                                        state.admittedModel().settings(),
                                        "admitted route");
                                if (scenario == Scenario.CANCELLED) {
                                    try {
                                        releaseChild.await();
                                    } catch (final InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                    }
                                    yield Message.assistant("cancelled", List.of());
                                }
                                try {
                                    final var result = state.awaitResult();
                                    if (scenario == Scenario.CHILD_CEILING || scenario == Scenario.GRANDCHILD_CEILING) {
                                        assertTrue(result.budgetExhausted(), result.error());
                                    } else if (scenario == Scenario.CLOSURE_DEBT) {
                                        assertFalse(result.success());
                                        assertTrue(result.error().contains("synthetic-close-debt"));
                                    } else {
                                        assertTrue(
                                                result.success(),
                                                result.error() + "; child rounds=" + childRounds.get()
                                                        + "; grandchildren=" + grandchildRounds.get() + "; cap="
                                                        + state.maxTurns());
                                    }
                                } catch (final InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException(e);
                                }
                                // Registry completion follows runner cleanup; inspect the actual owned descriptor too.
                                assertEquals(scenario != Scenario.CLOSURE_DEBT, historyClosed.get());
                                assertEquals(
                                        scenario == Scenario.CLOSURE_DEBT,
                                        childFile.get().isOpen());
                                assertEquals(
                                        scenario != Scenario.CLOSURE_DEBT,
                                        childResources.get().drained());
                                yield call(
                                        mapper,
                                        "collect",
                                        "check_subagents",
                                        Map.of("action", "collect", "subagent_id", state.id(), "max_wait_ms", "0"));
                            }
                            case 3 -> {
                                assertTrue(request.messages().stream()
                                        .anyMatch(message -> "tool".equals(message.role())
                                                && "collect".equals(message.toolCallId())
                                                && (scenario == Scenario.CHILD_CEILING
                                                        || scenario == Scenario.GRANDCHILD_CEILING
                                                        || scenario == Scenario.CLOSURE_DEBT
                                                        || message.content()
                                                                .toString()
                                                                .contains("child-result"))));
                                yield Message.assistant(
                                        scenario == Scenario.DIRECT
                                                ? "joined-result"
                                                : "{\"status\":\"completed\",\"summary\":\"joined-result\",\"artifacts\":[],\"evidence\":[],\"checkpoint\":null,\"reason\":null,\"nextEvaluation\":null}",
                                        List.of());
                            }
                            default ->
                                Message.assistant(
                                        "{\"status\":\"completed\",\"summary\":\"joined-result\",\"artifacts\":[],\"evidence\":[],\"checkpoint\":null,\"reason\":null,\"nextEvaluation\":null}",
                                        List.of());
                        };
                    }
                };
                final var memory = new MemoryStore(configuration);
                final var profiles = new AgentProvider(configuration);
                final var todos = new TodoPromptResolver();
                final var marker = new PrecisionDurationMarkerProvider();
                final var sleeper = new BackoffSleeper();
                final var ephemeral = new InMemorySessionStore(clock);
                final SubagentSessionHook observeClosure = origin -> {
                    assertEquals(new ChatSettings("p", "$p/m", null, null), origin.settings());
                    assertTrue(childId.compareAndSet(null, origin.session()), "Direct child must open once");
                    final var resources = new TurnToolResources();
                    childResources.set(resources);
                    try {
                        final var channel = FileChannel.open(
                                root.resolve("child-owned-" + origin.session()),
                                StandardOpenOption.CREATE_NEW,
                                StandardOpenOption.WRITE);
                        childFile.set(channel);
                        resources.own(new TurnToolResources.Resource() {
                            @Override
                            public boolean terminated() {
                                return !channel.isOpen();
                            }

                            @Override
                            public void close() {
                                assertDoesNotThrow(channel::close);
                            }
                        });
                    } catch (final IOException e) {
                        throw new IllegalStateException(e);
                    }
                    return new SubagentSessionHook.History() {
                        @Override
                        public void append(final SessionEntry entry) {}

                        @Override
                        public void close() {
                            try {
                                if (scenario == Scenario.CLOSURE_DEBT) {
                                    throw new IllegalStateException("synthetic-close-debt");
                                }
                                resources.close();
                                historyClosed.set(true);
                            } finally {
                                historyFinished.countDown();
                            }
                        }
                    };
                };
                final var emitter = BestieExecutionTestSupport.forwardTo(event -> {
                    if (event instanceof SubagentSessionOpeningEvent opening) {
                        if (rootId.get().equals(opening.origin().parentSession())) {
                            // Histories close in reverse order: signal only after the direct child's transcript close
                            // receipt.
                            opening.addHistory(observeClosure.open(opening.origin()));
                        }
                        childSessions.opening(opening);
                    } else {
                        BestieExecutionTestSupport.dispatch(executions, event);
                    }
                });
                final var service = new ToolExecutionService(configuration, emitter, List.of());
                // Injected fallback must never be used: only the root's explicit task client may dispatch.
                final ChatClient forbidden = new ChatClient() {
                    @Override
                    public Message stream(
                            final ChatCompletionRequest request,
                            final Consumer<PauseEvent> pauses,
                            final Consumer<LlmStreamEvent> deltas,
                            final BooleanSupplier cancelled) {
                        throw new AssertionError("Unqualified fallback client used");
                    }
                };
                final var runner = new SubagentRunner(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        bus,
                        List.of(),
                        forbidden,
                        ToolRegistry.isolated(List.of()),
                        service,
                        configuration,
                        null,
                        memory,
                        emitter,
                        mapper,
                        null,
                        providers,
                        new AgentModelResolver(providers),
                        profiles,
                        todos,
                        null,
                        clock,
                        executor,
                        registry,
                        marker,
                        sleeper,
                        null,
                        null);
                final var tools = List.<EmbeddedTool>of(
                        new SpawnSubagentTool(
                                registry,
                                runner,
                                ephemeral,
                                null,
                                configuration,
                                providers,
                                new AgentModelResolver(providers)),
                        new CheckSubagentsTool(registry, mapper));
                final var factory = new SessionRuntimeFactory(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        bus,
                        forbidden,
                        ToolRegistry.isolated(List.of()),
                        service,
                        configuration,
                        null,
                        ephemeral,
                        memory,
                        profiles,
                        providers,
                        todos,
                        null,
                        null,
                        null,
                        mapper,
                        emitter,
                        clock,
                        marker,
                        sleeper,
                        executor,
                        null,
                        null,
                        null,
                        null,
                        null);
                if (scenario != Scenario.DIRECT) {
                    final var taskDirectory = Files.createDirectory(root.resolve("task"));
                    final var workerPin = new WorkerSessionPin(
                            "p",
                            "m",
                            provider.baseUrl(),
                            digest(mapper, provider),
                            BestieConfigurationFingerprint.workerRuntimeDigest(mapper, configuration),
                            "pinned system",
                            "pinned agent",
                            taskDirectory.toString(),
                            workspace.toString(),
                            sandbox,
                            List.of(),
                            List.of(),
                            names,
                            32000,
                            1024,
                            false);
                    final var admitted = new RunSpec(
                            spec.taskId(),
                            spec.taskRevision(),
                            spec.configurationRevision(),
                            task,
                            Map.of(),
                            Map.of(
                                    WorkerSessionPin.KEY,
                                    mapper.toString(workerPin),
                                    BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY,
                                    pin.id(),
                                    BestieWorkerComposition.POLICY_PIN_KEY,
                                    mapper.toString(policy)),
                            List.of(),
                            clock.instant().toString(),
                            null,
                            "agent-task",
                            null);
                    final var scratch =
                            new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                                    root.resolve("scratch").toString())));
                    withControl(mapper, scenario, receipts, control -> {
                        final var composition = new BestieWorkerComposition(
                                factory,
                                client,
                                configuration,
                                providers,
                                scratch,
                                tools,
                                mapper,
                                knowledge,
                                adapter,
                                sessions,
                                qualifier);
                        if (scenario == Scenario.ROOT_EXHAUSTED) {
                            assertThrows(
                                    RuntimeException.class, () -> composition.execute(admitted, Map.of(), control));
                            assertEquals(2, receipts.reserved.size(), "denied root round must not dispatch");
                            assertEquals(2, receipts.settled.size());
                            assertEquals(1, childRounds.get(), "child spending exhausted the same root account");
                            assertEquals(1, parentRounds.get(), "root's next request was denied before dispatch");
                        } else if (scenario == Scenario.CLOSURE_DEBT) {
                            try {
                                assertThrows(
                                        RuntimeException.class, () -> composition.execute(admitted, Map.of(), control));
                                assertEquals(1, childRounds.get(), "close debt must follow normal child dispatch");
                                assertEquals(3, parentRounds.get());
                                assertEquals(4, receipts.reserved.size());
                                assertTrue(childFile.get().isOpen());
                                assertTrue(records.latest(
                                                "task-transcript-closed",
                                                rootId.get(),
                                                BestieTaskTranscriptPurge.Ownership.class)
                                        .isEmpty());
                            } finally {
                                final var channel = childFile.get();
                                if (channel != null) {
                                    channel.close();
                                }
                            }
                        } else if (scenario == Scenario.CANCELLED) {
                            final var workerFactory = composition.qualify(admitted);
                            final var scope = workerFactory.openTask(admitted, control, sessions);
                            final var running = executor.submit(() -> {
                                return scope.runtime()
                                        .loop()
                                        .run(
                                                scope.prompt(Map.of()),
                                                task.agent(),
                                                scope.sessionId(),
                                                null,
                                                control::cancelled,
                                                null,
                                                null,
                                                "invocation");
                            });
                            try {
                                assertTrue(childEntered.await(60, TimeUnit.SECONDS));
                                control.close(); // Transport revocation invokes the registered scope fence.
                                assertTrue(control.cancelled());
                                final var requestsAtRevocation = receipts.reserved.size();
                                final var rejectedAttempt = new ChatCompletionRequest(
                                        "m", List.of(), null, false, List.of(), null, 128, null, Map.of());
                                assertThrows(
                                        IllegalStateException.class,
                                        () -> dispatch.get()
                                                .reserveWire(
                                                        rejectedAttempt,
                                                        provider,
                                                        ApiFlavor.COMPLETIONS,
                                                        syntheticBody(mapper, rejectedAttempt)));
                                assertEquals(requestsAtRevocation, receipts.reserved.size());
                                assertFalse(scope.terminationQualified());
                                assertFalse(scope.effectsResolved());
                                assertThrows(RuntimeException.class, scope::close);
                                assertTrue(records.latest(
                                                "task-transcript-closed",
                                                scope.sessionId(),
                                                BestieTaskTranscriptPurge.Ownership.class)
                                        .isEmpty());
                            } finally {
                                releaseChild.countDown();
                            }

                            try {
                                running.get(60, TimeUnit.SECONDS);
                            } catch (final ExecutionException expected) {
                                // Revoked evidence authority may abort the parent before it can return.
                            }
                            assertFalse(scope.terminationQualified(), "a failed close cannot certify termination");
                            assertFalse(scope.effectsResolved());
                        } else {
                            final var completion = composition.execute(admitted, Map.of(), control);
                            assertEquals("joined-result", completion.outcome().summary());
                            assertTrue(completion.terminationQualified(), "positive descendant and sandbox closure");
                            assertEquals(
                                    scenario != Scenario.GRANDCHILD_CEILING,
                                    completion.effectsResolved(),
                                    "failed executed child controls retain their local effect debt");
                            assertTrue(
                                    parentRounds.get() >= 3 && parentRounds.get() <= 4,
                                    () -> "Unexpected parent round count: " + parentRounds.get());
                            assertEquals(scenario == Scenario.GRANDCHILD_CEILING ? 2 : 1, childRounds.get());
                            assertEquals(scenario == Scenario.GRANDCHILD_CEILING ? 1 : 0, grandchildRounds.get());
                        }
                    });
                    assertTrue(taskClientClosed.get());
                    assertTrue(historyFinished.await(60, TimeUnit.SECONDS));
                    executor.shutdown();
                    assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS), "Child workers must finish publishing");
                    assertEquals(Set.copyOf(receipts.reserved), Set.copyOf(receipts.settled));
                    assertEquals(
                            receipts.reserved.size(),
                            Set.copyOf(receipts.reserved).size());
                    assertEquals(
                            receipts.settled.size(),
                            Set.copyOf(receipts.settled).size());
                    final var persisted = new KnowledgeRecords(new BestieJournal(root.resolve("knowledge")), mapper);
                    final var persistedSources = new LearningSources(persisted, mapper);
                    final var rootSource = persistedSources.all().stream()
                            .filter(source -> source.purpose() == LearningSources.Purpose.TASK)
                            .findFirst()
                            .orElseThrow();
                    assertEquals(rootId.get(), rootSource.session());
                    assertTrue(store.load(rootSource.session()).stream()
                            .anyMatch(entry -> "user".equals(entry.role())
                                    && entry.content().toString().contains("root-only-task")));
                    final var descendants = persistedSources.all().stream()
                            .filter(source -> source.purpose() == LearningSources.Purpose.SUBAGENT)
                            .toList();
                    assertEquals(scenario == Scenario.GRANDCHILD_CEILING ? 2 : 1, descendants.size());
                    for (final var descendant : descendants) {
                        assertTrue(descendant.eligible());
                        assertFalse(descendant.historical());
                        assertFalse(descendant.inherited().independentWitness());
                        assertFalse(descendant.inherited().inheritedReferences().isEmpty());
                        assertTrue(persisted
                                .latest(
                                        "child-transcript-owner",
                                        descendant.session(),
                                        BestieOwnedSessionPurge.ChildOwnership.class)
                                .isPresent());
                        assertTrue(persisted
                                .latest(
                                        "child-transcript-closed",
                                        descendant.session(),
                                        BestieOwnedSessionPurge.ChildOwnership.class)
                                .isPresent());
                        assertFalse(store.load(descendant.session()).isEmpty());
                    }
                    if (scenario == Scenario.SUCCESS
                            || scenario == Scenario.CHILD_CEILING
                            || scenario == Scenario.GRANDCHILD_CEILING) {
                        assertTrue(persisted
                                .latest(
                                        "task-transcript-closed",
                                        rootId.get(),
                                        BestieTaskTranscriptPurge.Ownership.class)
                                .isPresent());
                    }
                    if (scenario == Scenario.SUCCESS) {
                        final var finalEntry = store.load(rootSource.session()).getLast();
                        assertEquals("assistant", finalEntry.role());
                        assertTrue(finalEntry.content().toString().contains("joined-result"));
                        assertTrue(rootSource
                                .boundaries()
                                .containsKey(LearningSources.recordDigest(
                                        "assistant", finalEntry.content().toString())));
                        assertEquals(4, receipts.reserved.size());
                        assertEquals(2, receipts.tools.get());
                        assertEquals(
                                List.of("child-only-task", "child-result"),
                                store.load(descendants.getFirst().session()).stream()
                                        .filter(entry ->
                                                "user".equals(entry.role()) || "assistant".equals(entry.role()))
                                        .map(Message::content)
                                        .toList());
                        assertFalse(childFile.get().isOpen());
                        assertTrue(childResources.get().drained());
                    }
                    return;
                }
                try (client;
                        final var transcript = sessions.open(spec, bound, settings, () -> true);
                        final var evidence = new TaskToolEvidence()) {
                    rootId.set(transcript.id());
                    final var prompt = new SystemPromptBuilder(
                            new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                            configuration,
                            memory,
                            null,
                            null,
                            profiles,
                            providers,
                            todos,
                            null,
                            null,
                            workspace);
                    final var taskPolicy = new TaskSandboxPolicy(
                            "joined",
                            AgentMode.BUILD,
                            workspace,
                            workspace,
                            Files.createDirectory(
                                    Files.createDirectory(root.resolve("scratch"))
                                            .resolve("scope"),
                                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))),
                            Set.copyOf(names),
                            List.of(),
                            List.of(),
                            false);
                    final var runtime = factory.createTask(
                            transcript.id(),
                            transcript.id(),
                            tools,
                            sandbox,
                            taskPolicy,
                            new SessionRuntimeFactory.TaskRuntimeWiring(
                                    client, prompt, profiles, budget::tool, null, evidence, () -> {}));
                    try {
                        runtime.updateChatSettings(settings);
                        assertEquals(
                                "joined-result",
                                runtime.loop()
                                        .run(
                                                "root-only-task",
                                                null,
                                                transcript.id(),
                                                null,
                                                () -> false,
                                                null,
                                                null,
                                                "invocation"));
                        assertTrue(transcript.toolResources().drained());
                    } finally {
                        runtime.close();
                    }
                    assertEquals(3, parentRounds.get());
                    assertEquals(1, childRounds.get());
                    assertEquals(4, receipts.reserved.size());
                    assertEquals(Set.copyOf(receipts.reserved), Set.copyOf(receipts.settled));
                    assertEquals(2, receipts.tools.get());
                    final var childSource = sources.all().stream()
                            .filter(source -> source.purpose() == LearningSources.Purpose.SUBAGENT)
                            .findFirst()
                            .orElseThrow();
                    assertEquals(
                            childSource.session(),
                            records.latest(
                                            "child-session-origin",
                                            KnowledgeCatalog.claimDigest(childId.get()),
                                            Map.class)
                                    .orElseThrow()
                                    .get("session"));
                    assertEquals(
                            List.of("child-only-task", "child-result"),
                            store.load(childSource.session()).stream()
                                    .filter(entry -> "user".equals(entry.role()) || "assistant".equals(entry.role()))
                                    .map(Message::content)
                                    .toList());
                    assertFalse(childFile.get().isOpen());
                    assertTrue(childResources.get().drained());
                } finally {
                    budget.revoke();
                }
            }
        }
    }

    private static String digest(final JsonMapper mapper, final Object value) {
        return BestieConfigurationFingerprint.digest(mapper, value);
    }

    private void withControl(
            final JsonMapper mapper,
            final Scenario scenario,
            final Receipts receipts,
            final ThrowingConsumer<WorkerControl> action)
            throws Exception {
        final var socket = root.resolve("control.sock");
        try (final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.bind(UnixDomainSocketAddress.of(socket));
            final var serving = executor.submit(() -> {
                try (final var channel = server.accept();
                        final var input = new DataInputStream(Channels.newInputStream(channel));
                        final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                    while (true) {
                        final WorkerProtocol.Request request;
                        try {
                            request = WorkerProtocol.read(mapper, WorkerProtocol.Request.class, input);
                        } catch (final EOFException end) {
                            return;
                        }
                        final var operation = request.operation().toJsonString();
                        final var denied = scenario == Scenario.ROOT_EXHAUSTED
                                && "request".equals(operation)
                                && receipts.reserved.size() == 2;
                        if (!denied) {
                            switch (operation) {
                                case "request" -> {
                                    assertEquals(1, request.inputTokens());
                                    assertEquals(1, request.outputTokens());
                                    receipts.reserved.add(request.operationId());
                                }
                                case "settle" -> {
                                    assertEquals(1, request.inputTokens());
                                    assertEquals(1, request.outputTokens());
                                    assertTrue(receipts.reserved.contains(request.operationId()));
                                    receipts.settled.add(request.operationId());
                                }
                                case "tool" -> receipts.tools.incrementAndGet();
                                default -> {}
                            }
                        }
                        WorkerProtocol.write(
                                mapper,
                                new WorkerProtocol.Reply(
                                        1,
                                        !denied,
                                        denied
                                                ? "budget"
                                                : "resources_closed".equals(operation) ? "resources-closed" : "ok",
                                        request.revision() + 1,
                                        "resources_closed".equals(operation)
                                                ? null
                                                : Instant.now().plusSeconds(30).toString(),
                                        null,
                                        Map.of(),
                                        null,
                                        null),
                                output);
                    }
                } catch (final IOException failure) {
                    throw new IllegalStateException(failure);
                }
            });
            try (final var control = new WorkerControl(
                    mapper,
                    new WorkerProtocol.Launch(1, socket.toString(), "synthetic", "boot", "run", "attempt", 1, 0),
                    Clock.systemUTC())) {
                control.register();
                assertDoesNotThrow(() -> action.accept(control));
            }
            serving.get(60, TimeUnit.SECONDS);
        } finally {
            Files.deleteIfExists(socket);
        }
    }

    private static Message call(
            final JsonMapper mapper, final String id, final String name, final Map<String, Object> args) {
        return Message.assistant(
                null,
                List.of(new ToolCall(id, "function", new ToolCall.FunctionCall(name, mapper.toString(args)), null)));
    }

    private static byte[] syntheticBody(final JsonMapper mapper, final ChatCompletionRequest request) {
        return mapper.toBytes(Map.of(
                "model",
                request.model(),
                "messages",
                request.messages(),
                "tools",
                request.tools() == null ? List.of() : request.tools(),
                "max_tokens",
                request.maxTokens(),
                "stream",
                false));
    }

    private static final class Receipts implements WorkerDispatchBudget.Accounting {
        private final List<String> reserved = new CopyOnWriteArrayList<>();
        private final List<String> settled = new CopyOnWriteArrayList<>();
        private final AtomicInteger tools = new AtomicInteger();
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public boolean cancelled() {
            return false;
        }

        @Override
        public String reserve(final long input, final long output) {
            assertEquals(1, input);
            assertEquals(1, output);
            final var id = "request-" + sequence.incrementAndGet();
            reserved.add(id);
            return id;
        }

        @Override
        public void settle(final String id, final long input, final long output) {
            assertTrue(reserved.contains(id));
            assertEquals(1, input);
            assertEquals(1, output);
            settled.add(id);
        }

        @Override
        public void tool() {
            tools.incrementAndGet();
        }
    }
}
