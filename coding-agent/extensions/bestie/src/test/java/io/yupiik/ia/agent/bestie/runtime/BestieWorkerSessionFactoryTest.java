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
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.framework.JsonModule;
import io.yupiik.ia.agent.bestie.BestieModule;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import io.yupiik.ia.agent.core.YcaCoreModule;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.MemoryConfiguration;
import io.yupiik.ia.agent.core.configuration.PermissionMode;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderListConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SkillsConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.sandbox.SandboxHttpTransport;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.builtin.ApplyPatchTool;
import io.yupiik.ia.agent.core.tools.builtin.ArtifactOutputTool;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.EditFileTool;
import io.yupiik.ia.agent.core.tools.builtin.GlobTool;
import io.yupiik.ia.agent.core.tools.builtin.GrepTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.tools.builtin.WebFetchTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import io.yupiik.llm.client.openai.OpenAiModule;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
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
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Model-free preflight and headless session construction; no provider transport qualification. */
class BestieWorkerSessionFactoryTest {
    private final SubagentDeliveryBus deliveryBus = new SubagentDeliveryBus();
    private static final String CONFIGURATION = """
        {"mode":"BUILD","compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
         "llm":{"maxIterations":2},"pruning":{},"compression":{},"optimize":{},"todos":{},"memory":{},"httpClient":{},
         "tools":{"parallelReadonly":false},
         "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
           "baseUrl":"https://example.invalid/v1/chat/completions",
           "contextWindow":32000,"outputTokens":1024}]}}
        """;
    private static final List<Class<?>> BUILTINS = List.of(
            ReadFileTool.class,
            GlobTool.class,
            GrepTool.class,
            WriteFileTool.class,
            EditFileTool.class,
            ApplyPatchTool.class);

    @TempDir
    Path root;

    private RuntimeContainer container;
    private Instance<JsonMapper> mapperHandle;
    private JsonMapper mapper;
    private CodingAgentConfiguration configuration;
    private final List<Instance<?>> handles = new ArrayList<>();
    private final Map<CodingAgentConfiguration, BestieKnowledgeAdapter> knowledgeAdapters = new IdentityHashMap<>();
    private KnowledgeRecords knowledgeRecords;
    private BestieKnowledgeService knowledgeService;
    private BestieKnowledgeService.Pin knowledgePin;
    private KnowledgePolicy knowledgePolicy;

