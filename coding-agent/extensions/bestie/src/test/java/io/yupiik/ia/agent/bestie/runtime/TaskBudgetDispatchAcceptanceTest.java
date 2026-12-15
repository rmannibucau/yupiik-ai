/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieTaskMoneyConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.execution.BestieTaskSpending;
import io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.Tool;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionInvocationEvidence;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.openai.model.ChatCompletionRequest;
import io.yupiik.llm.client.openai.model.ChatCompletionResponse;
import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Synthetic billing evidence only. Real factory, AgentLoop, task ChatClient, TLS, control and coordinator. */
// Up to three sequential child exits at 60s each, plus setup/cleanup; task budget deadlines stay unchanged.
@Timeout(240)
class TaskBudgetDispatchAcceptanceTest {
    @TempDir
    private Path root;

    @Test
    void durableReservationPrecedesWireAndDailyCashBlocksAnotherRoot() throws Exception {
        try (final var h = new Harness(root, 100, 1000000, 1000000, 1000000, 64265)) {
            final var first = h.run("first");
            assertEquals("completed", h.result(first));
            assertEquals(new RunBudgetLedger.Reservation(3, 2, true), h.reservation(first));
            final var second = h.run("second");
            assertTrue(h.ledger.state(second).requests().isEmpty());
            assertEquals(1, h.wire.size(), "10 settled micros plus 64256 reserved micros exceed daily cash");
            assertTrue(h.result(second).contains("budget-exhausted"), h.result(second));
            h.journal.checkpoint();
            final var history = new BudgetDenialHistory(new BestieJournal(root.resolve("journal")), h.mapper);
            final var denied = history.recent().receipts().getFirst();
            assertEquals(second, denied.runId());
            assertEquals("daily-money-limit", denied.limit());
            assertEquals(10L, denied.used());
            assertEquals(64265L, denied.cap());
            assertEquals(64256L, denied.requested());
            assertEquals(
                    h.ledger.state(first),
                    new RunBudgetLedger(new BestieJournal(root.resolve("journal")), h.clock).state(first));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"requests", "input", "output", "run-cash", "run-tokens"})
    void independentCeilingsRejectBeforeSecondWireRequest(final String ceiling) throws Exception {
        final long requests = ceiling.equals("requests") ? 1 : 100;
        final long input = ceiling.equals("input") ? 32002 : 1000000;
        final long output = ceiling.equals("output") ? 129 : 1000000;
        try (final var h =
                new Harness(root, requests, input, output, ceiling.equals("run-cash") ? 64265 : 1000000, 1000000)) {
            h.twoRequests = ceiling.startsWith("run-");
            h.runInputLimit = ceiling.equals("run-tokens") ? 32002 : 1000000;
            final var first = h.run("first");
            if (h.twoRequests) {
                assertEquals(1, h.ledger.state(first).requests().size());
                assertTrue(h.result(first).contains("budget-exhausted"), h.result(first));
            } else {
                final var second = h.run("second");
                assertTrue(h.ledger.state(second).requests().isEmpty());
                assertTrue(h.result(second).contains("budget-exhausted"), h.result(second));
            }
            assertEquals(1, h.wire.size());
        }
    }

    @ParameterizedTest
    // ChatClient's TaskDispatchBudgetTest covers the individual invalid usage shapes at the HTTP boundary.
    @ValueSource(strings = {"missing", "malformed", "retry"})
    void uncertainReceiptsAndTransportErrorsRetainFullDebtAcrossRestartAndDay(final String receipt) throws Exception {
        try (final var h = new Harness(root, 100, 1000000, 1000000, 1000000, 64256)) {
            h.receipt = receipt;
            final var first = h.run("first");
            assertEquals(new RunBudgetLedger.Reservation(32000, 128, false), h.reservation(first));
            h.journal.checkpoint();
            h.clock.now = h.clock.now.plusSeconds(86400);
            h.receipt = "complete";
            final var second = h.run("second");
            assertTrue(h.ledger.state(second).requests().isEmpty());
            assertTrue(h.result(second).contains("budget-exhausted"), h.result(second));
            assertEquals(1, h.wire.size(), "No implicit retry, refund, or new-day erasure of uncertain debt");
            assertEquals(
                    h.ledger.state(first),
                    new RunBudgetLedger(new BestieJournal(root.resolve("journal")), h.clock).state(first));
        }
    }

