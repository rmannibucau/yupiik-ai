/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPolicy;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPublisher;
import io.yupiik.ia.agent.bestie.git.BestieGitReadOnlyReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitResourceReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitService;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.ContextWindowCache;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.llm.Tool;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.gitproxy.GitOutboundPack;
import io.yupiik.ia.agent.gitproxy.GitPackNativeIndex;
import io.yupiik.ia.agent.gitproxy.Gits;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.reflect.ParameterizedType;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

/** Synthetic provider/qualification only; publication traverses real worker IPC and mandatory Linux Git. */
@Timeout(60)
@Isolated("Real worker JVM and sandboxed Git commands have independent deadlines")
class BestieGitPublicationJourneyTest {
    private static final String REF = "refs/heads/topic";
    private static final Pattern AUTHORIZATION =
            Pattern.compile("(?i)(Bearer|Basic)\\s+[^\\s\\\"'<>]+|synthetic-[a-zA-Z0-9-]+");
    private static final Emitter DISCARD = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };

    @TempDir
    private Path root;

    @Test
    void authenticatedWorkerPublishesOnlySelectedRefAndPathWithinFiniteLedger() throws Exception {
        final var clock = new JourneyClock(Instant.now());
        final var home = Files.createDirectory(
                root.resolve("home"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.createDirectory(
                home.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.createDirectory(root.resolve("checkout"));
        Files.createDirectory(root.resolve("tasks"));
        final var token = "Bearer synthetic-" + UUID.randomUUID();
        final var nativeGit = Gits.resolve(System.getenv("PATH"));
        final var tls = tls(home);
        try (final var receiver = new Receiver(home, root.resolve("checkout"), token, tls, nativeGit);
                final var container = jsonContainer();
                final var handle = container.lookup(JsonMapper.class);
                final var fixture = new Fixture(root, handle.instance(), clock);
                final var vault = new Pkcs12Vault(
                        home.resolve("vault"),
                        (policy, purpose) -> CompletableFuture.completedFuture("test-only-password".toCharArray()),
                        new VaultUnlock.Policy(false),
                        () -> {})) {
            final var mapper = handle.instance();
            vault.management()
                    .put(
                            "UPSTREAM",
                            token.toCharArray(),
                            vault.management().list().revision());
            final var publication = new BestieGitPolicy.Publication(
                    REF, List.of("src/"), 1, clock.instant().plusSeconds(60).toString(), "QUALIFIED_GIT_EXPECTED_OLD");
            final var grant = new BestieGitPolicy.Grant(
                    "v1",
                    true,
                    "origin",
                    receiver.url(),
                    "mediated-publication",
                    false,
                    "UPSTREAM",
                    "authorization-header",
                    publication);
            @SuppressWarnings("unchecked")
            final var document = (Map<String, Object>) mapper.fromString(
                    Object.class,
                    mapper.toString(Map.of(
                            "bestie",
                            Map.of(
                                    "git",
                                    new BestieGitPolicy.Settings(true, Map.of("origin", grant)),
                                    "executionPolicies",
                                    Map.of("git", Map.of("gitGrants", List.of("origin")))))));
            final var gitPolicy = new BestieGitPolicy(
                    () -> new BestieConfigurationService.Resolved(document, Map.of(), null, null, null),
                    () -> vault,
                    mapper);
            final AdmissionAuthority authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String id,
                        final TaskDefinition task,
                        final Map<String, TaskDefinition.Value> inputs) {
                    final var admitted = fixture.authority.authorize(catalog, id, task, inputs);
                    final var pins = new HashMap<>(admitted.content());
                    pins.put(BestieGitPolicy.PIN, mapper.toString(gitPolicy.select(task)));
                    return new Pin(admitted.bindings(), pins, admitted.claims());
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    fixture.authority.revalidate(spec);
                    gitPolicy.revalidate(spec);
                }
            };
            final var secrets = new SecretRegistry(null, List.of(), null, List.of());
            final var ledger = new BestieGitPublicationLedger(fixture.journal, mapper, clock);
            final var scratch = Files.createDirectory(
                    home.resolve("publisher-scratch"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            try (final var git = new BestieGitService(
                            home,
                            gitPolicy,
                            secrets,
                            clock,
                            tls,
                            fixture.records,
                            fixture.gate,
                            ledger,
                            () -> new BestieGitPublisher(
                                    ledger,
                                    () -> fixture.journal.snapshot().revision(),
                                    scratch,
                                    new GitPackNativeIndex(
                                            nativeGit, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                                    new GitOutboundPack(
                                            nativeGit, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                                    tls));
                    final var launcher = WorkerLauncher.create(
                            home.resolve("control"),
                            mapper,
                            List.of(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "--enable-native-access=ALL-UNNAMED",
                                    "-XX:ActiveProcessorCount=2",
                                    "-XX:+UseSerialGC",
                                    "-XX:TieredStopAtLevel=1",
                                    "-Djdk.httpclient.disableRetryConnect=true",
                                    "-Djdk.httpclient.enableAllMethodRetry=false",
                                    "-cp",
                                    System.getProperty("java.class.path"),
                                    BestieGitPublicationJourneyTest.class.getName(),
                                    root.toString(),
                                    clock.instant().toString()),
                            DISCARD);
                    final var coordinator = new BestieCoordinator(
                            fixture.journal,
                            mapper,
                            clock,
                            () -> fixture.catalog,
                            authority,
                            launcher,
                            new ResultSanitizer(new PersistentContentSecrets(secrets)),
                            1,
                            4,
                            git,
                            DISCARD)) {
                final var run = coordinator.runNow("owner", "publication-journey", "git", "task-v1", Map.of());
                coordinator.tick();
                try {
                    launcher.onExit().get(50, TimeUnit.SECONDS);
                } catch (final TimeoutException | InterruptedException failure) {
                    failure.addSuppressed(new IllegalStateException("Publication worker did not exit: stage="
                            + workerStage(root) + ", upstreamFetches=" + receiver.fetches.get()
                            + ", upstreamPosts=" + receiver.posts.get()));
                    throw failure;
                }
                diagnose(root, "CONTROLLER_BEFORE_RECONCILE=" + mapper.toString(coordinator.snapshot()));
                coordinator.tick();
                final var current = new CoordinatorRecords(fixture.journal, mapper)
                        .read()
                        .state()
                        .runs()
                        .get(run.id());
                assertFalse(
                        Files.exists(root.resolve("child-failure")),
                        () -> read(root.resolve("child-failure"))
                                + "\nReceiver failure: "
                                + (receiver.failure.get() == null ? "none" : redact(stack(receiver.failure.get())))
                                + "\nPublication ledger: "
                                + redact(mapper.toString(ledger.inspect(run.id()))));
                assertEquals(RunStatus.SUCCEEDED, current.status(), () -> read(root.resolve("worker-diagnostics")));
                assertFalse(current.claimsHeld());
                assertTrue(
                        git.attemptResourcesDrained(current),
                        "Proxy and private relay require positive resource proof");
                assertTrue(
                        git.attemptEffectsResolved(current), "Drains are independent of durable remote-effect proof");
                assertEquals("publication-git-ok", coordinator.outcome(run.id()).summary());
                assertNull(receiver.failure.get(), () -> stack(receiver.failure.get()));
                assertEquals(
                        1, receiver.posts.get(), "Only one rebuilt publication may reach native HTTPS receive-pack");
                assertTrue(receiver.fetches.get() >= 2, "Controller independently fetches base and post-state");
                final var account = ledger.inspect(run.id());
                assertEquals(1, account.limits().publications());
                assertEquals(publication.deadline(), account.limits().deadline());
                assertEquals(1, account.publications().size());
                final var published = account.publications().values().iterator().next();
                assertEquals(BestieGitPublicationLedger.State.CONFIRMED, published.state());
                assertEquals(REF, published.intent().ref());
                assertEquals(receiver.base, published.intent().expectedOld());
                final var remoteHead = receiver.text(receiver.git(new byte[0], "rev-parse", REF));
                assertEquals(published.intent().candidate(), remoteHead);
                assertEquals(
                        "qualified change", receiver.text(receiver.git(new byte[0], "show", REF + ":src/change.txt")));
                assertEquals(
                        "src/change.txt",
                        receiver.text(receiver.git(
                                new byte[0], "diff-tree", "--no-commit-id", "--name-only", "-r", remoteHead)));
                assertEquals(
                        receiver.other,
                        receiver.text(receiver.git(new byte[0], "rev-parse", "refs/heads/private-other")));
                final var binding = new LearningSources(fixture.records, mapper)
                        .all().stream()
                                .filter(it -> it.purpose() == LearningSources.Purpose.TASK)
                                .map(it -> fixture.records
                                        .latest(
                                                BestieGitSessionBinding.KIND,
                                                it.session(),
                                                BestieGitSessionBinding.class)
                                        .orElseThrow())
                                .findFirst()
                                .orElseThrow();
                assertEquals(run.id(), binding.invocation().run());
                assertNotEquals(
                        ProcessHandle.current().pid(), binding.invocation().pid());
                assertFalse(ProcessHandle.of(binding.invocation().pid())
                        .map(ProcessHandle::isAlive)
                        .orElse(false));
                assertEquals(
                        binding.owner(),
                        fixture.records
                                .latest(
                                        "task-transcript-owner",
                                        binding.session(),
                                        BestieTaskTranscriptPurge.Ownership.class)
                                .orElseThrow());
                assertEquals(
                        fixture.records.specFingerprint(current.spec()),
                        binding.owner().invocation());
                assertEquals(
                        mapper.fromString(Object.class, mapper.toString(current.spec())),
                        mapper.fromString(Object.class, read(root.resolve("worker-spec.json"))));
                final var receipt = fixture.records
                        .latest(
                                BestieGitReadOnlyReceipt.KIND,
                                binding.invocation().attempt(),
                                BestieGitReadOnlyReceipt.class)
                        .orElseThrow();
                assertEquals(
                        BestieGitReadOnlyReceipt.State.PENDING,
                        receipt.state(),
                        "No forged read-only certificate for writes");
                final var history = mapper.toString(fixture.store.load(binding.session()));
                assertTrue(history.contains("publication-git-ok"), "Persisted real mandatory BashTool result");
                assertFalse(history.contains(token));
                assertFalse(read(root.resolve("worker-spec.json")).contains(token));
                assertFalse(read(root.resolve("worker-diagnostics")).contains(token));
                assertFalse(mapper.toString(coordinator.snapshot()).contains(token));
                assertTrue(secrets.mandatoryValues().contains(token));
                final var budget = new RunBudgetLedger(fixture.journal, clock).state(run.id());
                assertEquals(2, budget.requests().size());
                assertTrue(budget.requests().values().stream().allMatch(RunBudgetLedger.Reservation::settled));
                assertEquals(1, budget.toolCalls());
                try (final var paths = Files.walk(home)) {
                    assertTrue(paths.noneMatch(p -> p.getFileName().toString().equals("bridge")));
                }
            }
        }
    }

    /** Test-only worker entry point; the launch ticket and specification come exclusively from production IPC. */
    public static void main(final String[] args) throws Exception {
        final var root = Path.of(args[0]);
        markWorkerStage(root, "STARTING");
        final var clock = new JourneyClock(Instant.parse(args[1]));
        try (final var container = jsonContainer();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final WorkerProtocol.Launch launch;
            try (final var input = new DataInputStream(System.in)) {
                launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
            }
            try (final var control = new WorkerControl(mapper, launch, clock)) {
                final var admitted = control.register();
                markWorkerStage(root, "REGISTERED");
                assertNotNull(admitted.spec());
                Files.writeString(root.resolve("worker-spec.json"), mapper.toString(admitted.spec()));
                try (final var fixture = new Fixture(root, mapper, clock)) {
                    markWorkerStage(root, "EXECUTING");
                    diagnose(
                            root, "EXECUTE_BEGIN pid=" + ProcessHandle.current().pid());
                    final var completion = fixture.workers.execute(admitted.spec(), admitted.checkpoints(), control);
                    markWorkerStage(root, "EXECUTED");
                    diagnose(root, "EXECUTE_RETURN=" + mapper.toString(completion));
                    diagnose(
                            root,
                            "BEFORE_COMPLETE rounds=" + fixture.rounds.get() + " cancelled=" + control.cancelled());
                    try {
                        control.complete(completion);
                        markWorkerStage(root, "COMPLETED");
                        diagnose(root, "COMPLETE_ACCEPTED");
                    } catch (final Throwable failure) {
                        diagnose(
                                root,
                                "COMPLETE_DENIED cancelled=" + control.cancelled() + " failure=" + stack(failure));
                        throw failure;
                    }
                    assertEquals(2, fixture.rounds.get());
                }
            }
        } catch (final Throwable failure) {
            Files.writeString(root.resolve("child-failure"), redact(stack(failure)));
            throw failure;
        }
        markWorkerStage(root, "CLOSED");
    }

    private static void markWorkerStage(final Path root, final String stage) throws IOException {
        Files.writeString(root.resolve("worker-stage"), stage);
    }

    private static String workerStage(final Path root) {
        try {
            // Report only a fixed marker, not worker output or the launch specification.
            final var stage = Files.readString(root.resolve("worker-stage"));
            return switch (stage) {
                case "STARTING", "REGISTERED", "EXECUTING", "EXECUTED", "COMPLETED", "CLOSED" -> stage;
                default -> "not observed";
            };
        } catch (final IOException unavailable) {
            return "not observed";
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Clock clock;
        private final JsonMapper mapper;
        private final SubagentDeliveryBus bus = new SubagentDeliveryBus();
        private final BestieJournal journal;
        private final KnowledgeRecords records;
        private final ServiceAdmissionGate gate;
        private final FileSessionStore store;
        private final BestieKnowledgeAdapter adapter;
        private final BestieWorkerComposition workers;
        private final BestieAdmissionAuthority authority;
        private final CoordinatorModels.Catalog catalog;
        private final AtomicInteger rounds = new AtomicInteger();

        private Fixture(final Path root, final JsonMapper mapper, final Clock clock) throws Exception {
            this.clock = clock;
            this.mapper = mapper;
            final var home = root.resolve("home");
            final var configuration =
                    mapper.fromString(CodingAgentConfiguration.class, """
                        {"mode":"BUILD","permissions":{"allow":["bash:*"]},
                         "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                         "llm":{"maxIterations":4},"pruning":{},"compression":{},"optimize":{},"todos":{},
                         "memory":{},"httpClient":{},"tools":{"parallelReadonly":false},"storageHome":%s,
                         "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                         "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                        """.formatted(mapper.toString(home.toString())));
            final var providers = new ProviderManager(configuration, mapper);
            final var provider = configuration.provider().providers().getFirst();
            journal = new BestieJournal(home.resolve("journal"));
            records = new KnowledgeRecords(journal, mapper);
            gate = new ServiceAdmissionGate(home, journal, mapper);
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
            adapter = new BestieKnowledgeAdapter(
                    configuration, knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
            store = new FileSessionStore(configuration, mapper, clock);
            final var taskSessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    new LearningSources(records, mapper),
                    store,
                    gate,
                    mapper,
                    clock,
                    (run, route) -> new LearningSources.Setup("test-only", "1", policy, true, false),
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()));
            final var core = new SessionRuntimeFactory(
                    bus,
                    null,
                    null,
                    new ToolExecutionService(configuration, DISCARD, List.of()),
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
                    DISCARD,
                    clock,
                    new PrecisionDurationMarkerProvider(),
                    new BackoffSleeper(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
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
                            diagnose(
                                    root,
                                    "PROVIDER_ENTER round=" + rounds.get() + " cancelled=" + cancelled.getAsBoolean());
                            request.messages().stream()
                                    .filter(message -> "tool".equals(message.role()))
                                    .forEach(message -> diagnose(root, "TOOL_RESULT=" + mapper.toString(message)));
                            final var bounded = new ChatCompletionRequest(
                                    "m", request.messages(), null, false, List.of(), null, 128, null, Map.of());
                            final var operation =
                                    budget.reserveWire(bounded, provider, ApiFlavor.COMPLETIONS, body(mapper, bounded));
                            budget.settle(operation, new Usage(10L, 10L, 20L));
                            if (rounds.getAndIncrement() == 0) {
                                return Message.assistant(
                                        null,
                                        List.of(new ToolCall(
                                                "private-git",
                                                "function",
                                                new ToolCall.FunctionCall(
                                                        "bash",
                                                        mapper.toString(Map.of(
                                                                "command", script(home), "timeout_seconds", 30))),
                                                null)));
                            }
                            assertTrue(
                                    request.messages().stream()
                                            .anyMatch(message -> "tool".equals(message.role())
                                                    && "private-git".equals(message.toolCallId())
                                                    && message.content()
                                                            .toString()
                                                            .contains("publication-git-ok")),
                                    () -> "Mandatory sandbox Bash must complete publication and policy-denial"
                                            + " assertions\n"
                                            + redact(read(root.resolve("worker-diagnostics"))));
                            return Message.assistant("""
                                {"status":"completed","summary":"publication-git-ok","artifacts":[],"evidence":[]}
                                """, List.of());
                        }
                    };
                }
            };
            workers = new BestieWorkerComposition(
                    core,
                    client,
                    configuration,
                    providers,
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            root.resolve("scratch").toString()))),
                    List.of(new BashTool(DISCARD, null)),
                    mapper,
                    knowledge,
                    adapter,
                    taskSessions,
                    (route, request, flavor, bytes) -> {
                        assertEquals(provider, route);
                        assertEquals(ApiFlavor.COMPLETIONS, flavor);
                        assertArrayEquals(body(mapper, request), bytes);
                        return new WorkerRouteQualification.Bounds(
                                "TEST-ONLY-private-git",
                                32000,
                                request.maxTokens(),
                                WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                    },
                    BestieWorkerCredentials.unavailable(mapper));
            final var sandbox = mapper.fromString(SandboxConfiguration.class, """
                {"enabled":true,"trustedIntegrations":[],"helper":{"executable":""},
                 "filesystem":{"allowRead":["/"],"allowWrite":["/"],"denyRead":[%s],"denyWrite":[%s]},
                 "network":{"allowedDomains":[]},"environment":{"inherit":[],"set":{}},
                 "macOs":{"experimental":false},"unix":{"socketBridges":[]}}
                """.formatted(
                            mapper.toString(home.toString()), mapper.toString(home.toString())));
            final var trusted = new BestieAdmissionAuthority.TrustedConfiguration(
                    root.resolve("tasks"),
                    Map.of("project", root),
                    Map.of("worker", new AgentConfiguration("worker", "Synthetic local Git fixture.", List.of("bash"))),
                    Map.of(
                            "git",
                            new BestieAdmissionAuthority.ExecutionPolicy(
                                    sandbox, List.of(), Set.of("bash"), true, Set.of(), null)),
                    "Synthetic fixture; no external provider or network.",
                    policy,
                    Set.of());
            final var task = mapper.fromString(TaskDefinition.class, """
                {"name":"Private Git","agent":"worker","project":"project","workspace":{"path":%s},
                 "prompt":"Publish one bounded src change to the disposable Git origin.","executionPolicy":"git",
                 "mode":"BUILD","modelRef":"$p/m","restrictions":{"tools":["bash"],"gitGrants":["origin"]},
                 "limits":{"maxDuration":"PT1M","maxInvocationDuration":"PT40S","maxModelRoundsPerInvocation":4,
                 "maxRequests":%d,"maxInputTokens":%d,"maxOutputTokens":2048,"maxToolCalls":%d,
                 "maxResultBytes":65536,"maxArtifactBytes":65536}%s}
                """.formatted(
                            mapper.toString(root.resolve("checkout").toString()), 2, 64000, 1, ""));
            catalog = new CoordinatorModels.Catalog(
                    "config-v1", Map.of("git", new CoordinatorModels.Task("task-v1", task)), Map.of());
            authority = new BestieAdmissionAuthority(
                    () -> catalog,
                    () -> trusted,
                    configuration,
                    providers,
                    knowledge,
                    workers,
                    mapper,
                    clock,
                    BestieWorkerCredentials.unavailable(mapper));
        }

        @Override
        public void close() {
            adapter.close();
            bus.close();
        }
    }

    /** Native stateless Git processes are confined to disposable fixture repositories. */
    private static final class Receiver implements AutoCloseable {
        private final Path home;
        private final Path nativeGit;
        private final Path repository;
        private final HttpsServer server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicInteger posts = new AtomicInteger();
        private final AtomicInteger fetches = new AtomicInteger();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final String base;
        private final String other;

        private Receiver(
                final Path home, final Path checkout, final String token, final SSLContext tls, final Path nativeGit)
                throws Exception {
            this.home = home;
            this.nativeGit = nativeGit;
            repository = Files.createDirectory(home.resolve("remote"));
            git(new byte[0], "init", "--bare", "--template=", repository.toString());
            git(new byte[0], "config", "pack.window", "0");
            git(new byte[0], "config", "pack.depth", "0");
            final var tree = text(git(new byte[0], "mktree"));
            base = text(git("base\n".getBytes(StandardCharsets.US_ASCII), "commit-tree", tree));
            other = text(git("private\n".getBytes(StandardCharsets.US_ASCII), "commit-tree", tree, "-p", base));
            git(new byte[0], "update-ref", REF, base);
            git(new byte[0], "update-ref", "refs/heads/private-other", other);
            // Seed only fixture base objects locally; worker has no access to the host repository or vault.
            git(
                    new byte[0],
                    "clone",
                    "--no-local",
                    "--single-branch",
                    "--branch",
                    "topic",
                    repository.toString(),
                    checkout.toString());
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.setExecutor(executor);
            server.createContext("/repo.git/", exchange -> {
                try (exchange) {
                    try {
                        assertEquals(token, exchange.getRequestHeaders().getFirst("Authorization"));
                        final var path = exchange.getRequestURI().getPath();
                        final byte[] response;
                        final String type;
                        if (path.endsWith("/info/refs")) {
                            assertEquals(
                                    "service=git-receive-pack",
                                    exchange.getRequestURI().getRawQuery());
                            final var ad = new ByteArrayOutputStream();
                            ad.writeBytes("001f# service=git-receive-pack\n0000".getBytes(StandardCharsets.US_ASCII));
                            ad.writeBytes(git(
                                    new byte[0],
                                    "receive-pack",
                                    "--stateless-rpc",
                                    "--advertise-refs",
                                    repository.toString()));
                            response = ad.toByteArray();
                            type = "application/x-git-receive-pack-advertisement";
                        } else if (path.endsWith("/git-upload-pack")) {
                            fetches.incrementAndGet();
                            response = git(
                                    exchange.getRequestBody().readNBytes(65536),
                                    "upload-pack",
                                    "--stateless-rpc",
                                    repository.toString());
                            type = "application/x-git-upload-pack-result";
                        } else if (path.endsWith("/git-receive-pack")) {
                            posts.incrementAndGet();
                            response = git(
                                    exchange.getRequestBody().readNBytes(1024 * 1024),
                                    "receive-pack",
                                    "--stateless-rpc",
                                    repository.toString());
                            type = "application/x-git-receive-pack-result";
                        } else {
                            throw new AssertionError("Unexpected Git receiver route: " + path);
                        }
                        exchange.getResponseHeaders().set("Content-Type", type);
                        exchange.sendResponseHeaders(200, response.length);
                        exchange.getResponseBody().write(response);
                    } catch (final Throwable error) {
                        failure.compareAndSet(null, error);
                        exchange.sendResponseHeaders(500, -1);
                    }
                }
            });
            server.start();
        }

        private String url() {
            return "https://127.0.0.1:" + server.getAddress().getPort() + "/repo.git";
        }

        private String text(final byte[] value) {
            return new String(value, StandardCharsets.US_ASCII).strip();
        }

        private byte[] git(final byte[] input, final String... arguments) throws Exception {
            final var command = new ArrayList<>(List.of(nativeGit.toString(), "--git-dir=" + repository));
            command.addAll(List.of(arguments));
            final var builder = new ProcessBuilder(command).directory(home.toFile());
            builder.environment().clear();
            builder.environment()
                    .putAll(Map.of(
                            "HOME",
                            "/nonexistent",
                            "GIT_CONFIG_NOSYSTEM",
                            "1",
                            "GIT_CONFIG_GLOBAL",
                            "/dev/null",
                            "GIT_AUTHOR_NAME",
                            "Fixture",
                            "GIT_AUTHOR_EMAIL",
                            "fixture@example.invalid",
                            "GIT_COMMITTER_NAME",
                            "Fixture",
                            "GIT_COMMITTER_EMAIL",
                            "fixture@example.invalid"));
            final var process = builder.start();
            final var stdout = new FutureTask<>(() -> process.getInputStream().readNBytes(2 * 1024 * 1024));
            final var stderr = new FutureTask<>(() -> process.getErrorStream().readNBytes(4096));
            final var out = Thread.ofVirtual().start(stdout);
            final var err = Thread.ofVirtual().start(stderr);
            try {
                try (final var stream = process.getOutputStream()) {
                    stream.write(input);
                }
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                assertEquals(
                        0, process.exitValue(), new String(stderr.get(5, TimeUnit.SECONDS), StandardCharsets.US_ASCII));
                return stdout.get(5, TimeUnit.SECONDS);
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                process.getInputStream().close();
                process.getErrorStream().close();
                out.join(5000);
                err.join(5000);
                assertFalse(out.isAlive());
                assertFalse(err.isAlive());
            }
        }

        @Override
        public void close() {
            server.stop(0);
            executor.close();
        }
    }

    private static final class JourneyClock extends Clock {
        private final AtomicReference<Instant> now;

        private JourneyClock(final Instant initial) {
            now = new AtomicReference<>(initial);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    // Native packet tracing on the candidate push records framing/capabilities, never HTTP credentials.
    // Keep it in the sanitized failure evidence so a mediation rejection is not reduced to an opaque 502.
    private static String script(final Path home) {
        return "set -eu; test -z \"${GH_TOKEN-}\"; test -z \"${UPSTREAM-}\"; "
                + "test ! -r '" + home.resolve("vault") + "'; "
                + "if env | grep -q 'Bearer '; then exit 90; fi; "
                + "url=$(git config --get-regexp '^http\\..*\\.proxy$' | "
                + "sed -n 's/^http\\.\\(http:.*\\.git\\)\\.proxy.*$/\\1/p'); test -n \"$url\"; "
                + "git config user.name Fixture; git config user.email fixture@example.invalid; "
                + "base=$(git rev-parse HEAD); "
                + "echo denied > outside.txt; git add outside.txt; git commit -qm outside; "
                + "if git push \"$url\" HEAD:" + REF + " >path-output 2>&1; then exit 91; fi; "
                + "grep -Eq '403|502' path-output; git reset --hard -q \"$base\"; "
                + "mkdir -p src; echo 'qualified change' >src/change.txt; git add src/change.txt; "
                + "git commit -qm candidate; candidate=$(git rev-parse HEAD); "
                + "if git push \"$url\" HEAD:refs/heads/other >ref-output 2>&1; then exit 92; fi; "
                + "grep -Eq '403|502' ref-output; "
                + "orphan=$(echo orphan | git commit-tree HEAD^{tree}); "
                + "if git push --force \"$url\" \"$orphan:" + REF + "\" >force-output 2>&1; then exit 93; fi; "
                + "grep -Eq '403|502' force-output; "
                + "GIT_TRACE_PACKET=1 git push \"$url\" HEAD:" + REF + "; "
                + "echo second >>src/change.txt; git add src/change.txt; git commit -qm second; "
                + "if git push \"$url\" HEAD:" + REF + " >budget-output 2>&1; then exit 94; fi; "
                + "grep -Eq '403|502' budget-output; echo publication-git-ok";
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

    private static RuntimeContainer jsonContainer() {
        // Pins are encoded strings and journal payloads are independent roots, not RunSpec children.
        // Object-valued fingerprint, session and provider payloads need their concrete models too.
        final var models = FixtureJsonMappers.modelTypes(
                CodingAgentConfiguration.class,
                ContextWindowCache.Entry.class,
                WorkerProtocol.Launch.class,
                WorkerProtocol.Request.class,
                WorkerProtocol.Reply.class,
                WorkerSessionPin.class,
                KnowledgePolicy.class,
                BestieConfigurationFingerprint.Document.class,
                BestieGitPolicy.Settings.class,
                BestieGitPolicy.Pin.class,
                BestieGitSessionBinding.class,
                BestieGitResourceReceipt.class,
                BestieGitReadOnlyReceipt.class,
                BestieGitService.MediatedEffects.class,
                BestieGitPublicationLedger.Account.class,
                LearningSources.Registration.class,
                LearningSources.Exposure.class,
                BestieKnowledgeService.Pin.class,
                BestieKnowledgeService.Publication.class,
                BestieTaskSessionTiming.class,
                SessionEntry.class,
                Message.class,
                Tool.class,
                CoordinatorRecords.SeparatedCommit.class,
                CoordinatorRecords.RunContent.class,
                CoordinatorRecords.ContentRetentions.class,
                CoordinatorModels.Snapshot.class,
                RunBudgetLedger.State.class,
                ChatCompletionRequest.class,
                io.yupiik.llm.client.openai.model.ChatCompletionRequest.class);
        return ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> (bean.type() instanceof ParameterizedType type
                                        && type.getRawType() == JsonCodec.class
                                        && models.contains(type.getActualTypeArguments()[0]))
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
    }

    private static String read(final Path path) {
        try {
            return Files.readString(path);
        } catch (final Exception failure) {
            return "Child diagnostic unavailable";
        }
    }

    private static String redact(final String value) {
        return AUTHORIZATION.matcher(value).replaceAll("[redacted]");
    }

    private static String stack(final Throwable failure) {
        final var text = new StringWriter();
        try (final var writer = new PrintWriter(text)) {
            failure.printStackTrace(writer);
        }
        return text.toString();
    }

    private static void diagnose(final Path root, final String message) {
        try {
            Files.writeString(
                    root.resolve("worker-diagnostics"),
                    Instant.now() + " " + redact(message) + "\n",
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static SSLContext tls(final Path home) throws Exception {
        final var file = home.resolve("upstream.p12");
        final var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                "local",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "2",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=IP:127.0.0.1,DNS:localhost",
                "-storetype",
                "PKCS12",
                "-keystore",
                file.toString(),
                "-storepass",
                "test-password",
                "-keypass",
                "test-password",
                "-noprompt"));
        final var process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(home.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
        }
        final var store = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(file)) {
            store.load(input, "test-password".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-password".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        final var tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return tls;
    }
}