    @BeforeEach
    void setup() {
        // Include the OpenAI codecs for the real loop's local context measurement without starting the application.
        final var selected = new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (runtime, bean) -> BUILTINS.contains(bean.type())
                        || bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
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
        };
        container = ConfiguringContainer.of()
                .disableAutoDiscovery(true)
                .register(new YcaCoreModule(), new BestieModule(), new OpenAiModule(), new JsonModule())
                .register(selected)
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, CodingAgentConfiguration.class, () -> configuration))
                .start();
        mapperHandle = container.lookup(JsonMapper.class);
        mapper = mapperHandle.instance();
        // Literal immutable record fixture, not application configuration discovery/loading.
        final var c = mapper.fromString(CodingAgentConfiguration.class, CONFIGURATION);
        final var p = c.provider();
        // ProviderListConfiguration does not defensively copy its list; admission supplies an immutable one.
        final var providers = new ProviderListConfiguration(
                List.copyOf(p.providers()),
                p.defaultProvider(),
                p.baseUrl(),
                p.apiKey(),
                p.model(),
                p.api(),
                p.contextWindow(),
                p.outputTokens(),
                p.maxConcurrent(),
                p.timeoutSeconds(),
                p.color());
        configuration = new CodingAgentConfiguration(
                c.storageHome(),
                c.home(),
                c.workingDir(),
                c.projectDir(),
                providers,
                c.model(),
                c.llm(),
                c.compaction(),
                c.pruning(),
                c.compression(),
                c.memory(),
                c.todos(),
                c.optimize(),
                c.permissions(),
                c.sandbox(),
                c.mcp(),
                c.mavenRepositoryKnowledge(),
                c.structuralCodeGraph(),
                c.sessions(),
                c.skills(),
                c.agents(),
                c.mode(),
                c.httpClient(),
                c.tools(),
                c.subagents(),
                c.schedulerThreads(),
                c.metrics(),
                c.maxLineLength(),
                c.resumeAliases(),
                c.slashcommands(),
                c.prompt(),
                c.labels(),
                c.logging(),
                c.hooks(),
                c.notifications(),
                c.secrets(),
                c.view(),
                c.vault(),
                c.acp());
    }

    @AfterEach
    void close() {
        deliveryBus.close();
        try {
            knowledgeAdapters.values().forEach(BestieKnowledgeAdapter::close);
            knowledgeAdapters.clear();
            for (final var handle : handles.reversed()) {
                handle.close();
            }
        } finally {
            try {
                if (mapperHandle != null) {
                    mapperHandle.close();
                }
            } finally {
                if (container != null) {
                    container.close();
                }
            }
        }
    }

    @Test
    @Timeout(30)
    void savedBuildRunsReuseManagedFilesButNotInvocationAuthority() throws Exception {
        root = root.toRealPath();
        final var home = Files.createDirectory(
                root.resolve("controller"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var project = Files.createDirectory(root.resolve("project"));
        final var taskRoot = home.resolve("tasks");
        final var workspace = taskRoot.resolve("local-build/workspace");
        final var scratchRoot = root.resolve("scratch");
        final var controllerFile =
                Files.writeString(Files.createDirectories(home.resolve("state")).resolve("owner-data"), "owner-only\n");
        final var siblingFile = Files.writeString(
                Files.createDirectories(taskRoot.resolve("sibling/workspace")).resolve("keep"), "sibling-only\n");
        final var projectFile = Files.writeString(project.resolve("keep"), "project-only\n");
        configuration = edit(
                configuration,
                CodingAgentConfiguration.class,
                json -> json.substring(0, json.length() - 1).replace("\"maxIterations\":2", "\"maxIterations\":3")
                        + ",\"storageHome\":" + mapper.toString(home.toString())
                        + ",\"permissions\":{\"allow\":[\"write_file\"],\"deny\":[]}}");

        final var profile = new BestieProductProfile(
                root.resolve("ordinary"),
                root.resolve("ordinary/configuration.json"),
                home,
                home.resolve("configuration.json"));
        final var config = savedBuildConfiguration(profile);
        final var saved = config.importOverlay(
                "save-local-build", config.resolve().snapshot().revision(), """
                {"bestie":{"projects":{"project":{}},"executionPolicies":{"local":{}},"tasks":{"local-build":{
                  "name":"Local build","agent":"reviewer","project":"project","executionPolicy":"local",
                  "prompt":"Maintain build.sh and README.md in the managed workspace.","mode":"BUILD","modelRef":"$p/m",
                  "restrictions":{"tools":["read","write_file"],"integrations":[],"credentials":[]},
                  "limits":{"maxDuration":"PT1M","maxInvocationDuration":"PT20S","maxModelRoundsPerInvocation":3,
                    "maxRequests":3,"maxInputTokens":96000,"maxOutputTokens":3072,"maxToolCalls":4,
                    "maxResultBytes":65536,"maxArtifactBytes":65536}}}}}
                """);
        assertFalse(Files.exists(workspace), "Saving is not execution or workspace provisioning");

        final var clock = Clock.systemUTC();
        final var providers = new ProviderManager(configuration, mapper);
        final var toolNames = Set.of("read", "write_file");
        final var backend = mapper.fromString(SandboxConfiguration.class, """
            {"enabled":true,"helper":{"executable":"never-launch"},"trustedIntegrations":[],
             "filesystem":{"allowRead":["/"],"allowWrite":["/"],"denyRead":[],"denyWrite":[]},
             "network":{"allowedDomains":[]},"environment":{"inherit":[],"set":{}},
             "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
            """);
        final var tools =
                List.<EmbeddedTool>of(new ReadFileTool(configuration), new WriteFileTool(), new EditFileTool());
        canonicalKnowledge(configuration);
        final var trusted = new BestieAdmissionAuthority.TrustedConfiguration(
                taskRoot,
                Map.of("project", project),
                Map.of(
                        "reviewer",
                        new AgentConfiguration(
                                "reviewer", "Local build fixture", List.of("read", "write_file", "edit_file"))),
                Map.of(
                        "local",
                        new BestieAdmissionAuthority.ExecutionPolicy(
                                backend, List.of(), Set.of("read", "write_file", "edit_file"), false, Set.of(), null)),
                "Offline build fixture.",
                knowledgePolicy,
                Set.of());
        final var core = offlineRuntime(providers, new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        }));
        final var credentials = BestieWorkerCredentials.unavailable(mapper);
        final var transcripts = taskSources();
        final var scratch = new BestieScratch(
                new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(scratchRoot.toString())));
        final var previousSandbox = new AtomicReference<Sandbox>();
        final var previousSession = new AtomicReference<String>();
        final var script = "#!/bin/sh\nprintf '%s\\n' managed-build\n";
        final var firstReadme = "# Local build\nRun `sh build.sh`.\n";
        final var secondReadme = firstReadme + "Reused the existing script.\n";

        for (final var rerun : List.of(false, true)) {
            // Both are independent admissions from disk, never a continuation or a checkpoint replay.
            final var catalog = new ConfigurationCatalog(savedBuildConfiguration(profile), mapper);
            final var current = catalog.get();
            assertEquals(saved.revision(), current.revision());
            final var definition = current.tasks().get("local-build");
            assertNotNull(definition);
            assertNull(definition.definition().workspace());
            assertEquals("BUILD", definition.definition().mode());

            final var rounds = new AtomicInteger();
            final var client = new ChatClient() {
                @Override
                public ChatClient forTask(final TaskDispatchBudget budget) {
                    return new ChatClient(configuration, mapper, providers, clock, null) {
                        @Override
                        public Message stream(
                                final ChatCompletionRequest request,
                                final Consumer<PauseEvent> pauses,
                                final Consumer<LlmStreamEvent> deltas,
                                final BooleanSupplier cancelled) {
                            assertEquals(
                                    toolNames,
                                    request.tools().stream()
                                            .map(tool -> tool.function().name())
                                            .collect(Collectors.toSet()));
                            final var operation = reserveWire(
                                    budget,
                                    new ChatCompletionRequest(
                                            "m",
                                            request.messages(),
                                            null,
                                            false,
                                            List.of(),
                                            null,
                                            128,
                                            null,
                                            Map.of()));
                            budget.settle(operation, new Usage(1L, 1L, 2L));
                            final var round = rounds.getAndIncrement();
                            if (round == 0) {
                                assertFalse(request.messages().stream().anyMatch(it -> "tool".equals(it.role())));
                                return Message.assistant(
                                        "",
                                        rerun
                                                ? List.of(
                                                        localFileCall("read-build", "read", "build.sh", null),
                                                        localFileCall("read-doc", "read", "README.md", null))
                                                : List.of(
                                                        localFileCall("write-build", "write_file", "build.sh", script),
                                                        localFileCall(
                                                                "write-doc", "write_file", "README.md", firstReadme)));
                            }
                            if (rerun && round == 1) {
                                assertTrue(
                                        localToolResult(request, "read-build").contains("managed-build"));
                                assertTrue(localToolResult(request, "read-doc").contains("Run `sh build.sh`."));
                                return Message.assistant(
                                        "",
                                        List.of(localFileCall("update-doc", "write_file", "README.md", secondReadme)));
                            }
                            if (rerun) {
                                assertTrue(
                                        localToolResult(request, "update-doc").contains("Wrote "));
                            } else {
                                assertTrue(
                                        localToolResult(request, "write-build").contains("Wrote "));
                                assertTrue(localToolResult(request, "write-doc").contains("Wrote "));
                            }
                            return Message.assistant("""
                                {"status":"completed","summary":"Local build files checked","artifacts":[],"evidence":[]}
                                """, List.of());
                        }
                    };
                }
            };
            final var workers = new BestieWorkerComposition(
                    core,
                    client,
                    configuration,
                    providers,
                    scratch,
                    tools,
                    mapper,
                    knowledgeService,
                    knowledgeAdapters.get(configuration),
                    transcripts,
                    syntheticQualification(configuration),
                    credentials);
            final var authority = new BestieAdmissionAuthority(
                    catalog,
                    () -> trusted,
                    configuration,
                    providers,
                    knowledgeService,
                    workers,
                    mapper,
                    clock,
                    credentials);
            final var admitted = authority.authorize(current, "local-build", definition.definition(), Map.of());
            final var spec = new RunSpec(
                    "local-build",
                    definition.revision(),
                    current.revision(),
                    definition.definition(),
                    Map.of(),
                    admitted.content(),
                    admitted.claims(),
                    clock.instant().toString(),
                    null,
                    "agent-task",
                    null);
            authority.revalidate(spec);
            assertEquals(List.of("workspace:" + workspace), spec.claims());
            final var factory = workers.qualify(spec);
            final var scopeRef = new AtomicReference<Sandbox>();
            final var worker = new BestieTaskWorkerRuntime(
                    (run, control) -> {
                        final var scope = factory.openTask(run, control, transcripts);
                        final var sandbox = scope.runtime().sandbox();
                        scopeRef.set(sandbox);
                        assertEquals(
                                AgentMode.BUILD, scope.runtime().permissions().mode());
                        assertNotEquals(previousSession.getAndSet(scope.sessionId()), scope.sessionId());
                        assertEquals(scratchRoot, sandbox.tempDir().getParent());
                        assertFalse(Files.exists(sandbox.tempDir().resolve("attempt-marker")));
                        sandbox.requireWrite(sandbox.tempDir().resolve("attempt-marker"));
                        assertDoesNotThrow(
                                () -> Files.writeString(sandbox.tempDir().resolve("attempt-marker"), "current run"));
                        for (final var outside : List.of(controllerFile, siblingFile, projectFile, scratchRoot)) {
                            assertThrows(
                                    SecurityException.class, () -> sandbox.requireRead(outside), outside.toString());
                            assertThrows(
                                    SecurityException.class, () -> sandbox.requireWrite(outside), outside.toString());
                        }
                        assertThrows(
                                SecurityException.class,
                                () -> sandbox.requireNetwork(URI.create("https://example.invalid")));
                        final var previous = previousSandbox.get();
                        if (previous != null) {
                            assertNotEquals(previous.tempDir(), sandbox.tempDir());
                            final var oldMarker = previous.tempDir().resolve("attempt-marker");
                            assertThrows(SecurityException.class, () -> sandbox.requireRead(oldMarker));
                            assertThrows(SecurityException.class, () -> sandbox.requireWrite(oldMarker));
                        }
                        return scope;
                    },
                    mapper);
            final var operations = new CopyOnWriteArrayList<String>();
            withControl(operations, rerun ? "run-second" : "run-first", control -> {
                final var completion = worker.execute(spec, Map.of(), control);
                assertEquals(TaskOutcome.Status.COMPLETED, completion.outcome().status());
                assertEquals(Map.of(), completion.checkpoints());
                assertTrue(completion.terminationQualified());
                assertTrue(completion.effectsResolved());
            });
            assertEquals(rerun ? 3 : 2, rounds.get());
            assertEquals(
                    1, operations.stream().filter("resources_closed"::equals).count());
            final var closed = scopeRef.get();
            assertThrows(SecurityException.class, () -> closed.requireWrite(workspace.resolve("README.md")));
            previousSandbox.set(closed);
            assertEquals(script, Files.readString(workspace.resolve("build.sh")));
            assertEquals(rerun ? secondReadme : firstReadme, Files.readString(workspace.resolve("README.md")));
        }
        assertEquals("owner-only\n", Files.readString(controllerFile));
        assertEquals("sibling-only\n", Files.readString(siblingFile));
        assertEquals("project-only\n", Files.readString(projectFile));
    }

    private BestieConfigurationService savedBuildConfiguration(final BestieProductProfile profile) {
        return new BestieConfigurationService(
                profile,
                mapper,
                new BestieRuntimeConfiguration(
                        configuration.storageHome(),
                        mapper.fromString(MemoryConfiguration.class, "{\"mode\":\"AUTO\"}"),
                        new SkillsConfiguration(false, true, List.of())));
    }

    private ToolCall localFileCall(final String id, final String tool, final String path, final String content) {
        return new ToolCall(
                id,
                "function",
                new ToolCall.FunctionCall(
                        tool,
                        mapper.toString(
                                content == null ? Map.of("path", path) : Map.of("path", path, "content", content))),
                null);
    }

    private String localToolResult(final ChatCompletionRequest request, final String id) {
        return request.messages().stream()
                .filter(message -> "tool".equals(message.role()) && id.equals(message.toolCallId()))
                .findFirst()
                .orElseThrow()
                .content()
                .toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"completed", "waiting", "nonzero", "network", "abrupt"})
    void offlineBashWorkerCompletionUsesActualCommandAndIndependentClosure(final String scenario) throws Exception {
        Files.createDirectories(root.resolve("task"));
        Files.createDirectories(root.resolve("workspace"));
        configuration = edit(
                configuration,
                CodingAgentConfiguration.class,
                json -> json.substring(0, json.length() - 1) + ",\"storageHome\":\"" + root.resolve("controller")
                        + "\",\"permissions\":{\"mode\":\"ASK\",\"allow\":[\"printf *\",\"exit *\",\"kill"
                        + " *\"],\"deny\":[]}}");
        final var providers = new ProviderManager(configuration, mapper);
        final var dispatch = new AtomicReference<TaskDispatchBudget>();
        final var rounds = new AtomicInteger();
        final var observedScope = new AtomicReference<BooleanSupplier>();
        final var answer =
                "waiting".equals(scenario) ? """
                    {"outcome":{"status":"waiting","summary":"local fixture","artifacts":[],"evidence":[],
                      "checkpoint":"next","reason":"continue later","nextEvaluation":"%s"},
                     "checkpoints":{"next":"fixture written"}}
                    """.formatted(Instant.now().plusSeconds(120)) : """
                        {"status":"completed","summary":"local fixture","artifacts":[],"evidence":[],
                         "checkpoint":null,"reason":null,"nextEvaluation":null}
                        """;
        final var taskClient = new ChatClient(configuration, mapper, providers, Clock.systemUTC(), null) {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                final var operation = reserveWire(
                        dispatch.get(),
                        new ChatCompletionRequest(
                                "m", request.messages(), null, false, List.of(), null, 128, null, Map.of()));
                dispatch.get().settle(operation, new Usage(1L, 1L, 2L));
                assertFalse(observedScope.get().getAsBoolean(), "open boundary is never effect-complete");
                if (rounds.getAndIncrement() == 0) {
                    final var command =
                            switch (scenario) {
                                case "nonzero" -> "printf local > fixture; exit 9";
                                case "abrupt" -> "printf local > fixture; kill -KILL $$";
                                default -> "printf local > fixture";
                            };
                    return Message.assistant(
                            "",
                            List.of(new ToolCall(
                                    "local",
                                    "function",
                                    new ToolCall.FunctionCall("bash", mapper.toString(Map.of("command", command))),
                                    null)));
                }
                assertTrue(Files.exists(root.resolve("workspace/fixture")), request.messages()::toString);
                assertEquals("local", assertDoesNotThrow(() -> Files.readString(root.resolve("workspace/fixture"))));
                assertTrue(request.messages().stream().anyMatch(message -> "tool".equals(message.role())));
                return Message.assistant(answer, null);
            }
        };
        final var source = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                assertTrue(dispatch.compareAndSet(null, budget));
                return taskClient;
            }
        };
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        });
        final var core = offlineRuntime(providers, emitter);
        final var factory = new BestieWorkerSessionFactory(
                core,
                source,
                configuration,
                providers,
                new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                        root.resolve("scratch").toString()))),
                List.of(new BashTool(emitter, null)),
                mapper,
                canonicalKnowledge(configuration),
                syntheticQualification(configuration));
        final var pinned = pin(factory, configuration, configuration, List.of("bash"));
        final var nativePin = edit(
                pinned,
                WorkerSessionPin.class,
                json -> json.replace("never-launch", "")
                        .replace("\"allowRead\":[\"/\"]", "\"allowRead\":[\"${projectdir}\",\"${tempdir}\"]")
                        .replace("\"allowWrite\":[\"/\"]", "\"allowWrite\":[\"${projectdir}\",\"${tempdir}\"]"));
        final var effectivePin = "network".equals(scenario)
                ? edit(
                        nativePin,
                        WorkerSessionPin.class,
                        json -> json.replace("\"allowedDomains\":[]", "\"allowedDomains\":[\"example.invalid\"]")
                                .replace("\"domains\":[]", "\"domains\":[\"example.invalid\"]"))
                : nativePin;
        final var definition =
                mapper.fromString(TaskDefinition.class, """
                    {"agent":"reviewer","project":"project","mode":"BUILD","modelRef":"$p/m","fallbackModelRefs":[],
                     "restrictions":{"tools":["bash"],"integrations":[],"credentials":[],"network":{"allowedDomains":%s}},
                     "continuation":{"minDelay":"PT1M","maxInvocations":3},
                     "limits":{"maxModelRoundsPerInvocation":250,"maxToolCalls":20,"maxResultBytes":65536}}
                    """.formatted(mapper.toString(effectivePin.domains())));
        final var spec = spec(effectivePin, definition);
        final var worker = new BestieTaskWorkerRuntime(
                (run, control) -> {
                    final var scope = factory.openTask(run, control, taskSources());
                    observedScope.set(scope::effectsResolved);
                    return scope;
                },
                mapper);
        final var operations = new CopyOnWriteArrayList<String>();
        withControl(operations, control -> {
            final var completion = worker.execute(spec, Map.of(), control);
            assertEquals(
                    "waiting".equals(scenario) ? "WAITING" : "COMPLETED",
                    completion.outcome().status().name());
            assertEquals(
                    "waiting".equals(scenario) ? Map.of("next", "fixture written") : Map.of(),
                    completion.checkpoints());
            assertEquals(2, rounds.get());
            // Local process and proxy drainage qualify termination, not external effects.
            assertTrue(completion.terminationQualified());
            assertEquals(Set.of("completed", "waiting").contains(scenario), completion.effectsResolved());
        });
        assertTrue(operations.contains("resources_closed"));
    }

    private SessionRuntimeFactory offlineRuntime(final ProviderManager providers, final EventSender emitter) {
        return new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                deliveryBus,
                null,
                null,
                new ToolExecutionService(configuration, emitter, List.of()),
                configuration,
                null,
                new InMemorySessionStore(Clock.systemUTC()),
                null,
                null,
                providers,
                null,
                null,
                null,
                null,
                mapper,
                emitter,
                Clock.systemUTC(),
                new PrecisionDurationMarkerProvider(),
                new BackoffSleeper(),
                null,
                null,
                null,
                null,
                null,
                null);
    }

    @ParameterizedTest
    @CsvSource({
        "false,read,false,false,true",
        "true,read,false,false,true",
        "false,write_file,false,false,true",
        "false,edit_file,false,false,true",
        "false,apply_patch,false,false,true",
        "false,webfetch,false,false,true",
        "false,write_file,true,false,true",
        "false,write_file,true,true,true",
        "false,webfetch,false,false,false"
    })
    void constructsPinnedSessionInstallsBothBudgetsAndKeepsUsageDebtSeparateFromTermination(
            final boolean executeTurn,
            final String toolName,
            final boolean repositoryControl,
            final boolean gitHardDenied,
            final boolean invokeTool)
            throws Exception {
        Files.createDirectories(root.resolve("task"));
        Files.createDirectories(root.resolve("workspace"));
        // All state stays in this test's workspace, including the core TodoStore.
        configuration = edit(
                configuration,
                CodingAgentConfiguration.class,
                json -> json.substring(0, json.length() - 1) + ",\"storageHome\":\"" + root.resolve("controller")
                        + "\"}");
        final var providers = new ProviderManager(configuration, mapper);
        final var dispatch = new AtomicReference<TaskDispatchBudget>();
        final var closed = new AtomicInteger();
        final var taskClient = new ChatClient(configuration, mapper, providers, Clock.systemUTC(), null) {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                assertTrue(executeTurn, "Unexpected provider invocation");
                assertTrue(request.messages().getFirst().content().toString().contains("Worker canonical preference."));
                // Synthetic transport/accounting only: the actual AgentLoop runs, without contacting a provider.
                final var operation = reserveWire(
                        dispatch.get(),
                        new ChatCompletionRequest(
                                "m", request.messages(), null, false, List.of(), null, 128, null, Map.of()));
                dispatch.get().settle(operation, new Usage(1L, 1L, 2L));
                return new Message("assistant", "completed", null, null, null, null);
            }

            @Override
            public void close() {
                closed.incrementAndGet();
                super.close();
            }
        };
        final var sourceClient = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                assertTrue(dispatch.compareAndSet(null, budget));
                return taskClient;
            }
        };
        final var toolReservation = new AtomicReference<Runnable>();
        final var toolEvidence = new AtomicReference<TaskToolEvidence>();
        final var events = new ArrayList<>();
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                events.add(event);
            }
        });
        final var coreFactory = new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                deliveryBus,
                null,
                null,
                new ToolExecutionService(configuration, emitter, List.of()) {
                    @Override
                    public ToolExecutionService withTaskReservation(
                            final Runnable reservation, final TaskToolEvidence evidence) {
                        toolReservation.set(reservation);
                        toolEvidence.set(evidence);
                        return super.withTaskReservation(reservation, evidence);
                    }
                },
                configuration,
                null,
                new InMemorySessionStore(Clock.systemUTC()),
                null,
                null,
                providers,
                null,
                null,
                null,
                null,
                mapper,
                emitter,
                Clock.systemUTC(),
                new PrecisionDurationMarkerProvider(),
                new BackoffSleeper(),
                null,
                null,
                null,
                null,
                null,
                null);
        final EmbeddedTool selectedTool =
                switch (toolName) {
                    case "write_file" -> new WriteFileTool();
                    case "edit_file" -> new EditFileTool();
                    case "apply_patch" -> new ApplyPatchTool(configuration);
                    case "webfetch" -> new WebFetchTool(null, null);
                    default -> new ReadFileTool(configuration);
                };
        final var factory = new BestieWorkerSessionFactory(
                coreFactory,
                sourceClient,
                configuration,
                providers,
                new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                        root.resolve("scratch").toString()))),
                List.of(selectedTool),
                mapper,
                canonicalKnowledge(configuration),
                syntheticQualification(configuration));
        final var originalPin = pin(factory, configuration, configuration, List.of(toolName));
        final var pin = repositoryControl
                ? edit(
                        originalPin,
                        WorkerSessionPin.class,
                        json -> json.replace("\"repositoryControl\":false", "\"repositoryControl\":true"))
                : originalPin;
        final var effectivePin = gitHardDenied
                ? edit(
                        pin,
                        WorkerSessionPin.class,
                        json -> json.replace(
                                "\"denyWrite\":[]", "\"denyWrite\":[\"" + root.resolve("workspace/.git") + "\"]"))
                : pin;
        final var spec = spec(effectivePin, task(effectivePin.tools()));
        final var operations = new CopyOnWriteArrayList<String>();
        withControl(operations, control -> {
            if (gitHardDenied) {
                assertTrue(assertThrows(RuntimeException.class, () -> factory.openTask(spec, control, taskSources()))
                        .getMessage()
                        .contains("repository-control-conflict"));
                assertEquals(1, closed.get());
                assertFalse(operations.contains("request"));
                return;
            }
            final var scope = factory.openTask(spec, control, taskSources());
            try {
                final var runtime = scope.runtime();
                final var transcript = bestieExecutions.task(scope.sessionId());
                assertNotNull(transcript);
                final var access = transcript.access();
                assertEquals(scope.sessionId(), access.session());
                assertEquals("invocation", access.turn());
                assertEquals(knowledgePin, access.pin());
                assertEquals(root.resolve("workspace"), runtime.workdir());
                assertEquals(new ChatSettings("p", "m", null, null), runtime.chatSettings());
                final var system = runtime.systemPromptBuilder().build("untrusted");
                assertTrue(system.startsWith("pinned system\npinned agent"));
                assertTrue(system.contains("Worker canonical preference."));
                assertTrue(system.contains("Read neighboring tests."));
                assertEquals(
                        List.of(toolName),
                        runtime.sandbox().taskPolicy().tools().stream().toList());
                assertEquals(repositoryControl, runtime.sandbox().taskPolicy().repositoryControl());
                assertFalse(scope.terminationQualified());
                assertFalse(scope.effectsResolved());
                if (executeTurn) {
                    assertEquals(
                            "completed",
                            runtime.loop()
                                    .run(
                                            "inspect",
                                            "reviewer",
                                            scope.sessionId(),
                                            null,
                                            control::cancelled,
                                            null,
                                            null,
                                            "invocation"),
                            events::toString);
                }
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.updateChatSettings(new ChatSettings("p", "other", null, null)));
                assertNotNull(toolReservation.get());
                toolReservation.get().run();
                if (!"read".equals(toolName) && invokeTool) {
                    final var context = ToolContext.empty(root.resolve("workspace"), runtime.sandbox())
                            .withTaskToolEvidence(toolEvidence.get());
                    final var target = root.resolve("workspace/file.txt");
                    assertDoesNotThrow(() -> Files.writeString(target, "before"));
                    final Map<String, Object> arguments =
                            switch (toolName) {
                                case "write_file" -> Map.of("path", "file.txt", "content", "after");
                                case "edit_file" ->
                                    Map.of("path", "file.txt", "oldString", "before", "newString", "after");
                                case "apply_patch" ->
                                    Map.of(
                                            "patch",
                                            "*** Begin Patch\n*** Add File: added.txt\n+after\n*** End Patch\n");
                                default -> Map.of("url", "http://127.0.0.1:1/", "format", "text");
                            };
                    final var result = toolEvidence.get().execute(selectedTool, arguments, context);
                    if ("webfetch".equals(toolName)) {
                        assertFalse(result.success(), result.output());
                        assertTrue(
                                result.output().contains("denied")
                                        || result.output().contains("restriction"),
                                result.output());
                    } else {
                        assertTrue(result.success(), result.output());
                        assertEquals(
                                "after",
                                assertDoesNotThrow(() -> Files.readString(
                                                "apply_patch".equals(toolName)
                                                        ? root.resolve("workspace/added.txt")
                                                        : target))
                                        .strip());
                        assertThrows(
                                SecurityException.class,
                                () -> runtime.sandbox().requireWrite(root.resolve("task/definition.json")));
                        assertThrows(
                                SecurityException.class,
                                () -> runtime.sandbox().requireWrite(root.resolve("workspace/.yca/policy.json")));
                        if (repositoryControl) {
                            assertDoesNotThrow(
                                    () -> runtime.sandbox().requireWrite(root.resolve("workspace/.git/config")));
                            assertThrows(
                                    SecurityException.class,
                                    () -> runtime.sandbox().requireWrite(root.resolve("task/.git/config")));
                        } else {
                            assertThrows(
                                    SecurityException.class,
                                    () -> runtime.sandbox().requireWrite(root.resolve("workspace/.git/config")));
                        }
                    }
                }
                final var request =
                        new ChatCompletionRequest("m", List.of(), null, false, List.of(), null, 100, null, Map.of());
                final var operation = reserveWire(dispatch.get(), request);
                final var expectedOperations = new ArrayList<>(
                        executeTurn
                                ? List.of("register", "request", "settle", "tool", "request")
                                : List.of("register", "tool", "request"));
                if (!"read".equals(toolName)) {
                    dispatch.get().settle(operation, new Usage(1L, 1L, 2L));
                    expectedOperations.add("settle");
                }
                // Heartbeats are model-free lease traffic and may interleave under load.
                assertEquals(
                        expectedOperations,
                        operations.stream()
                                .filter(op -> !"heartbeat".equals(op))
                                .toList());
                assertThrows(IllegalArgumentException.class, () -> factory.openTask(spec, control, taskSources()));
                final var memory = knowledgePin.documents().stream()
                        .filter(d -> d.kind() == BestieKnowledgeService.Kind.MEMORY)
                        .findFirst()
                        .orElseThrow();
                knowledgeService.forget("forget-worker-memory", knowledgeRecords.revision(), memory.id());
                assertThrows(
                        RuntimeException.class,
                        () -> runtime.systemPromptBuilder().build("cached prompt must not bypass purge"));
                assertThrows(BestieJournal.JournalException.class, () -> reserveWire(dispatch.get(), request));
                // Heartbeats are model-free lease traffic and may interleave under load.
                assertEquals(
                        expectedOperations,
                        operations.stream()
                                .filter(op -> !"heartbeat".equals(op))
                                .toList());
                control.close();
                assertEquals(1, closed.get());
                assertThrows(SecurityException.class, runtime.sandbox()::checkActive);
                assertThrows(IllegalStateException.class, toolReservation.get()::run);
                assertThrows(IllegalStateException.class, () -> reserveWire(dispatch.get(), request));
            } finally {
                scope.close();
                scope.close();
            }
            assertEquals(1, closed.get());
            assertTrue(
                    scope.terminationQualified(),
                    "returned local write bodies do not imply unresolved process termination");
            if ("read".equals(toolName)) {
                assertFalse(
                        assertInstanceOf(WorkerDispatchBudget.class, dispatch.get())
                                .resolved(),
                        "The request without usage must retain its accounting debt");
            }
            assertEquals(
                    !"webfetch".equals(toolName) || !invokeTool,
                    scope.effectsResolved(),
                    "Only the invoked unsupported network tool leaves effect debt in these cases; "
                            + "missing usage is separate accounting debt");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrong", "native-missing", "native-wrong"})
    void taskTransportPreflightDoesNotDependOnJvmRetryProperties(final String variant) throws Exception {
        final var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of("-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2", "-XX:+UseSerialGC"));
        if (variant.startsWith("native")) {
            command.add("-Dorg.graalvm.nativeimage.imagecode=runtime");
        }
        if (variant.endsWith("wrong")) {
            command.add("-Djdk.httpclient.disableRetryConnect=false");
            command.add("-Djdk.httpclient.enableAllMethodRetry=true");
        }
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        command.add(TaskTransportProbe.class.getName());
        command.add(root.toString());
        final var log = root.resolve("transport-guard.log");
        final var builder =
                new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        final var process = builder.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "guard subprocess timeout");
            assertEquals(0, process.exitValue(), Files.readString(log));
        } finally {
            process.destroyForcibly();
        }
    }

    /** JVM marker coverage only; the actual native transport fixture is qualified separately. */
    public static final class TaskTransportProbe {
        public static void main(final String[] args) {
            final var fixture = new BestieWorkerSessionFactoryTest();
            fixture.root = Path.of(args[0]);
            fixture.setup();
            try {
                final var config = fixture.configuration;
                final var factory = fixture.factory(config, config, List.of());
                final var pin = fixture.pin(factory, config, config, List.of());
                final var spec = fixture.spec(pin, fixture.task(List.of()));
                assertEquals(pin, factory.preflight(spec));
                final var denied = new BestieWorkerSessionFactory(
                        new SessionRuntimeFactory() {},
                        new ChatClient() {
                            @Override
                            public ChatClient forTask(final TaskDispatchBudget budget) {
                                throw new AssertionError("No dispatch without route qualification");
                            }
                        },
                        config,
                        new ProviderManager(config, fixture.mapper),
                        new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                                fixture.root.resolve("denied-scratch").toString()))),
                        List.of(),
                        fixture.mapper,
                        fixture.canonicalKnowledge(config),
                        null);
                assertTrue(assertThrows(IllegalArgumentException.class, () -> denied.preflight(spec))
                        .getMessage()
                        .contains("exact worker route qualification unavailable"));
                for (final var port : List.of(0, 65536)) {
                    final var malformed = fixture.edit(
                            config,
                            CodingAgentConfiguration.class,
                            json -> json.replace("https://example.invalid/", "https://example.invalid:" + port + "/"));
                    final var malformedFactory = fixture.factory(malformed, malformed, List.of());
                    final var malformedPin = fixture.pin(malformedFactory, malformed, malformed, List.of());
                    assertTrue(assertThrows(
                                    IllegalArgumentException.class,
                                    () -> malformedFactory.preflight(
                                            fixture.spec(malformedPin, fixture.task(List.of()))))
                            .getMessage()
                            .contains("single-attempt transport requires an exact HTTP(S) endpoint"));
                }
            } finally {
                fixture.close();
            }
        }
    }

    @Test
    void genuineBroaderBuiltinProxiesAreAdmittedButArbitrarySubclassesAreNot() {
        final var selected = new ArrayList<EmbeddedTool>();
        for (final var type : List.of(WriteFileTool.class, EditFileTool.class, ApplyPatchTool.class)) {
            final var handle = container.lookup(type);
            handles.add(handle);
            selected.add((EmbeddedTool) handle.instance());
        }
        final var factory = factory(configuration, configuration, selected);
        final var pin = pin(
                factory,
                configuration,
                configuration,
                selected.stream().map(EmbeddedTool::name).toList());
        assertPreflight(factory, spec(pin, task(pin.tools())), pin);
        final var spoof = factory(configuration, configuration, List.of(new WriteFileTool() {}));
        rejected(
                spoof,
                spec(pin(spoof, configuration, configuration, List.of("write_file")), task(List.of("write_file"))),
                "unsupported tool implementation");
    }

    @Test
    void realLinuxBashIsProbedConfinedAndDrainedWithoutHostFallback() throws Exception {
        assertEquals("Linux", System.getProperty("os.name"), "This qualification is Linux-specific");
        Files.createDirectories(root.resolve("task"));
        final var workspace = Files.createDirectories(root.resolve("workspace"));
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        });
        final var bash = new BashTool(emitter, null);
        final var factory = factory(configuration, configuration, List.of(bash));
        final var denied = pin(factory, configuration, configuration, List.of("bash"));
        final var deniedSpec = spec(denied, task(denied.tools()));
        assertEquals(denied, factory.revalidateAuthority(deniedSpec));
        final var probeFailure = assertThrows(IllegalArgumentException.class, () -> factory.preflight(deniedSpec));
        withControl(
                new CopyOnWriteArrayList<>(),
                control -> assertEquals(
                        probeFailure.getMessage(),
                        assertThrows(
                                        IllegalArgumentException.class,
                                        () -> factory.openTask(deniedSpec, control, taskSources()))
                                .getMessage()));
        final var pin = edit(denied, WorkerSessionPin.class, json -> json.replace("never-launch", ""));
        assertEquals(pin, factory.preflight(spec(pin, task(pin.tools()))));
        final var scratch = new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                root.resolve("native-scratch").toString())));
        final var permissions = new PermissionService(configuration, workspace);
        permissions.setGate(request -> ApprovalGate.Result.DENY);
        final var policy = new TaskSandboxPolicy(
                "linux-worker-test",
                configuration.mode(),
                root.resolve("task"),
                workspace,
                scratch.createScope(),
                Set.of("bash"),
                List.of(new SandboxFilesystemConfiguration(
                        List.of(workspace.toString()), List.of(workspace.toString()), List.of(), List.of())),
                List.of(),
                false);
        final var sandbox = new SessionSandbox(pin.sandbox(), permissions, policy);
        try (sandbox) {
            assertFalse(sandbox.resourcesDrained());
            final var result = bash.execute(
                    Map.of(
                            "command",
                            "printf confined > result; "
                                    + "if printf unsafe > '" + root.resolve("task/definition") + "'; then exit 91; fi; "
                                    + "test -z \"$HOME\"; printf done",
                            "timeout_seconds",
                            10),
                    ToolContext.empty(workspace, sandbox));
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("Exit code: 0"), result.output());
            assertEquals("confined", Files.readString(workspace.resolve("result")));
            assertFalse(Files.exists(root.resolve("task/definition")));
            // Wait for the background process to exist before revoking, then observe its exit
            // directly. Sleeping after an immediate revoke could pass without ever forking it.
            // Revocation can kill sleep before its shell. Only a completed delay should write the marker.
            final var command = sandbox.launch(
                    new ProcessBuilder("/bin/bash", "-c", "(echo ready; sleep 30 && printf escaped > late) & wait")
                            .directory(workspace.toFile()));
            final var process = command.process();
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (process.isAlive() && process.getInputStream().available() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(process.getInputStream().available() > 0, "Background child did not start");
            // PIDs reported by the shell are local to the sandbox namespace.
            final var descendants = process.descendants().toList();
            assertFalse(descendants.isEmpty());
            sandbox.revoke();
            assertFalse(process.isAlive());
            assertTrue(sandbox.resourcesDrained());
            for (final var child : descendants) {
                child.onExit().get(5, TimeUnit.SECONDS);
                assertFalse(child.isAlive());
            }
            assertFalse(Files.exists(workspace.resolve("late")), "Revoked background child must not survive");
            assertThrows(
                    SecurityException.class,
                    () -> sandbox.launch(new ProcessBuilder("/bin/true").directory(workspace.toFile())));
        }
        assertTrue(sandbox.resourcesDrained());
        try (final var unavailable = new SessionSandbox(denied.sandbox(), permissions, policy)) {
            assertThrows(
                    IOException.class,
                    () -> unavailable.launch(new ProcessBuilder(
                                    "/bin/bash", "-c", "printf host > '" + root.resolve("host-fallback") + "'")
                            .directory(workspace.toFile())));
        }
        assertFalse(Files.exists(root.resolve("host-fallback")));
    }

    @Test
    void sandboxDrainageRequiresReleaseNotJustSuccessfulCloseAndFailuresStayUnqualified() throws Exception {
        Files.createDirectories(root.resolve("task"));
        final var workspace = Files.createDirectories(root.resolve("workspace"));
        final var factory = factory(configuration, configuration, List.of());
        final var pin = pin(factory, configuration, configuration, List.of());
        final var scratch = new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                root.resolve("resource-scratch").toString())));
        for (final var fail : List.of(false, true)) {
            final var permissions = new PermissionService(configuration, workspace);
            final var policy = new TaskSandboxPolicy(
                    "resource-test",
                    configuration.mode(),
                    root.resolve("task"),
                    workspace,
                    scratch.createScope(),
                    Set.of(),
                    List.of(),
                    List.of(),
                    false);
            final var sandbox = new SessionSandbox(pin.sandbox(), permissions, policy);
            final var closes = new AtomicInteger();
            final var registration = sandbox.own(() -> {
                closes.incrementAndGet();
                if (fail) {
                    throw new IOException("uncertain resource close");
                }
            });
            sandbox.close();
            assertTrue(closes.get() > 0);
            assertFalse(sandbox.resourcesDrained(), "A revocation callback is not completion evidence");
            registration.close();
            assertEquals(!fail, sandbox.resourcesDrained());
            assertThrows(SecurityException.class, () -> sandbox.own(closes::incrementAndGet));
            assertFalse(sandbox.resourcesDrained(), "Rejected ownership has no positive release receipt");
        }
    }

    @Test
    void networkAuthorityIsExactAndConjunctive() {
        final var factory = factory(configuration, configuration, List.of(new WebFetchTool(null, null)));
        final var pin = edit(
                pin(factory, configuration, configuration, List.of("webfetch")),
                WorkerSessionPin.class,
                json -> json.replace("\"allowedDomains\":[]", "\"allowedDomains\":[\"8.8.8.8:80\"]")
                        .replace("\"domains\":[]", "\"domains\":[\"8.8.8.8:80\"]"));
        final var task = edit(
                task(pin.tools()),
                TaskDefinition.class,
                json -> json.replace(
                        "\"credentials\":[]", "\"credentials\":[],\"network\":{\"allowedDomains\":[\"8.8.8.8:80\"]}"));
        assertPreflight(factory, spec(pin, task), pin);
        rejected(factory, spec(pin, task(pin.tools())), "exact tool network ceiling");
        final var wider = edit(
                pin,
                WorkerSessionPin.class,
                json -> json.replace("\"domains\":[\"8.8.8.8:80\"]", "\"domains\":[\"8.8.4.4:80\"]"));
        assertThrows(IllegalArgumentException.class, () -> factory.preflight(spec(wider, task)));
    }

    @Test
    void httpRevocationClosesActualSocketAndWaitsForExchangeRelease() throws Exception {
        Files.createDirectories(root.resolve("task"));
        final var workspace = Files.createDirectories(root.resolve("workspace"));
        final var factory = factory(configuration, configuration, List.of());
        final var pin = edit(
                pin(factory, configuration, configuration, List.of()),
                WorkerSessionPin.class,
                json -> json.replace("\"allowedDomains\":[]", "\"allowedDomains\":[\"8.8.8.8:80\"]"));
        final var scratch = new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                root.resolve("http-scratch").toString())));
        final var permissions = new PermissionService(configuration, workspace);
        final var policy = new TaskSandboxPolicy(
                "http-test",
                configuration.mode(),
                root.resolve("task"),
                workspace,
                scratch.createScope(),
                Set.of(),
                List.of(),
                List.of("8.8.8.8:80"),
                false);
        try (final var sandbox = new SessionSandbox(pin.sandbox(), permissions, policy);
                final var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var requestSeen = new CountDownLatch(1);
            final var eof = executor.submit(() -> {
                try (final var socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    final var input =
                            new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = input.readLine()) != null && !line.isEmpty()) {
                        // Consume only headers, then leave the response deliberately incomplete.
                    }
                    socket.getOutputStream()
                            .write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nx"
                                    .getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    requestSeen.countDown();
                    return input.read();
                }
            });
            // Test-only endpoint translation: real sockets and production HTTP lifecycle, no external network.
            // Production WebFetchTool always constructs the unmodified transport, not this fixture.
            try (final var transport = new SandboxHttpTransport(sandbox, () -> false, 1024) {
                @Override
                protected Socket newSocket() {
                    return new Socket(Proxy.NO_PROXY) {
                        @Override
                        public void connect(final SocketAddress endpoint, final int timeout) throws IOException {
                            assertEquals(
                                    "8.8.8.8",
                                    ((InetSocketAddress) endpoint).getAddress().getHostAddress());
                            super.connect(
                                    new InetSocketAddress(InetAddress.getLoopbackAddress(), listener.getLocalPort()),
                                    timeout);
                        }
                    };
                }
            }) {
                final var result = transport.sendAsync(
                        HttpRequest.newBuilder(URI.create("http://8.8.8.8/"))
                                .timeout(Duration.ofSeconds(5))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertTrue(requestSeen.await(5, TimeUnit.SECONDS));
                sandbox.revoke();
                assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                assertEquals(-1, eof.get(5, TimeUnit.SECONDS));
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!sandbox.resourcesDrained() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(sandbox.resourcesDrained(), "HTTP worker must release its ownership registration");
            }
        }
    }

    private void withControl(final List<String> operations, final Consumer<WorkerControl> test) throws Exception {
        withControl(operations, request -> null, test);
    }

    private void withControl(final List<String> operations, final String run, final Consumer<WorkerControl> test)
            throws Exception {
        withControl(operations, request -> null, request -> {}, run, "attempt-" + run, test);
    }

    private void withControl(
            final List<String> operations,
            final Function<WorkerProtocol.Request, Object> reports,
            final Consumer<WorkerControl> test)
            throws Exception {
        withControl(operations, reports, request -> {}, test);
    }

    private void withControl(
            final List<String> operations,
            final Function<WorkerProtocol.Request, Object> reports,
            final Consumer<WorkerProtocol.Request> beforeReply,
            final Consumer<WorkerControl> test)
            throws Exception {
        withControl(operations, reports, beforeReply, "run", "attempt", test);
    }

    private void withControl(
            final List<String> operations,
            final Function<WorkerProtocol.Request, Object> reports,
            final Consumer<WorkerProtocol.Request> beforeReply,
            final String run,
            final String attempt,
            final Consumer<WorkerControl> test)
            throws Exception {
        final var socket = root.resolve("c.sock");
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
                            break;
                        }
                        operations.add(request.operation().toJsonString());
                        beforeReply.accept(request);
                        final var report = WorkerReportProtocol.OPERATION.equals(request.operation())
                                ? reports.apply(request)
                                : null;
                        if (WorkerReportProtocol.OPERATION.equals(request.operation()) && report == null) {
                            // A lost acknowledgment after receipt is an ambiguous publication, not a denial.
                            break;
                        }
                        if (report instanceof Map<?, ?>) {
                            // Malformed peers must be tested at the wire boundary, not by constructing
                            // an impossible typed production DTO.
                            WorkerProtocol.write(
                                    mapper,
                                    Map.of(
                                            "version",
                                            1,
                                            "allowed",
                                            true,
                                            "code",
                                            "ok",
                                            "revision",
                                            request.revision() + 1,
                                            "leaseUntil",
                                            Instant.now().plusSeconds(10).toString(),
                                            "checkpoints",
                                            Map.of(),
                                            "report",
                                            report),
                                    output);
                            // The malformed reply ends this fixture-owned exchange: decoding it
                            // revokes and closes the worker channel, so do not serve another reply.
                            break;
                        }
                        final var receipt = request.operation() == WorkerProtocol.Operation.SETTLE
                                || request.operation() == WorkerProtocol.Operation.RESOURCES_CLOSED;
                        // Receipt-only acknowledgments must not grant a fresh execution lease.
                        WorkerProtocol.write(
                                mapper,
                                new WorkerProtocol.Reply(
                                        1,
                                        true,
                                        switch (request.operation()) {
                                            case SETTLE -> "settled";
                                            case RESOURCES_CLOSED -> "resources-closed";
                                            default -> "ok";
                                        },
                                        request.revision() + 1,
                                        receipt
                                                ? null
                                                : Instant.now().plusSeconds(10).toString(),
                                        null,
                                        Map.of(),
                                        (WorkerProtocol.ReportResult) report,
                                        null),
                                output);
                    }
                }
                return null;
            });
            try (final var control = new WorkerControl(
                    mapper,
                    new WorkerProtocol.Launch(1, socket.toString(), "credential", "boot", run, attempt, 1, 0),
                    Clock.systemUTC())) {
                control.register();
                test.accept(control);
                if (!control.cancelled()) {
                    // COMPLETE serializes behind any in-flight heartbeat and stops future ones.
                    // Closing directly can otherwise race the fixture's heartbeat reply.
                    // This fixture-only completion makes no termination/effect claims.
                    control.complete(new WorkerProtocol.Completion(null, Map.of(), false, false));
                }
            }
            serving.get(5, TimeUnit.SECONDS);
        } finally {
            Files.deleteIfExists(socket);
        }
    }

    @Test
    void artifactToolAdmissionIsInternalExplicitUniqueAndRequiresReports() {
        final var factory = factory(configuration, configuration, List.of());
        final var pin = pin(factory, configuration, configuration, List.of("artifact_output"));
        rejected(factory, spec(pin, task(pin.tools())), "artifact reports disabled");
        rejected(factory, spec(pin, reportsTask(pin.tools(), false)), "artifact reports disabled");
        assertPreflight(factory, spec(pin, reportsTask(pin.tools(), true)), pin);
        final var duplicate = pin(factory, configuration, configuration, List.of("artifact_output", "artifact_output"));
        rejected(factory, spec(duplicate, reportsTask(duplicate.tools(), true)), "duplicate tool selection");
        for (final var supplied : List.of(
                List.<EmbeddedTool>of(new NamedTool("artifact_output")),
                List.<EmbeddedTool>of(new ArtifactOutputTool()),
                List.<EmbeddedTool>of(new ArtifactOutputTool(), new NamedTool("artifact_output")))) {
            final var unsafe = factory(configuration, configuration, supplied);
            rejected(unsafe, spec(pin, reportsTask(pin.tools(), true)), "externally supplied controller tool");
            final var noOutput = pin(unsafe, configuration, configuration, List.of());
            rejected(unsafe, spec(noOutput, task(List.of())), "externally supplied controller tool");
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "committed",
                "projectionPending",
                "rejected",
                "conflict",
                "unavailable",
                "failed",
                "failedThenCommitted",
                "invalidAcknowledgment",
                "transportFailure",
                "missingReceipt",
                "notSelected",
                "webfetch",
                "executedWebfetch",
                "htmlBytes",
                "htmlChars",
                "title",
                "summary",
                "key",
                "boundary",
                "maxExpiry"
            })
    void artifactOutputRunsThroughRealAgentLoopAndExactControl(final String scenario) throws Exception {
        Files.createDirectories(root.resolve("task"));
        Files.createDirectories(root.resolve("workspace"));
        configuration = edit(
                configuration,
                CodingAgentConfiguration.class,
                json -> json.substring(0, json.length() - 1) + ",\"storageHome\":\"" + root.resolve("controller")
                        + "\"}");
        final var providers = new ProviderManager(configuration, mapper);
        final var dispatch = new AtomicReference<TaskDispatchBudget>();
        final var rounds = new AtomicInteger();
        final var observed = new ArrayList<Message>();
        final var payload = new LinkedHashMap<String, Object>(Map.of(
                "html",
                "<p>Report</p>",
                "title",
                "Report",
                "summary",
                "Done",
                "retryKey",
                "stable-1",
                "expirySeconds",
                60));
        switch (scenario) {
            case "htmlBytes" -> payload.put("html", "<p>" + "\u00e9".repeat(32768));
            case "htmlChars" -> payload.put("html", "<p>" + "x".repeat(65536));
            case "title" -> payload.put("title", "t".repeat(257));
            case "summary" -> payload.put("summary", "s".repeat(2049));
            case "key" -> payload.put("retryKey", "k".repeat(65));
            case "maxExpiry" -> payload.put("expirySeconds", 604800);
            case "boundary" -> {
                payload.put("html", "<p>" + "x".repeat(65533));
                payload.put("title", "t".repeat(256));
                payload.put("summary", "s".repeat(2048));
                payload.put("retryKey", "k".repeat(64));
                payload.remove("expirySeconds");
            }
            default -> {}
        }
        final var taskClient = new ChatClient(configuration, mapper, providers, Clock.systemUTC(), null) {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                final var operation = reserveWire(
                        dispatch.get(),
                        new ChatCompletionRequest(
                                "m", request.messages(), null, false, List.of(), null, 128, null, Map.of()));
                dispatch.get().settle(operation, new Usage(1L, 1L, 2L));
                if (rounds.getAndIncrement() == 0) {
                    if ("committed".equals(scenario)) {
                        final var description = request.tools().stream()
                                .map(tool -> tool.function())
                                .filter(function -> "artifact_output".equals(function.name()))
                                .findFirst()
                                .orElseThrow()
                                .description();
                        assertTrue(description.contains("<details><summary>Label</summary>"));
                        assertTrue(description.contains("https://github.com/OWNER/REPOSITORY/pull/NUMBER"));
                        assertTrue(description.contains("65536 HTML bytes (UTF-8)"));
                    }
                    final var calls = new ArrayList<ToolCall>();
                    calls.add(artifactCall("one", payload));
                    if ("failedThenCommitted".equals(scenario)) {
                        final var other = new LinkedHashMap<>(payload);
                        other.put("retryKey", "different-key");
                        calls.add(artifactCall("two", other));
                    }
                    if ("executedWebfetch".equals(scenario)) {
                        calls.add(new ToolCall(
                                "web",
                                "function",
                                new ToolCall.FunctionCall(
                                        "webfetch",
                                        mapper.toString(Map.of("url", "http://127.0.0.1:1/", "format", "text"))),
                                null));
                    }
                    return Message.assistant("", calls);
                }
                observed.addAll(request.messages().stream()
                        .filter(m -> "tool".equals(m.role()))
                        .toList());
                return Message.assistant("completed", null);
            }
        };
        final var source = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                assertTrue(dispatch.compareAndSet(null, budget));
                return taskClient;
            }
        };
        final var emitter = BestieExecutionTestSupport.forwardTo(
                event -> BestieExecutionTestSupport.dispatch(bestieExecutions, event));
        final var core = new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                deliveryBus,
                null,
                null,
                new ToolExecutionService(configuration, emitter, List.of()),
                configuration,
                null,
                new InMemorySessionStore(Clock.systemUTC()),
                null,
                null,
                providers,
                null,
                null,
                null,
                null,
                mapper,
                emitter,
                Clock.systemUTC(),
                new PrecisionDurationMarkerProvider(),
                new BackoffSleeper(),
                null,
                null,
                null,
                null,
                null,
                null);
        final var factory = new BestieWorkerSessionFactory(
                core,
                source,
                configuration,
                providers,
                new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                        root.resolve("scratch").toString()))),
                Set.of("webfetch", "executedWebfetch").contains(scenario)
                        ? List.of(new WebFetchTool(null, null))
                        : List.of(),
                mapper,
                canonicalKnowledge(configuration),
                syntheticQualification(configuration));
        final var names = "notSelected".equals(scenario)
                ? List.<String>of()
                : Set.of("webfetch", "executedWebfetch").contains(scenario)
                        ? List.of("artifact_output", "webfetch")
                        : List.of("artifact_output");
        final var pin = pin(factory, configuration, configuration, names);
        final var submissions = new ArrayList<WorkerReportProtocol.Submission>();
        final var operations = new CopyOnWriteArrayList<String>();
        withControl(
                operations,
                request -> {
                    assertEquals("run", request.runId());
                    assertEquals("attempt", request.attempt());
                    assertEquals("credential", request.credential());
                    assertEquals(1, request.generation());
                    submissions.add(request.report());
                    if ("transportFailure".equals(scenario)) {
                        return null;
                    }
                    if ("invalidAcknowledgment".equals(scenario)) {
                        return Map.of(
                                "status",
                                "PRIVATE_INVALID_STATUS",
                                "failureCode",
                                "private-controller-path-or-secret",
                                "projectionReady",
                                false);
                    }
                    final var status =
                            switch (scenario) {
                                case "rejected" -> WorkerReportProtocol.Status.REJECTED;
                                case "conflict" -> WorkerReportProtocol.Status.CONFLICT;
                                case "unavailable" -> WorkerReportProtocol.Status.UNAVAILABLE;
                                case "failed" -> WorkerReportProtocol.Status.FAILED;
                                case "failedThenCommitted" ->
                                    submissions.size() == 1
                                            ? WorkerReportProtocol.Status.FAILED
                                            : WorkerReportProtocol.Status.COMMITTED;
                                default -> WorkerReportProtocol.Status.COMMITTED;
                            };
                    final var receipt = status == WorkerReportProtocol.Status.COMMITTED
                                    && !"missingReceipt".equals(scenario)
                            ? new ReportService.Reference(
                                    "controller-report", null, "Report", "Done", 1, 2, 13, "published", List.of())
                            : null;
                    return new WorkerProtocol.ReportResult(
                            status,
                            "private-controller-path-or-secret",
                            receipt,
                            !"projectionPending".equals(scenario));
                },
                control -> {
                    final var scope = factory.openTask(spec(pin, reportsTask(names, true)), control, taskSources());
                    try {
                        assertNotEquals(
                                PermissionMode.FULL_YOLO,
                                scope.runtime().permissions().permissionMode());
                        if ("executedWebfetch".equals(scenario)) {
                            scope.runtime().permissions().grantSession("webfetch");
                        }
                        scope.runtime()
                                .loop()
                                .run(
                                        "produce inline report",
                                        "reviewer",
                                        scope.sessionId(),
                                        null,
                                        control::cancelled,
                                        null,
                                        null,
                                        "invocation");
                        final var successful = Set.of(
                                        "committed",
                                        "projectionPending",
                                        "boundary",
                                        "maxExpiry",
                                        "webfetch",
                                        "executedWebfetch")
                                .contains(scenario);
                        if (!Set.of("invalidAcknowledgment", "transportFailure").contains(scenario)) {
                            assertFalse(
                                    observed.isEmpty(), "The actual provider continuation must see the tool result");
                            assertEquals(
                                    successful,
                                    observed.getFirst().content().toString().contains("Artifact submitted"),
                                    observed::toString);
                            assertEquals(
                                    !successful,
                                    observed.getFirst().others() != null
                                            && Boolean.TRUE.equals(
                                                    observed.getFirst().others().get("is_error")));
                            if ("failedThenCommitted".equals(scenario)) {
                                assertEquals(2, observed.size());
                                assertTrue(observed.get(1).content().toString().contains("Artifact submitted"));
                            }
                            if ("executedWebfetch".equals(scenario)) {
                                assertEquals(2, observed.size());
                                assertTrue(Boolean.TRUE.equals(
                                        observed.get(1).others().get("is_error")));
                            }
                            assertFalse(observed.toString().contains("private-controller-path-or-secret"));
                        }
                        final var blocked = Set.of("notSelected", "htmlBytes", "htmlChars", "title", "summary", "key")
                                .contains(scenario);
                        assertEquals(blocked ? 0 : "failedThenCommitted".equals(scenario) ? 2 : 1, submissions.size());
                        if (!submissions.isEmpty()) {
                            final var submitted = submissions.getFirst();
                            assertEquals(payload.get("retryKey"), submitted.id());
                            assertEquals(payload.get("html"), submitted.html());
                            assertEquals(payload.get("title"), submitted.title());
                            assertEquals(payload.get("summary"), submitted.summary());
                            assertEquals(
                                    payload.containsKey("expirySeconds")
                                            ? ((Number) payload.get("expirySeconds")).longValue() * 1000L
                                            : null,
                                    submitted.retentionMillis());
                        }
                        assertEquals(
                                Set.of("failedThenCommitted", "executedWebfetch")
                                                .contains(scenario)
                                        ? 2
                                        : 1,
                                operations.stream().filter("tool"::equals).count(),
                                "Denied attempts still consume the tool budget");
                        if ("invalidAcknowledgment".equals(scenario)) {
                            assertTrue(control.cancelled(), "A malformed wire acknowledgment must revoke control");
                        }
                    } finally {
                        scope.close();
                    }
                    assertTrue(scope.terminationQualified());
                    assertEquals(
                            !Set.of(
                                            "failed",
                                            "failedThenCommitted",
                                            "invalidAcknowledgment",
                                            "transportFailure",
                                            "missingReceipt",
                                            "executedWebfetch")
                                    .contains(scenario),
                            scope.effectsResolved(),
                            "A different success must not discharge ambiguous output debt");
                    assertThrows(SecurityException.class, scope.runtime().sandbox()::checkActive);
                });
    }

    private ToolCall artifactCall(final String id, final Map<String, Object> payload) {
        return new ToolCall(
                id, "function", new ToolCall.FunctionCall("artifact_output", mapper.toString(payload)), null);
    }

    private TaskDefinition reportsTask(final List<String> tools, final boolean enabled) {
        return edit(
                task(tools),
                TaskDefinition.class,
                json -> json.substring(0, json.length() - 1) + ",\"reports\":{\"enabled\":" + enabled
                        + ",\"required\":true}}");
    }

    @Test
    void canonicalAdmissionRejectsMissingSubstitutedAndCrossWorkspacePins() {
        final var factory = factory(configuration, configuration, List.of());
        final var pin = pin(factory, configuration, configuration, List.of());
        final var spec = spec(pin, task(List.of()));
        rejected(factory(configuration, configuration, List.of(), null), spec, "canonical knowledge unavailable");
        rejected(
                factory,
                edit(
                        spec,
                        RunSpec.class,
                        json -> json.replace(
                                "\"bestie.worker-knowledge.v1\":\"worker-knowledge\"",
                                "\"bestie.worker-knowledge.v1\":\"substituted\"")),
                "canonical knowledge pin");
        rejected(
                factory,
                spec(
                        edit(
                                pin,
                                WorkerSessionPin.class,
                                json -> json.replace(
                                        root.resolve("workspace").toString(),
                                        root.resolve("other-workspace").toString())),
                        task(List.of())),
                "canonical knowledge workspace");
    }

    @Test
    void canonicalDestinationIncludesActualProviderConfigurationAndModel() {
        final var destination = BestieWorkerSessionFactory.knowledgeDestination("p", "digest", "m");
        assertEquals(destination, BestieWorkerSessionFactory.knowledgeDestination("p", "digest", "m"));
        assertNotEquals(destination, BestieWorkerSessionFactory.knowledgeDestination("p", "changed", "m"));
        assertNotEquals(destination, BestieWorkerSessionFactory.knowledgeDestination("other", "digest", "m"));
        assertNotEquals(destination, BestieWorkerSessionFactory.knowledgeDestination("p", "digest", "other"));
    }

    @Test
    void canonicalAdmissionRejectsKnowledgeAuthorizedForAnotherDestination() {
        final var factory = factory(configuration, configuration, List.of());
        final var pin = pin(factory, configuration, configuration, List.of());
        final var other = new KnowledgePolicy.Destination("bestie-provider-v1", "other");
        final var otherPolicy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "other-runtime",
                "1",
                List.of(other),
                true,
                true,
                Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
        final var otherPin =
                knowledgeService.pin("other-pin", "other-pin", "project", "", other, Set.of(), 24000, Instant.now());
        final var access = knowledgeAdapters
                .get(configuration)
                .bind(otherPin, root.resolve("workspace"), "admission", "0", otherPolicy, null);
        final var spec = edit(
                spec(pin, task(List.of())),
                RunSpec.class,
                json -> json.replace(
                        "\"bestie.worker-knowledge.v1\":\"worker-knowledge\"",
                        "\"bestie.worker-knowledge.v1\":\"other-pin\""));
        rejected(factory(configuration, configuration, List.of(), access), spec, "canonical knowledge destination");
    }

    @Test
    void validImmutablePinsAndDirectBuiltinsDoNotRequireStartupRetryFlags() {
        final var tools = List.<EmbeddedTool>of(
                new ReadFileTool(configuration), new GlobTool(configuration), new GrepTool(configuration));
        final var factory = factory(configuration, configuration, tools);
        final var pin = pin(
                factory,
                configuration,
                configuration,
                tools.stream().map(EmbeddedTool::name).toList());
        assertThrows(UnsupportedOperationException.class, () -> pin.tools().clear());
        assertThrows(UnsupportedOperationException.class, () -> pin.domains().add("example.invalid"));
        assertThrows(UnsupportedOperationException.class, () -> pin.filesystem().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> configuration.provider().providers().clear());
        final var spec = spec(pin, task(pin.tools()));
        assertThrows(UnsupportedOperationException.class, () -> spec.pins().clear());
        assertPreflight(factory, spec, pin);
        assertPreflight(factory, spec, pin); // preflight does not consume the one-shot worker.
    }

    @Test
    void openingRevalidatesKnowledgeRevokedAfterSuccessfulPreflight() throws Exception {
        final var factory = factory(configuration, configuration, List.of());
        final var pin = pin(factory, configuration, configuration, List.of());
        final var spec = spec(pin, task(pin.tools()));
        assertPreflight(factory, spec, pin);

        final var memory = knowledgePin.documents().stream()
                .filter(document -> document.kind() == BestieKnowledgeService.Kind.MEMORY)
                .findFirst()
                .orElseThrow();
        knowledgeService.forget("forget-before-opening", knowledgeRecords.revision(), memory.id());

        withControl(new CopyOnWriteArrayList<>(), control -> {
            final var failure = assertThrows(
                    BestieJournal.JournalException.class, () -> factory.openTask(spec, control, taskSources()));
            assertEquals("revoked", failure.code());
            assertEquals("Content has been purged", failure.getMessage());
        });
    }

    @Test
    void admitsDirectChildControlsOnlyWhenExplicitlyPinned() {
        final var tools = List.<EmbeddedTool>of(
                new SpawnSubagentTool(null, null, null, null, configuration),
                new CheckSubagentsTool(null, mapper),
                new ListSubagentOptionsTool(null, null, configuration, mapper));
        final var factory = factory(configuration, configuration, tools);
        final var empty = pin(factory, configuration, configuration, List.of());
        assertPreflight(factory, spec(empty, task(List.of())), empty);
        assertTrue(empty.tools().isEmpty(), "Discovery must not add default child tools");
        for (final var tool : tools) {
            final var names = List.of(tool.name());
            final var selected = pin(factory, configuration, configuration, names);
            assertPreflight(factory, spec(selected, task(names)), selected);
            rejected(factory, spec(empty, task(names)), "exact tool/integration/credential ceiling");
            rejected(factory, spec(selected, task(List.of())), "exact tool/integration/credential ceiling");
            final var missing = factory(configuration, configuration, List.of());
            rejected(missing, spec(selected, task(names)), "unsupported tool implementation");
        }
    }

    @Test
    void childControlAdmissionStillRequiresExactWireQualifier() {
        final var tools = List.<EmbeddedTool>of(new CheckSubagentsTool(null, mapper));
        final var qualified = factory(configuration, configuration, tools);
        final var pin = pin(qualified, configuration, configuration, List.of("check_subagents"));
        final var denied = new BestieWorkerSessionFactory(
                new SessionRuntimeFactory() {},
                new ChatClient() {},
                configuration,
                new ProviderManager(configuration, mapper),
                new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                        root.resolve("scratch").toString()))),
                tools,
                mapper,
                canonicalKnowledge(configuration),
                null);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> denied.preflight(spec(pin, task(pin.tools()))))
                .getMessage()
                .contains("exact worker route qualification unavailable"));
        final var estimated = mapper.fromString(TaskDefinition.class, """
                {"agent":"reviewer","project":"project","mode":"BUILD","modelRef":"$p/m","fallbackModelRefs":[],
                 "restrictions":{"tools":["check_subagents"],"integrations":[],"credentials":[]},
                 "limits":{"estimatedTokenBudget":true,"maxModelRoundsPerInvocation":2,"maxToolCalls":20}}
                """).withDefaultLimits();
        assertTrue(estimated.usesEstimatedTokens());
        assertPreflight(denied, spec(pin, estimated), pin);
    }

    @Test
    void rejectsChildControlExtensionsAndUnadmittedNames() {
        for (final var tool : List.<EmbeddedTool>of(
                new SpawnSubagentTool(null, null, null, null, configuration) {},
                new CheckSubagentsTool(null, mapper) {},
                new ListSubagentOptionsTool(null, null, configuration, mapper) {},
                new NamedTool("spawn_subagent"),
                new NamedTool("check_subagents"),
                new NamedTool("list_subagent_options"),
                new NamedTool("cancel_subagent"))) {
            final var factory = factory(configuration, configuration, List.of(tool));
            final var pin = pin(factory, configuration, configuration, List.of(tool.name()));
            rejected(factory, spec(pin, task(pin.tools())), "unsupported tool implementation");
        }
    }

    @Test
    void acceptsExistingGeneratedBuiltinProxiesThroughPublicContainerLookup() {
        final var tools = new ArrayList<EmbeddedTool>();
        for (final var type : BUILTINS) {
            final var handle = container.lookup(type);
            handles.add(handle);
            final var tool = (EmbeddedTool) handle.instance();
            assertSame(type, tool.getClass().getSuperclass());
            assertSame(type.getClassLoader(), tool.getClass().getClassLoader());
            assertEquals(type.getName() + "$FusionSubclass", tool.getClass().getName());
            tools.add(tool);
        }
        final var factory = factory(configuration, configuration, tools);
        final var pin = pin(factory, configuration, configuration, List.of("read", "glob", "grep"));
        assertPreflight(factory, spec(pin, task(pin.tools())), pin);
    }

    @Test
    void rejectsConfigurationAndProviderDriftAndNeverFallsBackToDefaultProvider() {
        final var changed = mapper.fromString(CodingAgentConfiguration.class, CONFIGURATION.replace("32000", "64000"));
        final var factory = factory(changed, changed, List.of());
        final var old = pin(factory, configuration, configuration, List.of());
        rejected(factory, spec(old, task(List.of())), "worker configuration changed");

        final var providerDrift = factory(configuration, changed, List.of());
        rejected(providerDrift, spec(old, task(List.of())), "provider pin changed");
        rejected(
                providerDrift,
                spec(
                        edit(
                                old,
                                WorkerSessionPin.class,
                                json -> json.replace("\"providerId\":\"p\"", "\"providerId\":\"missing\"")),
                        task(List.of())),
                "exact provider unavailable");
        rejected(
                providerDrift,
                spec(
                        edit(old, WorkerSessionPin.class, json -> json.replace("example.invalid", "other.invalid")),
                        task(List.of())),
                "provider pin changed");
    }

    @Test
    void rejectsArbitrarySubclassesNameSpoofsAndDuplicateTools() {
        for (final var tools : List.of(
                List.<EmbeddedTool>of(new ReadFileTool(configuration) {}),
                List.<EmbeddedTool>of(new ReadFileTool$FusionSubclass()),
                List.<EmbeddedTool>of(new NamedTool("read")),
                List.<EmbeddedTool>of(new ReadFileTool(configuration), new ReadFileTool(configuration)))) {
            final var factory = factory(configuration, configuration, tools);
            final var pin = pin(factory, configuration, configuration, List.of("read"));
            rejected(factory, spec(pin, task(pin.tools())), "unsupported tool implementation");
        }
    }

    @Test
    void rejectsExactGeneratedProxyNameFromAnotherClassLoader() throws Exception {
        final var handle = container.lookup(ReadFileTool.class);
        handles.add(handle);
        final var genuine = handle.instance();
        final var type = genuine.getClass();
        final byte[] bytes;
        try (final var stream = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            assertNotNull(stream);
            bytes = stream.readAllBytes();
        }
        final var loader = new ClassLoader(type.getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (!name.equals(type.getName())) {
                    return super.loadClass(name, resolve);
                }
                final var defined = defineClass(name, bytes, 0, bytes.length);
                if (resolve) {
                    resolveClass(defined);
                }
                return defined;
            }
        };
        final var spoofType = loader.loadClass(type.getName());
        // Reuse the generated proxy's context, not a fabricated generated binding or production entry point.
        final var contextField = type.getDeclaredField("fusionContext");
        assertTrue(contextField.trySetAccessible());
        final var constructor = spoofType.getDeclaredConstructors()[0];
        assertTrue(constructor.trySetAccessible());
        final var spoof = (EmbeddedTool) constructor.newInstance(contextField.get(genuine));
        assertEquals(type.getName(), spoof.getClass().getName());
        assertSame(ReadFileTool.class, spoof.getClass().getSuperclass());
        assertNotSame(ReadFileTool.class.getClassLoader(), spoof.getClass().getClassLoader());
        final var factory = factory(configuration, configuration, List.of(spoof));
        final var pin = pin(factory, configuration, configuration, List.of("read"));
        rejected(factory, spec(pin, task(pin.tools())), "unsupported tool implementation");
    }

    @Test
    void rejectsUnsupportedInteractiveAndEgressToolsEvenWithReadonlyClaims() {
        for (final var name : List.of(
                "bash", "write_file", "spawn_subagent", "ask_user", "sandbox_access", "webfetch", "websearch")) {
            final var factory = factory(configuration, configuration, List.of(new NamedTool(name)));
            final var pin = pin(factory, configuration, configuration, List.of(name));
            rejected(factory, spec(pin, task(pin.tools())), "unsupported tool implementation");
        }
    }

    @Test
    void rejectsFallbackAndUnpinnedTaskRoutes() {
        final var factory = factory(configuration, configuration, List.of());
        final var pin = pin(factory, configuration, configuration, List.of());
        final var task = task(List.of());
        rejected(
                factory,
                spec(
                        pin,
                        edit(
                                task,
                                TaskDefinition.class,
                                json -> json.replace(
                                        "\"fallbackModelRefs\":[]", "\"fallbackModelRefs\":[\"$p/other\"]"))),
                "fallback routes");
        rejected(
                factory,
                spec(pin, edit(task, TaskDefinition.class, json -> json.replace("$p/m", "$p/other"))),
                "task model pin");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tinyWindowCompactionUsesTheWorkerBudgetAndTurnCancellation(final boolean cancelSecondTurn) throws Exception {
        Files.createDirectories(root.resolve("task"));
        Files.createDirectories(root.resolve("workspace"));
        configuration = mapper.fromString(
                CodingAgentConfiguration.class,
                CONFIGURATION
                        .replace(
                                "{\"enabled\":false,\"mode\":\"NO_LLM\",\"retriesMaxAttempts\":1}",
                                "{\"enabled\":true,\"mode\":\"LLM\",\"retriesMaxAttempts\":1,"
                                        + "\"thresholdPercent\":35,\"tail\":{\"budgetTokens\":128},"
                                        + "\"summarizer\":{\"chunkChars\":2400,\"minChunkChars\":1200,"
                                        + "\"digestChars\":400}}")
                        .replace("\"contextWindow\":32000", "\"contextWindow\":8192")
                        .replace("\"outputTokens\":1024", "\"outputTokens\":256"));
        final var providers = new ProviderManager(configuration, mapper);
        final var dispatch = new AtomicReference<TaskDispatchBudget>();
        final var stop = new AtomicBoolean();
        final var cancelSummary = new AtomicBoolean();
        final var summaries = new AtomicInteger();
        final var mainCalls = new AtomicInteger();
        final var usage = new Usage(1L, 1L, 2L);
        final var taskClient = new ChatClient(configuration, mapper, providers, Clock.systemUTC(), null) {
            @Override
            public ChatResult chat(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final BooleanSupplier cancelled) {
                assertFalse(cancelled.getAsBoolean());
                assertEquals("m", request.model());
                assertEquals(new ChatSettings("p", "m", null, null), request.settings());
                account(request);
                final var digest = "fixture digest " + summaries.incrementAndGet();
                if (cancelSummary.get()) {
                    stop.set(true);
                    assertTrue(cancelled.getAsBoolean(), "The summarizer must observe turn cancellation");
                }
                return new ChatResult(Message.assistant(digest, null), new io.yupiik.ia.agent.core.llm.Usage(1, 1, 2));
            }

            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                assertFalse(cancelled.getAsBoolean(), "A cancelled turn must not dispatch its main request");
                final var digest = "fixture digest " + summaries.get();
                assertTrue(request.messages().stream()
                        .anyMatch(message -> message.content() instanceof String content && content.contains(digest)));
                account(request);
                mainCalls.incrementAndGet();
                return Message.assistant("completed", null);
            }

            private void account(final ChatCompletionRequest request) {
                // Emulate the pinned completions wire adapter; no provider transport is used.
                final var operation = reserveWire(
                        dispatch.get(),
                        new ChatCompletionRequest(
                                "m", request.messages(), null, false, List.of(), null, 128, null, Map.of()));
                dispatch.get().settle(operation, usage);
            }
        };
        final var source = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                assertTrue(dispatch.compareAndSet(null, budget));
                return taskClient;
            }
        };
        final var events = new ArrayList<>();
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                events.add(event);
            }
        });
        final var clock = Clock.systemUTC();
        final var core = new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                deliveryBus,
                null,
                null,
                new ToolExecutionService(configuration, emitter, List.of()),
                configuration,
                null,
                new InMemorySessionStore(clock),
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
        final var operations = new CopyOnWriteArrayList<String>();
        withControl(operations, control -> {
            for (var turn = 0; turn < 2; turn++) {
                final var factory = new BestieWorkerSessionFactory(
                        core,
                        source,
                        configuration,
                        providers,
                        new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                                root.resolve("scratch").toString()))),
                        List.of(),
                        mapper,
                        canonicalKnowledge(configuration),
                        syntheticQualification(configuration));
                final var pinned = pin(factory, configuration, configuration, List.of());
                dispatch.set(null);
                try (final var scope = factory.openTask(spec(pinned, task(List.of())), control, taskSources())) {
                    final var runtime = scope.runtime();
                    cancelSummary.set(cancelSecondTurn && turn == 1);
                    final var history = new ArrayList<Message>();
                    for (var round = 0; round < 8; round++) {
                        history.add(Message.user("Earlier question " + turn + "/" + round));
                        history.add(Message.assistant("prior work and observations ".repeat(90), null));
                    }
                    final var before = summaries.get();
                    final var answer = runtime.loop()
                            .run(
                                    "Inspect the fixture",
                                    "reviewer",
                                    scope.sessionId(),
                                    history,
                                    () -> stop.get() || control.cancelled(),
                                    null,
                                    null,
                                    "invocation");
                    assertTrue(summaries.get() > before, events::toString);
                    if (cancelSummary.get()) {
                        assertTrue(stop.get());
                        assertEquals(before + 1, summaries.get(), "Do not dispatch another summary after cancellation");
                        assertEquals(1, mainCalls.get());
                    } else {
                        assertEquals("completed", answer, events::toString);
                        assertEquals(turn + 1, mainCalls.get());
                    }
                }
            }
            final var metered = operations.stream()
                    .filter(op -> "request".equals(op) || "settle".equals(op))
                    .toList();
            final var expected = new ArrayList<String>();
            for (var attempt = 0; attempt < summaries.get() + mainCalls.get(); attempt++) {
                expected.add("request");
                expected.add("settle");
            }
            assertEquals(expected, metered);
        });
    }

    @Test
    void rejectsParallelToolLifecycle() {
        final var config = mapper.fromString(
                CodingAgentConfiguration.class,
                CONFIGURATION.replace("\"parallelReadonly\":false", "\"parallelReadonly\":true"));
        final var factory = factory(config, config, List.of());
        rejected(factory, spec(pin(factory, config, config, List.of()), task(List.of())), "parallel tool lifecycle");
    }

    @Test
    void rejectsToolEgressCommandEnvironmentAndIntegrationOrCredentialAuthority() {
        final var factory = factory(configuration, configuration, List.of());
        final var pin = pin(factory, configuration, configuration, List.of());
        final var widened = edit(
                pin,
                WorkerSessionPin.class,
                json -> json.replace("\"domains\":[]", "\"domains\":[\"example.invalid:443\"]"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> factory.preflight(spec(widened, task(List.of()))))
                .getMessage()
                .contains("exceeds immediate ceiling"));
        for (final var change : List.of(
                "\"enabled\":true|\"enabled\":false",
                "\"trustedIntegrations\":[]|\"trustedIntegrations\":[\"mcp:any\"]")) {
            final var parts = change.split("\\|", -1);
            rejected(
                    factory,
                    spec(edit(pin, WorkerSessionPin.class, json -> json.replace(parts[0], parts[1])), task(List.of())),
                    "mandatory sandbox and empty command environment");
        }
        // Credential-bearing pins are rejected before a worker factory can inspect them.
        assertEquals(
                "unsupported-capability: worker pins cannot retain command credentials",
                assertThrows(
                                IllegalArgumentException.class,
                                () -> edit(
                                        pin,
                                        WorkerSessionPin.class,
                                        json -> json.replace("\"inherit\":[]", "\"inherit\":[\"HOME\"]")))
                        .getMessage());
        assertEquals(
                "unsupported-capability: worker pins cannot retain command credentials",
                assertThrows(
                                IllegalArgumentException.class,
                                () -> edit(
                                        pin,
                                        WorkerSessionPin.class,
                                        json -> json.replace("\"set\":{}", "\"set\":{\"TOKEN\":\"secret\"}")))
                        .getMessage());
        for (final var field : List.of("integrations", "credentials")) {
            rejected(
                    factory,
                    spec(
                            pin,
                            edit(
                                    task(List.of()),
                                    TaskDefinition.class,
                                    json -> json.replace("\"" + field + "\":[]", "\"" + field + "\":[\"extra\"]"))),
                    "exact tool/integration/credential ceiling");
        }
    }

    @ParameterizedTest
    @CsvSource({"-1,8", "0,8", "2,2", "50,8"})
    void typedIterationTuningCannotRemoveOrRaiseWorkerCeiling(final int tunedRounds, final int expected) {
        assertEquals(expected, BestieWorkerSessionFactory.modelRoundCap(8, tunedRounds));
    }

    @Test
    void acceptsPinnedTypedProviderTuningOnTheSameLiteralRoute() {
        final var config =
                mapper.fromString(CodingAgentConfiguration.class, CONFIGURATION.replace("\"outputTokens\":1024", """
                        "outputTokens":1024,"tuning":{
                          "reasoningEffort":"high","repairToolCallArguments":"DISABLED",
                          "inBandToolCalls":"DISABLED","reasoningFormat":"QWEN",
                          "forceNonEmptyContent":true,"outputTokens":4096,"systemPromptMaxChars":8192,
                          "plateauRounds":-1,"maxIterations":-1,"plateauFeedback":"NONE",
                          "explorationNudgeRounds":5,"turnContinuesOnTextEnd":true,
                          "repeatSuccessThreshold":2,"compressionBoundaryOnly":"ENABLED"}
                        """));
        final var factory = factory(config, config, List.of());
        final var pin = pin(factory, config, config, List.of());
        assertEquals(pin, factory.preflight(spec(pin, task(List.of()))));
        assertEquals("p", pin.providerId());
        assertEquals("m", pin.model());
        assertEquals(1024, pin.outputUpperBound());
        final var changed = edit(config, CodingAgentConfiguration.class, json -> json.replace("high", "low"));
        rejected(factory(config, changed, List.of()), spec(pin, task(List.of())), "provider pin changed");
    }

    @Test
    void acceptsTypedTuningPresetsOnPinnedProviders() {
        final var config =
                mapper.fromString(CodingAgentConfiguration.class, CONFIGURATION.replace("\"outputTokens\":1024", """
                        "outputTokens":1024,"tuning":{"defaultVariant":"custom",
                        "variants":[{"name":"custom","temperature":0.4,"reasoningEffort":"medium"}]}
                        """));
        final var factory = factory(config, config, List.of());
        final var pin = pin(factory, config, config, List.of());
        assertEquals(pin, factory.preflight(spec(pin, task(List.of()))));
    }

    @Test
    void rejectsRawTuningPayloadsAndModelOverridesEvenWhenPinned() {
        for (final var feature : List.of(
                "\"tuning\":{\"providerSpecificOptions\":\"{}\"}",
                "\"tuning\":{\"providerSpecificOptions\":\"{\\\"model\\\":\\\"other\\\"}\"}",
                "\"tuning\":{\"variants\":[{\"name\":\"custom\",\"extra\":\"{}\"}]}",
                "\"models\":[{\"model\":\"m\",\"behavior\":{\"reasoningEffort\":\"high\"}}]")) {
            final var config = mapper.fromString(
                    CodingAgentConfiguration.class,
                    CONFIGURATION.replace("\"outputTokens\":1024", "\"outputTokens\":1024," + feature));
            final var factory = factory(config, config, List.of());
            rejected(factory, spec(pin(factory, config, config, List.of()), task(List.of())), "provider options/quota");
        }
    }

    @Test
    void rejectsNonLiteralHttpsDestinationsAndProviderSideFeatures() {
        for (final var endpoint : List.of(
                "http://example.invalid/v1/chat/completions",
                "https://user@example.invalid/v1/chat/completions",
                "https://example.invalid/v1/chat/completions?route=m",
                "https://example.invalid/v1/chat/completions#fragment",
                "https://example.invalid/v1/responses")) {
            final var config = mapper.fromString(
                    CodingAgentConfiguration.class,
                    CONFIGURATION.replace("https://example.invalid/v1/chat/completions", endpoint));
            final var factory = factory(config, config, List.of());
            rejected(
                    factory,
                    spec(pin(factory, config, config, List.of()), task(List.of())),
                    endpoint.contains("@") || endpoint.contains("?") || endpoint.contains("#")
                            ? "single-attempt transport requires an exact HTTP(S) endpoint"
                            : "literal provider destination");
        }
        for (final var feature :
                List.of("\"providerSpecificOptions\":\"{}\"", "\"capabilities\":{\"codex\":{\"enableUsage\":true}}")) {
            final var config = mapper.fromString(
                    CodingAgentConfiguration.class,
                    CONFIGURATION.replace("\"outputTokens\":1024", "\"outputTokens\":1024," + feature));
            final var factory = factory(config, config, List.of());
            rejected(factory, spec(pin(factory, config, config, List.of()), task(List.of())), "provider options/quota");
        }
    }

    private BestieWorkerSessionFactory factory(
            final CodingAgentConfiguration config,
            final CodingAgentConfiguration providerConfig,
            final List<EmbeddedTool> tools) {
        return factory(config, providerConfig, tools, canonicalKnowledge(config));
    }

    private BestieWorkerSessionFactory factory(
            final CodingAgentConfiguration config,
            final CodingAgentConfiguration providerConfig,
            final List<EmbeddedTool> tools,
            final BestieKnowledgeAdapter.Snapshot access) {
        return new BestieWorkerSessionFactory(
                new SessionRuntimeFactory() {},
                new ChatClient() {
                    @Override
                    public ChatClient forTask(final TaskDispatchBudget budget) {
                        throw new AssertionError("Preflight must not create a task client");
                    }
                },
                config,
                new ProviderManager(providerConfig, mapper),
                new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                        root.resolve("scratch").toString()))),
                tools,
                mapper,
                access,
                syntheticQualification(providerConfig));
    }

    private String reserveWire(final TaskDispatchBudget budget, final ChatCompletionRequest request) {
        return budget.reserveWire(
                request,
                configuration.provider().providers().getFirst(),
                ApiFlavor.COMPLETIONS,
                syntheticBody(request));
    }

    // This in-process endpoint encodes plain text only; it is not a provider protocol qualification.
    private byte[] syntheticBody(final ChatCompletionRequest request) {
        return mapper.toBytes(Map.of(
                "model",
                request.model(),
                "max_tokens",
                request.maxTokens(),
                "stream",
                false,
                "messages",
                request.messages().stream()
                        .map(message -> Map.of(
                                "role", message.role(), "content", message.content() == null ? "" : message.content()))
                        .toList()));
    }

    private WorkerRouteQualification syntheticQualification(final CodingAgentConfiguration config) {
        return (provider, request, flavor, body) -> {
            assertEquals(config.provider().providers().getFirst(), provider);
            assertEquals("https://example.invalid/v1/chat/completions", provider.baseUrl());
            assertEquals("m", request.model());
            assertEquals(ApiFlavor.COMPLETIONS, flavor);
            assertArrayEquals(syntheticBody(request), body);
            return new WorkerRouteQualification.Bounds(
                    "synthetic-fixture",
                    provider.contextWindow(),
                    request.maxTokens(),
                    WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
        };
    }

    private final BestieExecutions bestieExecutions = new BestieExecutions();

    private BestieTaskSessions taskSources() {
        final var clock = Clock.systemUTC();
        final var storage = mapper.fromString(
                CodingAgentConfiguration.class, "{\"storageHome\":" + mapper.toString(root.toString()) + "}");
        return new BestieTaskSessions(
                knowledgeRecords,
                knowledgeService,
                new LearningSources(knowledgeRecords, mapper),
                new FileSessionStore(storage, mapper, clock),
                new ServiceAdmissionGate(root, new BestieJournal(root.resolve("knowledge")), mapper),
                mapper,
                clock,
                (run, route) -> new LearningSources.Setup("tasks", "1", knowledgePolicy, true, false),
                new SecretRedactor(
                        new SecretRegistry(storage, List.of(), new SecretVault(), List.of()), new SecretSessionModes()),
                bestieExecutions);
    }

    private BestieKnowledgeAdapter.Snapshot canonicalKnowledge(final CodingAgentConfiguration config) {
        if (knowledgeService == null) {
            knowledgeRecords = new KnowledgeRecords(new BestieJournal(root.resolve("knowledge")), mapper);
            knowledgeService = new BestieKnowledgeService(knowledgeRecords);
            final var providerDigest = BestieConfigurationFingerprint.digest(
                    mapper, config.provider().providers().getFirst());
            final var destination = BestieWorkerSessionFactory.knowledgeDestination("p", providerDigest, "m");
            knowledgePolicy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "test-runtime",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            for (final var kind : List.of(BestieKnowledgeService.Kind.MEMORY, BestieKnowledgeService.Kind.SKILL)) {
                knowledgeService.importMarkdown(
                        KnowledgeRecords.transaction(),
                        knowledgeRecords.revision(),
                        new BestieKnowledgeService.TrustedImport(
                                "human",
                                "selected-markdown",
                                kind,
                                "project",
                                kind == BestieKnowledgeService.Kind.MEMORY
                                        ? "Worker canonical preference."
                                        : "# Workspace review\nRead neighboring tests.",
                                "Read neighboring tests."),
                        knowledgePolicy,
                        destination,
                        Instant.now());
            }
            knowledgePin = knowledgeService.pin(
                    "worker-knowledge", "worker-knowledge", "project", "", destination, Set.of(), 24000, Instant.now());
        }
        final var adapter = knowledgeAdapters.computeIfAbsent(
                config,
                selected -> testAdapter(
                        knowledgeService,
                        knowledgeRecords,
                        Clock.systemUTC(),
                        () -> BestieKnowledgeService.Mode.REVIEW));
        return adapter.bind(knowledgePin, root.resolve("workspace"), "admission", "0", knowledgePolicy, null);
    }

    private WorkerSessionPin pin(
            final BestieWorkerSessionFactory factory,
            final CodingAgentConfiguration config,
            final CodingAgentConfiguration providerConfig,
            final List<String> tools) {
        final ProviderConfiguration provider =
                providerConfig.provider().providers().getFirst();
        final var sandbox = mapper.fromString(SandboxConfiguration.class, """
            {"enabled":true,"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
             "filesystem":{"allowRead":["/"],"allowWrite":["/"],"denyRead":[],"denyWrite":[]},
             "network":{"allowedDomains":[]},"helper":{"executable":"never-launch"},
             "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
            """);
        return new WorkerSessionPin(
                "p",
                "m",
                provider.baseUrl(),
                factory.digest(provider),
                factory.digest(config),
                "pinned system",
                "pinned agent",
                root.resolve("task").toString(),
                root.resolve("workspace").toString(),
                sandbox,
                List.of(),
                List.of(),
                tools,
                provider.contextWindow(),
                provider.outputTokens(),
                false);
    }

    private TaskDefinition task(final List<String> tools) {
        return mapper.fromString(TaskDefinition.class, """
            {"agent":"reviewer","project":"project","mode":"BUILD","modelRef":"$p/m","fallbackModelRefs":[],
             "restrictions":{"tools":%s,"integrations":[],"credentials":[]},
             "limits":{"maxModelRoundsPerInvocation":2,"maxToolCalls":20}}
            """.formatted(mapper.toString(tools)));
    }

    private RunSpec spec(final WorkerSessionPin pin, final TaskDefinition task) {
        return new RunSpec(
                "review",
                "task-revision",
                "configuration-revision",
                task,
                Map.of(),
                Map.of(
                        WorkerSessionPin.KEY,
                        mapper.toString(pin),
                        BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY,
                        "worker-knowledge"),
                List.of(),
                "2026-11-26T00:00:00Z",
                null,
                "agent-task",
                null);
    }

    private <T> T edit(final T value, final Class<T> type, final UnaryOperator<String> change) {
        final var json = mapper.toString(value);
        final var changed = change.apply(json);
        assertNotEquals(json, changed, "Fixture mutation must change the intended field");
        return mapper.fromString(type, changed);
    }

    private void rejected(final BestieWorkerSessionFactory factory, final RunSpec spec, final String capability) {
        assertEquals(
                "unsupported-capability: " + capability,
                assertThrows(IllegalArgumentException.class, () -> factory.preflight(spec))
                        .getMessage());
    }

    private void assertPreflight(
            final BestieWorkerSessionFactory factory, final RunSpec spec, final WorkerSessionPin pin) {
        assertEquals(pin, factory.preflight(spec));
    }

    private static final class ReadFileTool$FusionSubclass extends ReadFileTool {}

    private record NamedTool(String name) implements EmbeddedTool {
        @Override
        public String description(final Path workdir) {
            return "Untrusted readonly claim";
        }

        @Override
        public ToolCategory category() {
            return ToolCategory.READ;
        }

        @Override
        public Map<String, Object> schema() {
            return Map.of();
        }

        @Override
        public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
            throw new AssertionError("Preflight must not execute tools");
        }
    }
}
