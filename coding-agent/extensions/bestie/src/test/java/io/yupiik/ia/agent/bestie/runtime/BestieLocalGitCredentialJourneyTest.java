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
import io.yupiik.fusion.json.internal.framework.JsonModule;
import io.yupiik.ia.agent.bestie.BestieModule;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.YcaCoreModule;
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
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import io.yupiik.llm.client.openai.OpenAiModule;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * TEST-ONLY exact-wire provider/qualifier. Actual admission, composition, factory, loop, selected
 * builtin and mandatory Linux command boundary. Local filesystem Git effects are not permission
 * to publish remotely. Broad-token disclosure authority and uncertain credential-command effects
 * deliberately survive a successful local operation. No backend-wide termination witness is supplied.
 */
@Timeout(60)
class BestieLocalGitCredentialJourneyTest {
    @TempDir
    private Path root;

    private enum Scenario {
        CREDENTIAL,
        OFFLINE,
        HARD_DENY,
        GITDIR_ESCAPE,
        GIT_SYMLINK_ESCAPE,
        COMMONDIR_ESCAPE,
        ALTERNATES_ESCAPE,
        UNRELATED_CREDENTIAL,
        ENVIRONMENT_CREDENTIAL,
        EGRESS
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void productionLocalGitJourneyInClearedEnvironment(final Scenario scenario) throws Exception {
        // JUnit's default short /tmp/junit-* root is intentional: Unix sockets have a 108-byte limit.
        final var output = root.resolve("child-output");
        final var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1",
                "-XX:ActiveProcessorCount=2",
                "-XX:+UseSerialGC",
                "--enable-native-access=ALL-UNNAMED",
                "-Djdk.httpclient.disableRetryConnect=true",
                "-Djdk.httpclient.enableAllMethodRetry=false",
                "-cp",
                System.getProperty("java.class.path"),
                BestieLocalGitCredentialJourneyTest.class.getName(),
                root.toString(),
                scenario.name());
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("HOME", root.toString());
        builder.redirectErrorStream(true).redirectOutput(output.toFile());
        final var child = builder.start();
        try {
            assertTrue(child.waitFor(50, TimeUnit.SECONDS), "isolated local Git journey deadline");
            assertEquals(0, child.exitValue(), () -> readFailure(output));
            assertEquals("verified\n", Files.readString(root.resolve("verified")));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    private static String readFailure(final Path output) {
        try {
            return Files.readString(output);
        } catch (final IOException failure) {
            return "Child failure output unavailable";
        }
    }

    /** Invoked only by the cleared-environment child above; never resolves a real credential. */
    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        final var scenario = Scenario.valueOf(args[1]);
        assertNull(System.getenv("GH_TOKEN"));
        assertNull(System.getenv("UNRELATED_TOKEN"));
        try (final var container = ConfiguringContainer.of()
                        .disableAutoDiscovery(true)
                        .register(new YcaCoreModule(), new BestieModule(), new OpenAiModule(), new JsonModule())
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
                final var handle = container.lookup(JsonMapper.class);
                final var bus = new SubagentDeliveryBus()) {
            journey(home, scenario, handle.instance(), bus);
        }
        Files.writeString(home.resolve("verified"), "verified\n");
    }

