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
import io.yupiik.fusion.json.internal.framework.JsonModule;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.BestieModule;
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
import io.yupiik.ia.agent.core.YcaCoreModule;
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
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import io.yupiik.llm.client.openai.OpenAiModule;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.reflect.ParameterizedType;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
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

/** Synthetic exact-wire model only; control, task membership, Git and mandatory Linux sandbox are real. */
@Timeout(60)
@Isolated("Real worker JVMs and sandboxed Git commands have independent deadlines")
class BestieGitProductionJourneyTest {
    private static final String HEAD = "1111111111111111111111111111111111111111";
    private static final Pattern COMMAND_EXIT = Pattern.compile("Exit code: (-?[0-9]{1,11})(?:\\s|$)");
    private static final Pattern AUTHORIZATION =
            Pattern.compile("(?i)(Bearer|Basic)\\s+[^\\s\\\"'<>]+|synthetic-[a-zA-Z0-9-]+");
    private static final Emitter DISCARD = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };

    @TempDir
    private Path root;

    @Test
    void authenticatedWorkerReadsPrivateGitButCannotWriteOrAcquireUpstreamCredential() throws Exception {
        journey(false);
    }

    @Test
    void waitingRevokesGitUntilExplicitEligibleContinuationWithFreshTaskAuthority() throws Exception {
        journey(true);
    }

    @Test
    void commandDiagnosticsExcludeCredentialsAndUntrustedOutput() {
        assertEquals(
                List.of("PRIVATE_GIT_READ_BEGIN", "timedOut=true", "interrupted=false", "exit=128"),
                commandDiagnostics("PRIVATE_GIT_READ_BEGIN\nCommand timed out after 8s\n"
                        + "Bearer synthetic-not-a-real-secret http://user:password@localhost/private\n"
                        + "Exit code: 128\nuntrusted diagnostic text"));
        assertEquals(List.of("timedOut=false", "interrupted=true"), commandDiagnostics("Interrupted"));
        assertEquals(List.of("timedOut=false", "interrupted=false"), commandDiagnostics("untrusted output"));
    }

    @Test
    void selectedFixtureCodecsCoverObjectValuesAndSeparateJournalRecords() {
        try (final var container = jsonContainer();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var call =
                    new ToolCall("call", "function", new ToolCall.FunctionCall("bash", "{\"command\":\"true\"}"), null);
            final var entry = SessionEntry.of(123, "assistant", "text", List.of(call), null, null, Map.of());
            final var message = Message.assistant("text", List.of(call));
            final var document = new BestieConfigurationFingerprint.Document(Map.of(
                    "entry", entry,
                    "message", message,
                    "input", new TaskDefinition.Value("string", "value", null, null)));
            final var tree = mapper.fromString(Map.class, mapper.toString(document));
            final var values = (Map<?, ?>) tree.get("value");
            assertEquals(mapper.fromString(Object.class, mapper.toString(entry)), values.get("entry"));
            assertEquals(mapper.fromString(Object.class, mapper.toString(message)), values.get("message"));
            assertEquals(entry, mapper.fromString(SessionEntry.class, mapper.toString(entry)));

            // Pins are strings in RunSpec; retention, content and accounting are separate payloads.
            assertFixtureRoundTrip(mapper, BestieGitPolicy.Pin.class, "{\"grants\":{}}");
            assertFixtureRoundTrip(
                    mapper,
                    KnowledgePolicy.class,
                    "{\"bindings\":[{\"policyId\":\"fixture\",\"revision\":\"1\",\"destinations\":[],\"learningAllowed\":false,\"reusable\":true,\"retainUntilEpochMilli\":4070908800000}]}");
            assertFixtureRoundTrip(
                    mapper,
                    CoordinatorRecords.ContentRetentions.class,
                    "{\"runs\":{\"run\":{\"generation\":2,\"redacted\":false}}}");
            assertFixtureRoundTrip(
                    mapper,
                    CoordinatorRecords.RunContent.class,
                    "{\"runId\":\"run\",\"generation\":2,\"summary\":\"done\","
                            + "\"checkpoints\":{\"step\":\"text\"},"
                            + "\"outcomeText\":{\"reason\":\"fixture\",\"qualifications\":[\"observed\"]}}");
            assertFixtureRoundTrip(
                    mapper,
                    RunBudgetLedger.State.class,
                    "{\"runId\":\"run\",\"invocations\":2,\"toolCalls\":1,"
                            + "\"limits\":{\"maxInvocations\":2,\"maxRequests\":4},"
                            + "\"requests\":{\"request\":{\"inputTokens\":10,\"outputTokens\":10,\"settled\":true}}}");
        }
    }

    private static <T> void assertFixtureRoundTrip(final JsonMapper mapper, final Class<T> type, final String json) {
        final var value = mapper.fromString(type, json);
        assertEquals(value, mapper.fromString(type, mapper.toString(value)));
    }

    private void journey(final boolean continuation) throws Exception {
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
        final var tls = tls(home);
        final var calls = new AtomicInteger();
        final var upstreamFailure = new AtomicReference<Throwable>();
        final var upstream = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setHttpsConfigurator(new HttpsConfigurator(tls));
        upstream.createContext("/repo.git", exchange -> {
            try (exchange) {
                try {
                    calls.incrementAndGet();
                    assertEquals("/repo.git/info/refs", exchange.getRequestURI().getPath());
                    assertEquals(
                            "service=git-upload-pack", exchange.getRequestURI().getRawQuery());
                    assertEquals(token, exchange.getRequestHeaders().getFirst("Authorization"));
                    final var ref = HEAD + " HEAD\n";
                    final var data = ("001e# service=git-upload-pack\n0000" + "%04x".formatted(ref.length() + 4) + ref
                                    + "0000")
                            .getBytes(StandardCharsets.US_ASCII);
                    exchange.getResponseHeaders().set("Content-Type", "application/x-git-upload-pack-advertisement");
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                } catch (final Throwable failure) {
                    upstreamFailure.compareAndSet(null, failure);
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
        upstream.start();
        try (final var container = jsonContainer();
                final var handle = container.lookup(JsonMapper.class);
                final var fixture = new Fixture(root, handle.instance(), clock, continuation, 0);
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
            final var url = "https://127.0.0.1:" + upstream.getAddress().getPort() + "/repo.git";
            final var gitPolicy = new BestieGitPolicy(
                    () -> new BestieConfigurationService.Resolved(
                            Map.of(
                                    "bestie",
                                    Map.of(
                                            "git",
                                                    Map.of(
                                                            "privateBridge",
                                                            true,
                                                            "grants",
                                                            Map.of(
                                                                    "origin",
                                                                    Map.of(
                                                                            "revision",
                                                                            "v1",
                                                                            "enabled",
                                                                            true,
                                                                            "alias",
                                                                            "origin",
                                                                            "upstream",
                                                                            url,
                                                                            "permission",
                                                                            "read",
                                                                            "anonymous",
                                                                            false,
                                                                            "secret",
                                                                            "UPSTREAM",
                                                                            "authentication",
                                                                            "authorization-header"))),
                                            "executionPolicies",
                                                    Map.of("git", Map.of("gitGrants", List.of("origin"))))),
                            Map.of(),
                            null,
                            null,
                            null),
                    () -> vault,
                    mapper);
            // Same composition as BestieWorkerProducer: production admission plus owner Git metadata.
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
            try (final var git = new BestieGitService(
                            home,
                            gitPolicy,
                            secrets,
                            fixture.clock,
                            tls,
                            fixture.records,
                            fixture.gate,
                            new BestieGitPublicationLedger(fixture.journal, mapper, fixture.clock),
                            () -> {
                                throw new AssertionError("Read must not construct publisher");
                            });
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
                                    BestieGitProductionJourneyTest.class.getName(),
                                    root.toString(),
                                    Boolean.toString(continuation),
                                    clock.instant().toString()),
                            DISCARD);
                    final var coordinator = new BestieCoordinator(
                            fixture.journal,
                            mapper,
                            fixture.clock,
                            () -> fixture.catalog,
                            authority,
                            launcher,
                            new ResultSanitizer(new PersistentContentSecrets(secrets)),
                            1,
                            4,
                            git,
                            DISCARD)) {
                final var run = coordinator.runNow("owner", "git-journey", "git", "task-v1", Map.of());
                coordinator.tick();
                awaitWorkerExit(launcher, 1);
                System.out.println("CONTROLLER_BEFORE_RECONCILE");
                System.out.println("WORKER_DIAGNOSTICS=" + redact(read(root.resolve("worker-diagnostics"))));
                coordinator.tick();
                if (continuation) {
                    final var waiting = new CoordinatorRecords(fixture.journal, mapper)
                            .read()
                            .state()
                            .runs()
                            .get(run.id());
                    assertEquals(RunStatus.WAITING, waiting.status());
                    assertTrue(waiting.claimsHeld());
                    assertEquals(1, waiting.invocation());
                    assertEquals(Map.of("git-checkpoint", "private-git-ok"), waiting.checkpoints());
                    assertEquals(run.expiresAt(), coordinator.task(run.id()).expiresAt());
                    assertTrue(git.attemptResourcesDrained(waiting));
                    assertTrue(git.attemptEffectsResolved(waiting));
                    final var first = taskBinding(fixture, run.id(), 1);
                    final var firstReceipt = fixture.records
                            .latest(
                                    BestieGitReadOnlyReceipt.KIND,
                                    first.invocation().attempt(),
                                    BestieGitReadOnlyReceipt.class)
                            .orElseThrow();
                    final var oldBasic = secrets.mandatoryValues().stream()
                            .filter(it -> it.startsWith("Basic "))
                            .findFirst()
                            .orElseThrow();
                    final var firstBudget = new RunBudgetLedger(fixture.journal, clock).state(run.id());
                    assertEquals(1, firstBudget.invocations());
                    assertEquals(2, firstBudget.requests().size());
                    assertEquals(1, firstBudget.toolCalls());
                    final var diagnostics = read(root.resolve("worker-diagnostics"));
                    final var firstRepository = URI.create(read(root.resolve("worker-repository-1")));
                    rejectOldCredential(firstRepository, oldBasic);
                    assertEquals(
                            "not-ready",
                            assertThrows(
                                            BestieJournal.JournalException.class,
                                            () -> coordinator.resume(
                                                    "owner", "too-early", run.id(), waiting.generation()))
                                    .code());
                    coordinator.tick();
                    assertEquals(RunStatus.WAITING, coordinator.task(run.id()).status());
                    assertEquals(firstBudget, new RunBudgetLedger(fixture.journal, clock).state(run.id()));
                    assertEquals(diagnostics, read(root.resolve("worker-diagnostics")), "No model calls while WAITING");
                    assertEquals(1, calls.get());
                    clock.set(Instant.parse(waiting.nextEligible()));
                    final var queued = coordinator.resume("owner", "eligible", run.id(), waiting.generation());
                    assertEquals(RunStatus.QUEUED, queued.status());
                    assertTrue(queued.claimsHeld());
                    assertEquals(run.expiresAt(), queued.expiresAt());
                    assertEquals(firstBudget, new RunBudgetLedger(fixture.journal, clock).state(run.id()));
                    coordinator.tick();
                    awaitWorkerExit(launcher, 2);
                    coordinator.tick();
                    final var second = taskBinding(fixture, run.id(), 2);
                    final var secondRepository = URI.create(read(root.resolve("worker-repository-2")));
                    assertEquals(
                            firstRepository.getPort(),
                            secondRepository.getPort(),
                            "Eligible continuation must reuse the logical task's embedded listener");
                    assertNotEquals(firstRepository.getPath(), secondRepository.getPath());
                    final var secondReceipt = fixture.records
                            .latest(
                                    BestieGitReadOnlyReceipt.KIND,
                                    second.invocation().attempt(),
                                    BestieGitReadOnlyReceipt.class)
                            .orElseThrow();
                    assertNotEquals(first.session(), second.session());
                    assertNotEquals(first.invocation(), second.invocation());
                    assertNotEquals(
                            first.invocation().attempt(), second.invocation().attempt());
                    assertEquals(first.invocation().run(), second.invocation().run());
                    assertNotEquals(firstReceipt.scopeUsername(), secondReceipt.scopeUsername());
                    assertEquals(firstReceipt.selectionFingerprint(), secondReceipt.selectionFingerprint());
                    final var credentials = secrets.mandatoryValues().stream()
                            .filter(it -> it.startsWith("Basic "))
                            .toList();
                    assertEquals(2, credentials.size(), "Each actual GIT_OPEN must mint a fresh credential");
                    assertEquals(
                            2,
                            credentials.stream()
                                    .map(it -> BestieConfigurationFingerprint.digest(mapper, it))
                                    .distinct()
                                    .count());
                    final var finished = new CoordinatorRecords(fixture.journal, mapper)
                            .read()
                            .state()
                            .runs()
                            .get(run.id());
                    assertEquals(waiting.spec(), finished.spec(), "Continuation retains root budget and claims");
                    assertEquals(run.expiresAt(), coordinator.task(run.id()).expiresAt());
                    assertEquals(2, finished.invocation());
                    final var total = new RunBudgetLedger(fixture.journal, clock).state(run.id());
                    assertEquals(2, total.invocations());
                    assertTrue(total.requests()
                            .keySet()
                            .containsAll(firstBudget.requests().keySet()));
                    assertFalse(
                            mapper.toString(fixture.store.load(first.session())).contains(oldBasic));
                }
                System.out.println("CONTROLLER_AFTER_RECONCILE");
                final var current = new CoordinatorRecords(fixture.journal, mapper)
                        .read()
                        .state()
                        .runs()
                        .get(run.id());
                System.out.println("CONTROLLER_CURRENT status=" + current.status());
                System.out.println("CONTROLLER_LEDGER");
                System.out.println("UPSTREAM_CALLS=" + calls.get());
                // No fabricated remote-effects receipt: inspect the observed outcome independently of run
                // status.
                final var source = new LearningSources(fixture.records, mapper)
                        .all().stream()
                                .filter(it -> it.purpose() == LearningSources.Purpose.TASK)
                                .filter(it -> !continuation
                                        || taskBinding(fixture, run.id(), 2)
                                                .session()
                                                .equals(it.session()))
                                .findFirst()
                                .orElseThrow();
                final var binding = fixture.records
                        .latest(BestieGitSessionBinding.KIND, source.session(), BestieGitSessionBinding.class)
                        .orElseThrow();
                assertEquals(run.id(), binding.invocation().run());
                assertEquals(source.session(), binding.session());
                assertNotEquals(
                        ProcessHandle.current().pid(), binding.invocation().pid());
                assertFalse(
                        ProcessHandle.of(binding.invocation().pid())
                                .map(ProcessHandle::isAlive)
                                .orElse(false),
                        "Owned worker must have exited");
                final var owner = fixture.records
                        .latest("task-transcript-owner", source.session(), BestieTaskTranscriptPurge.Ownership.class)
                        .orElseThrow();
                assertEquals(owner, binding.owner(), "Worker and controller must agree on root ownership");
                final var retained = new CoordinatorRecords(fixture.journal, mapper)
                        .read()
                        .state()
                        .runs()
                        .get(run.id());
                final var controllerSpec = mapper.toString(retained.spec());
                final var workerSpec = Files.readString(root.resolve("worker-spec.json"));
                System.out.println("CONTROLLER_SPEC_OBSERVED");
                System.out.println("WORKER_SPEC_OBSERVED");
                assertEquals(
                        mapper.fromString(Object.class, controllerSpec),
                        mapper.fromString(Object.class, workerSpec),
                        "Decoded worker/controller spec trees must match before comparing identities");
                assertEquals(
                        fixture.records.specFingerprint(retained.spec()),
                        owner.invocation(),
                        "Worker and controller must agree on the pinned invocation fingerprint");
                final var diagnostic = root.resolve("child-failure");
                System.out.println("PERSISTED_HISTORY_OBSERVED");
                assertFalse(Files.exists(diagnostic), () -> read(diagnostic));
                assertNull(upstreamFailure.get());
                assertEquals(
                        continuation ? 2 : 1, calls.get(), "Only upload-pack discovery may reach the HTTPS upstream");
                assertEquals(RunStatus.SUCCEEDED, current.status());
                assertFalse(current.claimsHeld(), "Qualified read-only completion must release conflict claims");
                assertTrue(git.attemptResourcesDrained(current), "Proxy and relay must positively drain");
                assertTrue(
                        git.attemptEffectsResolved(current), "Resource drainage alone is not read-only effect proof");
                assertNotNull(coordinator.outcome(run.id()));
                assertEquals("private-git-ok", coordinator.outcome(run.id()).summary());
                assertTrue(fixture.records
                        .latest("task-transcript-owner", source.session(), BestieTaskTranscriptPurge.Ownership.class)
                        .isPresent());
                final var history = mapper.toString(fixture.store.load(source.session()));
                assertTrue(history.contains("private-git-ok"), "Persisted real BashTool result");
                assertFalse(history.contains(token));
                assertFalse(mapper.toString(coordinator.snapshot()).contains(token));
                assertTrue(secrets.mandatoryValues().contains(token), "Host registers the upstream header");
                final var ledger = new RunBudgetLedger(fixture.journal, fixture.clock).state(run.id());
                assertEquals(continuation ? 4 : 2, ledger.requests().size());
                assertTrue(ledger.requests().values().stream().allMatch(RunBudgetLedger.Reservation::settled));
                assertEquals(continuation ? 2 : 1, ledger.toolCalls());
                try (final var paths = Files.walk(home)) {
                    assertTrue(
                            paths.noneMatch(p -> p.getFileName().toString().equals("bridge")),
                            "Invocation private bridge must close");
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private void awaitWorkerExit(final WorkerLauncher launcher, final int invocation) throws Exception {
        final var exit = launcher.onExit();
        final var waitStarted = System.nanoTime();
        System.out.println(
                "JOURNEY_WAIT_BEGIN invocation=" + invocation + " wall=" + Instant.now() + " nano=" + waitStarted);
        final var ready = root.resolve("worker-ready-" + invocation);
        final var startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try {
            // Cold JVM/codec startup has its own bound; this marker grants no execution or closure authority.
            while (!Files.isRegularFile(ready)) {
                if (exit.isDone()) {
                    exit.get();
                    fail("Worker exited before invocation " + invocation + " was ready: "
                            + redact(read(root.resolve("child-failure"))));
                }
                if (System.nanoTime() >= startupDeadline) {
                    throw new TimeoutException("Worker startup exceeded 20 seconds for invocation " + invocation);
                }
                TimeUnit.MILLISECONDS.sleep(20);
            }
            System.out.println(
                    "JOURNEY_READY invocation=" + invocation + " wall=" + Instant.now() + " nano=" + System.nanoTime());
            exit.get(20, TimeUnit.SECONDS);
            System.out.println("JOURNEY_EXIT_OBSERVED invocation=" + invocation + " wall=" + Instant.now()
                    + " elapsedNanos=" + (System.nanoTime() - waitStarted));
        } catch (final TimeoutException | InterruptedException failure) {
            final var phase = failure instanceof InterruptedException ? "JOURNEY_INTERRUPTED" : "JOURNEY_TIMEOUT";
            System.out.println(phase + " invocation=" + invocation + " wall=" + Instant.now() + " elapsedNanos="
                    + (System.nanoTime() - waitStarted));
            System.out.println("WORKER_DIAGNOSTICS=" + redact(read(root.resolve("worker-diagnostics"))));
            System.out.println("CHILD_FAILURE_PRESENT=" + Files.isRegularFile(root.resolve("child-failure")));
            throw failure;
        }
    }

    /** Test-only worker entry point; the launch ticket and specification come exclusively from production IPC. */
    public static void main(final String[] args) throws Exception {
        final var root = Path.of(args[0]);
        diagnose(root, "ENTRY");
        final var continuation = Boolean.parseBoolean(args[1]);
        final var clock = new JourneyClock(Instant.parse(args[2]));
        diagnose(root, "JSON_CONTAINER_START_BEGIN");
        try (final var container = jsonContainer()) {
            diagnose(root, "JSON_CONTAINER_START_END");
            diagnose(root, "MAPPER_LOOKUP_BEGIN");
            try (final var handle = container.lookup(JsonMapper.class)) {
                diagnose(root, "MAPPER_LOOKUP_END");
                diagnose(root, "MAPPER_INSTANCE_BEGIN");
                final var mapper = handle.instance();
                diagnose(root, "MAPPER_INSTANCE_END");
                final WorkerProtocol.Launch launch;
                diagnose(root, "LAUNCH_DECODE_BEGIN");
                try (final var input = new DataInputStream(System.in)) {
                    launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
                }
                diagnose(root, "LAUNCH_DECODE_END");
                try (final var control = new WorkerControl(mapper, launch, clock)) {
                    diagnose(root, "REGISTER_BEGIN");
                    final var admitted = control.register();
                    diagnose(root, "REGISTER_END");
                    final var invocation = admitted.checkpoints().isEmpty() ? 1 : 2;
                    if (invocation == 2) {
                        assertEquals(Map.of("git-checkpoint", "private-git-ok"), admitted.checkpoints());
                        clock.set(clock.instant().plusSeconds(1));
                    }
                    assertNotNull(admitted.spec());
                    Files.writeString(root.resolve("worker-spec.json"), mapper.toString(admitted.spec()));
                    diagnose(root, "FIXTURE_CONSTRUCTION_BEGIN");
                    try (final var fixture = new Fixture(root, mapper, clock, continuation, invocation)) {
                        diagnose(root, "FIXTURE_CONSTRUCTION_END");
                        Files.writeString(
                                root.resolve("worker-ready-" + invocation),
                                Long.toString(ProcessHandle.current().pid()),
                                StandardOpenOption.CREATE_NEW);
                        diagnose(root, "EXECUTE_BEGIN");
                        final var completion =
                                fixture.workers.execute(admitted.spec(), admitted.checkpoints(), control);
                        diagnose(root, "EXECUTE_RETURN");
                        diagnose(
                                root,
                                "BEFORE_COMPLETE rounds=" + fixture.rounds.get() + " cancelled=" + control.cancelled());
                        try {
                            control.complete(completion);
                            diagnose(root, "COMPLETE_ACCEPTED");
                        } catch (final Throwable failure) {
                            diagnose(root, "COMPLETE_DENIED cancelled=" + control.cancelled());
                            throw failure;
                        }
                        assertEquals(2, fixture.rounds.get());
                        diagnose(root, "FIXTURE_CLOSE_BEGIN");
                    }
                    diagnose(root, "FIXTURE_CLOSE_END");
                    diagnose(root, "CONTROL_CLOSE_BEGIN");
                }
                diagnose(root, "CONTROL_CLOSE_END");
                diagnose(root, "MAPPER_HANDLE_CLOSE_BEGIN");
            }
            diagnose(root, "MAPPER_HANDLE_CLOSE_END");
            diagnose(root, "JSON_CONTAINER_CLOSE_BEGIN");
        } catch (final Throwable failure) {
            Files.writeString(root.resolve("child-failure"), redact(stack(failure)));
            throw failure;
        }
        diagnose(root, "JSON_CONTAINER_CLOSE_END");
        diagnose(root, "EXIT");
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

        private Fixture(
                final Path root,
                final JsonMapper mapper,
                final Clock clock,
                final boolean continuation,
                final int invocation)
                throws Exception {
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
            final Emitter errors = new Emitter() {
                @Override
                public <T> void emit(final T event) {
                    if (event instanceof io.yupiik.ia.agent.core.agent.AgentEvent.Error error) {
                        diagnose(root, "AGENT_ERROR");
                    }
                }
            };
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
                    errors,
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
                                    .forEach(message -> diagnose(root, "TOOL_RESULT_RETURN"));
                            final var bounded = new ChatCompletionRequest(
                                    "m", request.messages(), null, false, List.of(), null, 128, null, Map.of());
                            diagnose(root, "WIRE_RESERVE_BEGIN round=" + rounds.get());
                            final var operation =
                                    budget.reserveWire(bounded, provider, ApiFlavor.COMPLETIONS, body(mapper, bounded));
                            diagnose(root, "WIRE_RESERVE_END round=" + rounds.get());
                            diagnose(root, "WIRE_SETTLE_BEGIN round=" + rounds.get());
                            budget.settle(operation, new Usage(10L, 10L, 20L));
                            diagnose(root, "WIRE_SETTLE_END round=" + rounds.get());
                            if (rounds.getAndIncrement() == 0) {
                                final var toolMessage = Message.assistant(
                                        null,
                                        List.of(new ToolCall(
                                                "private-git",
                                                "function",
                                                new ToolCall.FunctionCall(
                                                        "bash",
                                                        mapper.toString(
                                                                Map.of("command", script(home), "timeout_seconds", 8))),
                                                null)));
                                diagnose(root, "TOOL_CALL_RETURN");
                                return toolMessage;
                            }
                            final var diagnostics = request.messages().stream()
                                    .filter(message ->
                                            "tool".equals(message.role()) && "private-git".equals(message.toolCallId()))
                                    .map(message -> commandDiagnostics(String.valueOf(message.content())))
                                    .toList();
                            diagnose(root, "TOOL_DIAGNOSTICS " + diagnostics);
                            assertTrue(
                                    request.messages().stream()
                                            .anyMatch(message -> "tool".equals(message.role())
                                                    && "private-git".equals(message.toolCallId())
                                                    && message.content()
                                                            .toString()
                                                            .contains("private-git-ok")),
                                    "Mandatory sandbox Bash must complete read and write-denial assertions: "
                                            + diagnostics);
                            if (continuation) {
                                final var result = request.messages().stream()
                                        .filter(it -> "tool".equals(it.role()))
                                        .findFirst()
                                        .orElseThrow();
                                final var repository = Pattern.compile("invocation-repository=(http://[^\\s\\\"]+)")
                                        .matcher(result.content().toString());
                                assertTrue(repository.find());
                                try {
                                    Files.writeString(
                                            root.resolve("worker-repository-" + invocation), repository.group(1));
                                } catch (final java.io.IOException failure) {
                                    throw new java.io.UncheckedIOException(failure);
                                }
                                if (invocation == 1) {
                                    return Message.assistant(
                                            mapper.toString(Map.of(
                                                    "outcome",
                                                            Map.of(
                                                                    "status",
                                                                    "waiting",
                                                                    "summary",
                                                                    "private-git-ok",
                                                                    "artifacts",
                                                                    List.of(),
                                                                    "evidence",
                                                                    List.of(),
                                                                    "checkpoint",
                                                                    "git-checkpoint",
                                                                    "reason",
                                                                    "Explicit continuation fixture",
                                                                    "nextEvaluation",
                                                                    clock.instant()
                                                                            .plusSeconds(1)
                                                                            .toString()),
                                                    "checkpoints", Map.of("git-checkpoint", "private-git-ok"))),
                                            List.of());
                                }
                                assertTrue(
                                        request.messages().stream()
                                                .anyMatch(it -> it.content() != null
                                                        && it.content()
                                                                .toString()
                                                                .contains("git-checkpoint")),
                                        "Fresh TASK runtime receives the original checkpoint");
                            }
                            return Message.assistant("""
                  {"status":"completed","summary":"private-git-ok","artifacts":[],"evidence":[]}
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
           "prompt":"Read the disposable Git origin and verify write denial.","executionPolicy":"git",
           "mode":"BUILD","modelRef":"$p/m","restrictions":{"tools":["bash"],"gitGrants":["origin"]},
           "limits":{"maxDuration":"PT1M","maxInvocationDuration":"PT16S","maxModelRoundsPerInvocation":4,
           "maxRequests":%d,"maxInputTokens":%d,"maxOutputTokens":2048,"maxToolCalls":%d,
           "maxResultBytes":65536,"maxArtifactBytes":65536}%s}
          """.formatted(
                            mapper.toString(root.resolve("checkout").toString()),
                            continuation ? 4 : 2,
                            continuation ? 128000 : 64000,
                            continuation ? 2 : 1,
                            continuation
                                    ? ",\"continuation\":{\"maxInvocations\":2,\"minDelay\":\"PT1S\",\"defaultDelay\":\"PT1S\"}"
                                    : ""));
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

    private static BestieGitSessionBinding taskBinding(final Fixture fixture, final String run, final long generation) {
        return new LearningSources(fixture.records, fixture.mapper)
                .all().stream()
                        .filter(it -> it.purpose() == LearningSources.Purpose.TASK)
                        .map(it -> fixture.records
                                .latest(BestieGitSessionBinding.KIND, it.session(), BestieGitSessionBinding.class)
                                .orElseThrow())
                        .filter(it -> run.equals(it.invocation().run())
                                && generation == it.invocation().generation())
                        .findFirst()
                        .orElseThrow();
    }

    private static void rejectOldCredential(final URI repository, final String authorization) throws Exception {
        // This is a revocation probe only, never a substitute for worker Git/Bash execution.
        // Match native Git's HTTP/1.1 request; the strict proxy intentionally rejects h2c upgrade
        // headers before authentication, which would otherwise mask the revocation assertion.
        try (final var client =
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            final var response = client.send(
                    HttpRequest.newBuilder(URI.create(repository + "/info/refs?service=git-upload-pack"))
                            .timeout(Duration.ofSeconds(5))
                            .header("Authorization", authorization)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(401, response.statusCode(), "Retired credential is rejected by the still-live task listener");
        }
    }

    private static final class JourneyClock extends Clock {
        private final AtomicReference<Instant> now;

        private JourneyClock(final Instant initial) {
            now = new AtomicReference<>(initial);
        }

        private void set(final Instant instant) {
            now.set(instant);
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

    private static List<String> commandDiagnostics(final String output) {
        // Only fixed phase labels and a bounded numeric status leave the tool output. Never include
        // arbitrary output, repository URLs, capability paths, or authentication values.
        final var result = new ArrayList<String>();
        for (final var phase : List.of(
                "PRIVATE_GIT_READ_BEGIN", "PRIVATE_GIT_READ_END",
                "PRIVATE_GIT_COMMIT_BEGIN", "PRIVATE_GIT_COMMIT_END",
                "PRIVATE_GIT_DENIAL_BEGIN", "PRIVATE_GIT_DENIAL_END")) {
            if (output.contains(phase)) {
                result.add(phase);
            }
        }
        result.add("timedOut=" + output.contains("Command timed out after "));
        result.add("interrupted=" + output.contains("Interrupted"));
        final var exit = COMMAND_EXIT.matcher(output);
        if (exit.find()) {
            result.add("exit=" + exit.group(1));
        }
        return List.copyOf(result);
    }

    private static String script(final Path home) {
        // Discover only the disposable origin URL from production Git config, never print its auth
        // header.
        return "set -eu; test -z \"${GH_TOKEN-}\"; test -z \"${UPSTREAM-}\"; "
                + "test ! -r '" + home.resolve("vault") + "'; "
                + "if env | grep -q 'Bearer '; then exit 90; fi; "
                + "url=$(git config --get-regexp '^http\\..*\\.proxy$' | "
                + "sed -n 's/^http\\.\\(http:.*\\.git\\)\\.proxy.*$/\\1/p'); test -n \"$url\"; "
                + "echo invocation-repository=$url; "
                + "echo PRIVATE_GIT_READ_BEGIN >&2; "
                + "git ls-remote \"$url\" > refs; grep -q '^" + HEAD + "' refs; "
                + "echo PRIVATE_GIT_READ_END >&2; "
                + "git init -q .; echo fixture >> file; git add file; "
                + "echo PRIVATE_GIT_COMMIT_BEGIN >&2; "
                + "git -c user.name=Fixture -c user.email=fixture@example.invalid commit -qm fixture; "
                + "echo PRIVATE_GIT_COMMIT_END >&2; echo PRIVATE_GIT_DENIAL_BEGIN >&2; "
                + "if git push \"$url\" HEAD:refs/heads/main >push-output 2>&1; then exit 91; fi; "
                + "grep -q '403' push-output; echo PRIVATE_GIT_DENIAL_END >&2; echo private-git-ok";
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
        // Serialization-only fixture: Fusion still discovers modules and owns codec creation.
        // Record components (including generic values/enums) are selected transitively. Pins are
        // encoded strings, journal payloads are independent, and Object values need concrete roots.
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
        // This serialization-only fixture uses the real generated codecs, not application discovery.
        // Register their owning modules before applying the existing transitive model filter.
        return ConfiguringContainer.of()
                .disableAutoDiscovery(true)
                .register(new YcaCoreModule(), new BestieModule(), new OpenAiModule(), new JsonModule())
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
                    Instant.now() + " nano=" + System.nanoTime() + " pid="
                            + ProcessHandle.current().pid()
                            + " start="
                            + ProcessHandle.current().info().startInstant().orElse(null)
                            + " " + redact(message) + "\n",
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
