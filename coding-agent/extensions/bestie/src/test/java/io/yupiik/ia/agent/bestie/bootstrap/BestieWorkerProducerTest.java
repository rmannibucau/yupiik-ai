/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.main.CliLauncher;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieAdmissionTestDefaults;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorReceiptWorker;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger.DailyLimits;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerCredentials;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.bestie.runtime.WorkerRouteQualification;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol.Completion;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol.Operation;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol.Reply;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real service discovery and generated Fusion producers, never a manually assembled worker graph. */
class BestieWorkerProducerTest {
    @TempDir
    Path root;

    private final AtomicInteger secretLookups = new AtomicInteger();
    private boolean rejectSecretLookups;

    @ParameterizedTest
    @ValueSource(strings = {"completed", "failed", "cancelled"})
    void workerRunsRealBootstrapCanonicalSessionAndExactReadonlyTools(final String mode) throws Exception {
        configured("");
        writeMarkdownAgentShadows();
        final var file = root.resolve("configuration.json");
        Files.writeString(
                file,
                Files.readString(file)
                        .replace("\"BUILD\"", "\"PLAN\"")
                        .replace(
                                "\"bestie\":{\"execution\":{",
                                "\"bestie\":{\"execution\":{\"tempRoot\":\"" + root.resolve("scratch") + "\",")
                        .replace("\"maxModelRoundsPerInvocation\":2", "\"maxModelRoundsPerInvocation\":250")
                        .replace(
                                "\"tools\":{\"parallelReadonly\":false}",
                                "\"llm\":{\"maxIterations\":250},\"tools\":{\"parallelReadonly\":false}"));
        Files.writeString(root.resolve("project/fixture.txt"), "READONLY-CONTAINED-WORKER\n");
        try (final var container = container(new AtomicInteger(), false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var journal = container.lookup(BestieJournal.class);
                final var profile = container.lookup(BestieProductProfile.class)) {
            final var definitions = catalog.instance().get();
            final var task = definitions.tasks().get("review").definition();
            final var admitted = authority.instance().authorize(definitions, "review", task, Map.of());
            final var spec = new CoordinatorModels.RunSpec(
                    "review",
                    "revision",
                    definitions.revision(),
                    task,
                    Map.of(),
                    admitted.content(),
                    admitted.claims(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
            final var services = root.resolve("fixture-services/META-INF/services");
            Files.createDirectories(services);
            Files.writeString(services.resolve(FusionModule.class.getName()), NamespaceFixtureModule.class.getName());
            final var command = new ArrayList<>(BestieControllerProducer.workerCommand(profile.instance()));
            tuneFixtureJvm(command);
            command.set(
                    command.indexOf("io.yupiik.fusion.framework.api.main.CliLauncher"), FixtureEntry.class.getName());
            command.add(1, "-Dbestie.fixture.diagnostics=" + root.resolve("worker-failure"));
            command.add(1, "-Dbestie.fixture.mode=" + mode);
            BestieAdmissionTestDefaults.configuration(root, Map.of())
                    .forEach((key, value) -> command.add(1, "-D" + key + "=" + value));
            final var cp = command.indexOf("-cp") + 1;
            command.set(cp, root.resolve("fixture-services") + File.pathSeparator + command.get(cp));
            // The test module replaces only the model transport with an in-process, accounted
            // fixture. Bootstrap, worker control, factory, tools and canonical stores are real.
            final var completed = new AtomicReference<Completion>();
            final var seenPid = new AtomicLong();
            final var requests = new AtomicInteger();
            final var registered = new CompletableFuture<Long>();
            try (final var launcher = WorkerLauncher.create(
                    profile.instance().home().resolve("control"),
                    mapper.instance(),
                    () -> command,
                    TestBestieEmitter.DISCARD)) {
                final var gate =
                        new ServiceAdmissionGate(profile.instance().home(), journal.instance(), mapper.instance());
                launcher.start(request -> {
                    assertTrue(request.pid() > 1, "Controller must never persist namespace-local PID1");
                    seenPid.compareAndSet(0, request.pid());
                    assertEquals(seenPid.get(), request.pid());
                    if (request.operation() == WorkerProtocol.Operation.REGISTER) {
                        // WorkerLauncher authenticates requests before invoking this controller handler.
                        registered.complete(request.pid());
                    }
                    if (request.operation() == WorkerProtocol.Operation.REQUEST
                            && requests.incrementAndGet() == 2
                            && mode.equals("cancelled")) {
                        return new Reply(1, false, "revoked", request.revision(), null, null, Map.of(), null, null);
                    }
                    if (request.operation() == WorkerProtocol.Operation.COMPLETE) {
                        completed.set(request.completion());
                    }
                    return new Reply(
                            1,
                            true,
                            "ok",
                            request.revision(),
                            Instant.now().plusSeconds(30).toString(),
                            spec,
                            Map.of(),
                            null,
                            null);
                });
                final var process = launcher.launch("run", "attempt", 1, 0, gate);
                final var diagnostic = root.resolve("worker-failure");
                awaitRegistration(process, registered, diagnostic, 20);
                awaitCompletion(process, diagnostic, 10);
                awaitWorkerClosure(launcher, gate, process, diagnostic);
                assertEquals(
                        mode.equals("cancelled") ? 1 : 0,
                        process.exitValue(),
                        () -> "Execution phase: unexpected worker exit\n" + readFailure(diagnostic));
                if (!mode.equals("cancelled")) {
                    assertNotNull(completed.get(), "Real worker must complete its actual session, not just exit");
                    assertTrue(completed.get().terminationQualified());
                    assertTrue(completed.get().effectsResolved());
                    if (mode.equals("failed")) {
                        assertEquals(
                                "failed", completed.get().outcome().status().toJsonString());
                        assertEquals(
                                "invalid-completion", completed.get().outcome().reason());
                    } else {
                        assertEquals(
                                "completed", completed.get().outcome().status().toJsonString());
                    }
                } else {
                    assertNull(completed.get(), "Cancellation must never emit an outcome");
                }
                assertEquals(process.pid(), seenPid.get(), "Controller tracks its exact spawned worker");
                assertFalse(gate.workerKnownClosed("attempt", 2));
                assertTrue(journal.instance().snapshot().entries().stream()
                        .anyMatch(entry -> entry.kind().equals("task-transcript-owner")));
                final var sessions = profile.instance().home().resolve("sessions");
                try (final var paths = Files.walk(sessions)) {
                    final var transcripts = paths.filter(path -> path.toString().endsWith(".jsonl"))
                            .toList();
                    assertEquals(1, transcripts.size());
                    final var text = Files.readString(transcripts.getFirst());
                    assertTrue(text.contains("READONLY-CONTAINED-WORKER"), text);
                    assertTrue(text.contains("fixture.txt"), text);
                }
                assertTrue(gate.workersKnownEmpty());
            }
        }
    }

    @Test
    @Timeout(45)
    void workerRevalidatesCustomMetadataWithoutControllerExecutablesAndInvokesChargedProxy() throws Exception {
        configured("");
        final var file = root.resolve("configuration.json");
        // Deliberately unusable private executable settings: this journey must use only the RPC proxy.
        Files.writeString(
                file,
                Files.readString(file)
                        .replace("\"name\":\"reviewer\"", "\"name\":\"reviewer\",\"tools\":[\"fixture_custom\"]")
                        .replace("\"read\",\"glob\",\"grep\"", "\"fixture_custom\"")
                        .replace("\"tools\":{\"parallelReadonly\":false}", """
                        "sandbox":{"enabled":true,"trustedIntegrations":["custom:fixture_custom"]},
                        "tools":{"parallelReadonly":false,"custom":[{
                          "name":"fixture_custom","description":"Public custom fixture metadata",
                          "jsonSchema":"{\\"type\\":\\"object\\"}","readonly":true,
                          "binary":"/private/controller-only-fixture","args":["private-controller-argument"],
                          "environment":{"set":{"FIXTURE_PRIVATE":"private-controller-environment"}}}]}
                        """)
                        .replace(
                                "\"bestie\":{",
                                "\"permissions\":{\"allow\":[\"fixture_custom\"]},"
                                        + "\"bestie\":{\"customTools\":{\"enabled\":true},"));
        try (final var container = container(new AtomicInteger(), false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var journal = container.lookup(BestieJournal.class);
                final var profile = container.lookup(BestieProductProfile.class)) {
            final var definitions = catalog.instance().get();
            final var task = definitions.tasks().get("review").definition();
            final var admitted = authority.instance().authorize(definitions, "review", task, Map.of());
            final var spec = new CoordinatorModels.RunSpec(
                    "review",
                    "revision",
                    definitions.revision(),
                    task,
                    Map.of(),
                    admitted.content(),
                    admitted.claims(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
            final var selection = BestieCustomTools.selection(spec, mapper.instance());
            assertEquals(1, selection.descriptors().size());
            final var descriptor = selection.descriptors().getFirst();
            assertEquals("fixture_custom", descriptor.name());
            assertFalse(mapper.instance().toString(selection).contains("/private/controller-only-fixture"));
            assertFalse(mapper.instance().toString(selection).contains("private-controller"));
            final var services = root.resolve("fixture-services/META-INF/services");
            Files.createDirectories(services);
            Files.writeString(services.resolve(FusionModule.class.getName()), NamespaceFixtureModule.class.getName());
            final var command = new ArrayList<>(BestieControllerProducer.workerCommand(profile.instance()));
            tuneFixtureJvm(command);
            command.set(
                    command.indexOf("io.yupiik.fusion.framework.api.main.CliLauncher"), FixtureEntry.class.getName());
            command.add(1, "-Dbestie.fixture.diagnostics=" + root.resolve("worker-failure"));
            command.add(1, "-Dbestie.fixture.mode=custom");
            BestieAdmissionTestDefaults.configuration(root, Map.of())
                    .forEach((key, value) -> command.add(1, "-D" + key + "=" + value));
            final var cp = command.indexOf("-cp") + 1;
            command.set(cp, root.resolve("fixture-services") + File.pathSeparator + command.get(cp));
            final var registered = new CompletableFuture<Long>();
            final var completed = new AtomicReference<Completion>();
            final var tools = new AtomicInteger();
            final var invocations = new AtomicInteger();
            final var requests = new AtomicInteger();
            // Keep both calls in the single bootstrap witness: the second result must leave
            // unresolved effects on the same worker that successfully handled the first.
            final var invocationIds = new HashSet<String>();
            try (final var launcher = WorkerLauncher.create(
                    profile.instance().home().resolve("control"),
                    mapper.instance(),
                    () -> command,
                    TestBestieEmitter.DISCARD)) {
                final var gate =
                        new ServiceAdmissionGate(profile.instance().home(), journal.instance(), mapper.instance());
                // WorkerLauncher authenticates this controlled controller endpoint. Coordinator authorization
                // is not replaced in production; this fixture observes the worker's real TOOL/RPC ordering.
                launcher.start(request -> {
                    WorkerCustomToolProtocol.Result result = null;
                    switch (request.operation()) {
                        case REGISTER -> registered.complete(request.pid());
                        case REQUEST -> {
                            assertTrue(requests.incrementAndGet() <= 2, "Only two model rounds are permitted");
                        }
                        case TOOL -> {
                            assertEquals(invocations.get() + 1, tools.incrementAndGet());
                            assertTrue(tools.get() <= 2);
                        }
                        case CUSTOM_INVOKE -> {
                            final var index = invocations.incrementAndGet();
                            assertEquals(index, tools.get(), "Every custom invocation needs its preceding TOOL charge");
                            assertEquals(descriptor.name(), request.custom().name());
                            assertEquals(descriptor.revision(), request.custom().revision());
                            assertNotNull(request.custom().id());
                            assertTrue(
                                    invocationIds.add(request.custom().id()), "Custom calls need distinct identities");
                            assertEquals(
                                    Map.of("case", index == 1 ? "json" : "error"),
                                    request.custom().arguments());
                            result = index == 1
                                    ? new WorkerCustomToolProtocol.Result(
                                            "{\"answer\":42}",
                                            null,
                                            null,
                                            true,
                                            request.custom().id())
                                    : new WorkerCustomToolProtocol.Result(null, "EXIT_NONZERO", 7);
                        }
                        case COMPLETE -> completed.set(request.completion());
                        default -> {}
                    }
                    return new Reply(
                            1,
                            true,
                            "ok",
                            request.revision(),
                            Instant.now().plusSeconds(30).toString(),
                            spec,
                            Map.of(),
                            null,
                            null,
                            result);
                });
                final var process = launcher.launch("run", "attempt", 1, 0, gate);
                final var diagnostic = root.resolve("worker-failure");
                awaitRegistration(process, registered, diagnostic, 20);
                awaitCompletion(process, diagnostic, 10);
                awaitWorkerClosure(launcher, gate, process, diagnostic);
                assertEquals(0, process.exitValue(), () -> readFailure(diagnostic));
                assertNotNull(completed.get(), () -> readFailure(diagnostic));
                assertTrue(completed.get().terminationQualified());
                // A qualified first custom call must not clear the second nonzero call's debt.
                // The worker must retain uncertainty despite successful transport closure.
                assertFalse(completed.get().effectsResolved());
                assertEquals(2, requests.get());
                assertEquals(2, tools.get());
                assertEquals(2, invocations.get());
            }
        }
    }

    private static void awaitRegistration(
            final Process process,
            final CompletableFuture<Long> registered,
            final Path diagnostic,
            final long startupSeconds)
            throws Exception {
        try {
            // An exited JVM cannot register later: do not blindly spend the startup budget.
            CompletableFuture.anyOf(registered, process.onExit()).get(startupSeconds, TimeUnit.SECONDS);
        } catch (final TimeoutException timeout) {
            fail("Startup phase: authenticated REGISTER not received within budget\n" + readFailure(diagnostic));
        }
        assertTrue(
                registered.isDone(),
                () -> "Startup phase: worker exited before authenticated REGISTER\n" + readFailure(diagnostic));
        assertEquals(process.pid(), registered.get(), "Startup phase: REGISTER must belong to the spawned worker");
    }

    private static void awaitCompletion(final Process process, final Path diagnostic, final long completionSeconds)
            throws InterruptedException {
        // Registration is readiness, not semantic completion; this budget starts after registration.
        assertTrue(
                process.waitFor(completionSeconds, TimeUnit.SECONDS),
                () -> "Execution phase: registered worker did not exit within budget\n" + readFailure(diagnostic));
    }

    private static void awaitWorkerClosure(
            final WorkerLauncher launcher,
            final ServiceAdmissionGate gate,
            final Process process,
            final Path diagnostic)
            throws Exception {
        launcher.onExit().get(10, TimeUnit.SECONDS);
        // The exit callback does not join the control handler, which must also drain before closure.
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            launcher.reconcileClosures();
            if (gate.workerKnownClosed("attempt", 1)) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("Reconciliation phase: no durable closure for attempt generation 1 (pid=" + process.pid() + ", exit="
                + process.exitValue() + ")\n" + readFailure(diagnostic));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void startupRejectsExitWithoutRegistration(final int exitCode) throws Exception {
        try (final var control = phaseControlChild(exitCode)) {
            final var process = control.process;
            control.awaitReady();
            final var registered = new CompletableFuture<Long>();
            process.getOutputStream().write(1);
            process.getOutputStream().flush();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            final var failure = assertThrows(
                    AssertionError.class,
                    () -> awaitRegistration(process, registered, root.resolve("absent-diagnostic"), 20));
            assertTrue(failure.getMessage().contains("Startup phase: worker exited before authenticated REGISTER"));
            assertFalse(registered.isDone(), "Neither successful nor failed exit substitutes for REGISTER");
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    @Test
    void startupAndExecutionHaveSeparateBudgets() throws Exception {
        try (final var control = phaseControlChild(0)) {
            final var process = control.process;
            control.awaitReady();
            final var registered = new CompletableFuture<Long>();
            final var diagnostic = root.resolve("absent-diagnostic");
            // Zero budgets are deterministic: this child cannot exit until explicitly released.
            final var startup =
                    assertThrows(AssertionError.class, () -> awaitRegistration(process, registered, diagnostic, 0));
            assertTrue(
                    startup.getMessage().contains("Startup phase: authenticated REGISTER not received within budget"));
            registered.complete(process.pid());
            awaitRegistration(process, registered, diagnostic, 20);
            final var execution = assertThrows(AssertionError.class, () -> awaitCompletion(process, diagnostic, 0));
            assertTrue(
                    execution.getMessage().contains("Execution phase: registered worker did not exit within budget"));
            assertTrue(process.isAlive(), "Registration must not be accepted as completion");
            process.getOutputStream().write(1);
            process.getOutputStream().flush();
            awaitCompletion(process, diagnostic, 10);
            assertEquals(0, process.exitValue());
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    private PhaseControl phaseControlChild(final int exitCode) throws IOException {
        final var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                PhaseControlChild.class.getName(),
                Integer.toString(exitCode)));
        tuneFixtureJvm(command);
        return new PhaseControl(new ProcessBuilder(command).start());
    }

    /** Owns a direct, descendant-free control child and its sole pipe reader. */
    private static final class PhaseControl implements Closeable {
        private final Process process;
        private final ExecutorService reader = Executors.newVirtualThreadPerTaskExecutor();
        private IOException cleanupFailure;
        private boolean interrupted;

        private PhaseControl(final Process process) {
            this.process = process;
        }

        private void awaitReady() throws Exception {
            assertEquals(
                    1,
                    reader.submit(() -> process.getInputStream().read())
                            .get(20, TimeUnit.SECONDS)
                            .intValue(),
                    "Child is held at its input barrier");
        }

        @Override
        public void close() throws IOException {
            interrupted = Thread.interrupted();
            try {
                // Kill and reap before awaiting the reader: interrupting a pipe read alone is insufficient.
                try {
                    // Process.destroyForcibly() also closes streams; defer that until the reader drains.
                    process.toHandle().destroyForcibly();
                } catch (final RuntimeException failure) {
                    recordFailure(failure);
                }
                awaitCleanup(nanos -> process.waitFor(nanos, TimeUnit.NANOSECONDS), "Control child did not exit");
                reader.shutdown();
                awaitCleanup(
                        nanos -> reader.awaitTermination(nanos, TimeUnit.NANOSECONDS),
                        "Control pipe reader did not terminate");
                // Never close a pipe while the owned reader could still hold its read lock.
                if (reader.isTerminated()) {
                    for (final var stream : new Closeable[] {
                        process.getInputStream(), process.getErrorStream(), process.getOutputStream()
                    }) {
                        try {
                            stream.close();
                        } catch (final IOException | RuntimeException failure) {
                            recordFailure(failure);
                        }
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (cleanupFailure != null) {
                throw cleanupFailure;
            }
        }

        private void awaitCleanup(final CleanupWait wait, final String message) {
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                try {
                    if (!wait.await(Math.max(0, deadline - System.nanoTime()))) {
                        recordFailure(new TimeoutException(message + " within 5 seconds"));
                    }
                    return;
                } catch (final InterruptedException failure) {
                    interrupted = true;
                    recordFailure(failure);
                } catch (final RuntimeException failure) {
                    recordFailure(failure);
                    return;
                }
            } while (System.nanoTime() < deadline);
            recordFailure(new TimeoutException(message + " within 5 seconds"));
        }

        private void recordFailure(final Exception failure) {
            if (cleanupFailure == null) {
                cleanupFailure = new IOException("Phase-control cleanup failed", failure);
            } else {
                cleanupFailure.addSuppressed(failure);
            }
        }

        @FunctionalInterface
        private interface CleanupWait {
            boolean await(long nanos) throws InterruptedException;
        }
    }

    /** Pipe barrier only; real authenticated registration remains covered by the three worker modes. */
    public static final class PhaseControlChild {
        public static void main(final String[] args) throws IOException {
            System.out.write(1);
            System.out.flush();
            if (System.in.read() != 1) {
                throw new IOException("Missing phase-control release");
            }
            System.exit(Integer.parseInt(args[0]));
        }
    }

    private static String readFailure(final Path path) {
        try {
            return Files.readString(path) + "\n"
                    + (Files.exists(Path.of(path + ".error")) ? Files.readString(Path.of(path + ".error")) : "");
        } catch (final IOException failure) {
            return "No worker diagnostic";
        }
    }

    public static final class FixtureEntry {
        public static void main(final String[] args) throws Throwable {
            try {
                CliLauncher.main(args);
            } catch (final Throwable failure) {
                final var text = new StringWriter();
                failure.printStackTrace(new PrintWriter(text));
                final var diagnostic = Path.of(System.getProperty("bestie.fixture.diagnostics"));
                try (final var paths = Files.walk(diagnostic.getParent().resolve("bestie/sessions"))) {
                    for (final var path :
                            paths.filter(p -> p.toString().endsWith(".jsonl")).toList()) {
                        text.append(Files.readString(path));
                    }
                }
                Files.writeString(diagnostic, text.toString());
                throw failure;
            }
        }
    }

    /** Explicit subprocess-only synthetic transport; never discovered in the normal application. */
    public static final class NamespaceFixtureModule implements FusionModule {
        @Override
        public java.util.stream.Stream<io.yupiik.fusion.framework.api.container.FusionListener<?>> listeners() {
            return java.util.stream.Stream.of(
                    new io.yupiik.fusion.framework.api.container.FusionListener<
                            io.yupiik.ia.agent.core.agent.AgentEvent.Error>() {
                        @Override
                        public java.lang.reflect.Type eventType() {
                            return io.yupiik.ia.agent.core.agent.AgentEvent.Error.class;
                        }

                        @Override
                        public void onEvent(
                                final RuntimeContainer runtime,
                                final io.yupiik.ia.agent.core.agent.AgentEvent.Error event) {
                            try {
                                Files.writeString(
                                        Path.of(System.getProperty("bestie.fixture.diagnostics") + ".error"),
                                        event.toString());
                            } catch (final IOException failure) {
                                throw new UncheckedIOException(failure);
                            }
                        }
                    });
        }

        @Override
        public java.util.stream.Stream<FusionBean<?>> beans() {
            return java.util.stream.Stream.of(new ProvidedInstanceBean<>(
                    DefaultScoped.class,
                    WorkerRouteQualification.class,
                    () -> (provider, request, flavor, body) -> new WorkerRouteQualification.Bounds(
                            "in-process-test-only",
                            32000,
                            request.maxTokens(),
                            WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL)));
        }

        @Override
        public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
            return (container, bean) -> "custom".equals(System.getProperty("bestie.fixture.mode"))
                            && bean.type() == BestieCustomTools.class
                    ? new ProvidedInstanceBean<>(DefaultScoped.class, BestieCustomTools.class, () -> {
                        throw new AssertionError("Worker resolved controller-only custom executable authority");
                    })
                    : bean.type() != ChatClient.class
                            ? bean
                            : new io.yupiik.fusion.framework.api.container.bean.FunctionalBean<ChatClient>(
                                    ChatClient.class,
                                    DefaultScoped.class,
                                    10000,
                                    0,
                                    Map.of(),
                                    (runtime, dependencies) -> {
                                        final var config = runtime.lookup(
                                                io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration.class);
                                        final var json = runtime.lookup(JsonMapper.class);
                                        final var providers = runtime.lookup(ProviderManager.class);
                                        dependencies.add(config);
                                        dependencies.add(json);
                                        dependencies.add(providers);
                                        if ("custom".equals(System.getProperty("bestie.fixture.mode"))) {
                                            assertTrue(
                                                    config.instance()
                                                            .tools()
                                                            .custom()
                                                            .isEmpty(),
                                                    "Worker typed configuration must mask private executable definitions");
                                            try (final var catalog = runtime.lookup(CustomToolCatalog.class)) {
                                                assertTrue(
                                                        catalog.instance()
                                                                .tools()
                                                                .isEmpty(),
                                                        "Real worker catalog must contain no executable definitions");
                                                assertNull(catalog.instance().find("fixture_custom"));
                                            }
                                        }
                                        return new ChatClient() {
                                            @Override
                                            public ChatClient forTask(
                                                    final io.yupiik.ia.agent.core.llm.TaskDispatchBudget budget) {
                                                return new ChatClient(
                                                        config.instance(),
                                                        json.instance(),
                                                        providers.instance(),
                                                        Clock.systemUTC(),
                                                        null) {
                                                    private int round;

                                                    @Override
                                                    public io.yupiik.ia.agent.core.llm.Message stream(
                                                            final io.yupiik.ia.agent.core.llm.ChatCompletionRequest
                                                                    request,
                                                            final java.util.function.Consumer<
                                                                            io.yupiik.ia.agent.core.llm.PauseEvent>
                                                                    pauses,
                                                            final java.util.function.Consumer<
                                                                            io.yupiik.llm.client.model.LlmStreamEvent>
                                                                    deltas,
                                                            final java.util.function.BooleanSupplier cancelled) {
                                                        assertTrue(ProcessHandle.current()
                                                                        .pid()
                                                                > 1);
                                                        final var provider = providers
                                                                .instance()
                                                                .providers()
                                                                .getFirst();
                                                        final var operation = budget.reserveWire(
                                                                new io.yupiik.ia.agent.core.llm.ChatCompletionRequest(
                                                                        "m",
                                                                        request.messages(),
                                                                        null,
                                                                        false,
                                                                        request.tools(),
                                                                        null,
                                                                        budget.outputLimit(),
                                                                        null,
                                                                        Map.of()),
                                                                provider,
                                                                io.yupiik.ia.agent.core.llm.ApiFlavor.COMPLETIONS,
                                                                new byte[] {1});
                                                        budget.settle(
                                                                operation,
                                                                new io.yupiik.llm.client.model.Usage(1L, 1L, 2L));
                                                        if (round++ == 0) {
                                                            if ("custom"
                                                                    .equals(System.getProperty(
                                                                            "bestie.fixture.mode"))) {
                                                                assertTrue(json.instance()
                                                                        .toString(request.tools())
                                                                        .contains("Public custom fixture metadata"));
                                                                assertFalse(json.instance()
                                                                        .toString(request.tools())
                                                                        .contains("private-controller"));
                                                                return io.yupiik.ia.agent.core.llm.Message.assistant(
                                                                        "",
                                                                        List.of(
                                                                                new io.yupiik.ia.agent.core.llm
                                                                                        .ToolCall(
                                                                                        "custom-json",
                                                                                        "function",
                                                                                        new io.yupiik.ia.agent.core.llm
                                                                                                .ToolCall.FunctionCall(
                                                                                                "fixture_custom",
                                                                                                "{\"case\":\"json\"}"),
                                                                                        null),
                                                                                new io.yupiik.ia.agent.core.llm
                                                                                        .ToolCall(
                                                                                        "custom-error",
                                                                                        "function",
                                                                                        new io.yupiik.ia.agent.core.llm
                                                                                                .ToolCall.FunctionCall(
                                                                                                "fixture_custom",
                                                                                                "{\"case\":\"error\"}"),
                                                                                        null)));
                                                            }
                                                            final var messages = json.instance()
                                                                    .toString(request.messages());
                                                            assertTrue(
                                                                    messages.contains("Expanded owner instructions."));
                                                            assertFalse(messages.contains(
                                                                    "Ambient Markdown instructions."));
                                                            return io.yupiik.ia.agent.core.llm.Message.assistant(
                                                                    "",
                                                                    List.of(
                                                                            call("read", "{\"path\":\"fixture.txt\"}"),
                                                                            call("glob", "{\"pattern\":\"*.txt\"}"),
                                                                            call(
                                                                                    "grep",
                                                                                    "{\"pattern\":\"READONLY-CONTAINED-WORKER\"}")));
                                                        }
                                                        assertTrue(request.messages().stream()
                                                                .anyMatch(message -> "tool".equals(message.role())));
                                                        if ("custom"
                                                                .equals(System.getProperty("bestie.fixture.mode"))) {
                                                            final var results = request.messages().stream()
                                                                    .filter(message -> "tool".equals(message.role()))
                                                                    .toList();
                                                            assertEquals(2, results.size());
                                                            final var success = results.stream()
                                                                    .filter(message ->
                                                                            "custom-json".equals(message.toolCallId()))
                                                                    .findFirst()
                                                                    .orElseThrow();
                                                            final var value = json.instance()
                                                                    .fromString(
                                                                            Object.class,
                                                                            String.valueOf(success.content()));
                                                            assertInstanceOf(Map.class, value);
                                                            assertEquals(
                                                                    42,
                                                                    assertInstanceOf(
                                                                                    Number.class,
                                                                                    ((Map<?, ?>) value).get("answer"))
                                                                            .intValue());
                                                            final var text = json.instance()
                                                                    .toString(results);
                                                            assertTrue(text.contains("answer"), text);
                                                            assertTrue(text.contains("42"), text);
                                                            assertTrue(text.contains("EXIT_NONZERO"), text);
                                                            assertTrue(
                                                                    text.contains("process exited with status 7"),
                                                                    text);
                                                            assertFalse(text.contains("private-controller"), text);
                                                        }
                                                        if ("failed"
                                                                .equals(System.getProperty("bestie.fixture.mode"))) {
                                                            return io.yupiik.ia.agent.core.llm.Message.assistant(
                                                                    "invalid task output", null);
                                                        }
                                                        return io.yupiik.ia.agent.core.llm.Message.assistant("""
                                                    {"status":"completed","summary":"contained readonly lifecycle","artifacts":[],"evidence":[],
                                                     "checkpoint":null,"reason":null,"nextEvaluation":null}
                                                    """, null);
                                                    }
                                                };
                                            }
                                        };
                                    },
                                    null,
                                    null,
                                    null,
                                    false);
        }

        private static io.yupiik.ia.agent.core.llm.ToolCall call(final String name, final String arguments) {
            return new io.yupiik.ia.agent.core.llm.ToolCall(
                    name, "function", new io.yupiik.ia.agent.core.llm.ToolCall.FunctionCall(name, arguments), null);
        }
    }

    @Test
    void productionRuntimeAndAdmissionLookupsAreInertWithoutAnyProvider() {
        final var constructed = new AtomicInteger();
        try (final var container = container(constructed, true);
                final var runtime = container.lookup(WorkerRuntime.class);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var journal = container.lookup(BestieJournal.class)) {
            assertNotNull(runtime.instance());
            assertNotNull(authority.instance());
            assertEquals(0, constructed.get());
            final var revision = journal.instance().snapshot().revision();
            final var failure = assertThrows(
                    IllegalArgumentException.class,
                    () -> authority.instance().authorize(catalog.instance().get(), "review", null, Map.of()));
            assertTrue(failure.getMessage().contains("explicit project and execution policies"));
            assertEquals(revision, journal.instance().snapshot().revision());
            assertEquals(0, constructed.get());
            assertFalse(Files.exists(root.resolve("bestie/tasks")));
            assertFalse(Files.exists(root.resolve("bestie/sessions")));
            assertFalse(Files.exists(root.resolve("bestie/control")));
        }
    }

    @Test
    void productionAdmissionUsesExpandedOwnerBindingsAndPinsSharedKnowledge() throws Exception {
        configured("");
        writeMarkdownAgentShadows();
        final var config = root.resolve("configuration.json");
        Files.writeString(
                config,
                Files.readString(config)
                        .replace(
                                "{\"mode\":\"BUILD\",",
                                "{\"mode\":\"BUILD\",\"projectDir\":\"%s\",".formatted(root.resolve("project"))));
        final var constructed = new AtomicInteger();
        try (final var container = container(constructed, false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var runtime = container.lookup(WorkerRuntime.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var knowledge = container.lookup(BestieKnowledgeService.class);
                final var records = container.lookup(KnowledgeRecords.class);
                final var journal = container.lookup(BestieJournal.class)) {
            assertEquals(0, constructed.get());
            final var definitions = catalog.instance().get();
            assertNotNull(runtime.instance());
            final var task = definitions.tasks().get("review").definition();
            final var pin = authority.instance().authorize(definitions, "review", task, Map.of());
            final var session = mapper.instance()
                    .fromString(WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY));
            assertEquals("Expanded owner instructions.", session.agentPrompt());
            assertEquals(List.of("read", "glob", "grep"), session.tools());
            assertFalse(session.repositoryControl());
            final var encoded = mapper.instance().toString(session);
            final var legacy =
                    encoded.replace("\"repositoryControl\":false,", "").replace(",\"repositoryControl\":false", "");
            assertNotEquals(encoded, legacy);
            assertEquals(session, mapper.instance().fromString(WorkerSessionPin.class, legacy));
            assertEquals(root.resolve("project").toRealPath().toString(), session.workspace());
            assertEquals(List.of("workspace:" + session.workspace()), pin.claims());
            assertEquals(1, constructed.get()); // Construction only; no task client or model dispatch.
            assertEquals(
                    records.instance().revision(), journal.instance().snapshot().revision());
            assertEquals(
                    "project",
                    knowledge
                            .instance()
                            .loadPin(pin.content().get("bestie.worker-knowledge.v1"))
                            .project());
            final var spec = new CoordinatorModels.RunSpec(
                    "review",
                    "invocation",
                    definitions.revision(),
                    task,
                    Map.of(),
                    pin.content(),
                    pin.claims(),
                    "2026-11-27T00:00:00Z",
                    null,
                    "agent-task",
                    null);
            authority.instance().revalidate(spec);
            Files.writeString(root.resolve("agent.txt"), "Changed owner instructions.");
            assertEquals(
                    AdmissionRejection.Reason.CONFIGURATION_CHANGED,
                    assertThrows(
                                    AdmissionRejection.class,
                                    () -> authority.instance().revalidate(spec))
                            .reason());
            assertFalse(Files.exists(root.resolve("bestie/sessions")));
            assertFalse(Files.exists(root.resolve("bestie/control")));
        }
    }

    @Test
    void repositoryControlUsesTheGeneratedOwnerConfigurationAndPinCodecs() throws Exception {
        configured(",\"repositoryControl\":true");
        final var constructed = new AtomicInteger();
        try (final var container = container(constructed, false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            final var definitions = catalog.instance().get();
            final var pin = authority
                    .instance()
                    .authorize(
                            definitions,
                            "review",
                            definitions.tasks().get("review").definition(),
                            Map.of());
            final var retained = mapper.instance()
                    .fromString(WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY));
            assertTrue(retained.repositoryControl());
            assertEquals(
                    retained,
                    mapper.instance()
                            .fromString(
                                    WorkerSessionPin.class, mapper.instance().toString(retained)));
            assertFalse(Files.exists(root.resolve("bestie/sessions")));
            assertFalse(Files.exists(root.resolve("bestie/control")));
        }
    }

    @Test
    void generatedProductionCredentialAdapterUsesInjectedConfigurationOnlyAtLaunch() throws Exception {
        configured(",\"credentials\":[\"publisher\"]");
        final var file = root.resolve("configuration.json");
        Files.writeString(
                file,
                Files.readString(file)
                        .replace("\"name\":\"reviewer\"", "\"name\":\"reviewer\",\"tools\":[\"bash\"]")
                        .replace("\"read\",\"glob\",\"grep\"", "\"bash\"")
                        .replace(
                                "\"restrictions\":{\"tools\":[\"bash\"]}",
                                "\"restrictions\":{\"tools\":[\"bash\"],\"credentials\":[\"publisher\"]}")
                        .replace("\"bestie\":{", """
                            "bestie":{"credentialReferences":{"publisher":{"revision":"r1",
                              "configurationKey":"bestie.workerSecrets.publisher","environment":"PUBLISH_TOKEN",
                              "trustMode":"local-trust","enabled":true,"allowOutputDisclosure":true,
                              "allowedModelRefs":["$p/m"]}},
                            """));
        try (final var container = container(new AtomicInteger(), false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var credentials = container.lookup(BestieWorkerCredentials.class);
                final var secrets = container.lookup(SecretRegistry.class)) {
            final var definitions = catalog.instance().get();
            final var task = definitions.tasks().get("review").definition();
            final var pin = authority.instance().authorize(definitions, "review", task, Map.of());
            final var session = mapper.instance()
                    .fromString(WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY));
            assertEquals(1, session.credentials().size());
            assertEquals(0, secretLookups.get());
            assertFalse(pin.content().toString().contains("injected-fixture-value"));
            final var launch =
                    credentials.instance().bind(task.modelRef(), task.executionPolicy(), session.credentials());
            assertEquals(
                    "injected-fixture-value",
                    launch.resolve(session.credentials().getFirst()));
            assertEquals(1, secretLookups.get());
            assertFalse(
                    new PersistentContentSecrets(secrets.instance()).safe("output includes injected-fixture-value"));
            Files.writeString(file, Files.readString(file).replace("\"enabled\":true", "\"enabled\":false"));
            assertThrows(
                    SecurityException.class,
                    () -> launch.resolve(session.credentials().getFirst()));
            assertEquals(1, secretLookups.get());
        }
    }

    @Test
    void clearedEnvironmentChildResolvesPrivateSourceThroughGeneratedProductionAdapter() throws Exception {
        privateSourceChild("");
    }

    @Test
    void differentExplicitCliConfigurationRejectsTheControllerPin() throws Exception {
        final var spec = writeAdmittedPrivateSourceSpec(false);
        rejectSecretLookups = true;
        try (final var container = container(
                        new AtomicInteger(),
                        false,
                        true,
                        Map.of(
                                "yca.secrets.maven.settings",
                                root.resolve("different-settings.xml").toString()));
                final var authority = container.lookup(AdmissionAuthority.class)) {
            assertChangedCredentialConfiguration(authority.instance(), spec);
        }
    }

    @Test
    void differentExplicitSystemConfigurationRejectsTheControllerPin() throws Exception {
        privateSourceChild("system");
    }

    private CoordinatorModels.RunSpec writeAdmittedPrivateSourceSpec(final boolean verifyRevocations) throws Exception {
        configured(",\"credentials\":[\"publisher\"]");
        final var directory = Files.createDirectory(
                root.resolve("secrets"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var secret = Files.createFile(
                directory.resolve("publisher"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(secret, "private-child-fixture-value");
        final var configuration = root.resolve("configuration.json");
        Files.writeString(
                configuration,
                Files.readString(configuration)
                        .replace("\"name\":\"reviewer\"", "\"name\":\"reviewer\",\"tools\":[\"bash\"]")
                        .replace("\"read\",\"glob\",\"grep\"", "\"bash\"")
                        .replace(
                                "\"restrictions\":{\"tools\":[\"bash\"]}",
                                "\"restrictions\":{\"tools\":[\"bash\"],\"credentials\":[\"publisher\"]}")
                        .replace("\"bestie\":{", """
                            "bestie":{"credentialReferences":{"publisher":{"revision":"r1",
                              "configurationKey":"private-file:%s","environment":"GH_TOKEN",
                              "trustMode":"local-trust","enabled":true,"allowOutputDisclosure":true,
                              "allowedModelRefs":["$p/m"]}},
                            """.formatted(secret)));
        // Retain the actual controller pin, then revalidate it and resolve its grants in an
        // independent empty-environment worker. Only reference metadata crosses this boundary.
        try (final var container = container(new AtomicInteger(), false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            final var definitions = catalog.instance().get();
            final var task = definitions.tasks().get("review").definition();
            final var pin = authority.instance().authorize(definitions, "review", task, Map.of());
            final var spec = new CoordinatorModels.RunSpec(
                    "review",
                    "invocation",
                    definitions.revision(),
                    task,
                    Map.of(),
                    pin.content(),
                    pin.claims(),
                    "2026-11-28T00:00:00Z",
                    null,
                    "agent-task",
                    null);
            final var encoded = mapper.instance().toString(spec);
            assertFalse(encoded.contains("private-child-fixture-value"));
            assertEquals(0, secretLookups.get());
            Files.writeString(root.resolve("admitted-run.json"), encoded);
            assertFalse(Files.readString(configuration).contains("private-child-fixture-value"));
            if (verifyRevocations) {
                // Exercise redaction and revocation with the same generated adapter and private file,
                // then restore the admitted configuration for the isolated launch witness.
                assertPrivateSourceResolution(container, authority.instance(), mapper.instance(), spec, true);
            }
            return spec;
        }
    }

    private void privateSourceChild(final String override) throws Exception {
        writeAdmittedPrivateSourceSpec(override.isEmpty());
        final var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        tuneFixtureJvm(command);
        if ("system".equals(override)) {
            command.add("-Dyca.secrets.maven.profilePropertyNames=changed-policy");
        }
        command.addAll(List.of(
                "-cp",
                System.getProperty("java.class.path"),
                CredentialChild.class.getName(),
                root.toString(),
                override));
        final var log = root.resolve("credential-child.log");
        final var builder =
                new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().clear();
        assertFalse(builder.command().toString().contains("private-child-fixture-value"));
        final var child = builder.start();
        try {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS), "Credential child did not exit");
            final var output = Files.readString(log);
            assertEquals(0, child.exitValue(), output);
            assertEquals(override.isEmpty() ? "private-source-resolved\n" : "changed-launch-rejected\n", output);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(10, TimeUnit.SECONDS), "Credential child did not terminate after kill");
            }
        }
        assertFalse(Files.readString(root.resolve("configuration.json")).contains("private-child-fixture-value"));
    }

    private void assertChangedCredentialConfiguration(
            final AdmissionAuthority authority, final CoordinatorModels.RunSpec spec) {
        assertEquals(
                AdmissionRejection.Reason.CONFIGURATION_CHANGED,
                assertThrows(AdmissionRejection.class, () -> authority.revalidate(spec))
                        .reason());
        assertEquals(0, secretLookups.get());
    }

    /** Runs in an actual empty-environment JVM; no value crosses the launch arguments or stdin. */
    public static final class CredentialChild {
        public static void main(final String[] args) {
            final var fixture = new BestieWorkerProducerTest();
            fixture.root = Path.of(args[0]);
            final var override = args[1];
            fixture.rejectSecretLookups = !override.isEmpty();
            try (final var container = fixture.container(new AtomicInteger(), false);
                    final var authority = container.lookup(AdmissionAuthority.class);
                    final var mapper = container.lookup(JsonMapper.class)) {
                final var spec = mapper.instance()
                        .fromString(
                                CoordinatorModels.RunSpec.class,
                                Files.readString(fixture.root.resolve("admitted-run.json")));
                if (!override.isEmpty()) {
                    fixture.assertChangedCredentialConfiguration(authority.instance(), spec);
                    System.out.println("changed-launch-rejected");
                    return;
                }
                fixture.assertPrivateSourceResolution(container, authority.instance(), mapper.instance(), spec, false);
                System.out.println("private-source-resolved");
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    private void assertPrivateSourceResolution(
            final RuntimeContainer container,
            final AdmissionAuthority authority,
            final JsonMapper json,
            final CoordinatorModels.RunSpec spec,
            final boolean verifyRevocations)
            throws IOException {
        authority.revalidate(spec);
        try (final var credentials = container.lookup(BestieWorkerCredentials.class);
                final var secrets = container.lookup(SecretRegistry.class)) {
            final var session =
                    json.fromString(WorkerSessionPin.class, spec.pins().get(WorkerSessionPin.KEY));
            final var grants = session.credentials();
            assertEquals(1, grants.size());
            credentials.instance().check(spec.task().modelRef(), grants);
            credentials.instance().checkPolicy(spec.task().executionPolicy(), grants);
            final var launch = credentials
                    .instance()
                    .bind(spec.task().modelRef(), spec.task().executionPolicy(), grants);
            assertEquals("private-child-fixture-value", launch.resolve(grants.getFirst()));
            assertEquals(0, secretLookups.get());
            final var protection = new PersistentContentSecrets(secrets.instance());
            assertFalse(protection.safe("private-child-fixture-value"));
            if (!verifyRevocations) {
                return;
            }
            final var completion =
                    new Completion(null, Map.of("checkpoint", "output private-child-fixture-value"), true, true);
            final var persisted = root.resolve("sanitized-checkpoint.json");
            Files.writeString(persisted, json.toString(new ResultSanitizer(protection).sanitize(completion)));
            final var text = Files.readString(persisted);
            assertFalse(text.contains("private-child-fixture-value"));
            assertTrue(text.contains("redacted"));
            final var configuration = root.resolve("configuration.json");
            final var original = Files.readString(configuration);
            try {
                Files.writeString(configuration, original.replace("\"revision\":\"r1\"", "\"revision\":\"r2\""));
                assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
                assertThrows(IllegalArgumentException.class, () -> authority.revalidate(spec));
                Files.writeString(
                        configuration, original.replace("\"credentials\":[\"publisher\"]", "\"credentials\":[]"));
                assertThrows(SecurityException.class, () -> launch.resolve(grants.getFirst()));
                assertThrows(SecurityException.class, () -> authority.revalidate(spec));
            } finally {
                Files.writeString(configuration, original);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingDailyConfigurationPinsDefaultsOrRetainsAnExistingPolicy(final boolean existing) throws Exception {
        configured("");
        final var file = root.resolve("configuration.json");
        final var original = Files.readString(file);
        final var daily = "\"execution\":{\"dailyLimits\":{\"timezone\":\"UTC\",\"maxRequests\":10,"
                + "\"maxInputTokens\":1280000,\"maxOutputTokens\":40960}},";
        final var omitted = original.replace(daily, "");
        assertFalse(original.equals(omitted));
        Files.writeString(file, omitted);
        try (final var container = container(new AtomicInteger(), false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var journal = container.lookup(BestieJournal.class)) {
            final var ledger = new RunBudgetLedger(journal.instance(), Clock.systemUTC());
            final Runnable authorize = () -> {
                final var definitions = catalog.instance().get();
                authority
                        .instance()
                        .authorize(
                                definitions,
                                "review",
                                definitions.tasks().get("review").definition(),
                                Map.of());
            };
            final var pinned = existing
                    ? new DailyLimits("Europe/Paris", 20, 1_280_000, 40_960)
                    : new DailyLimits("UTC", 480, 500_000_000, 10_000_000);
            if (existing) {
                ledger.pinDailyLimits("task-daily-policy-v1", pinned);
            }
            authorize.run();
            assertEquals(pinned, ledger.resolveDailyLimits("test-check", current -> {
                assertNotNull(current);
                return current;
            }));
            Files.writeString(
                    file,
                    original.replace(
                            daily,
                            "\"execution\":{\"dailyLimits\":{\"maxRequests\":%d}},".formatted(pinned.maxRequests())));
            authorize.run();
            Files.writeString(file, original.replace(daily, "\"execution\":{\"dailyLimits\":{\"maxRequests\":2}},"));
            authorize.run();
            assertEquals(
                    new DailyLimits(pinned.timezone(), 2, pinned.maxInputTokens(), pinned.maxOutputTokens()),
                    ledger.resolveDailyLimits("check-edited", current -> current));
            Files.writeString(file, omitted);
            authorize.run();
            assertEquals(
                    2,
                    ledger.resolveDailyLimits("check-omitted", current -> current)
                            .maxRequests());
            Files.writeString(file, original.replace(daily, daily.replace("UTC", "Asia/Tokyo")));
            assertEquals(
                    "invalid-definition",
                    assertThrows(BestieJournal.JournalException.class, authorize::run)
                            .code());
        }
    }

    @Test
    void dailySpendingPolicyIsNotSilentlyPromised() throws Exception {
        configured(",\"maxDailyRequests\":2");
        final var constructed = new AtomicInteger();
        try (final var container = container(constructed, true);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class)) {
            final var definitions = catalog.instance().get();
            final var failure = assertThrows(
                    IllegalArgumentException.class,
                    () -> authority
                            .instance()
                            .authorize(
                                    definitions,
                                    "review",
                                    definitions.tasks().get("review").definition(),
                                    Map.of()));
            assertTrue(failure.getMessage()
                    .contains("daily-budget unsupported: per-policy ceilings require the shared"
                            + " execution.dailyLimits policy instead"));
            assertEquals(0, constructed.get());
        }
    }

    @Test
    void continuationAuthorityRejectsEditsToPinnedDependencies() throws Exception {
        final var file = root.resolve("configuration.json");
        final var original = configureContinuation("");
        try (final var container = container(new AtomicInteger(), false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class)) {
            final var definitions = catalog.instance().get();
            final var task = definitions.tasks().get("review");
            final var admitted = authority.instance().authorize(definitions, "review", task.definition(), Map.of());
            final var spec = new CoordinatorModels.RunSpec(
                    "review",
                    task.revision(),
                    definitions.revision(),
                    task.definition(),
                    Map.of(),
                    admitted.content(),
                    admitted.claims(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
            // Admit once. Before testing each individual edit, prove that restoring the file also
            // restores the original revision and the eligibility of this exact pin.
            for (final var edit :
                    List.of("tools", "policy", "data-policy", "provider", "runtime", "agent-config", "execution")) {
                Files.writeString(file, original);
                assertEquals(
                        spec.configurationRevision(), catalog.instance().get().revision(), edit);
                authority.instance().revalidate(spec);
                final var edited =
                        switch (edit) {
                            case "tools" ->
                                original.replace(
                                        "\"read-only\":{\"tools\":[\"bash\"]", "\"read-only\":{\"tools\":[\"read\"]");
                            case "policy" ->
                                original.replace(
                                                "\"executionPolicies\":{\"read-only\":",
                                                "\"executionPolicies\":{\"removed\":")
                                        .replace(
                                                "\"executionPolicy\":\"read-only\"", "\"executionPolicy\":\"removed\"");
                            case "data-policy" ->
                                original.replace(
                                        "\"private\":{\"allowedModelRefs\":[\"$p/m\"]}",
                                        "\"private\":{\"allowedModelRefs\":[\"$p/other\"]}");
                            case "provider" ->
                                original.replace("https://example.invalid/v1", "https://changed.invalid/v1");
                            case "runtime" ->
                                original.replace("\"parallelReadonly\":false", "\"parallelReadonly\":true");
                            case "agent-config" ->
                                original.replace(root + "/agent.txt", "Changed inline owner prompt.");
                            case "execution" ->
                                original.replace("\"execution\":{", "\"execution\":{\"foregroundTools\":[\"read\"],");
                            default -> throw new AssertionError(edit);
                        };
                Files.writeString(file, edited);
                assertNotEquals(
                        spec.configurationRevision(), catalog.instance().get().revision(), edit);
                final var failure = assertThrows(
                        IllegalArgumentException.class,
                        () -> authority.instance().revalidate(spec),
                        edit);
                switch (edit) {
                    case "tools" ->
                        assertEquals(
                                AdmissionRejection.Reason.TOOL_NOT_ALLOWED,
                                assertInstanceOf(AdmissionRejection.class, failure)
                                        .reason());
                    case "policy" ->
                        assertEquals(
                                AdmissionRejection.Reason.EXECUTION_POLICY_UNAVAILABLE,
                                assertInstanceOf(AdmissionRejection.class, failure)
                                        .reason());
                    case "data-policy" ->
                        assertEquals(
                                AdmissionRejection.Reason.CONFIGURATION_CHANGED,
                                assertInstanceOf(AdmissionRejection.class, failure)
                                        .reason());
                    default ->
                        assertTrue(failure.getMessage().contains("Pinned owner runtime inputs changed or unavailable"));
                }
                assertEquals(0, secretLookups.get(), "Revalidation must not resolve credential values");
            }
        }
    }

    // Keep actual WAITING/exit and resumption (pause), and actual WAITING followed by denial (knowledge).
    @ParameterizedTest
    @ValueSource(strings = {"pause", "knowledge"})
    void liveWaitingContinuationUsesProductionAuthorityAndRealCatalog(final String edit) throws Exception {
        waitingContinuation(edit, true);
    }

    @Execution(ExecutionMode.CONCURRENT) // Each invocation owns its home, container and recording launcher.
    @ParameterizedTest
    @ValueSource(strings = {"remove", "unrelated", "remove-task", "manual-pause", "prompt", "credential", "malformed"})
    void seededWaitingContinuationUsesProductionAuthorityAndRealCatalog(final String edit) throws Exception {
        waitingContinuation(edit, false);
    }

    private void waitingContinuation(final String edit, final boolean live) throws Exception {
        final var file = root.resolve("configuration.json");
        // All admission, current configuration, canonical knowledge and factory qualification
        // use the generated production graph, independent of the worker boundary under test.
        final var now = new AtomicReference<>(Instant.now());
        final var started = System.nanoTime();
        final var liveClock = new AtomicBoolean();
        final var clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                // WorkerControl uses real UTC; advance the test offset without freezing renewable leases.
                return liveClock.get() ? now.get().plusNanos(System.nanoTime() - started) : now.get();
            }
        };
        final var automation = "\"automations\":{\"hourly\":{\"enabled\":true,"
                + "\"trigger\":{\"type\":\"interval\",\"anchor\":\"" + now.get() + "\",\"interval\":\"PT1H\"},"
                + "\"action\":{\"type\":\"agent-task\",\"task\":\"review\"}}},";
        final var original = configureContinuation(automation);
        try (final var container = container(new AtomicInteger(), false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var journal = container.lookup(BestieJournal.class);
                final var secrets = container.lookup(SecretRegistry.class);
                final var knowledge = container.lookup(BestieKnowledgeService.class);
                final var providers = container.lookup(ProviderManager.class)) {
            final var json = mapper.instance();
            final var provider = providers.instance().providers().getFirst();
            final var destination = BestieWorkerSessionFactory.knowledgeDestination(
                    provider.id(), BestieConfigurationFingerprint.digest(json, provider), "m");
            knowledge
                    .instance()
                    .importMarkdown(
                            "fixture-memory",
                            journal.instance().snapshot().revision(),
                            new BestieKnowledgeService.TrustedImport(
                                    "human",
                                    "source",
                                    BestieKnowledgeService.Kind.MEMORY,
                                    "project",
                                    "Pinned preference for PRIVATE-PINNED-PROMPT.",
                                    "Review workspace."),
                            new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                                    "fixture",
                                    "1",
                                    List.of(destination),
                                    false,
                                    true,
                                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli()))),
                            destination,
                            now.get());
            final var requiredId =
                    knowledge.instance().current().values().iterator().next().id();
            final var supported = original.replace(
                    "\"limits\":{",
                    "\"knowledge\":{\"references\":[{\"kind\":\"memory\",\"id\":\"" + requiredId
                            + "\",\"required\":true}]},\"limits\":{");
            Files.writeString(file, supported);
            final var launches = new AtomicInteger();
            final var launcher =
                    live ? liveContinuationLauncher(json, launches) : new RecordingContinuationLauncher(root, launches);
            try (final var coordinator = new BestieCoordinator(
                    journal.instance(),
                    json,
                    clock,
                    catalog.instance(),
                    authority.instance(),
                    launcher,
                    new ResultSanitizer(new PersistentContentSecrets(secrets.instance())),
                    1,
                    64,
                    null,
                    TestBestieEmitter.DISCARD)) {
                final var admitted = coordinator.tick().runs();
                liveClock.set(live);
                assertEquals(1, admitted.size());
                final var id = admitted.getFirst().id();
                finishContinuationWorker(launcher);
                final var waiting = coordinator.tick().runs().getFirst();
                assertEquals(id, waiting.id());
                assertEquals(RunStatus.WAITING, waiting.status(), waiting.toString());
                assertTrue(waiting.claimsHeld());
                assertEquals(1, waiting.generation());
                assertEquals(1, launches.get());
                final var records = new CoordinatorRecords(journal.instance(), json);
                final var retained = records.read().state().runs().get(id);
                assertEquals(Map.of("checkpoint", "PRIVATE-CHECKPOINT"), retained.checkpoints());
                final var ledger = new RunBudgetLedger(journal.instance(), clock);
                final var usage = ledger.state(id);
                assertEquals(1, usage.invocations());
                assertEquals(
                        List.of(new RunBudgetLedger.Reservation(10, 5, true)),
                        List.copyOf(usage.requests().values()));
                final var selected =
                        knowledge.instance().loadPin(retained.spec().pins().get("bestie.worker-knowledge.v1"));
                assertFalse(selected.documents().isEmpty());
                final var edited =
                        switch (edit) {
                            case "pause", "manual-pause" ->
                                supported.replace("\"enabled\":true,\"trigger\"", "\"enabled\":false,\"trigger\"");
                            case "remove", "remove-task" -> supported.replace(automation, "");
                            case "unrelated" ->
                                supported.replace(
                                        "\"automations\":{",
                                        "\"automations\":{\"unrelated\":{\"enabled\":false,\"trigger\":{\"type\":\"once\",\"instant\":\"2099-01-01T00:00:00Z\"},\"action\":{\"type\":\"reminder\",\"text\":\"Unrelated\"}},");
                            case "credential" -> supported.replace("\"revision\":\"r1\"", "\"revision\":\"r2\"");
                            case "malformed" -> "{invalid";
                            case "prompt", "knowledge" -> supported;
                            default -> throw new AssertionError(edit);
                        };
                Files.writeString(file, edited);
                if (edit.equals("remove-task")) {
                    // Removing a definition, like its schedule, does not replace the admitted task.
                    final var value = json.fromString(Object.class, edited);
                    @SuppressWarnings("unchecked")
                    final var document = (Map<String, Object>) value;
                    @SuppressWarnings("unchecked")
                    final var bestie = (Map<String, Object>) document.get("bestie");
                    bestie.put("tasks", Map.of());
                    Files.writeString(file, json.toString(value));
                } else if (edit.equals("prompt")) {
                    Files.writeString(root.resolve("agent.txt"), "Revoked owner prompt.");
                } else if (edit.equals("knowledge")) {
                    knowledge
                            .instance()
                            .forget(
                                    "forget",
                                    journal.instance().snapshot().revision(),
                                    selected.documents().getFirst().id());
                }
                final var positive = List.of("pause", "manual-pause", "remove", "unrelated", "remove-task")
                        .contains(edit);
                if (!List.of("prompt", "knowledge", "malformed").contains(edit)) {
                    assertNotEquals(
                            retained.spec().configurationRevision(),
                            catalog.instance().get().revision());
                }
                now.set(Instant.parse(waiting.nextEligible()));
                if (edit.equals("malformed")) {
                    // Manual resume still fails closed and leaves WAITING untouched. The tick
                    // below must stay live and record the due continuation's revalidation denial.
                    assertThrows(
                            RuntimeException.class,
                            () -> coordinator.resume("cli", "resume", id, waiting.generation()));
                    assertEquals(waiting, coordinator.task(id));
                    assertEquals(usage, ledger.state(id));
                }
                if (edit.equals("manual-pause")) {
                    final var resumed = coordinator.resume("cli", "resume", id, waiting.generation());
                    assertEquals(RunStatus.QUEUED, resumed.status());
                    assertEquals(usage, ledger.state(id));
                    assertEquals(resumed, coordinator.resume("cli", "resume", id, waiting.generation()));
                    assertEquals(usage, ledger.state(id));
                    assertEquals(1, launches.get(), "Manual resume only queues until the next tick");
                }
                final var continued = coordinator.tick().runs();
                if (positive) {
                    finishContinuationWorker(launcher);
                    final var settled = coordinator.tick().runs();
                    final var completed = settled.getFirst();
                    assertEquals(id, completed.id());
                    assertEquals(RunStatus.SUCCEEDED, completed.status(), completed::toString);
                    assertEquals(2, completed.generation());
                    final var finalUsage = ledger.state(id);
                    assertEquals(2, finalUsage.invocations());
                    assertEquals(2, finalUsage.requests().size());
                    assertTrue(finalUsage.requests().values().stream()
                            .allMatch(new RunBudgetLedger.Reservation(10, 5, true)::equals));
                    assertFalse(completed.claimsHeld());
                    final var scheduleCheck = !edit.equals("unrelated");
                    if (scheduleCheck) {
                        now.set(now.get().plusSeconds(3601));
                    }
                    final var afterScheduleCheck =
                            scheduleCheck ? coordinator.tick().runs() : settled;
                    assertEquals(1, afterScheduleCheck.size(), "No new occurrence from paused/removed schedule");
                    assertEquals(2, launches.get());
                } else {
                    assertEquals(1, continued.size(), "Denied continuation must not admit another run");
                    final var blocked = continued.getFirst();
                    assertEquals(id, blocked.id());
                    assertEquals(RunStatus.BLOCKED, blocked.status());
                    assertTrue(blocked.claimsHeld());
                    assertEquals(waiting.generation(), blocked.generation());
                    assertEquals(usage, ledger.state(id));
                    assertThrows(
                            RuntimeException.class,
                            () -> coordinator.resume("cli", "resume", id, waiting.generation()));
                    assertEquals(usage, ledger.state(id));
                    assertEquals(1, launches.get(), "Denied continuation must not relaunch the worker");
                }
                assertEquals(
                        retained.spec(), records.read().state().runs().get(id).spec());
                if (edit.equals("knowledge")) {
                    assertThrows(
                            BestieJournal.JournalException.class,
                            () -> knowledge.instance().loadPin(selected.id()));
                } else {
                    assertEquals(selected, knowledge.instance().loadPin(selected.id()));
                }
                assertEquals(0, secretLookups.get(), "Revalidation must not resolve credential values");
            }
        }
    }

    private WorkerLauncher liveContinuationLauncher(final JsonMapper json, final AtomicInteger launches)
            throws IOException {
        final var serviceFile = root.resolve("spi/META-INF/services/" + FusionModule.class.getName());
        Files.createDirectories(serviceFile.getParent());
        Files.writeString(serviceFile, ContinuationWorkerFixtureModule.class.getName());
        final var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                root.resolve("spi") + File.pathSeparator + System.getProperty("java.class.path"),
                "io.yupiik.fusion.framework.api.main.Launcher"));
        tuneFixtureJvm(command);
        return WorkerLauncher.create(
                root.resolve("control"),
                json,
                () -> {
                    launches.incrementAndGet();
                    return command;
                },
                TestBestieEmitter.DISCARD);
    }

    private static void finishContinuationWorker(final WorkerLauncher launcher) throws Exception {
        if (launcher instanceof RecordingContinuationLauncher recording) {
            recording.finish();
        } else {
            launcher.onExit().get(15, TimeUnit.SECONDS);
        }
    }

    /** Replaces only the authenticated worker boundary; the coordinator writes every durable record. */
    private static final class RecordingContinuationLauncher extends CoordinatorReceiptWorker {
        private final AtomicInteger launches;
        private Attempt pending;
        private long launchRevision;

        private RecordingContinuationLauncher(final Path home, final AtomicInteger launches) {
            super(home);
            this.launches = launches;
        }

        @Override
        public Attempt launch(
                final String runId,
                final String attempt,
                final long generation,
                final long revision,
                final ServiceAdmissionGate gate,
                final WorkerControlConfiguration control,
                final String definitionRevision) {
            assertNull(pending, "Previous attempt must close before a fresh launch");
            assertEquals((long) launches.incrementAndGet(), generation);
            launchRevision = revision;
            pending = super.launch(runId, attempt, generation, revision, gate, control, definitionRevision);
            return pending;
        }

        private void finish() {
            assertNotNull(pending, "Expected a worker launch");
            final var register = pending.send(Operation.REGISTER, launchRevision, null, null);
            assertTrue(register.allowed(), register.code());
            assertEquals("PRIVATE-PINNED-PROMPT", register.spec().task().prompt());
            final var first = launches.get() == 1;
            assertEquals(first ? Map.of() : Map.of("checkpoint", "PRIVATE-CHECKPOINT"), register.checkpoints());
            final var reserved = pending.account(Operation.REQUEST, register.revision(), false, "request", 100, 20);
            assertTrue(reserved.allowed(), reserved.code());
            final var settled = pending.account(Operation.SETTLE, reserved.revision(), false, "request", 10, 5);
            assertTrue(settled.allowed(), settled.code());
            final var completed = pending.send(
                    Operation.COMPLETE,
                    settled.revision(),
                    new Completion(
                            new TaskOutcome(
                                    first ? TaskOutcome.Status.WAITING : TaskOutcome.Status.COMPLETED,
                                    first ? "Waiting" : "Completed",
                                    List.of(),
                                    List.of(),
                                    first ? "checkpoint" : null,
                                    first ? "not-yet" : null,
                                    first
                                            ? Instant.parse(register.spec().admittedAt())
                                                    .plusSeconds(120)
                                                    .toString()
                                            : null),
                            first ? Map.of("checkpoint", "PRIVATE-CHECKPOINT") : Map.of(),
                            true,
                            true),
                    null);
            assertTrue(completed.allowed(), completed.code());
            pending.qualifiedExit(0, true);
            pending = null;
        }

        @Override
        public void verifyOwnership() {
            // Owns only the captured coordinator callback, not a socket or process.
        }
    }

    private String configureContinuation(final String automation) throws Exception {
        configured(",\"credentials\":[\"publisher\"]");
        final var file = root.resolve("configuration.json");
        final var configuration = Files.readString(file)
                .replace("\"name\":\"reviewer\"", "\"name\":\"reviewer\",\"tools\":[\"bash\"]")
                .replace("\"read\",\"glob\",\"grep\"", "\"bash\"")
                .replace(
                        "\"restrictions\":{\"tools\":[\"bash\"]}",
                        "\"restrictions\":{\"tools\":[\"bash\"],\"credentials\":[\"publisher\"]}")
                .replace("Inspect tests.", "PRIVATE-PINNED-PROMPT")
                .replace(
                        "\"limits\":{",
                        "\"continuation\":{\"maxInvocations\":3,\"minDelay\":\"PT1M\",\"defaultDelay\":\"PT2M\"},\"limits\":{")
                .replace("\"bestie\":{", "\"bestie\":{" + automation + """
                    "credentialReferences":{"publisher":{"revision":"r1",
                      "configurationKey":"bestie.workerSecrets.publisher","environment":"PUBLISH_TOKEN",
                      "trustMode":"local-trust","enabled":true,"allowOutputDisclosure":true,
                      "allowedModelRefs":["$p/m"]}},
                    """);
        Files.writeString(file, configuration);
        return configuration;
    }

    private static void tuneFixtureJvm(final List<String> command) {
        command.removeIf(option -> option.startsWith("-XX:ActiveProcessorCount="));
        command.addAll(1, List.of("-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2", "-XX:+UseSerialGC"));
    }

    private void writeMarkdownAgentShadows() throws Exception {
        for (final var directory : List.of(root.resolve("agents"), root.resolve("project/.yca/agents"))) {
            Files.writeString(Files.createDirectories(directory).resolve("reviewer.md"), """
                ---
                name: reviewer
                tools: []
                ---
                Ambient Markdown instructions.
                """);
        }
    }

    private void configured(final String extraPolicy) throws Exception {
        Files.createDirectory(root.resolve("project"));
        Files.writeString(root.resolve("agent.txt"), "Expanded owner instructions.");
        Files.writeString(root.resolve("configuration.json"), """
            {"mode":"BUILD","agents":[{"name":"reviewer","prompt":"%s/agent.txt"}],
             "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
             "tools":{"parallelReadonly":false},
             "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
               "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024,
               "usageEnabled":false}]},
             "bestie":{"execution":{"dailyLimits":{"timezone":"UTC","maxRequests":10,"maxInputTokens":1280000,"maxOutputTokens":40960}},
              "projects":{"project":{"path":"%s/project"}},
              "knowledge":{"defaultDataPolicy":"private"},"dataPolicies":{"private":{"allowedModelRefs":["$p/m"]}},
              "executionPolicies":{"read-only":{"tools":["read","glob","grep"]%s}},
              "tasks":{"review":{"name":"Review","agent":"reviewer","project":"project",
                "workspace":{"path":"%s/project"},"prompt":"Inspect tests.","executionPolicy":"read-only",
                "mode":"BUILD","modelRef":"$p/m","restrictions":{"tools":["read","glob","grep"]},
                "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":2,
                  "maxRequests":4,"maxInputTokens":128000,"maxOutputTokens":4096,"maxToolCalls":4,
                  "maxResultBytes":65536,"maxArtifactBytes":65536}}}}}
            """.formatted(root, root, extraPolicy, root));
    }

    private RuntimeContainer container(final AtomicInteger constructed, final boolean denyProviders) {
        return container(constructed, denyProviders, true);
    }

    @Test
    void configuredProductionAdmissionStillDeniesAnUnqualifiedRoute() throws Exception {
        configured("");
        final var constructed = new AtomicInteger();
        try (final var container = container(constructed, false, false);
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class)) {
            final var definitions = catalog.instance().get();
            final var failure = assertThrows(
                    AdmissionRejection.class,
                    () -> authority
                            .instance()
                            .authorize(
                                    definitions,
                                    "review",
                                    definitions.tasks().get("review").definition(),
                                    Map.of()));
            assertEquals(AdmissionRejection.Reason.WORKER_NOT_QUALIFIED, failure.reason());
            assertFalse(Files.exists(root.resolve("bestie/sessions")));
            assertFalse(Files.exists(root.resolve("bestie/control")));
        }
    }

    private RuntimeContainer container(
            final AtomicInteger constructed, final boolean denyProviders, final boolean syntheticQualification) {
        return container(constructed, denyProviders, syntheticQualification, Map.of());
    }

    private RuntimeContainer container(
            final AtomicInteger constructed,
            final boolean denyProviders,
            final boolean syntheticQualification,
            final Map<String, String> overrides) {
        final var args = new ArrayList<>(List.of(
                "bestie",
                "management",
                "--storageHome",
                root.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString()));
        args.addAll(BestieAdmissionTestDefaults.arguments(root, overrides));
        final var configuring = ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, ConfigurationSource.class, () -> key -> {
                    if ("bestie.workerSecrets.publisher".equals(key)) {
                        secretLookups.incrementAndGet();
                        assertFalse(
                                rejectSecretLookups, "Configuration revalidation must not resolve credential values");
                        return "injected-fixture-value";
                    }
                    return null;
                }))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .register(new FusionModule() {
                    @Override
                    public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                        return (container, bean) -> {
                            if (bean.type() == ProviderManager.class && denyProviders) {
                                return new ProvidedInstanceBean<>(DefaultScoped.class, ProviderManager.class, () -> {
                                    throw new AssertionError("Inert lookup constructed provider catalog");
                                });
                            }
                            if (bean.type() == ChatClient.class) {
                                return new ProvidedInstanceBean<>(DefaultScoped.class, ChatClient.class, () -> {
                                    constructed.incrementAndGet();
                                    if (denyProviders) {
                                        throw new AssertionError("Inert lookup constructed model client");
                                    }
                                    // No usable transport: any attempt to construct a task client fails closed.
                                    return new ChatClient() {};
                                });
                            }
                            return bean;
                        };
                    }
                });
        if (syntheticQualification) {
            // Admission-only fixture: this does not qualify any real provider or permit a request.
            configuring.register(new ProvidedInstanceBean<>(
                    DefaultScoped.class, WorkerRouteQualification.class, () -> (provider, request, flavor, body) -> {
                        throw new AssertionError("Admission inspection must not dispatch or qualify a wire request");
                    }));
        }
        return configuring.start();
    }
}
