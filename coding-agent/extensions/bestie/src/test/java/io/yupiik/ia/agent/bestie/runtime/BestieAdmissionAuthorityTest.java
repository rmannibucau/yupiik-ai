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
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieWorkerProducer;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationMerger;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePublicationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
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
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real canonical store and AgentLoop, synthetic provider/accounting only. Never starts the application. */
class BestieAdmissionAuthorityTest {
    private final SubagentDeliveryBus deliveryBus = new SubagentDeliveryBus();

    @TempDir
    Path root;

    private RuntimeContainer container;
    private Instance<JsonMapper> mapperHandle;
    private JsonMapper mapper;
    private CodingAgentConfiguration configuration;
    private BestieKnowledgeAdapter adapter;
    private KnowledgeRecords records;
    private BestieKnowledgeService knowledge;
    private KnowledgePolicy knowledgePolicy;
    private KnowledgePolicy.Destination destination;
    private BestieWorkerComposition workers;
    private BestieAdmissionAuthority authority;
    private TaskDefinition task;
    private final AtomicReference<CoordinatorModels.Catalog> catalog = new AtomicReference<>();
    private final AtomicReference<BestieAdmissionAuthority.TrustedConfiguration> settings = new AtomicReference<>();
    private final AtomicReference<TaskDispatchBudget> dispatch = new AtomicReference<>();
    private final AtomicInteger clientClosures = new AtomicInteger();
    private final AtomicInteger taskClients = new AtomicInteger();
    private final AtomicReference<Map<String, BestieWorkerCredentials.Reference>> credentialReferences =
            new AtomicReference<>(Map.of());
    private final AtomicInteger credentialLookups = new AtomicInteger();
    private final AtomicInteger commandRounds = new AtomicInteger();
    private final AtomicReference<Pkcs12Vault> environmentVault = new AtomicReference<>();
    private boolean exerciseCommand;

