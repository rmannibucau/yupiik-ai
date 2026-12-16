/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.SystemdCredentialUnlock;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionInvocationEvidence;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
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
import java.time.Clock;
import java.time.Instant;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Actual empty-environment JVM, admission, worker factory, Bash and bundled mandatory Linux helper.
 * Synthetic exact-wire model fixture only: no provider, network or remote authority qualification.
 */
@Timeout(60)
class BestieEnvironmentSecretTest {
    @TempDir
    private Path root;

    @Test
    void admissionFactoryLaunchAndSameValueRotationDeleteFenceOldPins() throws Exception {
        runChild(false);
    }

    @Test
    void taskEnvironmentThroughMandatorySandboxAndDurableRedaction() throws Exception {
        runChild(true);
    }

    @Test
    void rootChildrenAndInvocationLocatorsUseOnlySanitizedEvidence() throws Exception {
        try (final var container = ConfiguringContainer.of()
                        .register(new FusionModule() {
                            @Override
                            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                return (runtime, bean) -> bean.type()
                                                .getTypeName()
                                                .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                        || bean.type() == JsonMapper.class
                                        || bean.type() == Configuration.class
                                        || bean.type() == Emitter.class;
                            }

                            @Override
                            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                return (runtime, listener) -> false;
                            }
                        })
                        .start();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var directory = root.toRealPath();
            final var configuration = mapper.fromString(
                    CodingAgentConfiguration.class,
                    mapper.toString(Map.of(
                            "storageHome",
                            directory.toString(),
                            "workingDir",
                            directory.toString(),
                            "memory",
                            Map.of("mode", "AUTO"),
                            "skills",
                            Map.of("enabled", false))));
            final var clock = Clock.systemUTC();
            final var journal = new BestieJournal(directory.resolve("state/journal"));
            final var records = new KnowledgeRecords(journal, mapper);
            final var sources = new LearningSources(records, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            final var gate = new ServiceAdmissionGate(directory, journal, mapper);
            final var store = new FileSessionStore(configuration, mapper, clock);
            final var destination = new KnowledgePolicy.Destination("test", "exact-provider");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            final var registry = new SecretRegistry(null, List.of(), null, List.of());
            final var redactor = new SecretRedactor(registry, null);
            try (final var adapter = new BestieKnowledgeAdapter(
                    configuration, knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF)) {
                final var pin = knowledge.pin(
                        KnowledgeRecords.transaction(),
                        "task-pin",
                        directory.toString(),
                        "",
                        destination,
                        Set.of(),
                        24000,
                        clock.instant());
                final var bound = adapter.bind(pin, directory, "admitted", "invocation", policy, null);
                final var task = mapper.fromString(
                        TaskDefinition.class,
                        mapper.toString(Map.of("project", directory.toString(), "modelRef", "$p/m")));
                final var spec = new CoordinatorModels.RunSpec(
                        "task",
                        "1",
                        "1",
                        task,
                        Map.of(),
                        Map.of(),
                        List.of(),
                        clock.instant().toString(),
                        null,
                        "agent-task",
                        "");
                final var sessions = new BestieTaskSessions(
                        records,
                        knowledge,
                        sources,
                        store,
                        gate,
                        mapper,
                        clock,
                        (run, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                        redactor);
                Files.writeString(
                        directory.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":true}}}");
                final var profile = new BestieProductProfile(
                        directory.resolve("ordinary"),
                        directory.resolve("ordinary/configuration.json"),
                        directory,
                        directory.resolve("configuration.json"));
                final var children = new BestieChildSessions(
                        records,
                        knowledge,
                        sources,
                        store,
                        mapper,
                        clock,
                        new BestieConfigurationService(
                                profile,
                                mapper,
                                new BestieRuntimeConfiguration(
                                        configuration.storageHome(), configuration.memory(), configuration.skills())),
                        profile);
                final var settings = new ChatSettings("p", "m", null, null);
                // Discovered after constructing the boundary, with characters escaped by JSON serialization.
                final var secret = "runtime-\"inventory\\secret\n" + UUID.randomUUID();
                try (final var session = sessions.open(spec, bound, settings, () -> true)) {
                    registry.registerMandatoryValues(secret);
                    final var text = "visible " + secret;
                    session.evidenceAppender(session.id()).accept(SessionEntry.of(1, "user", text, null, null));
                    final var child = session.child("runtime-child", "child-turn", "untrusted-policy");
                    try (final var history = children.open(new SubagentSessionHook.Origin(
                            session.id(),
                            "runtime-child",
                            "child-turn",
                            directory,
                            settings,
                            CanonicalKnowledgeAccess.Selection.canonicalRequired(child)))) {
                        history.append(SessionEntry.of(2, "user", text, null, null));
                        history.append(SessionEntry.of(
                                3,
                                "assistant",
                                "visible",
                                List.of(new ToolCall(
                                        "call",
                                        "function",
                                        new ToolCall.FunctionCall("bash", mapper.toString(Map.of("command", text))),
                                        null)),
                                null));
                        history.append(SessionEntry.of(4, "tool", text, null, "call", "bash"));
                        history.append(new SessionEntry(
                                5,
                                null,
                                null,
                                null,
                                null,
                                null,
                                "display",
                                Map.of("nested", List.of(Map.of(secret, text)))));
                        final var grandchild = child.child("runtime-grandchild", "grand-turn", "untrusted-policy");
                        try (final var nested = children.open(new SubagentSessionHook.Origin(
                                "runtime-child",
                                "runtime-grandchild",
                                "grand-turn",
                                directory,
                                settings,
                                CanonicalKnowledgeAccess.Selection.canonicalRequired(grandchild)))) {
                            nested.append(SessionEntry.of(6, "user", text, null, null));
                            ((SessionInvocationEvidence) child)
                                    .appendInvocation(
                                            new AgentEvent.SubagentInvocationChanged(
                                                    "succeeded",
                                                    1,
                                                    false,
                                                    text,
                                                    "runtime-child",
                                                    "grand-turn",
                                                    text,
                                                    directory),
                                            "runtime-grandchild");
                        }
                        session.appendInvocation(
                                new AgentEvent.SubagentInvocationChanged(
                                        "succeeded", 1, false, text, session.id(), "child-turn", text, directory),
                                "runtime-child");
                    }
                }
                final var safeDigest = LearningSources.recordDigest("user", "visible [redacted]");
                final var rawDigest = LearningSources.recordDigest("user", "visible " + secret);
                assertEquals(3, sources.all().size(), "Root, child and nested child all produced evidence");
                for (final var source : sources.all()) {
                    assertTrue(source.boundaries().containsKey(safeDigest), "Sanitized exposure digest required");
                    assertFalse(source.boundaries().containsKey(rawDigest), "No plaintext exposure digest");
                    final var transcript = Files.readString(store.path(source.session()));
                    assertFalse(transcript.contains("runtime-"));
                    assertFalse(mapper.toString(store.load(source.session())).contains("inventory"));
                    for (final var line : transcript.lines().toList()) {
                        final var entry = mapper.fromString(SessionEntry.class, line);
                        if ("subagent-invocation-changed".equals(entry.event())) {
                            assertEquals("visible [redacted]", entry.others().get("summary"));
                            final var digest = LearningSources.recordDigest("event-v1", mapper.toString(entry));
                            final var locator = records.latest(
                                            "invocation-cleanup", digest, LearningSources.InvocationLocator.class)
                                    .orElseThrow();
                            assertEquals(
                                    digest, locator.eventDigest(), "Cleanup locator matches sanitized durable event");
                        }
                        if (entry.toolCalls() != null && !entry.toolCalls().isEmpty()) {
                            assertEquals(
                                    "visible [redacted]",
                                    mapper.fromString(
                                                    Map.class,
                                                    entry.toolCalls()
                                                            .getFirst()
                                                            .function()
                                                            .arguments())
                                            .get("command"));
                        }
                    }
                }
                assertEquals(2, records.entries("invocation-cleanup").size());
                journal.checkpoint();
                try (final var files = Files.walk(directory.resolve("state/journal"))) {
                    for (final var file : files.filter(Files::isRegularFile).toList()) {
                        assertFalse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains("inventory"));
                    }
                }
            }
        }
    }

    private void runChild(final boolean verifyTranscript) throws Exception {
        final var output = root.resolve("child-output");
        final var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-XX:ActiveProcessorCount=14",
                "-cp",
                System.getProperty("java.class.path"),
                BestieEnvironmentSecretTest.class.getName(),
                root.toString(),
                Boolean.toString(verifyTranscript));
        builder.environment().clear();
        builder.redirectErrorStream(true).redirectOutput(output.toFile());
        final var child = builder.start();
        try {
            assertTrue(child.waitFor(50, TimeUnit.SECONDS), "isolated environment journey deadline");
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
        assertTrue(System.getenv().isEmpty(), "Child starts with an actually empty environment");
        assertNull(System.getenv("GH_TOKEN"));
        assertNull(System.getenv("UNRELATED_TOKEN"));
        try (final var container = ConfiguringContainer.of()
                        .register(new FusionModule() {
                            @Override
                            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                return (runtime, bean) -> bean.type()
                                                .getTypeName()
                                                .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                        || bean.type() == JsonMapper.class
                                        || bean.type() == Configuration.class
                                        || bean.type() == Emitter.class;
                            }

                            @Override
                            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                return (runtime, listener) -> false;
                            }
                        })
                        .start();
                final var handle = container.lookup(JsonMapper.class);
                final var bus = new SubagentDeliveryBus()) {
            journey(home, handle.instance(), bus, Boolean.parseBoolean(args[1]));
        }
        Files.writeString(home.resolve("verified"), "verified\n");
    }

    private static void journey(
            final Path home, final JsonMapper mapper, final SubagentDeliveryBus bus, final boolean verifyTranscript)
            throws Exception {
        final var workspace = Files.createDirectory(home.resolve("checkout"));
        final var controller = Files.createDirectory(home.resolve("controller"));
        final var privateDirectory = Files.createDirectory(
                home.resolve("private"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var delivery = Files.createFile(
                privateDirectory.resolve("password"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(delivery, "synthetic-delivered-password\n");
        final var value = "synthetic-environment-only-secret-" + UUID.randomUUID();
        final var registry = new SecretRegistry(null, List.of(), null, List.of());
        final var redactor = new SecretRedactor(registry, null);
        final var vaultHome = Files.createDirectory(
                privateDirectory.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var vault = new Pkcs12Vault(
                vaultHome, new SystemdCredentialUnlock(delivery), new VaultUnlock.Policy(false), () -> {})) {
            vault.management()
                    .put("TOKEN", value.toCharArray(), vault.management().list().revision());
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
                    "r1", "${secrets.TOKEN}", "APP_TOKEN", "local-trust", true, true, List.of("$p/m"));
            final var resolutions = new AtomicInteger();
            final var credentials = new BestieWorkerCredentials(
                    () -> Map.of("environment-token", reference),
                    () -> Map.of("environment", Set.of("environment-token")),
                    key -> {
                        fail("No ambient credential lookup");
                        return Optional.empty();
                    },
                    resolved -> {
                        assertTrue(value.equals(resolved), "Vault value identity");
                        registry.registerMandatoryValues(resolved);
                        resolutions.incrementAndGet();
                    },
                    () -> vault,
                    mapper);
            final Emitter emitter = new Emitter() {
                @Override
                public <T> void emit(final T event) {
                    /* Never log credentials, argv, events or pins. */
                }
            };
            final var core = new SessionRuntimeFactory(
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
                    redactor,
                    null);
            final var rounds = new AtomicInteger();
            final var closes = new AtomicInteger();
            final var script = "set -eu; test -n \"$APP_TOKEN\"; "
                    + "/bin/cat /proc/$$/cmdline > argv-witness; "
                    + "test ! -r '" + delivery + "'; test ! -r '" + vaultHome.resolve("vault.p12") + "'; "
                    + "test -z \"${GH_TOKEN-}\"; test -z \"${UNRELATED_TOKEN-}\"; "
                    + "printf '%s' \"$APP_TOKEN\"; printf '\\nenvironment-ok\\n'; "
                    + "printf verified > environment-witness";
            assertFalse(script.contains(value), "No secret literal in command argv");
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
                                                "environment",
                                                "function",
                                                new ToolCall.FunctionCall(
                                                        "bash",
                                                        mapper.toString(
                                                                Map.of("command", script, "timeout_seconds", 8))),
                                                null)));
                            }
                            assertTrue(
                                    request.messages().stream()
                                            .anyMatch(message -> "tool".equals(message.role())
                                                    && "environment".equals(message.toolCallId())
                                                    && message.content()
                                                            .toString()
                                                            .contains("environment-ok")),
                                    "Actual Bash result required");
                            assertTrue(
                                    request.messages().stream()
                                            .anyMatch(message -> "tool".equals(message.role())
                                                    && message.content()
                                                            .toString()
                                                            .contains(value)),
                                    "Exact vault value reached Bash output");
                            return Message.assistant(
                                    mapper.toString(Map.of(
                                            "outcome",
                                            Map.of(
                                                    "status",
                                                    "waiting",
                                                    "summary",
                                                    "environment-ok",
                                                    "artifacts",
                                                    List.of(),
                                                    "evidence",
                                                    List.of(),
                                                    "checkpoint",
                                                    "next",
                                                    "reason",
                                                    "fixture continuation",
                                                    "nextEvaluation",
                                                    Instant.now()
                                                            .plusSeconds(120)
                                                            .toString()),
                                            "checkpoints",
                                            Map.of("next", "checkpoint " + value))),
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
            try (final var adapter = new BestieKnowledgeAdapter(
                    configuration, knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF)) {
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
                        redactor);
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
                                    "TEST-ONLY-environment",
                                    32000,
                                    request.maxTokens(),
                                    WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                        },
                        credentials);
                final var sandbox = mapper.fromString(SandboxConfiguration.class, """
                    {"enabled":true,"trustedIntegrations":[],"helper":{"executable":""},
                     "filesystem":{"allowRead":["/"],"allowWrite":["/"],"denyRead":[%s],"denyWrite":[%s]},
                     "network":{"allowedDomains":[]},"environment":{"inherit":[],"set":{}},
                     "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
                    """.formatted(
                        mapper.toString(privateDirectory.toString()), mapper.toString(privateDirectory.toString())));
                final var settings = new BestieAdmissionAuthority.TrustedConfiguration(
                        Files.createDirectory(home.resolve("tasks")),
                        Map.of("project", home),
                        Map.of("worker", new AgentConfiguration("worker", "Local fixture only.", List.of("bash"))),
                        Map.of(
                                "environment",
                                new BestieAdmissionAuthority.ExecutionPolicy(
                                        sandbox, List.of(), Set.of("bash"), false, Set.of("environment-token"))),
                        "Local environment fixture only.",
                        policy,
                        Set.of());
                final var task =
                        mapper.fromString(TaskDefinition.class, """
                    {"name":"Environment secret","agent":"worker","project":"project","workspace":{"path":%s},
                     "prompt":"Use only the synthetic environment binding.","executionPolicy":"environment","mode":"BUILD","modelRef":"$p/m",
                     "restrictions":{"tools":["bash"],"integrations":[],"credentials":[],
                     "environment":{"APP_TOKEN":"${secrets.TOKEN}"}},
                     "limits":{"maxDuration":"PT1M","maxInvocationDuration":"PT16S","maxModelRoundsPerInvocation":250,
                     "maxRequests":2,"maxInputTokens":64000,"maxOutputTokens":2048,"maxToolCalls":1,
                     "maxResultBytes":65536,"maxArtifactBytes":65536}}
                    """.formatted(mapper.toString(workspace.toString())));
                final var catalog = new CoordinatorModels.Catalog(
                        "config-v1", Map.of("environment", new CoordinatorModels.Task("task-v1", task)), Map.of());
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
                final var pin = authority.authorize(catalog, "environment", task, Map.of());
                final var retained =
                        mapper.fromString(WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY));
                assertFalse(retained.repositoryControl());
                assertTrue(task.restrictions().credentials().isEmpty());
                assertEquals(
                        List.of("environment-token"),
                        retained.credentials().stream().map(g -> g.reference()).toList());
                assertEquals(workspace.toString(), retained.workspace());
                assertTrue(retained.sandbox().network().allowedDomains().isEmpty());
                assertTrue(retained.sandbox().environment().inherit().isEmpty());
                assertTrue(retained.sandbox().environment().set().isEmpty());
                assertFalse(mapper.toString(pin.content()).contains(value), "No credential values in admission pins");
                assertTrue(pin.claims().stream()
                        .anyMatch(claim -> claim.startsWith("credential-local-trust-output-disclosure:")));
                final var spec = new CoordinatorModels.RunSpec(
                        "environment",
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
                        new RunBudgetLedger.Limits(
                                clock.instant().plusSeconds(60).toString(), 1, 2, 64000, 2048, 1));
                ledger.beginInvocation("begin", "run");
                withControl(home, mapper, ledger, control -> {
                    final var raw = workers.execute(spec, Map.of(), control);
                    assertTrue(raw.checkpoints().get("next").contains(value), "Exercise real completion redaction");
                    final var completion = new ResultSanitizer(new PersistentContentSecrets(registry)).sanitize(raw);
                    assertFalse(mapper.toString(completion).contains(value));
                    assertEquals(
                            "checkpoint [redacted]", completion.checkpoints().get("next"));
                    journal.commit(
                            "checkpoint",
                            journal.snapshot().revision(),
                            "environment-checkpoint",
                            "next",
                            mapper.toBytes(completion.checkpoints()));
                    journal.checkpoint();
                    assertEquals("environment-ok", completion.outcome().summary());
                    // No synthetic complete-workload backend receipt. Credential-bearing Bash cannot
                    // acquire the credential-free offline command receipt by virtue of process exit.
                    assertFalse(completion.effectsResolved(), "Credential use does not acquire offline effect proof");
                    assertTrue(
                            completion.terminationQualified(), "Actual local resource drain, not backend-wide closure");
                    return completion;
                });
                assertEquals(2, rounds.get());
                assertEquals(1, closes.get());
                assertEquals(1, resolutions.get());
                assertEquals(2, ledger.state("run").requests().size());
                assertTrue(ledger.state("run").requests().values().stream()
                        .allMatch(RunBudgetLedger.Reservation::settled));
                assertEquals(1, ledger.state("run").toolCalls());
                final var session = sources.all().stream()
                        .filter(source -> source.purpose() == LearningSources.Purpose.TASK)
                        .findFirst()
                        .orElseThrow()
                        .session();
                assertTrue(store.load(session).stream()
                        .anyMatch(message -> "tool".equals(message.role())
                                && "environment".equals(message.toolCallId())
                                && message.content().toString().contains("environment-ok")));
                assertThrows(RuntimeException.class, () -> ledger.reserveRequest("extra", "run", "extra", 1, 1));
                assertThrows(RuntimeException.class, () -> ledger.reserveToolCall("extra-tool", "run"));
                assertEquals("verified", Files.readString(workspace.resolve("environment-witness")));
                final var argv = Files.readString(workspace.resolve("argv-witness"));
                assertTrue(argv.contains("APP_TOKEN"), "Inspect the actual Bash argv, not a host substitute");
                assertFalse(argv.contains(value), "No resolved credential in actual Bash argv");
                assertFalse(argv.contains("synthetic-delivered-password"));
                final var replay =
                        new BestieJournal(home.resolve("journal")).readView(Set.of("environment-checkpoint"));
                assertTrue(replay.content().values().stream()
                        .anyMatch(
                                bytes -> new String(bytes, StandardCharsets.UTF_8).contains("checkpoint [redacted]")));
                try (final var files = Files.walk(home.resolve("journal"))) {
                    for (final var file : files.filter(Files::isRegularFile).toList()) {
                        assertFalse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains(value));
                    }
                }

                // Same-value replacement is a new incarnation, not a value hash or metadata-only revision.
                final var previous = retained.credentials();
                final var resolver = credentials.bind("$p/m", "environment", previous);
                vault.management()
                        .put(
                                "TOKEN",
                                value.toCharArray(),
                                vault.management().list().revision());
                assertThrows(RuntimeException.class, () -> authority.revalidate(spec));
                assertThrows(SecurityException.class, () -> resolver.resolve(previous.getFirst()));
                final var fresh = authority.authorize(catalog, "environment", task, Map.of());
                final var rotated = mapper.fromString(
                        WorkerSessionPin.class, fresh.content().get(WorkerSessionPin.KEY));
                assertNotEquals(
                        previous.getFirst().fingerprint(),
                        rotated.credentials().getFirst().fingerprint());
                final var nextResolver = credentials.bind("$p/m", "environment", rotated.credentials());
                assertEquals(value, nextResolver.resolve(rotated.credentials().getFirst()));
                final var rotatedSpec = new CoordinatorModels.RunSpec(
                        spec.taskId(),
                        spec.taskRevision(),
                        spec.configurationRevision(),
                        task,
                        Map.of(),
                        fresh.content(),
                        fresh.claims(),
                        clock.instant().toString(),
                        null,
                        "agent-task",
                        null);
                authority.revalidate(rotatedSpec);
                vault.management().remove("TOKEN", vault.management().list().revision());
                assertThrows(RuntimeException.class, () -> authority.revalidate(rotatedSpec));
                assertThrows(
                        SecurityException.class,
                        () -> nextResolver.resolve(rotated.credentials().getFirst()));
                // Delete/recreate with exactly the same bytes must not resurrect either old pin.
                vault.management()
                        .put(
                                "TOKEN",
                                value.toCharArray(),
                                vault.management().list().revision());
                assertThrows(RuntimeException.class, () -> authority.revalidate(rotatedSpec));
                assertThrows(
                        SecurityException.class,
                        () -> nextResolver.resolve(rotated.credentials().getFirst()));
                assertThrows(SecurityException.class, () -> resolver.resolve(previous.getFirst()));
                assertFalse(mapper.toString(fresh.content()).contains(value));
                if (verifyTranscript) {
                    final var transcript = Files.readString(store.path(session));
                    assertFalse(transcript.contains(value), "No literal credential in durable TASK transcript");
                    assertTrue(transcript.contains("environment-ok"), "Non-secret command output survives");
                    assertFalse(
                            mapper.toString(store.load(session)).contains(value), "Reload cannot restore a credential");
                }
            }
        }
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
                // COMPLETE serializes with in-flight heartbeats and prevents new ones before close.
                control.complete(action.apply(control));
                serving.get(5, TimeUnit.SECONDS);
            }
        } finally {
            Files.deleteIfExists(socket);
        }
    }
}