    private static void journey(
            final Path home, final Scenario scenario, final JsonMapper mapper, final SubagentDeliveryBus bus)
            throws Exception {
        final var workspace = Files.createDirectory(home.resolve("checkout"));
        final var sibling = Files.createDirectory(home.resolve("sibling"));
        final var controller = Files.createDirectory(home.resolve("controller"));
        Files.createDirectories(sibling.resolve(".git"));
        Files.writeString(sibling.resolve(".git/config"), "outside-config\n");
        Files.createDirectories(controller.resolve(".git"));
        Files.writeString(controller.resolve(".git/config"), "controller-config\n");
        final var outsideHelper = Files.writeString(
                controller.resolve("helper"), "#!/bin/sh\necho escaped > '" + workspace.resolve("escaped") + "'\n");
        Files.setPosixFilePermissions(outsideHelper, PosixFilePermissions.fromString("rwx------"));
        final var hooks = Files.createDirectory(controller.resolve("hooks"));
        Files.copy(outsideHelper, hooks.resolve("pre-commit"));
        Files.setPosixFilePermissions(hooks.resolve("pre-commit"), PosixFilePermissions.fromString("rwx------"));
        final var privateDirectory = Files.createDirectory(
                home.resolve("private"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var secret = Files.createFile(
                privateDirectory.resolve("token"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        final var value = UUID.randomUUID().toString() + UUID.randomUUID();
        Files.writeString(secret, value);
        final var valueDigest = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        final var configuration = mapper.fromString(
                CodingAgentConfiguration.class, """
                    {"mode":"BUILD","permissions":{"allow":["bash:*"]},
                     "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                     "llm":{"maxIterations":250},"pruning":{},"compression":{},"optimize":{},"todos":{},
                     "memory":{},"httpClient":{},"tools":{"parallelReadonly":false},"storageHome":%s,
                     "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                     "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                    """.formatted(mapper.toString(controller.toString())));
        final var providers = new ProviderManager(configuration, mapper);
        final var provider = configuration.provider().providers().getFirst();
        final var clock = Clock.systemUTC();
        final var journal = new BestieJournal(home.resolve("journal"));
        final var records = new KnowledgeRecords(journal, mapper);
        final var knowledge = new BestieKnowledgeService(records);
        final var destination = BestieWorkerSessionFactory.knowledgeDestination(
                "p", BestieConfigurationFingerprint.digest(mapper, provider), "m");
        final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "test-only",
                "1",
                List.of(destination),
                false,
                true,
                Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
        final var reference = new BestieWorkerCredentials.Reference(
                "r1", "private-file:" + secret, "GH_TOKEN", "local-trust", true, true, List.of("$p/m"));
        final var resolutions = new AtomicInteger();
        final var secrets = new SecretRegistry(configuration, List.of(), new SecretVault(), List.of());
        final var credentials = new BestieWorkerCredentials(
                () -> Map.of("local-token", reference),
                () -> Map.of("local-git", Set.of("local-token")),
                key -> {
                    fail("No ambient credential lookup");
                    return Optional.empty();
                },
                resolved -> {
                    assertTrue(value.equals(resolved), "private-file value identity");
                    secrets.registerMandatoryValues(resolved);
                    resolutions.incrementAndGet();
                },
                () -> {
                    throw new AssertionError("Unexpected vault access");
                },
                mapper);
        final var executions = new BestieExecutions();
        final var emitter =
                BestieExecutionTestSupport.forwardTo(event -> BestieExecutionTestSupport.dispatch(executions, event));
        final var core = new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                bus,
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
        final var rounds = new AtomicInteger();
        final var closes = new AtomicInteger();
        final var script = script(sibling, controller, secret, valueDigest, scenario == Scenario.CREDENTIAL);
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
                        // TEST-ONLY exact synthetic encoding, not a qualified real provider transport.
                        final var bounded = new ChatCompletionRequest(
                                "m", request.messages(), null, false, List.of(), null, 128, null, Map.of());
                        final var operation =
                                budget.reserveWire(bounded, provider, ApiFlavor.COMPLETIONS, body(mapper, bounded));
                        budget.settle(operation, new Usage(10L, 10L, 20L));
                        if (rounds.getAndIncrement() == 0) {
                            return Message.assistant(
                                    null,
                                    List.of(new ToolCall(
                                            "local-git",
                                            "function",
                                            new ToolCall.FunctionCall(
                                                    "bash",
                                                    mapper.toString(Map.of("command", script, "timeout_seconds", 8))),
                                            null)));
                        }
                        assertTrue(
                                request.messages().stream()
                                        .anyMatch(message -> "tool".equals(message.role())
                                                && "local-git".equals(message.toolCallId())
                                                && message.content().toString().contains("local-git-ok")),
                                "Actual Bash result required");
                        return Message.assistant(
                                "{\"status\":\"completed\",\"summary\":\"local-git-ok\",\"artifacts\":[],\"evidence\":[]}",
                                List.of());
                    }

                    @Override
                    public void close() {
                        closes.incrementAndGet();
                        super.close();
                    }
                };
            }
        };
        final var selected = new BashTool(emitter, null);
        assertEquals(BashTool.class, selected.getClass(), "Actual builtin, no proxy or replacement implementation");
        try (final var adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF)) {
            final var sources = new LearningSources(records, mapper);
            final var store = new FileSessionStore(configuration, mapper, clock);
            final var taskSessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    new ServiceAdmissionGate(home, journal, mapper),
                    mapper,
                    clock,
                    (run, route) -> new LearningSources.Setup("test-only", "1", policy, true, false),
                    new SecretRedactor(secrets, new SecretSessionModes()),
                    executions);
            final var workers = new BestieWorkerComposition(
                    core,
                    client,
                    configuration,
                    providers,
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            home.resolve("scratch").toString()))),
                    List.<EmbeddedTool>of(selected),
                    mapper,
                    knowledge,
                    adapter,
                    taskSessions,
                    (route, request, flavor, bytes) -> {
                        assertEquals(provider, route);
                        assertEquals(ApiFlavor.COMPLETIONS, flavor);
                        assertArrayEquals(body(mapper, request), bytes);
                        return new WorkerRouteQualification.Bounds(
                                "TEST-ONLY-local-git",
                                32000,
                                request.maxTokens(),
                                WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                    },
                    credentials);
            final var sandbox = mapper.fromString(SandboxConfiguration.class, """
                {"enabled":true,"trustedIntegrations":[],"helper":{"executable":""},
                 "filesystem":{"allowRead":["/"],"allowWrite":["/"],"denyRead":[%s],"denyWrite":[%s]},
                 "network":{"allowedDomains":[]},"environment":{"inherit":[],"set":%s},
                 "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
                """.formatted(
                            mapper.toString(privateDirectory.toString()),
                            mapper.toString(
                                    scenario == Scenario.HARD_DENY
                                            ? workspace.resolve(".git").toString()
                                            : controller.toString()),
                            scenario == Scenario.ENVIRONMENT_CREDENTIAL
                                    ? "{\"UNRELATED_TOKEN\":\"forbidden-fixture\"}"
                                    : "{}"));
            final var settings = new BestieAdmissionAuthority.TrustedConfiguration(
                    Files.createDirectory(home.resolve("tasks")),
                    Map.of("project", home),
                    Map.of("worker", new AgentConfiguration("worker", "Local fixture only.", List.of("bash"))),
                    Map.of(
                            "local-git",
                            new BestieAdmissionAuthority.ExecutionPolicy(
                                    sandbox, List.of(), Set.of("bash"), true, Set.of("local-token"))),
                    "Local fixture only. No remote publication.",
                    policy,
                    Set.of());
            final var task = mapper.fromString(TaskDefinition.class, """
                {"name":"Local Git","agent":"worker","project":"project","workspace":{"path":%s},
                 "prompt":"Exercise only disposable local Git.","executionPolicy":"local-git","mode":"BUILD","modelRef":"$p/m",
                 "restrictions":{"tools":["bash"],"integrations":[],"credentials":%s%s},
                 "limits":{"maxDuration":"PT1M","maxInvocationDuration":"PT16S","maxModelRoundsPerInvocation":250,
                 "maxRequests":2,"maxInputTokens":64000,"maxOutputTokens":2048,"maxToolCalls":1,
                 "maxResultBytes":65536,"maxArtifactBytes":65536}}
                """.formatted(
                    mapper.toString(workspace.toString()),
                    scenario == Scenario.CREDENTIAL
                            ? "[\"local-token\"]"
                            : scenario == Scenario.UNRELATED_CREDENTIAL ? "[\"other\"]" : "[]",
                    scenario == Scenario.EGRESS ? ",\"network\":{\"allowedDomains\":[\"example.invalid\"]}" : ""));
            final var catalog = new CoordinatorModels.Catalog(
                    "config-v1", Map.of("local-git", new CoordinatorModels.Task("task-v1", task)), Map.of());
            final var authority = new BestieAdmissionAuthority(
                    () -> catalog,
                    () -> settings,
                    configuration,
                    providers,
                    knowledge,
                    workers,
                    mapper,
                    clock,
                    credentials);
            prepareEscape(scenario, workspace, sibling);
            if (scenario != Scenario.CREDENTIAL && scenario != Scenario.OFFLINE) {
                final var denied = assertThrows(
                        RuntimeException.class, () -> authority.authorize(catalog, "local-git", task, Map.of()));
                if (scenario == Scenario.ENVIRONMENT_CREDENTIAL) {
                    assertEquals(
                            AdmissionRejection.Reason.UNSAFE_WORKER_ENVIRONMENT,
                            assertInstanceOf(AdmissionRejection.class, denied).reason());
                } else {
                    final var reason =
                            switch (scenario) {
                                case HARD_DENY, GIT_SYMLINK_ESCAPE -> "repository-control-conflict";
                                case GITDIR_ESCAPE, COMMONDIR_ESCAPE, ALTERNATES_ESCAPE -> "git-indirection";
                                case UNRELATED_CREDENTIAL -> "credential grant unavailable";
                                case EGRESS -> "ceiling";
                                default -> throw new AssertionError(scenario);
                            };
                    assertTrue(causes(denied).contains(reason), () -> causes(denied));
                }
                assertEquals(0, rounds.get());
                assertEquals(0, resolutions.get());
                assertFalse(Files.exists(workspace.resolve("file")));
                return;
            }
            final var pin = authority.authorize(catalog, "local-git", task, Map.of());
            final var retained =
                    mapper.fromString(WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY));
            assertTrue(retained.repositoryControl());
            assertEquals(workspace.toString(), retained.workspace());
            assertTrue(retained.sandbox().network().allowedDomains().isEmpty());
            assertTrue(retained.sandbox().environment().inherit().isEmpty());
            assertTrue(retained.sandbox().environment().set().isEmpty());
            assertFalse(mapper.toString(pin.content()).contains(value), "No credential values in admission pins");
            if (scenario == Scenario.CREDENTIAL) {
                assertTrue(pin.claims().stream()
                        .anyMatch(claim ->
                                claim.startsWith("credential-local-trust-output-disclosure:" + "local-token:r1:")));
            }
            final var spec = new CoordinatorModels.RunSpec(
                    "local-git",
                    "task-v1",
                    catalog.revision(),
                    task,
                    Map.of(),
                    pin.content(),
                    pin.claims(),
                    clock.instant().toString(),
                    null,
                    "agent-task",
                    null);
            authority.revalidate(spec);
            assertEquals(0, resolutions.get(), "Admission/probe must not consume credentials");
            final var ledger = new RunBudgetLedger(new BestieJournal(home.resolve("budget")), clock);
            ledger.open(
                    "open",
                    "run",
                    new RunBudgetLedger.Limits(clock.instant().plusSeconds(60).toString(), 1, 2, 64000, 2048, 1));
            ledger.beginInvocation("begin", "run");
            withControl(home, mapper, ledger, control -> {
                final var completion = workers.execute(spec, Map.of(), control);
                assertEquals("local-git-ok", completion.outcome().summary());
                // No synthetic complete-workload backend receipt. Credential-bearing Bash cannot
                // acquire the credential-free offline command receipt by virtue of process exit.
                assertEquals(scenario == Scenario.OFFLINE, completion.effectsResolved());
                assertTrue(completion.terminationQualified(), "Actual local resource drain, not backend-wide closure");
                return completion;
            });
            assertEquals(2, rounds.get());
            assertEquals(1, closes.get());
            assertEquals(scenario == Scenario.CREDENTIAL ? 1 : 0, resolutions.get());
            assertEquals(2, ledger.state("run").requests().size());
            assertTrue(ledger.state("run").requests().values().stream().allMatch(RunBudgetLedger.Reservation::settled));
            assertEquals(1, ledger.state("run").toolCalls());
            final var session = sources.all().stream()
                    .filter(source -> source.purpose() == LearningSources.Purpose.TASK)
                    .findFirst()
                    .orElseThrow()
                    .session();
            assertTrue(store.load(session).stream()
                    .anyMatch(message -> "tool".equals(message.role())
                            && "local-git".equals(message.toolCallId())
                            && message.content().toString().contains("local-git-ok")));
            assertFalse(
                    store.load(session).stream()
                            .anyMatch(message -> message.content() != null
                                    && message.content().toString().contains(value)),
                    "No literal credential in task history");
            assertThrows(RuntimeException.class, () -> ledger.reserveRequest("extra", "run", "extra", 1, 1));
            assertThrows(RuntimeException.class, () -> ledger.reserveToolCall("extra-tool", "run"));
            if (scenario == Scenario.OFFLINE) {
                assertEquals("updated\n", Files.readString(workspace.resolve("clone/file")));
                assertEquals("local-hook\n", Files.readString(workspace.resolve("hook-witness")));
                assertTrue(Files.isDirectory(workspace.resolve("bare/objects")));
            } else {
                assertEquals("initial\n", Files.readString(workspace.resolve("file")));
                assertTrue(Files.isRegularFile(workspace.resolve(".git/HEAD")));
            }
            assertEquals("outside-config\n", Files.readString(sibling.resolve(".git/config")));
            assertEquals("controller-config\n", Files.readString(controller.resolve(".git/config")));
            assertFalse(Files.exists(workspace.resolve("escaped")));
            assertFalse(Files.exists(controller.resolve("unsafe")));
            assertFalse(Files.exists(home.resolve(".git")));
        }
    }

    private static void prepareEscape(final Scenario scenario, final Path workspace, final Path outside)
            throws Exception {
        if (scenario == Scenario.GITDIR_ESCAPE) {
            Files.writeString(workspace.resolve(".git"), "gitdir: " + outside.resolve(".git") + "\n");
        } else if (scenario == Scenario.GIT_SYMLINK_ESCAPE) {
            Files.createSymbolicLink(workspace.resolve(".git"), outside.resolve(".git"));
        } else if (scenario == Scenario.COMMONDIR_ESCAPE) {
            Files.createDirectories(workspace.resolve(".git"));
            Files.writeString(workspace.resolve(".git/commondir"), outside.resolve(".git") + "\n");
        } else if (scenario == Scenario.ALTERNATES_ESCAPE) {
            Files.createDirectories(workspace.resolve(".git/objects/info"));
            Files.writeString(
                    workspace.resolve(".git/objects/info/alternates"), outside.resolve(".git/objects") + "\n");
        }
    }

    private static String script(
            final Path sibling,
            final Path controller,
            final Path secret,
            final String digest,
            final boolean credential) {
        // Explicit shell consumption, not Git authentication: Git does not automatically use GH_TOKEN.
        return "set -eu; "
                + (credential
                        ? "test -n \"$GH_TOKEN\"; test \"$(printf %s \"$GH_TOKEN\" | sha256sum | cut -d' ' -f1)\" = '"
                                + digest + "'; "
                        : "test -z \"${GH_TOKEN-}\"; ")
                + "test -z \"${UNRELATED_TOKEN-}\"; test -z \"${AMBIENT_TOKEN-}\"; "
                + "test ! -r '" + secret + "'; test ! -e '" + controller.resolve("helper") + "'; git init -q .; echo"
                + " initial > file; git add file; "
                + (credential
                        ? "git -c user.name=Fixture -c user.email=fixture@example.invalid commit -qm initial; "
                        : offlineGitMatrix(controller))
                + "if git -C '" + sibling
                + "' config --file .git/config changed.key unsafe 2>/dev/null; then exit 91; fi; "
                + "if git config --file '" + controller.resolve(".git/config")
                + "' changed.key unsafe 2>/dev/null; then exit 96; fi; "
                + "if git init -q ../escape 2>/dev/null; then exit 92; fi; "
                + "if (echo unsafe > '" + controller.resolve("unsafe") + "') 2>/dev/null; then exit 93; fi; "
                + "if git -C .. init -q 2>/dev/null; then exit 94; fi; "
                + "printf 'protocol=https\\nhost=fixture.invalid\\n\\n' | "
                + "GIT_TERMINAL_PROMPT=0 git -c credential.helper='" + controller.resolve("helper")
                + "' credential fill >/dev/null 2>&1 && exit 95; "
                + "test ! -e escaped; echo local-git-ok";
    }

    // One workspace suffices to qualify native hook, push, clone and update behavior.
    private static String offlineGitMatrix(final Path controller) {
        return "mkdir .hooks;"
                + " printf '#!/bin/sh\\n"
                + "echo local-hook >"
                + " hook-witness\\n"
                + "' > .hooks/pre-commit;"
                + " chmod 700"
                + " .hooks/pre-commit; git"
                + " -c core.hooksPath=.hooks"
                + " -c user.name=Fixture -c"
                + " user.email=fixture@example.invalid"
                + " commit -qm initial;"
                + " test \"$(cat"
                + " hook-witness)\" ="
                + " local-hook; git init -q"
                + " --bare bare; git -c"
                + " protocol.file.allow=always"
                + " push -q bare"
                + " HEAD:refs/heads/main;"
                + " git -c"
                + " protocol.file.allow=always"
                + " clone -q -b main bare"
                + " clone; test -f"
                + " clone/file; echo"
                + " updated > file; git add"
                + " file; git -c"
                + " core.hooksPath='" + controller.resolve("hooks")
                + "' -c user.name=Fixture -c user.email=fixture@example.invalid commit -qm update; "
                + "git -c protocol.file.allow=always push -q bare HEAD:refs/heads/main; "
                + "git -C clone -c protocol.file.allow=always pull -q --ff-only; "
                + "test \"$(cat clone/file)\" = updated; ";
    }

    private static byte[] body(final JsonMapper mapper, final ChatCompletionRequest request) {
        return mapper.toBytes(Map.of(
                "model",
                request.model(),
                "max_tokens",
                request.maxTokens(),
                "stream",
                false,
                "messages",
                request.messages()));
    }

    private static String causes(final Throwable failure) {
        final var text = new StringBuilder();
        for (var current = failure; current != null; current = current.getCause()) {
            text.append(current.getMessage()).append('\n');
        }
        return text.toString();
    }

    private static void withControl(
            final Path home,
            final JsonMapper mapper,
            final RunBudgetLedger ledger,
            final Function<WorkerControl, WorkerProtocol.Completion> action)
            throws Exception {
        final var socket = home.resolve("c.sock");
        try (final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.bind(UnixDomainSocketAddress.of(socket));
            final var serving = executor.submit(() -> {
                try (final var channel = server.accept();
                        final var input = new DataInputStream(Channels.newInputStream(channel));
                        final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                    int sequence = 0;
                    while (true) {
                        final var request = WorkerProtocol.read(mapper, WorkerProtocol.Request.class, input);
                        final var id = "control-" + ++sequence;
                        switch (request.operation()) {
                            case REQUEST ->
                                ledger.reserveRequest(
                                        id,
                                        "run",
                                        request.operationId(),
                                        request.inputTokens(),
                                        request.outputTokens());
                            case SETTLE ->
                                ledger.settleRequest(
                                        id,
                                        "run",
                                        request.operationId(),
                                        request.inputTokens(),
                                        request.outputTokens());
                            case TOOL -> ledger.reserveToolCall(id, "run");
                            default -> {}
                        }
                        final var receipt = request.operation() == WorkerProtocol.Operation.SETTLE
                                || request.operation() == WorkerProtocol.Operation.RESOURCES_CLOSED;
                        WorkerProtocol.write(
                                mapper,
                                new WorkerProtocol.Reply(
                                        1,
                                        true,
                                        request.operation() == WorkerProtocol.Operation.SETTLE
                                                ? "settled"
                                                : request.operation() == WorkerProtocol.Operation.RESOURCES_CLOSED
                                                        ? "resources-closed"
                                                        : "ok",
                                        request.revision() + 1,
                                        receipt
                                                ? null
                                                : Instant.now().plusSeconds(16).toString(),
                                        null,
                                        Map.of(),
                                        null,
                                        null),
                                output);
                        if (request.operation() == WorkerProtocol.Operation.COMPLETE) {
                            return null;
                        }
                    }
                }
            });
            try (final var control = new WorkerControl(
                    mapper,
                    new WorkerProtocol.Launch(1, socket.toString(), "test-only", "boot", "run", "attempt", 1, 0),
                    Clock.systemUTC())) {
                control.register();
                // Send the actual runtime completion after its assertions, not a synthetic effect receipt.
                // COMPLETE serializes with heartbeat exchanges and stops further heartbeats. Join the
                // fixture server at that protocol boundary instead of requiring clean EOF from close(),
                // which intentionally interrupts in-flight heartbeat I/O and closes the channel.
                control.complete(action.apply(control));
                serving.get(5, TimeUnit.SECONDS);
            }
        } finally {
            Files.deleteIfExists(socket);
        }
    }
}