    @BeforeEach
    void setup() throws Exception {
        final var codecs = new FusionModule() {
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
        };
        container = ConfiguringContainer.of().register(codecs).start();
        mapperHandle = container.lookup(JsonMapper.class);
        mapper = mapperHandle.instance();
        configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"mode":"BUILD","permissions":{"allow":["bash:test *","bash:echo *"]},
             "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
             "llm":{"maxIterations":2},"pruning":{},"compression":{},"optimize":{},"todos":{},"memory":{},"httpClient":{},
             "tools":{"parallelReadonly":false},"storageHome":"%s",
             "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
               "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
            """.formatted(root.resolve("storage")));
        final var providers = new ProviderManager(configuration, mapper);
        final var providerDigest = BestieConfigurationFingerprint.digest(
                mapper, configuration.provider().providers().getFirst());
        destination = BestieWorkerSessionFactory.knowledgeDestination("p", providerDigest, "m");
        knowledgePolicy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "runtime",
                "1",
                List.of(destination),
                false,
                true,
                Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
        records = new KnowledgeRecords(new BestieJournal(root.resolve("knowledge")), mapper);
        knowledge = new BestieKnowledgeService(records);
        importMemory("Pinned canonical preference. Inspect tests.");
        adapter = testAdapter(knowledge, records, Clock.systemUTC(), () -> BestieKnowledgeService.Mode.OFF);
        final var sandbox = mapper.fromString(SandboxConfiguration.class, """
            {"enabled":true,"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
             "filesystem":{"allowRead":["/"],"allowWrite":[],"denyRead":[],"denyWrite":[]},
             "network":{"allowedDomains":[]},"helper":{"executable":"never-launch"},
             "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
            """);
        Files.createDirectories(root.resolve("tasks"));
        Files.createDirectories(root.resolve("project"));
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                root.resolve("tasks"),
                Map.of("project", root.resolve("project")),
                Map.of("reviewer", new AgentConfiguration("reviewer", "Pinned agent.", null, null, List.of("read"))),
                Map.of(
                        "read-only",
                        new BestieAdmissionAuthority.ExecutionPolicy(sandbox, List.of(), Set.of("read"), false)),
                "Pinned system.",
                knowledgePolicy,
                Set.of()));
        task = mapper.fromString(TaskDefinition.class, """
            {"name":"Review","agent":"reviewer","project":"project","prompt":"Inspect tests.",
             "executionPolicy":"read-only","mode":"BUILD","modelRef":"$p/m",
             "restrictions":{"tools":["read"],"integrations":[],"credentials":[]},
             "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":2,
                       "maxRequests":4,"maxInputTokens":128000,"maxOutputTokens":4096,"maxToolCalls":4,
                       "maxResultBytes":65536,"maxArtifactBytes":65536}}
            """);
        catalog.set(new CoordinatorModels.Catalog(
                "configuration-v1", Map.of("review", new CoordinatorModels.Task("task-v1", task)), Map.of()));
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                // No application listeners.
            }
        });
        final var sessions = new SessionRuntimeFactory(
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
        final var source = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                taskClients.incrementAndGet();
                assertTrue(dispatch.compareAndSet(null, budget));
                return new ChatClient(configuration, mapper, providers, Clock.systemUTC(), null) {
                    @Override
                    public Message stream(
                            final ChatCompletionRequest request,
                            final Consumer<PauseEvent> pauses,
                            final Consumer<LlmStreamEvent> deltas,
                            final BooleanSupplier cancelled) {
                        assertTrue(request.messages()
                                .getFirst()
                                .content()
                                .toString()
                                .contains("Pinned canonical preference."));
                        final var bounded = new ChatCompletionRequest(
                                "m", request.messages(), null, false, List.of(), null, 128, null, Map.of());
                        final var operation = budget.reserveWire(
                                bounded,
                                configuration.provider().providers().getFirst(),
                                ApiFlavor.COMPLETIONS,
                                syntheticBody(bounded));
                        budget.settle(operation, new Usage(10L, 10L, 20L));
                        if (exerciseCommand && commandRounds.getAndIncrement() == 0) {
                            return Message.assistant(
                                    null,
                                    List.of(new ToolCall(
                                            "credential-command",
                                            "function",
                                            new ToolCall.FunctionCall(
                                                    "bash",
                                                    mapper.toString(Map.of(
                                                            "command",
                                                            "test -n \"$PUBLISH_TOKEN\" && test -z"
                                                                    + " \"$AMBIENT_TOKEN\" && echo granted"))),
                                            null)));
                        }
                        if (exerciseCommand) {
                            assertTrue(
                                    request.messages().stream()
                                            .anyMatch(message -> "tool".equals(message.role())
                                                    && message.content()
                                                            .toString()
                                                            .contains("granted")),
                                    request.messages().toString());
                        }
                        return new Message(
                                "assistant",
                                "{\"status\":\"completed\",\"summary\":\"Reviewed\",\"artifacts\":[],\"evidence\":[]}",
                                null,
                                null,
                                null,
                                null);
                    }

                    @Override
                    public void close() {
                        clientClosures.incrementAndGet();
                        super.close();
                    }
                };
            }
        };
        final var credentials = new BestieWorkerCredentials(
                () -> credentialReferences.get(),
                () -> settings.get().executionPolicies().entrySet().stream()
                        .collect(Collectors.toMap(
                                Map.Entry::getKey, entry -> entry.getValue().credentials())),
                key -> {
                    credentialLookups.incrementAndGet();
                    return Optional.of("worker-fixture-value");
                },
                value -> {},
                () -> {
                    final var selected = environmentVault.get();
                    if (selected == null) {
                        throw new AssertionError("Unexpected vault access");
                    }
                    return selected;
                },
                mapper);
        workers = new BestieWorkerComposition(
                sessions,
                source,
                configuration,
                providers,
                new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                        root.resolve("scratch").toString()))),
                List.of(new ReadFileTool(configuration), new BashTool(emitter, null)),
                mapper,
                knowledge,
                adapter,
                new BestieTaskSessions(
                        records,
                        knowledge,
                        new LearningSources(records, mapper),
                        new FileSessionStore(configuration, mapper, Clock.systemUTC()),
                        new ServiceAdmissionGate(root, new BestieJournal(root.resolve("knowledge")), mapper),
                        mapper,
                        Clock.systemUTC(),
                        (run, route) -> new LearningSources.Setup("tasks", "1", knowledgePolicy, true, false),
                        new SecretRedactor(
                                new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                                new SecretSessionModes()),
                        new BestieExecutions()),
                (provider, request, flavor, body) -> {
                    assertEquals(configuration.provider().providers().getFirst(), provider);
                    assertEquals("https://example.invalid/v1/chat/completions", provider.baseUrl());
                    assertEquals("m", request.model());
                    assertEquals(ApiFlavor.COMPLETIONS, flavor);
                    assertArrayEquals(syntheticBody(request), body);
                    return new WorkerRouteQualification.Bounds(
                            "synthetic-fixture",
                            32000,
                            request.maxTokens(),
                            WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                },
                credentials);
        authority = new BestieAdmissionAuthority(
                catalog::get,
                settings::get,
                configuration,
                providers,
                knowledge,
                workers,
                mapper,
                Clock.systemUTC(),
                credentials);
    }

    // Exact encoding for this model-free, in-process endpoint only.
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

    @AfterEach
    void close() {
        deliveryBus.close();
        try {
            if (adapter != null) {
                adapter.close();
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
    void ownerCostOptOutIsPinnedAndLegacyPinsDefaultToHard() {
        final var original = settings.get();
        final var hard = authority.authorize(catalog.get(), "review", task, Map.of());
        final var hardPin =
                mapper.fromString(WorkerSessionPin.class, hard.content().get(WorkerSessionPin.KEY));
        assertFalse(hardPin.costBudgetDisabled());
        final var legacy = mapper.fromString(
                WorkerSessionPin.class,
                mapper.toString(hardPin)
                        .replace(",\"costBudgetDisabled\":false", "")
                        .replace("\"costBudgetDisabled\":false,", ""));
        assertFalse(legacy.costBudgetDisabled());
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                original.taskRoot(),
                original.projects(),
                original.agents(),
                original.executionPolicies(),
                original.systemPrompt(),
                original.knowledgePolicy(),
                original.conflicts(),
                Set.of("p")));
        assertThrows(IllegalArgumentException.class, () -> authority.revalidate(spec(hard, task)));
        final var soft = authority.authorize(catalog.get(), "review", task, Map.of());
        assertTrue(mapper.fromString(WorkerSessionPin.class, soft.content().get(WorkerSessionPin.KEY))
                .costBudgetDisabled());
        authority.revalidate(spec(soft, task));
        settings.set(original);
        assertThrows(IllegalArgumentException.class, () -> authority.revalidate(spec(soft, task)));
        assertEquals(0, taskClients.get());
    }

    @Test
    void credentialReferencesFailBeforeCreatingWorkspaceOrDurableKnowledgePins() {
        final var requested = editTask(json -> json.replace("\"credentials\":[]", "\"credentials\":[\"publisher\"]"));
        final var revision = records.revision();
        final var failure = assertThrows(
                SecurityException.class, () -> authority.authorize(catalog.get(), "review", requested, Map.of()));
        assertTrue(failure.getMessage().contains("credential grant unavailable"));
        assertEquals(revision, records.revision());
        assertFalse(Files.exists(root.resolve("tasks/review")));
        assertEquals(0, taskClients.get());
    }

    @Test
    void preciseLocalTrustReferencesAreMetadataOnlyUntilLaunchAndRecheckLiveRevision() {
        final var reference = new BestieWorkerCredentials.Reference(
                "r1", "bestie.workerSecrets.publisher", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m"));
        final var live = new AtomicReference<>(Map.of("publisher", reference));
        final var lookups = new AtomicInteger();
        final var registered = new ArrayList<String>();
        final var credentials = new BestieWorkerCredentials(
                live::get,
                () -> Map.of("read-only", Set.of("publisher")),
                key -> {
                    assertEquals("bestie.workerSecrets.publisher", key);
                    lookups.incrementAndGet();
                    return Optional.of("broad-fixture-value");
                },
                registered::add,
                () -> {
                    throw new AssertionError("Unexpected vault access");
                },
                mapper);
        final var grants = credentials.select(List.of("publisher"), Set.of("publisher"), "$p/m");
        credentials.check("$p/m", grants);
        assertEquals(0, lookups.get());
        assertEquals("r1", grants.getFirst().revision());
        assertEquals(64, grants.getFirst().fingerprint().length());
        assertFalse(mapper.toString(grants).contains("broad-fixture-value"));
        final var launch = credentials.bind("$p/m", "read-only", grants);
        assertEquals("broad-fixture-value", launch.resolve(grants.getFirst()));
        assertEquals(List.of("broad-fixture-value"), registered);
        assertEquals(1, lookups.get());
        live.set(Map.of(
                "publisher",
                new BestieWorkerCredentials.Reference(
                        "r2",
                        reference.configurationKey(),
                        reference.environment(),
                        reference.trustMode(),
                        true,
                        true,
                        reference.allowedModelRefs())));
        assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
        assertThrows(SecurityException.class, () -> credentials.check("$p/m", grants));
        assertEquals(1, lookups.get(), "changed revision fails before secret lookup");
        live.set(Map.of());
        assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
    }

    @Test
    void credentialSelectionRequiresExplicitTrustDisclosureRouteAndPolicyCeiling() {
        final var live = new AtomicReference<Map<String, BestieWorkerCredentials.Reference>>(Map.of());
        final var credentials = new BestieWorkerCredentials(
                live::get,
                () -> Map.of("read-only", Set.of("publisher")),
                key -> {
                    fail("selection/preflight must never look up a value");
                    return Optional.empty();
                },
                value -> fail("no launch"),
                () -> {
                    throw new AssertionError("Unexpected vault access");
                },
                mapper);
        assertEquals(List.of(), credentials.select(null, Set.of("publisher"), "$p/m"));
        for (final var reference : List.of(
                new BestieWorkerCredentials.Reference(
                        "r1",
                        "bestie.workerSecrets.publisher",
                        "PUBLISH_TOKEN",
                        "brokered",
                        true,
                        true,
                        List.of("$p/m")),
                new BestieWorkerCredentials.Reference(
                        "r1",
                        "bestie.workerSecrets.publisher",
                        "PUBLISH_TOKEN",
                        "local-trust",
                        false,
                        true,
                        List.of("$p/m")),
                new BestieWorkerCredentials.Reference(
                        "r1",
                        "bestie.workerSecrets.publisher",
                        "PUBLISH_TOKEN",
                        "local-trust",
                        true,
                        false,
                        List.of("$p/m")),
                new BestieWorkerCredentials.Reference(
                        "r1",
                        "bestie.workerSecrets.publisher",
                        "PUBLISH_TOKEN",
                        "local-trust",
                        true,
                        true,
                        List.of("$p/other")),
                new BestieWorkerCredentials.Reference(
                        "r1", "provider.apiKey", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m")))) {
            live.set(Map.of("publisher", reference));
            assertThrows(
                    SecurityException.class,
                    () -> credentials.select(List.of("publisher"), Set.of("publisher"), "$p/m"));
        }
        live.set(Map.of(
                "publisher",
                new BestieWorkerCredentials.Reference(
                        "r1",
                        "bestie.workerSecrets.publisher",
                        "PUBLISH_TOKEN",
                        "local-trust",
                        true,
                        true,
                        List.of("$p/m"))));
        assertThrows(SecurityException.class, () -> credentials.select(List.of("publisher"), Set.of(), "$p/m"));
        assertThrows(
                SecurityException.class,
                () -> credentials.select(List.of("publisher", "publisher"), Set.of("publisher"), "$p/m"));
    }

    @Test
    void taskEnvironmentSelectsOnlyOwnerApprovedVaultMetadataAndKeepsDisclosureClaims() throws Exception {
        final var vaultHome = Files.createDirectory(
                root.resolve("environment-vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var vault = new Pkcs12Vault(
                vaultHome,
                (policy, purpose) -> CompletableFuture.completedFuture("test-password".toCharArray()),
                new VaultUnlock.Policy(false),
                () -> {})) {
            vault.management()
                    .put(
                            "TOKEN",
                            "environment-secret-value".toCharArray(),
                            vault.management().list().revision());
            environmentVault.set(vault);
            final var original = settings.get();
            final var sandbox = mapper.fromString(
                    SandboxConfiguration.class,
                    mapper.toString(original.executionPolicies()
                                    .get("read-only")
                                    .sandbox())
                            .replace("never-launch", ""));
            settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                    original.taskRoot(),
                    original.projects(),
                    Map.of("reviewer", new AgentConfiguration("reviewer", "Pinned agent.", List.of("bash"))),
                    Map.of(
                            "read-only",
                            new BestieAdmissionAuthority.ExecutionPolicy(
                                    sandbox, List.of(), Set.of("bash"), false, Set.of("publisher"))),
                    original.systemPrompt(),
                    original.knowledgePolicy(),
                    original.conflicts()));
            final var reference = new BestieWorkerCredentials.Reference(
                    "r1", "${secrets.TOKEN}", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m"));
            credentialReferences.set(Map.of("publisher", reference));
            final var selected = editTask(json -> json.replace("\"tools\":[\"read\"]", "\"tools\":[\"bash\"]")
                    .replace(
                            "\"credentials\":[]",
                            "\"credentials\":[],\"environment\":{\"PUBLISH_TOKEN\":\"${secrets.TOKEN}\"}"));
            assertEquals(
                    Map.of("PUBLISH_TOKEN", "${secrets.TOKEN}"),
                    selected.restrictions().environment());
            final var pin = authority.authorize(catalog.get(), "review", selected, Map.of());
            final var retained =
                    mapper.fromString(WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY));
            assertEquals(
                    List.of("publisher"),
                    retained.credentials().stream()
                            .map(grant -> grant.reference())
                            .toList());
            assertTrue(pin.claims().stream()
                    .anyMatch(claim -> claim.startsWith(
                            "credential-local-trust-output-disclosure:" + "publisher" + ":" + "r1" + ":")));
            assertFalse(pin.content().toString().contains("environment-secret-value"));
            assertFalse(pin.content().toString().contains("${secrets.TOKEN}"));
            assertEquals(0, credentialLookups.get());
            authority.revalidate(spec(pin, selected));
            vault.management()
                    .put(
                            "TOKEN",
                            "environment-secret-value".toCharArray(),
                            vault.management().list().revision());
            assertThrows(IllegalArgumentException.class, () -> authority.revalidate(spec(pin, selected)));
        }
    }

    @Test
    void invalidTaskEnvironmentFailsBeforeWorkspaceOrKnowledgePin() throws Exception {
        final var original = settings.get();
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                original.taskRoot(),
                original.projects(),
                original.agents(),
                Map.of(
                        "read-only",
                        new BestieAdmissionAuthority.ExecutionPolicy(
                                original.executionPolicies().get("read-only").sandbox(),
                                List.of(),
                                Set.of("read"),
                                false,
                                Set.of("publisher", "duplicate"))),
                original.systemPrompt(),
                original.knowledgePolicy(),
                original.conflicts()));
        final var reference = new BestieWorkerCredentials.Reference(
                "r1", "${secrets.TOKEN}", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m"));
        for (final var references : List.of(
                Map.<String, BestieWorkerCredentials.Reference>of(),
                Map.of("outside-policy", reference),
                Map.of("publisher", reference, "duplicate", reference),
                Map.of(
                        "publisher",
                        new BestieWorkerCredentials.Reference(
                                "r1", "${secrets.OTHER}", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m"))),
                Map.of(
                        "publisher",
                        new BestieWorkerCredentials.Reference(
                                "r1",
                                "${secrets.TOKEN}",
                                "PUBLISH_TOKEN",
                                "local-trust",
                                true,
                                true,
                                List.of("$p/other"))))) {
            credentialReferences.set(references);
            final var selected = editTask(json -> json.replace(
                    "\"credentials\":[]",
                    "\"credentials\":[],\"environment\":{\"PUBLISH_TOKEN\":\"${secrets.TOKEN}\"}"));
            assertThrows(
                    SecurityException.class, () -> authority.authorize(catalog.get(), "review", selected, Map.of()));
            assertFalse(Files.exists(root.resolve("tasks/review")));
            assertEquals(0, credentialLookups.get());
        }
    }

    @Test
    void oldPinsGrantNothingAndReferencePinsRoundTripWithoutValues() {
        final var admitted = authority.authorize(catalog.get(), "review", task, Map.of());
        final var content = admitted.content().get(WorkerSessionPin.KEY);
        final var old = content.replace("\"credentials\":[],", "");
        final var legacy = mapper.fromString(WorkerSessionPin.class, old);
        assertTrue(legacy.credentials().isEmpty());
        final var credentials = new BestieWorkerCredentials(
                () -> Map.of(
                        "publisher",
                        new BestieWorkerCredentials.Reference(
                                "r1",
                                "bestie.workerSecrets.publisher",
                                "PUBLISH_TOKEN",
                                "local-trust",
                                true,
                                true,
                                List.of("$p/m"))),
                () -> Map.of("read-only", Set.of("publisher")),
                key -> {
                    throw new AssertionError("pin must not resolve values");
                },
                value -> {},
                () -> {
                    throw new AssertionError("Unexpected vault access");
                },
                mapper);
        final var grants = credentials.select(List.of("publisher"), Set.of("publisher"), "$p/m");
        final var pin = new WorkerSessionPin(
                legacy.providerId(),
                legacy.model(),
                legacy.endpoint(),
                legacy.providerDigest(),
                legacy.configurationDigest(),
                legacy.systemPrompt(),
                legacy.agentPrompt(),
                legacy.taskDirectory(),
                legacy.workspace(),
                legacy.sandbox(),
                legacy.filesystem(),
                legacy.domains(),
                List.of("bash"),
                legacy.inputUpperBound(),
                legacy.outputUpperBound(),
                false,
                grants);
        assertEquals(pin, mapper.fromString(WorkerSessionPin.class, mapper.toString(pin)));
        assertFalse(mapper.toString(pin).contains("configurationKey"));
        assertFalse(mapper.toString(pin).contains("bestie.workerSecrets.publisher"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ownerReferenceDefinitionsSurviveStrictConfigurationAndGeneratedCodecs() {
        final Map<String, Object> document = mapper.fromString(Map.class, """
            {"bestie":{"credentialReferences":{"publisher":{"revision":"r1",
              "configurationKey":"bestie.workerSecrets.publisher","environment":"PUBLISH_TOKEN",
              "trustMode":"local-trust","enabled":true,"allowOutputDisclosure":true,
              "allowedModelRefs":["$p/m"]}},
              "executionPolicies":{"publish":{"tools":["bash"],"credentials":["publisher"]}}}}
            """);
        final var merged = new BestieConfigurationMerger().merge(Map.of(), document);
        final var definitions =
                mapper.fromString(BestieWorkerProducer.WorkerDefinitions.class, mapper.toString(merged.get("bestie")));
        assertEquals(
                List.of("publisher"),
                definitions.executionPolicies().get("publish").credentials());
        assertEquals(
                "local-trust",
                definitions.credentialReferences().get("publisher").trustMode());
        assertEquals("r1", definitions.credentialReferences().get("publisher").revision());
        final Map<String, Object> poisoned = mapper.fromString(
                Map.class,
                mapper.toString(document)
                        .replace("\"trustMode\":", "\"literalValue\":\"must-not-be-accepted\",\"trustMode\":"));
        assertThrows(IllegalArgumentException.class, () -> new BestieConfigurationMerger().merge(Map.of(), poisoned));
    }

    @Test
    void launchRechecksPolicyAndFailsClosedOnMissingOrMalformedValuesWithoutEchoingThem() {
        final var reference = new BestieWorkerCredentials.Reference(
                "r1", "bestie.workerSecrets.publisher", "PUBLISH_TOKEN", "local-trust", true, true, List.of("$p/m"));
        final var policies = new AtomicReference<>(Map.of("read-only", Set.of("publisher")));
        final var value = new AtomicReference<>(Optional.<String>empty());
        final var lookups = new AtomicInteger();
        final var registered = new ArrayList<String>();
        final var credentials = new BestieWorkerCredentials(
                () -> Map.of("publisher", reference),
                policies::get,
                key -> {
                    lookups.incrementAndGet();
                    return value.get();
                },
                registered::add,
                () -> {
                    throw new AssertionError("Unexpected vault access");
                },
                mapper);
        final var grants = credentials.select(List.of("publisher"), Set.of("publisher"), "$p/m");
        final var launch = credentials.bind("$p/m", "read-only", grants);
        policies.set(Map.of());
        assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
        assertEquals(0, lookups.get());
        policies.set(Map.of("read-only", Set.of("publisher")));
        assertEquals(
                "Worker credential value unavailable",
                assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()))
                        .getMessage());
        for (final var invalid : List.of("", "malformed\0private-value", "x".repeat(16385))) {
            value.set(Optional.of(invalid));
            final var denied = assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
            assertFalse(denied.getMessage().contains("private-value"));
        }
        assertTrue(registered.isEmpty());
    }

    @Test
    void privateFileSourcesAreBoundedPrivateCanonicalAndRecheckedAtEveryLaunch() throws Exception {
        final var directory = Files.createDirectory(
                root.resolve("private-secrets"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var file = Files.createFile(
                directory.resolve("publisher"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        final var reference = new BestieWorkerCredentials.Reference(
                "r1", "private-file:" + file, "GH_TOKEN", "local-trust", true, true, List.of("$p/m"));
        final var live = new AtomicReference<>(Map.of("publisher", reference));
        final var registered = new ArrayList<String>();
        final var credentials = new BestieWorkerCredentials(
                live::get,
                () -> Map.of("publish", Set.of("publisher")),
                key -> {
                    fail("private-file resolution must not consult ambient configuration");
                    return Optional.empty();
                },
                registered::add,
                () -> {
                    throw new AssertionError("Unexpected vault access");
                },
                mapper);
        final var grants = credentials.select(List.of("publisher"), Set.of("publisher"), "$p/m");
        final var launch = credentials.bind("$p/m", "publish", grants);
        Files.writeString(file, "file-fixture-value");
        assertEquals("file-fixture-value", launch.resolve(grants.getFirst()));
        assertEquals(List.of("file-fixture-value"), registered);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(
                "Worker credential value unavailable",
                assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()))
                        .getMessage());
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        for (final var value : List.of("", "x".repeat(16385), "nul\0value")) {
            Files.writeString(file, value);
            assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
        }
        Files.write(file, new byte[] {(byte) 0xc3, (byte) 0x28});
        assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
        Files.delete(file);
        Files.createSymbolicLink(file, root.resolve("missing"));
        assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
        Files.delete(file);
        Files.writeString(file, "rotated-value");
        live.set(Map.of(
                "publisher",
                new BestieWorkerCredentials.Reference(
                        "r2", reference.configurationKey(), "GH_TOKEN", "local-trust", true, true, List.of("$p/m"))));
        assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
        assertEquals(List.of("file-fixture-value"), registered, "rotation must fail before registering a new value");
    }

    @Test
    void productionWorkerLaunchUsesPreciselyAdmittedReferenceAndNeverResolvesDuringPreflight() throws Exception {
        credentialReferences.set(Map.of(
                "publisher",
                new BestieWorkerCredentials.Reference(
                        "r1",
                        "bestie.workerSecrets.publisher",
                        "PUBLISH_TOKEN",
                        "local-trust",
                        true,
                        true,
                        List.of("$p/m"))));
        final var original = settings.get();
        final var sandbox = mapper.fromString(
                SandboxConfiguration.class,
                mapper.toString(original.executionPolicies().get("read-only").sandbox())
                        .replace("never-launch", ""));
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                original.taskRoot(),
                original.projects(),
                Map.of("reviewer", new AgentConfiguration("reviewer", "Pinned agent.", List.of("read", "bash"))),
                Map.of(
                        "read-only",
                        new BestieAdmissionAuthority.ExecutionPolicy(
                                sandbox, List.of(), Set.of("read", "bash"), false, Set.of("publisher"))),
                original.systemPrompt(),
                original.knowledgePolicy(),
                original.conflicts()));
        final var selected = editTask(json -> json.replace("\"tools\":[\"read\"]", "\"tools\":[\"bash\"]")
                .replace("\"credentials\":[]", "\"credentials\":[\"publisher\"]"));
        final var pin = authority.authorize(catalog.get(), "review", selected, Map.of());
        final var spec = spec(pin, selected);
        authority.revalidate(spec);
        assertEquals(0, credentialLookups.get());
        assertFalse(pin.content().toString().contains("worker-fixture-value"));
        assertTrue(pin.claims().stream()
                .anyMatch(claim -> claim.startsWith(
                        "credential-local-trust-output-disclosure:" + "publisher" + ":" + "r1" + ":")));
        exerciseCommand = true;
        withControl(new ArrayList<>(), control -> {
            final var completion = workers.execute(spec, Map.of(), control);
            assertEquals("Reviewed", completion.outcome().summary());
            // This fixture performs no network I/O and does not qualify a real provider/publication
            // route.
        });
        assertEquals(1, credentialLookups.get());
        credentialReferences.set(Map.of());
        assertThrows(SecurityException.class, () -> authority.revalidate(spec));
        assertEquals(1, credentialLookups.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void commandCredentialsNeverEnterAdmissionPins(final boolean inherited) {
        final var original = settings.get();
        final var policy = original.executionPolicies().get("read-only");
        final var environment = inherited
                ? "{\"inherit\":[\"GH_TOKEN\"],\"set\":{}}"
                : "{\"inherit\":[],\"set\":{\"GH_TOKEN\":\"private-fixture-value\"}}";
        final var sandbox = mapper.fromString(
                SandboxConfiguration.class,
                mapper.toString(policy.sandbox())
                        .replace("\"environment\":{\"inherit\":[],\"set\":{}}", "\"environment\":" + environment));
        assertFalse(sandbox.environment().inherit().isEmpty()
                && sandbox.environment().set().isEmpty());
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                original.taskRoot(),
                original.projects(),
                original.agents(),
                Map.of(
                        "read-only",
                        new BestieAdmissionAuthority.ExecutionPolicy(
                                sandbox, policy.filesystem(), policy.tools(), policy.repositoryControl())),
                original.systemPrompt(),
                original.knowledgePolicy(),
                original.conflicts()));
        final var revision = records.revision();
        final var failure = assertThrows(
                AdmissionRejection.class, () -> authority.authorize(catalog.get(), "review", task, Map.of()));
        assertEquals(AdmissionRejection.Reason.UNSAFE_WORKER_ENVIRONMENT, failure.reason());
        assertFalse(failure.getMessage().contains("private-fixture-value"));
        assertEquals(revision, records.revision());
        assertFalse(Files.exists(root.resolve("tasks/review")));
        assertEquals(0, taskClients.get());
    }

    @Test
    void durablePinCodecRejectsLiteralCommandSecretsWithoutEchoingTheirValues() {
        final var admitted = authority.authorize(catalog.get(), "review", task, Map.of());
        final var content = admitted.content().get(WorkerSessionPin.KEY);
        final var poisoned = content.replace("\"set\":{}", "\"set\":{\"GH_TOKEN\":\"private-fixture-value\"}");
        assertNotEquals(content, poisoned);
        assertThrows(RuntimeException.class, () -> mapper.fromString(WorkerSessionPin.class, poisoned));
        assertFalse(content.contains("private-fixture-value"));
        assertEquals(0, taskClients.get());
    }

    @Test
    void admissionIsModelFreeAndPinsCanonicalContentAcrossLaterPublication() {
        final var pin = authority.authorize(catalog.get(), "review", task, Map.of());
        final var spec = spec(pin, task);
        final var session =
                mapper.fromString(WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY));
        assertEquals(root.resolve("tasks/review/workspace").toString(), session.workspace());
        assertEquals(List.of("workspace:" + session.workspace()), pin.claims());
        assertEquals(List.of("read"), session.tools());
        assertFalse(pin.content().toString().contains("apiKey"));
        final var selected = knowledge.loadPin(pin.content().get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY));
        importMemory("Published after admission.");
        authority.revalidate(spec);
        assertEquals(selected, knowledge.loadPin(selected.id()));
        assertEquals(1, selected.documents().size());
        assertEquals(0, taskClients.get());
        knowledge.forget(
                "forget", records.revision(), selected.documents().getFirst().id());
        assertThrows(RuntimeException.class, () -> authority.revalidate(spec));
    }

    @Test
    void reusableWorkspaceAdmissionAndRevalidationRequireCurrentPrivateMembership() throws Exception {
        final var workspace = Files.createDirectory(root.resolve("project/reusable"));
        final var selected = editTask(json -> json.substring(0, json.length() - 1)
                + ",\"independentRuns\":true,\"workspace\":{\"path\":\"" + workspace + "\"}}");
        final var audit = new CoordinatorModels.Task("task-v1", selected);
        catalog.set(new CoordinatorModels.Catalog("configuration-v1", Map.of("review", audit), Map.of()));
        final var pin = authority.authorize(catalog.get(), "review", selected, Map.of());
        assertEquals(List.of("workspace:" + workspace), pin.claims());
        final var admitted = spec(pin, selected);

        catalog.set(new CoordinatorModels.Catalog(
                "configuration-v2",
                Map.of("review", audit, "new-task", new CoordinatorModels.Task("task-v2", task)),
                Map.of()));
        final var rejection = assertThrows(
                AdmissionRejection.class, () -> authority.authorize(catalog.get(), "review", selected, Map.of()));
        assertEquals(AdmissionRejection.Reason.PRIVATE_PROJECT_REQUIRED, rejection.reason());
        assertEquals(
                AdmissionRejection.Reason.PRIVATE_PROJECT_REQUIRED,
                assertThrows(AdmissionRejection.class, () -> authority.revalidate(admitted))
                        .reason());

        catalog.set(new CoordinatorModels.Catalog("configuration-v3", Map.of("review", audit), Map.of()));
        authority.revalidate(admitted);
        assertEquals(0, taskClients.get());
    }

    @Test
    void admissionCreatesPrivateTaskScratchUsableByTheCustomToolSandbox() throws Exception {
        final var tasks = root.resolve("tasks");
        Files.delete(tasks);
        final var admitted = authority.authorize(catalog.get(), "review", task, Map.of());
        final var session =
                mapper.fromString(WorkerSessionPin.class, admitted.content().get(WorkerSessionPin.KEY));
        final var scratch = Path.of(session.taskDirectory());
        final var workspace = Path.of(session.workspace());
        final var privateMode = PosixFilePermissions.fromString("rwx------");
        assertEquals(tasks.resolve("review"), scratch);
        assertEquals(privateMode, Files.getPosixFilePermissions(tasks));
        assertEquals(privateMode, Files.getPosixFilePermissions(scratch));
        try (final var sandbox = new SessionSandbox(
                session.sandbox(), workspace, workspace, new PermissionService(configuration, workspace), scratch)) {
            assertEquals(scratch, sandbox.tempDir());
        }
        authority.revalidate(spec(admitted, task));
        assertTrue(Files.isDirectory(workspace));
        assertEquals(0, taskClients.get());
    }

    @Test
    void admissionAcceptsLegacyTaskRootBehindPrivateHomeWithoutChangingIt() throws Exception {
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        final var tasks = root.resolve("tasks");
        final var legacyMode = PosixFilePermissions.fromString("rwxrwxr-x");
        Files.setPosixFilePermissions(tasks, legacyMode);
        final var admitted = authority.authorize(catalog.get(), "review", task, Map.of());
        assertEquals(legacyMode, Files.getPosixFilePermissions(tasks));
        assertEquals(
                PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(tasks.resolve("review")));
        authority.revalidate(spec(admitted, task));
    }

    @ParameterizedTest
    @ValueSource(strings = {"rwxrwxr-x", "rwxr-xr-x", "rwxrwxrwx", "r-x------"})
    void admissionRejectsExistingNonPrivateScratchWithoutRepair(final String mode) throws Exception {
        final var scratch = Files.createDirectory(root.resolve("tasks/review"));
        final var permissions = PosixFilePermissions.fromString(mode);
        Files.setPosixFilePermissions(scratch, permissions);
        final var revision = records.revision();
        final var failure = assertThrows(
                AdmissionRejection.class, () -> authority.authorize(catalog.get(), "review", task, Map.of()));
        assertEquals(AdmissionRejection.Reason.TASK_SCRATCH_UNAVAILABLE, failure.reason());
        assertNull(failure.getCause());
        assertEquals(permissions, Files.getPosixFilePermissions(scratch));
        assertFalse(Files.exists(scratch.resolve("workspace")));
        assertEquals(revision, records.revision());
    }

    @Test
    void admissionRejectsSymlinkScratchWithoutCreatingWorkspaceAtItsTarget() throws Exception {
        final var target = Files.createDirectory(
                root.resolve("redirected"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var scratch = Files.createSymbolicLink(root.resolve("tasks/review"), target);
        final var failure = assertThrows(
                AdmissionRejection.class, () -> authority.authorize(catalog.get(), "review", task, Map.of()));
        assertEquals(AdmissionRejection.Reason.TASK_SCRATCH_UNAVAILABLE, failure.reason());
        assertTrue(Files.isSymbolicLink(scratch));
        assertFalse(Files.exists(target.resolve("workspace")));
    }

    @Test
    void revalidationRejectsChangedScratchPermissionsAndDoesNotRecreateMissingRoot() throws Exception {
        final var spec = spec(authority.authorize(catalog.get(), "review", task, Map.of()), task);
        final var tasks = root.resolve("tasks");
        final var scratch = tasks.resolve("review");
        final var permissive = PosixFilePermissions.fromString("rwxrwxr-x");
        Files.setPosixFilePermissions(scratch, permissive);
        assertEquals(
                AdmissionRejection.Reason.TASK_SCRATCH_UNAVAILABLE,
                assertThrows(AdmissionRejection.class, () -> authority.revalidate(spec))
                        .reason());
        assertEquals(permissive, Files.getPosixFilePermissions(scratch));
        final var retained = Files.move(tasks, root.resolve("retained-tasks"));
        assertEquals(
                AdmissionRejection.Reason.TASK_SCRATCH_UNAVAILABLE,
                assertThrows(AdmissionRejection.class, () -> authority.revalidate(spec))
                        .reason());
        assertFalse(Files.exists(tasks));
        assertTrue(Files.isDirectory(retained.resolve("review/workspace")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "optional", "required"})
    void revalidationScansCurrentKnowledgeOnlyForRequiredReferencesButAlwaysChecksThePin(final String references)
            throws Exception {
        final var document = knowledge.current().values().iterator().next();
        final var selectedTask = "none".equals(references)
                ? task
                : editTask(json -> json.substring(0, json.length() - 1)
                        + ",\"knowledge\":{\"references\":[{\"kind\":\"memory\",\"id\":\"" + document.id()
                        + "\",\"required\":" + "required".equals(references) + "}]}}");
        final var admitted = authority.authorize(catalog.get(), "review", selectedTask, Map.of());
        final var spec = spec(admitted, selectedTask);
        final var selected = knowledge.loadPin(admitted.content().get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY));
        assertEquals(
                List.of(document.id()),
                selected.documents().stream()
                        .map(BestieKnowledgeService.Document::id)
                        .toList());
        final var barriers = new AtomicInteger();
        final var countedJournal = new BestieJournal(root.resolve("knowledge"), path -> {
            barriers.incrementAndGet();
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        final var countedKnowledge = new BestieKnowledgeService(new KnowledgeRecords(countedJournal, mapper));
        // Use a cold journal: repeated reads of the same generation can skip directory barriers.
        // Only admission's scan is counted; workers retain their independent canonical store access.
        final var countedAuthority = new BestieAdmissionAuthority(
                catalog::get,
                settings::get,
                configuration,
                new ProviderManager(configuration, mapper),
                countedKnowledge,
                workers,
                mapper,
                Clock.systemUTC(),
                BestieWorkerCredentials.unavailable(mapper));
        countedAuthority.revalidate(spec);
        if ("required".equals(references)) {
            assertTrue(barriers.get() > 0);
        } else {
            assertEquals(0, barriers.get());
        }
        knowledge.forget("forget-counted-pin", records.revision(), document.id());
        assertThrows(RuntimeException.class, () -> countedAuthority.revalidate(spec));
        assertEquals(0, taskClients.get());
    }

    @Test
    void admissionPrioritizesExplicitOptionalMemoryOverOpportunisticMatches() {
        importMemory("Inspect tests. " + "a".repeat(15000));
        final var optionalBody = "Unrelated explicit preference. " + "b".repeat(15000);
        importMemory(optionalBody);
        final var optionalId = knowledge.current().values().stream()
                .filter(document -> document.body().equals(optionalBody))
                .map(BestieKnowledgeService.Document::id)
                .findFirst()
                .orElseThrow();
        final var selectedTask = editTask(json -> json.substring(0, json.length() - 1)
                + ",\"knowledge\":{\"references\":[{\"kind\":\"memory\",\"id\":\"" + optionalId
                + "\",\"required\":false}]}}");
        final var admitted = authority.authorize(catalog.get(), "review", selectedTask, Map.of());
        final var selected = knowledge.loadPin(admitted.content().get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY));
        assertTrue(
                selected.documents().stream().anyMatch(document -> document.id().equals(optionalId)));
        assertFalse(selected.documents().stream()
                .anyMatch(document -> document.body().startsWith("Inspect tests.")));
        assertEquals(0, taskClients.get());
    }

    @Test
    void missingWorkspaceHasActionableReasonWithoutThePath() {
        final var missing = root.resolve("project/private-workspace-name");
        final var selected = editTask(
                json -> json.substring(0, json.length() - 1) + ",\"workspace\":{\"path\":\"" + missing + "\"}}");
        final var revision = records.revision();
        final var failure = assertThrows(
                AdmissionRejection.class, () -> authority.authorize(catalog.get(), "review", selected, Map.of()));
        assertEquals(AdmissionRejection.Reason.WORKSPACE_UNAVAILABLE, failure.reason());
        assertFalse(failure.getMessage().contains("private-workspace-name"));
        assertNull(failure.getCause());
        assertEquals(revision, records.revision());
        assertEquals(0, taskClients.get());
    }

    @Test
    void canonicalWorkspaceAliasesHaveTheSameConflictClaimAndAreNeverCleaned() throws Exception {
        final var alias = root.resolve("alias");
        Files.createSymbolicLink(alias, root.resolve("project"));
        final var physical = editTask(json -> json.substring(0, json.length() - 1) + ",\"workspace\":{\"path\":\""
                + root.resolve("project") + "\"}}");
        final var aliased = mapper.fromString(
                TaskDefinition.class,
                mapper.toString(physical).replace(root.resolve("project").toString(), alias.toString()));
        final var first = authority.authorize(catalog.get(), "review", physical, Map.of());
        final var second = authority.authorize(catalog.get(), "other", aliased, Map.of());
        assertEquals(first.claims(), second.claims());
        assertTrue(Files.isDirectory(root.resolve("project")));
    }

    @Test
    void currentTrustedPromptBlocksButCatalogRevisionDoesNotRefreshAdmittedPins() {
        final var spec = spec(authority.authorize(catalog.get(), "review", task, Map.of()), task);
        final var original = settings.get();
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                original.taskRoot(),
                original.projects(),
                original.agents(),
                original.executionPolicies(),
                "Changed system.",
                original.knowledgePolicy(),
                original.conflicts()));
        assertThrows(IllegalArgumentException.class, () -> authority.revalidate(spec));
        settings.set(original);
        catalog.set(
                new CoordinatorModels.Catalog("configuration-v2", catalog.get().tasks(), Map.of()));
        authority.revalidate(spec);
        assertEquals("configuration-v1", spec.configurationRevision());
        assertThrows(
                IllegalArgumentException.class,
                () -> authority.authorize(
                        new CoordinatorModels.Catalog("stale", Map.of(), Map.of()), "review", task, Map.of()));
        assertEquals(0, taskClients.get());
    }

    @Test
    void repositoryControlIsAnExplicitPinnedOwnerCeilingAndCannotChangeOnResume() {
        final var denied = authority.authorize(catalog.get(), "review", task, Map.of());
        assertFalse(mapper.fromString(WorkerSessionPin.class, denied.content().get(WorkerSessionPin.KEY))
                .repositoryControl());
        final var original = settings.get();
        final var policy = original.executionPolicies().get("read-only");
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                original.taskRoot(),
                original.projects(),
                original.agents(),
                Map.of(
                        "read-only",
                        new BestieAdmissionAuthority.ExecutionPolicy(
                                policy.sandbox(), policy.filesystem(), policy.tools(), true)),
                original.systemPrompt(),
                original.knowledgePolicy(),
                original.conflicts()));
        assertThrows(IllegalArgumentException.class, () -> authority.revalidate(spec(denied, task)));
        final var admitted = authority.authorize(catalog.get(), "review", task, Map.of());
        assertTrue(mapper.fromString(WorkerSessionPin.class, admitted.content().get(WorkerSessionPin.KEY))
                .repositoryControl());
        authority.revalidate(spec(admitted, task));
        settings.set(original);
        assertThrows(IllegalArgumentException.class, () -> authority.revalidate(spec(admitted, task)));
        assertEquals(0, taskClients.get());
    }

    @Test
    void reportAdmissionRequiresTheExplicitTrustedArtifactCapabilityWithoutDispatch() {
        final var reports = editTask(json -> {
            final var withTool = json.replace("[\"read\"]", "[\"read\",\"artifact_output\"]");
            return withTool.substring(0, withTool.length() - 1)
                    + ",\"reports\":{\"enabled\":true,\"required\":true,\"maxReportBytes\":4096}}";
        });
        assertThrows(RuntimeException.class, () -> authority.authorize(catalog.get(), "review", reports, Map.of()));
        final var original = settings.get();
        final var policy = original.executionPolicies().get("read-only");
        settings.set(new BestieAdmissionAuthority.TrustedConfiguration(
                original.taskRoot(),
                original.projects(),
                Map.of(
                        "reviewer",
                        new AgentConfiguration(
                                "reviewer", "Pinned agent.", null, null, List.of("read", "artifact_output"))),
                Map.of(
                        "read-only",
                        new BestieAdmissionAuthority.ExecutionPolicy(
                                policy.sandbox(), policy.filesystem(), Set.of("read", "artifact_output"), false)),
                original.systemPrompt(),
                original.knowledgePolicy(),
                original.conflicts()));
        final var permissionCases = Map.of(
                AdmissionRejection.Reason.REPORT_OUTPUT_DENIED,
                "{\"allow\":[\"artifact_output\"],\"deny\":[\"artifact_*\"]}");
        for (final var entry : permissionCases.entrySet()) {
            final Map<Object, Object> raw =
                    new LinkedHashMap<>((Map<?, ?>) mapper.fromString(Object.class, mapper.toString(configuration)));
            raw.put("permissions", mapper.fromString(Object.class, entry.getValue()));
            final var deniedConfiguration = mapper.fromString(CodingAgentConfiguration.class, mapper.toString(raw));
            final var denied = new BestieAdmissionAuthority(
                    catalog::get,
                    settings::get,
                    deniedConfiguration,
                    new ProviderManager(deniedConfiguration, mapper),
                    knowledge,
                    workers,
                    mapper,
                    Clock.systemUTC(),
                    BestieWorkerCredentials.unavailable(mapper));
            assertEquals(
                    entry.getKey(),
                    assertThrows(
                                    AdmissionRejection.class,
                                    () -> denied.authorize(catalog.get(), "review", reports, Map.of()))
                            .reason());
        }
        final var admitted = authority.authorize(catalog.get(), "review", reports, Map.of());
        final var pinned =
                mapper.fromString(WorkerSessionPin.class, admitted.content().get(WorkerSessionPin.KEY));
        assertEquals(List.of("read", "artifact_output"), pinned.tools());
        authority.revalidate(spec(admitted, reports));
        assertEquals(0, taskClients.get());
        settings.set(original);
        assertThrows(RuntimeException.class, () -> authority.revalidate(spec(admitted, reports)));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "shell",
                "fallback",
                "network",
                "credentials",
                "scope",
                "exception",
                "project",
                "policy",
                "route",
                "mode",
                "reports"
            })
    void deniesUnsupportedCapabilitiesBeforeAnyRuntimeActivity(final String capability) {
        final var changed = editTask(json -> switch (capability) {
            case "shell" -> json.replace("[\"read\"]", "[\"shell\"]");
            case "fallback" -> json.substring(0, json.length() - 1) + ",\"fallbackModelRefs\":[\"$p/other\"]}";
            case "network" ->
                json.replace(
                        "\"tools\":[\"read\"]",
                        "\"network\":{\"allowedDomains\":[\"example.invalid\"]},\"tools\":[\"read\"]");
            case "credentials" -> json.replace("\"credentials\":[]", "\"credentials\":[\"secret\"]");
            case "scope" ->
                json.substring(0, json.length() - 1) + ",\"knowledge\":{\"scopes\":[{\"kind\":\"owner-global\"}]}}";
            case "exception" ->
                json.substring(0, json.length() - 1)
                        + ",\"knowledge\":{\"providerExceptions\":[{\"sourceId\":\"s\"}]}}";
            case "project" -> json.replace("\"project\":\"project\"", "\"project\":\"unknown\"");
            case "policy" -> json.replace("\"read-only\"", "\"unknown\"");
            case "route" -> json.replace("\"$p/m\"", "\"m\"");
            case "mode" -> json.replace("\"BUILD\"", "\"PLAN\"");
            case "reports" -> json.substring(0, json.length() - 1) + ",\"reports\":{\"enabled\":true}}";
            default -> throw new AssertionError(capability);
        });
        assertThrows(RuntimeException.class, () -> authority.authorize(catalog.get(), "review", changed, Map.of()));
        assertEquals(0, taskClients.get());
    }

    @Test
    void compositionRejectsTamperedProviderAndMissingCanonicalPin() {
        final var pin = authority.authorize(catalog.get(), "review", task, Map.of());
        final var tampered = new HashMap<>(pin.content());
        tampered.put(
                WorkerSessionPin.KEY,
                tampered.get(WorkerSessionPin.KEY).replace("\"model\":\"m\"", "\"model\":\"other\""));
        assertThrows(
                RuntimeException.class,
                () -> workers.qualify(spec(new AdmissionAuthority.Pin(pin.bindings(), tampered, pin.claims()), task)));
        tampered.put(WorkerSessionPin.KEY, pin.content().get(WorkerSessionPin.KEY));
        tampered.remove(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY);
        assertThrows(
                RuntimeException.class,
                () -> workers.qualify(spec(new AdmissionAuthority.Pin(pin.bindings(), tampered, pin.claims()), task)));
        catalog.set(new CoordinatorModels.Catalog("unrelated-edit", Map.of(), Map.of()));
        assertThrows(
                RuntimeException.class,
                () -> authority.revalidate(
                        spec(new AdmissionAuthority.Pin(pin.bindings(), tampered, pin.claims()), task)));
        assertEquals(0, taskClients.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"providerDigest", "configurationDigest", "model", "agentPrompt"})
    void catalogEditsNeverPermitReplacingAnyRetainedSessionDependency(final String dependency) {
        final var pin = authority.authorize(catalog.get(), "review", task, Map.of());
        final var admitted = spec(pin, task);
        final var values = new HashMap<>(pin.content());
        @SuppressWarnings("unchecked")
        final var session = (Map<String, Object>) mapper.fromString(Object.class, values.get(WorkerSessionPin.KEY));
        session.put(dependency, "changed");
        values.put(WorkerSessionPin.KEY, mapper.toString(session));
        final var tampered = new CoordinatorModels.RunSpec(
                admitted.taskId(),
                admitted.taskRevision(),
                admitted.configurationRevision(),
                admitted.task(),
                admitted.inputs(),
                values,
                admitted.claims(),
                admitted.admittedAt(),
                admitted.budget(),
                admitted.action(),
                admitted.text());
        catalog.set(new CoordinatorModels.Catalog("unrelated-edit", Map.of(), Map.of()));
        authority.revalidate(admitted);
        assertEquals(
                AdmissionRejection.Reason.CONFIGURATION_CHANGED,
                assertThrows(AdmissionRejection.class, () -> authority.revalidate(tampered))
                        .reason());
        assertEquals(pin.content(), admitted.pins());
        assertEquals(0, taskClients.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changedContextBlocksRequiredContinuationWithoutRefreshingHistoricalPins(final boolean required) {
        final var sources = new LearningSources(records, mapper);
        final var source = sources.registerRealSession(
                KnowledgeRecords.transaction(),
                records.revision(),
                new LearningSources.Setup("fixture-root", "1", knowledgePolicy, true, false),
                root,
                "fixture-session",
                "project",
                LearningSources.Purpose.FOREGROUND,
                new LearningSources.Exposure(List.of(), List.of(), "fixture-session", "turn", true));
        final var original = knowledge.current().values().iterator().next();
        final var supported = new BestieKnowledgeService.Document(
                original.id(),
                original.kind(),
                original.body(),
                original.scope(),
                original.applicability(),
                original.policy(),
                original.qualification(),
                false,
                BestieKnowledgeService.State.ACTIVE,
                original.evidence(),
                Map.of(source + "/record/fragment", "original-context"),
                "fixture-support");
        KnowledgePublicationTestSupport.publish(
                records,
                "supported-fixture",
                "supported-fixture",
                new BestieKnowledgeService.Publication("supported-fixture", List.of(supported)),
                Set.of());
        final var selectedTask = editTask(json -> json.substring(0, json.length() - 1)
                + ",\"knowledge\":{\"references\":[{\"kind\":\"memory\",\"id\":\"" + supported.id()
                + "\",\"required\":" + required + "}]}}");
        final var selected = authority.authorize(catalog.get(), "review", selectedTask, Map.of());
        final var admitted = spec(selected, selectedTask);
        final var retained = knowledge.loadPin(selected.content().get(BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY));
        authority.revalidate(admitted);
        knowledge.invalidateContext(source, Map.of());
        assertEquals(
                BestieKnowledgeService.State.CONTEXT_STALE,
                knowledge.current().get(supported.id()).state());
        if (required) {
            assertThrows(IllegalArgumentException.class, () -> authority.revalidate(admitted));
        } else {
            authority.revalidate(admitted);
        }
        knowledge.publish(
                "empty-reassessment",
                records.revision(),
                "empty-reassessment",
                List.of(),
                BestieKnowledgeService.Mode.AUTOMATIC,
                destination,
                Instant.now());
        if (required) {
            assertThrows(IllegalArgumentException.class, () -> authority.revalidate(admitted));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> authority.authorize(catalog.get(), "review", selectedTask, Map.of()));
        } else {
            authority.revalidate(admitted);
        }
        assertEquals(retained, knowledge.loadPin(retained.id()));
        assertEquals(0, taskClients.get());
    }

    @Test
    void executesOneRealAgentLoopWithPerRequestReservationAndQualifiedReadOnlyClosure() throws Exception {
        final var spec = spec(authority.authorize(catalog.get(), "review", task, Map.of()), task);
        final var operations = new ArrayList<String>();
        withControl(operations, control -> {
            final var completion = workers.execute(spec, Map.of(), control);
            assertEquals("Reviewed", completion.outcome().summary());
            assertTrue(completion.terminationQualified());
            assertTrue(completion.effectsResolved());
            assertThrows(IllegalArgumentException.class, () -> workers.execute(spec, Map.of(), control));
        });
        assertEquals(
                List.of("register", "request", "settle", "resources_closed"),
                operations.stream()
                        .filter(operation -> !"heartbeat".equals(operation))
                        .toList());
        assertEquals(1, taskClients.get());
        assertEquals(1, clientClosures.get());
    }

    @Test
    void revalidationDoesNotRecreateAMissingWorkspace() throws Exception {
        final var spec = spec(authority.authorize(catalog.get(), "review", task, Map.of()), task);
        final var workspace = root.resolve("tasks/review/workspace");
        Files.move(workspace, root.resolve("retained-workspace"));
        assertThrows(RuntimeException.class, () -> authority.revalidate(spec));
        assertFalse(Files.exists(workspace));
        assertTrue(Files.isDirectory(root.resolve("retained-workspace")));
        assertEquals(0, taskClients.get());
    }

    @Test
    void launcherArgvPinsRetryFlagsBeforeTheFusionWorkerCommand() {
        assertEquals(
                List.of(
                        "/java",
                        "-Djdk.httpclient.disableRetryConnect=true",
                        "-Djdk.httpclient.enableAllMethodRetry=false",
                        "-cp",
                        "/bestie.jar",
                        "io.yupiik.fusion.framework.api.main.CliLauncher",
                        "bestie",
                        "worker",
                        "--interactive",
                        "false"),
                BestieWorkerComposition.jvmCommand(Path.of("/java"), "/bestie.jar"));
        assertThrows(IllegalArgumentException.class, () -> BestieWorkerComposition.jvmCommand(Path.of("java"), "x"));
    }

    private TaskDefinition editTask(final UnaryOperator<String> edit) {
        final var json = mapper.toString(task);
        final var changed = edit.apply(json);
        assertNotEquals(json, changed);
        return mapper.fromString(TaskDefinition.class, changed);
    }

    private CoordinatorModels.RunSpec spec(final AdmissionAuthority.Pin pin, final TaskDefinition definition) {
        return new CoordinatorModels.RunSpec(
                "review",
                "task-v1",
                catalog.get().revision(),
                definition,
                Map.of(),
                pin.content(),
                pin.claims(),
                Instant.now().toString(),
                null,
                "agent-task",
                null);
    }

    private void importMemory(final String text) {
        knowledge.importMarkdown(
                KnowledgeRecords.transaction(),
                records.revision(),
                new BestieKnowledgeService.TrustedImport(
                        "human", "source", BestieKnowledgeService.Kind.MEMORY, "project", text, "Review workspace."),
                knowledgePolicy,
                destination,
                Instant.now());
    }

    private void withControl(final List<String> operations, final Consumer<WorkerControl> test) throws Exception {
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
                        final var receipt = request.operation() == WorkerProtocol.Operation.SETTLE
                                || request.operation() == WorkerProtocol.Operation.RESOURCES_CLOSED;
                        // Acknowledge the runtime's local closure claim, not a backend-wide witness.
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
                                        null,
                                        null),
                                output);
                    }
                }
                return null;
            });
            try (final var control = new WorkerControl(
                    mapper,
                    new WorkerProtocol.Launch(1, socket.toString(), "credential", "boot", "run", "attempt", 1, 0),
                    Clock.systemUTC())) {
                control.register();
                test.accept(control);
            }
            serving.get(5, TimeUnit.SECONDS);
        } finally {
            Files.deleteIfExists(socket);
        }
    }
}