    @Test
    void settledDailyAllowanceRollsForwardButRollbackCannotReopenIt() throws Exception {
        try (final var h = new Harness(root, 2, 1000000, 1000000, 1000000, 1000000)) {
            h.run("first");
            h.clock.now = h.clock.now.plusSeconds(86400);
            h.run("next-day");
            h.clock.now = h.clock.now.minusSeconds(1); // Same-day rollback, not merely a timezone/day check.
            final var denied = h.run("rollback");
            assertTrue(h.ledger.state(denied).requests().isEmpty());
            assertEquals(2, h.wire.size());
            assertTrue(h.result(denied).contains("not-ready"), h.result(denied));
        }
    }

    /** Invoked only by the real WorkerLauncher in an isolated child with a private fixture truststore. */
    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class,
                        WorkerProtocol.Request.class,
                        WorkerProtocol.Reply.class,
                        CodingAgentConfiguration.class,
                        WorkerSessionPin.class,
                        BestieConfigurationFingerprint.Document.class,
                        BestieTaskSessionTiming.class,
                        KnowledgePolicy.class,
                        BestieKnowledgeService.Pin.class,
                        LearningSources.Registration.class,
                        LearningSources.InvocationLocator.class,
                        SessionEntry.class,
                        SessionEvidence.class,
                        SessionInvocationEvidence.class,
                        Message.class,
                        Tool.class,
                        ChatCompletionRequest.class,
                        ChatCompletionResponse.class);
                final var input = new DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
            // Both ends must observe the same synthetic accounting/control clock. A frozen
            // coordinator paired with a wall-clock worker expires otherwise valid leases
            // under concurrent build load, independently of the spending boundary under test.
            final var controlClock =
                    Clock.fixed(Instant.parse(Files.readString(home.resolve("control-clock"))), ZoneId.of("UTC"));
            try (final var control = new WorkerControl(mapper, launch, controlClock)) {
                final var registered = control.register();
                final var spec = registered.spec();
                final var configuration = mapper.fromString(
                        CodingAgentConfiguration.class, Files.readString(home.resolve("configuration.json")));
                try (final var fixture = new RuntimeFixture(
                        home, new BestieJournal(home.resolve("journal")), mapper, configuration, false)) {
                    final var factory = fixture.factory;
                    final var scope = factory.openTask(spec, control, fixture.taskSessions);
                    String answer;
                    try (scope) {
                        answer = scope.runtime()
                                .loop()
                                .run(
                                        "Return the bounded fixture result.",
                                        "reviewer",
                                        scope.sessionId(),
                                        null,
                                        control::cancelled,
                                        null,
                                        null,
                                        scope.runtime().knowledgeSelection().turn(scope.sessionId(), "invocation"));
                    }
                    Files.writeString(
                            home.resolve(launch.runId() + ".result"),
                            answer == null ? fixture.events.toString() : answer);
                } catch (final Exception failure) {
                    Files.writeString(home.resolve(launch.runId() + ".result"), failure.toString());
                }
            } catch (final Exception failure) {
                Files.writeString(home.resolve(launch.runId() + ".result"), failure.toString());
            }
        }
    }

    private static final class Harness implements AutoCloseable {
        private final Path home;
        private final ArtifactTestSupport support;
        private final JsonMapper mapper;
        private final BestieJournal journal;
        private final MutableClock clock = new MutableClock();
        private final RunBudgetLedger ledger;
        private final HttpsServer provider;
        private final List<CompletableFuture<Void>> wire = new CopyOnWriteArrayList<>();
        private final AtomicReference<String> activeRun = new AtomicReference<>();
        private final RuntimeFixture runtime;
        private final WorkerLauncher workers;
        private final BestieCoordinator coordinator;
        private final Map<String, CoordinatorModels.Task> tasks = new ConcurrentHashMap<>();
        private final long maxRunMicros;
        private final long maxDailyMicros;
        private volatile String receipt = "complete";
        private boolean twoRequests;
        private long runInputLimit = 1000000;

        private Harness(
                final Path home,
                final long dailyRequests,
                final long dailyInput,
                final long dailyOutput,
                final long maxRunMicros,
                final long maxDailyMicros)
                throws Exception {
            this.home = home;
            this.maxRunMicros = maxRunMicros;
            this.maxDailyMicros = maxDailyMicros;
            support = new ArtifactTestSupport(home);
            mapper = support.mapper();
            journal = support.journal();
            ledger = new RunBudgetLedger(journal, clock);
            ledger.pinDailyLimits(
                    "daily", new RunBudgetLedger.DailyLimits("UTC", dailyRequests, dailyInput, dailyOutput));
            final var store = KeyStore.getInstance("PKCS12");
            final var keyStore = home.resolve("provider.p12");
            try (final var in = TaskBudgetDispatchAcceptanceTest.class.getResourceAsStream("budget-provider.p12")) {
                assertNotNull(in);
                Files.copy(in, keyStore);
            }
            try (final var in = Files.newInputStream(keyStore)) {
                store.load(in, "changeit".toCharArray());
            }
            final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, "changeit".toCharArray());
            final var tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), null, null);
            provider = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            provider.setHttpsConfigurator(new HttpsConfigurator(tls));
            provider.createContext("/v1/chat/completions", exchange -> {
                final var reply = new CompletableFuture<Void>();
                wire.add(reply);
                try (exchange) {
                    assertEquals("POST", exchange.getRequestMethod());
                    final var state = new RunBudgetLedger(new BestieJournal(home.resolve("journal")), clock)
                            .state(activeRun.get());
                    // This independent journal recovery happens inside the actual wire handler, before replying.
                    assertTrue(state.requests().values().stream()
                            .anyMatch(r -> !r.settled() && r.inputTokens() == 32000 && r.outputTokens() == 128));
                    final var requestBody =
                            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    final var usage = receipt.equals("missing")
                            ? ""
                            : ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}";
                    // Exercise another provider round within one invocation-owned evidence turn.
                    // The unknown tool is denied locally and grants no filesystem capability.
                    final var message = twoRequests && !requestBody.contains("fixture-budget-next")
                            ? "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"fixture-budget-next\",\"type\":\"function\",\"function\":{\"name\":\"fixture-budget-next\",\"arguments\":\"{}\"}}]}"
                            : "{\"role\":\"assistant\",\"content\":\"completed\"}";
                    final var body = receipt.equals("malformed")
                            ? "not-json"
                            : receipt.equals("retry")
                                    ? "{\"error\":{\"message\":\"retry\"}}"
                                    : "{\"id\":\"fixture\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":"
                                            + message + ",\"finish_reason\":\"stop\"}]" + usage + "}";
                    final var bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(receipt.equals("retry") ? 503 : 200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (final Exception | AssertionError failure) {
                    reply.completeExceptionally(failure);
                    return;
                }
                reply.complete(null);
            });
            provider.start();
            Files.createDirectories(home.resolve("task"));
            Files.createDirectories(home.resolve("workspace"));
            final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":%s,"mode":"BUILD","compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "llm":{"maxIterations":2},"pruning":{},"compression":{},"optimize":{},"todos":{},"memory":{},"httpClient":{},
                 "tools":{"parallelReadonly":false},"provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                 "baseUrl":"https://localhost:%d/v1/chat/completions","timeoutSeconds":30,"contextWindow":32000,"outputTokens":128}]}}
                """.formatted(
                            mapper.toString(home.resolve("controller").toString()),
                            provider.getAddress().getPort()));
            Files.writeString(home.resolve("configuration.json"), mapper.toString(configuration));
            runtime = new RuntimeFixture(home, journal, mapper, configuration, true);
            final var command = List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:TieredStopAtLevel=1",
                    "-XX:ActiveProcessorCount=2",
                    "-XX:+UseSerialGC",
                    "-Djdk.httpclient.disableRetryConnect=true",
                    "-Djdk.httpclient.enableAllMethodRetry=false",
                    "-Djavax.net.ssl.trustStore=" + keyStore,
                    "-Djavax.net.ssl.trustStorePassword=" + String.valueOf("changeit"),
                    "-cp",
                    System.getProperty("java.class.path"),
                    TaskBudgetDispatchAcceptanceTest.class.getName(),
                    home.toString());
            workers = WorkerLauncher.create(home.resolve("control"), mapper, command, TestBestieEmitter.DISCARD);
            final AdmissionAuthority authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog catalog,
                        final String taskId,
                        final TaskDefinition task,
                        final Map<String, TaskDefinition.Value> inputs) {
                    final var pin = runtime.pin();
                    final var money = mapper.fromString(BestieTaskMoneyConfiguration.class, """
                        {"currency":"USD","maxRunMicros":%d,"maxDailyMicros":%d,"routes":{"$p/m":{
                        "maximumMicrosPerToken":2,"qualification":"synthetic-only","validUntil":"2099-01-01T00:00:00Z",
                        "providerFingerprint":"%s"}}}
                        """.formatted(
                                    Harness.this.maxRunMicros, Harness.this.maxDailyMicros, pin.providerDigest()));
                    return new Pin(
                            new TaskValidationService.Bindings(
                                    Set.of("reviewer"),
                                    Set.of("project"),
                                    Set.of("audit"),
                                    Set.of("$p/m"),
                                    Set.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    "admission"),
                            Map.of(
                                    WorkerSessionPin.KEY,
                                    mapper.toString(pin),
                                    BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY,
                                    "worker-knowledge",
                                    BestieTaskSpending.PIN,
                                    mapper.toString(
                                            BestieTaskSpending.select(money, "$p/m", pin.providerDigest(), clock)),
                                    "two-requests",
                                    Boolean.toString(twoRequests)),
                            List.of());
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    runtime.factory.preflight(spec);
                }
            };
            coordinator = new BestieCoordinator(
                    journal,
                    mapper,
                    clock,
                    () -> new CoordinatorModels.Catalog("config-v1", Map.copyOf(tasks), Map.of()),
                    authority,
                    workers,
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    64,
                    64,
                    null,
                    TestBestieEmitter.DISCARD);
        }

        private TaskDefinition task() {
            return mapper.fromString(TaskDefinition.class, """
                {"name":"Audit","agent":"reviewer","project":"project","prompt":"Synthetic fixture only",
                 "executionPolicy":"audit","mode":"BUILD","modelRef":"$p/m","fallbackModelRefs":[],
                 "restrictions":{"tools":[],"integrations":[],"credentials":[]},
                 "limits":{"maxDuration":"PT48H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":2,
                 "maxRequests":8,"maxInputTokens":%d,"maxOutputTokens":1000000,"maxToolCalls":8,"maxResultBytes":65536,"maxArtifactBytes":65536}}
                """.formatted(runInputLimit));
        }

        private String run(final String request) throws Exception {
            // Independent roots must not bypass the same-task uncertainty claim left by this
            // deliberately incomplete billing fixture. No tools run or mutable workspace is used.
            tasks.put(request, new CoordinatorModels.Task("task-v1", task()));
            final var run = coordinator.runNow("owner", request, request, "task-v1", Map.of());
            activeRun.set(run.id());
            Files.writeString(home.resolve("control-clock"), clock.instant().toString());
            coordinator.tick();
            // Child exit is harness liveness, not a task budget expiry assertion.
            workers.onExit().get(60, TimeUnit.SECONDS);
            // A dropped reply could also leave debt. Require the HTTPS handler to have sent
            // the intended response and surface any off-thread fixture failure to JUnit.
            for (final var reply : wire) {
                reply.get(15, TimeUnit.SECONDS);
            }
            assertTrue(
                    Files.exists(home.resolve(run.id() + ".result")),
                    "Fixture child must reach factory execution: " + run.id());
            coordinator.tick();
            return run.id();
        }

        private String result(final String run) throws Exception {
            return Files.readString(home.resolve(run + ".result"));
        }

        private RunBudgetLedger.Reservation reservation(final String run) {
            return ledger.state(run).requests().values().iterator().next();
        }

        @Override
        public void close() {
            coordinator.close();
            runtime.close();
            provider.stop(0);
            support.close();
        }
    }

    private static final class RuntimeFixture implements AutoCloseable {
        private final Path home;
        private final JsonMapper mapper;
        private final CodingAgentConfiguration configuration;
        private final SubagentDeliveryBus bus = new SubagentDeliveryBus();
        private final List<Object> events = new CopyOnWriteArrayList<>();
        private final BestieKnowledgeAdapter adapter;
        private final ChatClient client;
        private final BestieWorkerSessionFactory factory;
        private final BestieTaskSessions taskSessions;

        private RuntimeFixture(
                final Path home,
                final BestieJournal journal,
                final JsonMapper mapper,
                final CodingAgentConfiguration configuration,
                final boolean createPin) {
            this.home = home;
            this.mapper = mapper;
            this.configuration = configuration;
            final var providers = new ProviderManager(configuration, mapper);
            client = new ChatClient(configuration, mapper, providers, Clock.systemUTC(), null);
            final Emitter emitter = new Emitter() {
                @Override
                public <T> void emit(final T event) {
                    events.add(event);
                }
            };
            final var sessions = new SessionRuntimeFactory(
                    bus,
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
            final var records = new KnowledgeRecords(journal, mapper);
            final var service = new BestieKnowledgeService(records);
            adapter = new BestieKnowledgeAdapter(
                    configuration, service, records, Clock.systemUTC(), () -> BestieKnowledgeService.Mode.REVIEW);
            // Empty canonical pin: no publication, imported knowledge, or paid qualification is implied.
            // The pin destination must match the factory's provider/account/endpoint fingerprint.
            final var digestFactory = new BestieWorkerSessionFactory(
                    new SessionRuntimeFactory() {},
                    client,
                    configuration,
                    providers,
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            home.resolve("scratch").toString()))),
                    List.of(),
                    mapper);
            final var destination = BestieWorkerSessionFactory.knowledgeDestination(
                    "p",
                    digestFactory.digest(configuration.provider().providers().getFirst()),
                    "m");
            final var exact = createPin
                    ? service.pin(
                            "worker-knowledge",
                            "worker-knowledge",
                            "project",
                            "",
                            destination,
                            Set.of(),
                            24000,
                            Instant.now())
                    : service.loadPin("worker-knowledge");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "test-runtime",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            taskSessions = new BestieTaskSessions(
                    records,
                    service,
                    new LearningSources(records, mapper),
                    new FileSessionStore(configuration, mapper, Clock.systemUTC()),
                    new ServiceAdmissionGate(home, journal, mapper),
                    mapper,
                    Clock.systemUTC(),
                    (run, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()));
            factory = new BestieWorkerSessionFactory(
                    sessions,
                    client,
                    configuration,
                    providers,
                    new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                            home.resolve("scratch").toString()))),
                    List.of(),
                    mapper,
                    adapter.bind(exact, home.resolve("workspace"), "admission", "0", policy, null),
                    (provider, request, flavor, body) -> {
                        assertEquals(configuration.provider().providers().getFirst(), provider);
                        assertTrue(provider.baseUrl().startsWith("https://localhost:"), provider.baseUrl());
                        assertEquals("m", request.model());
                        assertEquals(ApiFlavor.COMPLETIONS, flavor);
                        final var payload = mapper.fromBytes(Map.class, body);
                        assertEquals("m", payload.get("model"));
                        assertEquals(request.maxTokens().longValue(), ((Number) payload.get("max_tokens")).longValue());
                        assertEquals(Boolean.FALSE, payload.get("stream"));
                        assertEquals(128, request.maxTokens());
                        return new WorkerRouteQualification.Bounds(
                                "synthetic-tls-fixture",
                                32000,
                                request.maxTokens(),
                                WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                    });
        }

        private WorkerSessionPin pin() {
            final var provider = configuration.provider().providers().getFirst();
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
                    factory.digest(configuration),
                    "pinned system",
                    "pinned agent",
                    home.resolve("task").toString(),
                    home.resolve("workspace").toString(),
                    sandbox,
                    List.of(),
                    List.of(),
                    List.of(),
                    32000,
                    128,
                    false);
        }

        @Override
        public void close() {
            client.close();
            adapter.close();
            bus.close();
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-06-15T12:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
