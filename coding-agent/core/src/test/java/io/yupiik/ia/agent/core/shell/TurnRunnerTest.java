/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.shell;

import static java.util.concurrent.CompletableFuture.completedStage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.acp.ScriptedAcpPeer;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.CodexLoginService;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.AgentSessionService;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.llm.client.codex.CodexNotAuthenticatedException;
import io.yupiik.llm.client.codex.model.CodexTokenStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@FusionSupport(modules = TurnRunnerTest.AcpModule.class)
class TurnRunnerTest {
    @Fusion
    private CodingAgentConfiguration configuration;

    @TempDir
    private static Path testWorkdir;

    @TempDir
    private static Path acpFixture;

    private static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    public static class AcpModule extends ConfigurationTestModule {
        public AcpModule() {
            super(Map.of(
                    "yca.storageHome",
                    acpFixture.resolve("storage").toString(),
                    "yca.acp.clients.length",
                    "2",
                    "yca.acp.clients.0.id",
                    "peer",
                    "yca.acp.clients.0.argv",
                    String.join(",", peerCommand(acpTrace(), "normal")),
                    "yca.acp.clients.1.id",
                    "auth-peer",
                    "yca.acp.clients.1.argv",
                    String.join(",", peerCommand(authTrace(), "auth-required"))));
        }
    }

    private static List<String> peerCommand(final Path trace, final String scenario) {
        return List.of(
                ProcessHandle.current().info().command().orElseThrow(),
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                ScriptedAcpPeer.class.getName(),
                trace.toString(),
                scenario);
    }

    private static Path acpTrace() {
        return acpFixture.resolve("peer.jsonl");
    }

    private static Path authTrace() {
        return acpFixture.resolve("auth-peer.jsonl");
    }

    @Test
    void reportsSessionSetupAuthRejectionAsASafeTerminalError(
            @TempDir final Path root, @Fusion final AgentSessionService service, @Fusion final SessionStore store)
            throws Exception {
        final var id = store.create();
        final var events = new ArrayList<AgentEvent>();
        final var loop = new RecordingLoop();
        final var runtime = new SessionRuntime(
                loop,
                new PermissionService(configuration, root),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                id,
                root,
                new DisabledSandbox(root),
                null,
                null,
                new EventSender(null) {
                    @Override
                    public <T> void emit(final T event) {
                        if (event instanceof AgentEvent agentEvent) {
                            events.add(agentEvent);
                        }
                    }
                });
        try {
            final var frontend = new RecordingFrontend();
            final var session = new ShellSession().sessionId(id).runtime(runtime);
            final var env = new ShellEnv(frontend, new FixedIo(true), session, null);
            final var runner = new TurnRunner(null, EXECUTOR, service);
            assertTrue(service.selectProvider(runtime, "auth-peer", () -> false));
            assertFalse(runner.submit(new TurnRunner.TurnRequest(loop, env, id, null, "first", null, () -> false))
                    .toCompletableFuture()
                    .get(15, TimeUnit.SECONDS));
            assertEquals(
                    List.of(
                            new AgentEvent.AcpControlsChanged(id, root.toRealPath()),
                            new AgentEvent.Error(
                                    "ACP peer rejected the request (JSON-RPC 1001)", id, root.toRealPath())),
                    events.stream()
                            .filter(event -> !(event instanceof AgentEvent.UsageUpdated))
                            .toList());
            assertEquals(List.of("begin", "end"), frontend.events());
            assertFalse(session.busy());
            assertTrue(store.load(id).isEmpty());
            final var frames = Files.readAllLines(authTrace());
            assertTrue(frames.stream().anyMatch(line -> line.contains("\"session/new\"")));
            assertFalse(frames.stream().anyMatch(line -> line.contains("\"session/prompt\"")));
        } finally {
            runtime.close();
        }
    }

    @Test
    void delegatesSeparateQueuedTurnsAndParksTheBinding(
            @TempDir final Path root, @Fusion final AgentSessionService service, @Fusion final SessionStore store)
            throws Exception {
        final var trace = acpTrace();
        final var id = store.create();
        final var loop = new RecordingLoop();
        final var runtime = new SessionRuntime(
                loop,
                new PermissionService(configuration, root),
                null,
                null,
                null,
                null,
                null,
                null,
                root,
                new DisabledSandbox(root));
        final var frontend = new RecordingFrontend();
        final var session = new ShellSession().sessionId(id).runtime(runtime);
        final var env = new ShellEnv(frontend, new FixedIo(true), session, null);
        // Neither the native Maven gate nor native history is available to this runner.
        final var runner = new TurnRunner(null, EXECUTOR, service);
        try {
            assertTrue(service.interactiveProviderIds().contains("peer"));
            final var nativeSettings = runtime.chatSettings();
            assertTrue(service.selectProvider(runtime, "peer", () -> false));
            final var binding = runtime.acpDelegate();
            assertEquals("peer", runtime.effectiveProviderId());
            assertSame(nativeSettings, runtime.chatSettings());
            assertFalse(Files.exists(trace));
            assertFalse(service.selectProvider(runtime, "missing", () -> false));
            assertFalse(service.selectProvider(runtime, "default", () -> true));
            assertSame(binding, runtime.acpDelegate());
            final var resume = runner.submit(new TurnRunner.TurnRequest(loop, env, id, null, null, null, () -> false));
            assertThrows(
                    CompletionException.class,
                    () -> resume.toCompletableFuture().join());
            assertFalse(Files.exists(trace));

            final var pending = new ArrayDeque<>(List.of("second", "third"));
            assertTrue(runner.submit(new TurnRunner.TurnRequest(loop, env, id, null, "first", null, () -> false, () -> {
                        // The provider stays locked even between separate ACP turns.
                        assertFalse(service.selectProvider(runtime, "default", () -> false));
                        return pending.pollFirst();
                    }))
                    .toCompletableFuture()
                    .get(15, TimeUnit.SECONDS));
            assertEquals(List.of("begin", "end", "begin", "end", "begin", "end"), frontend.events());
            assertNull(loop.prompt().get());
            assertNull(loop.resumedSession().get());
            final var frames = Files.readAllLines(trace);
            assertEquals(
                    1,
                    frames.stream()
                            .filter(line -> line.contains("\"session/new\""))
                            .count());
            final var prompts = frames.stream()
                    .filter(line -> line.contains("\"session/prompt\""))
                    .toList();
            assertEquals(3, prompts.size());
            assertTrue(prompts.get(0).contains("\"first\""));
            assertTrue(prompts.get(1).contains("\"second\""));
            assertTrue(prompts.get(2).contains("\"third\""));

            assertTrue(service.selectProvider(runtime, "default", () -> false));
            assertFalse(runtime.acpSelected());
            assertTrue(service.selectProvider(runtime, "peer", () -> false));
            assertSame(binding, runtime.acpDelegate());
        } finally {
            runtime.close();
        }
        assertFalse(runtime.acpSelected());
        assertFalse(service.selectProvider(runtime, "peer", () -> false));
    }

    @Test
    void runsThePromptThroughBeginAndEndTurn() {
        final var loop = new RecordingLoop();
        final var frontend = new RecordingFrontend();
        final var session = new ShellSession()
                .runtime(new SessionRuntime(
                        null,
                        new PermissionService(configuration, testWorkdir),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        testWorkdir,
                        new DisabledSandbox(testWorkdir)));
        final var env = new ShellEnv(frontend, new FixedIo(true), session, null);
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSessionService());

        final var ran = runner.submit(new TurnRunner.TurnRequest(
                        loop,
                        env,
                        "s1",
                        "coder",
                        "hi",
                        () -> List.of(new Message("user", null, "old", null, null, null)),
                        () -> false))
                .toCompletableFuture()
                .join();

        assertTrue(ran);
        assertEquals("hi", loop.prompt().get());
        assertEquals("s1", loop.sessionId().get());
        assertFalse(session.busy());
        assertEquals(List.of("begin", "end"), frontend.events());
    }

    @Test
    void nullPromptResumesInsteadOfRunning() {
        final var loop = new RecordingLoop();
        final var env = new ShellEnv(
                new RecordingFrontend(),
                new FixedIo(true),
                new ShellSession()
                        .runtime(new SessionRuntime(
                                null,
                                new PermissionService(configuration, testWorkdir),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                testWorkdir,
                                new DisabledSandbox(testWorkdir))),
                null);
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSessionService());

        runner.submit(new TurnRunner.TurnRequest(loop, env, "s1", null, null, List::of, () -> false))
                .toCompletableFuture()
                .join();

        assertEquals("s1", loop.resumedSession().get());
        assertNull(loop.prompt().get());
    }

    @Test
    void explicitTurnIdSurvivesIndexGateAndExecutorForRunAndResume() throws Exception {
        final var loop = new RecordingLoop();
        final var runtime = new SessionRuntime(
                loop,
                new PermissionService(configuration, testWorkdir),
                null,
                null,
                null,
                null,
                null,
                null,
                testWorkdir,
                new DisabledSandbox(testWorkdir));
        final var session = new ShellSession().sessionId("s1").runtime(runtime);
        final var env = new ShellEnv(new RecordingFrontend(), new FixedIo(true), session, null);
        final var runner = new TurnRunner(indexing(3), EXECUTOR, agentSessionService());
        for (final var id : List.of("run", "resume")) {
            final var submittedFrom = Thread.currentThread();
            loop.onRun = () -> assertFalse(Thread.currentThread() == submittedFrom);
            assertTrue(runner.submit(new TurnRunner.TurnRequest(
                            loop,
                            env,
                            "s1",
                            null,
                            "run".equals(id) ? "inspect" : null,
                            List::of,
                            () -> false,
                            null,
                            id))
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS));
            assertEquals(id, loop.turnId.get());
            assertFalse(session.busy());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new TurnRunner.TurnRequest(
                            loop, env, "other", null, "inspect", List::of, () -> false, null, id));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new TurnRunner.TurnRequest(
                            loop, env, "s1", null, "inspect", List::of, () -> false, () -> "unrelated", id));
        }
        assertEquals("inspect", loop.prompt().get());
        assertEquals("s1", loop.resumedSession().get());
        assertThrows(
                IllegalArgumentException.class,
                () -> new TurnRunner.TurnRequest(loop, env, "s1", null, "inspect", List::of, () -> false, null, " "));
    }

    @Test
    void busyIsVisibleDuringTheTurn() {
        final var loop = new RecordingLoop();
        final var session = new ShellSession()
                .runtime(new SessionRuntime(
                        null,
                        new PermissionService(configuration, testWorkdir),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        testWorkdir,
                        new DisabledSandbox(testWorkdir)));
        final var seenBusy = new AtomicBoolean(false);
        final var env = new ShellEnv(new RecordingFrontend(), new FixedIo(true), session, null);
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSessionService());
        loop.onRun = () -> seenBusy.set(session.busy());

        runner.submit(new TurnRunner.TurnRequest(loop, env, "s1", null, "go", List::of, () -> false))
                .toCompletableFuture()
                .join();

        assertTrue(seenBusy.get());
        assertFalse(session.busy());
    }

    @Test
    void declinedConfirmSkipsTheTurnAndReturnsFalse() throws Exception {
        final var loop = new RecordingLoop();
        final var env = new ShellEnv(
                new RecordingFrontend(),
                new FixedIo(false),
                new ShellSession()
                        .runtime(new SessionRuntime(
                                null,
                                new PermissionService(configuration, testWorkdir),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                testWorkdir,
                                new DisabledSandbox(testWorkdir))),
                null);
        final var runner = new TurnRunner(indexing(3), EXECUTOR, agentSessionService());

        final var ran = runner.submit(new TurnRunner.TurnRequest(loop, env, "s1", null, "hi", List::of, () -> false))
                .toCompletableFuture()
                .join();

        assertFalse(ran);
        assertNull(loop.prompt().get());
        assertNull(loop.resumedSession().get());
    }

    @Test
    void missingPromptBuilderKeepsLegacyIndexGate() throws Exception {
        final var loop = new RecordingLoop();
        final var session = new ShellSession()
                .runtime(new SessionRuntime(
                        loop,
                        new PermissionService(configuration, testWorkdir),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        testWorkdir,
                        new DisabledSandbox(testWorkdir)));
        final var env = new ShellEnv(new RecordingFrontend(), new FixedIo(false), session, null);
        final var runner = new TurnRunner(indexing(3), EXECUTOR, agentSessionService());

        assertFalse(runner.submit(new TurnRunner.TurnRequest(loop, env, "s1", null, "hi", List::of, () -> false))
                .toCompletableFuture()
                .join());
        assertNull(loop.prompt().get());
    }

    @Test
    void indexingGateUsesEachSessionsRootWhenReturningToAnEarlierSession() throws Exception {
        final var rootA = Path.of("project-a").toAbsolutePath();
        final var rootB = Path.of("project-b").toAbsolutePath();
        final var ctor = MavenRepositoryKnowledgeService.IndexRun.class.getDeclaredConstructor(
                Path.class, int.class, ChatSettings.class, List.class);
        ctor.setAccessible(true);
        final var idleA = ctor.newInstance(rootA, 0, null, List.of());
        final var indexingB = ctor.newInstance(rootB, 3, null, List.of());
        final var roots = new ArrayList<Path>();
        final var service = new MavenRepositoryKnowledgeService() {

            @Override
            public IndexRun currentIndex(final Path root) {
                roots.add(root);
                return rootA.equals(root) ? idleA : indexingB;
            }
        };
        final var runner = new TurnRunner(service, EXECUTOR, agentSessionService());
        final var loopA = new RecordingLoop();
        final var loopB = new RecordingLoop();
        final var builderA = new SystemPromptBuilder(testWorkdir) {
            @Override
            public Path effectiveWorkdir() {
                return rootA;
            }
        };
        final var builderB = new SystemPromptBuilder(testWorkdir) {
            @Override
            public Path effectiveWorkdir() {
                return rootB;
            }
        };
        final var envA = new ShellEnv(
                new RecordingFrontend(),
                new FixedIo(false),
                new ShellSession()
                        .runtime(new SessionRuntime(
                                loopA,
                                new PermissionService(configuration, rootA),
                                null,
                                null,
                                null,
                                null,
                                null,
                                builderA,
                                rootA,
                                new DisabledSandbox(rootA))),
                null);
        final var envB = new ShellEnv(
                new RecordingFrontend(),
                new FixedIo(false),
                new ShellSession()
                        .runtime(new SessionRuntime(
                                loopB,
                                new PermissionService(configuration, rootB),
                                null,
                                null,
                                null,
                                null,
                                null,
                                builderB,
                                rootB,
                                new DisabledSandbox(rootB))),
                null);

        assertTrue(runner.submit(new TurnRunner.TurnRequest(loopA, envA, "a", null, "first", List::of, () -> false))
                .toCompletableFuture()
                .join());
        assertFalse(runner.submit(new TurnRunner.TurnRequest(loopB, envB, "b", null, "blocked", List::of, () -> false))
                .toCompletableFuture()
                .join());
        assertTrue(runner.submit(new TurnRunner.TurnRequest(loopA, envA, "a", null, "again", List::of, () -> false))
                .toCompletableFuture()
                .join());

        assertEquals(List.of(rootA, rootB, rootA), roots);
        assertEquals("again", loopA.prompt().get());
        assertNull(loopB.prompt().get());
    }

    @Test
    void pendingModeIsAppliedAtTheEndOfTheTurn() {
        final var loop = new RecordingLoop();
        final var frontend = new RecordingFrontend();
        final var session = new ShellSession()
                .runtime(new SessionRuntime(
                        null,
                        new PermissionService(configuration, testWorkdir),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        testWorkdir,
                        new DisabledSandbox(testWorkdir)));
        final var agentSession = new RecordingAgentSessionService();
        final var env = new ShellEnv(frontend, new FixedIo(true), session, null);
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSession);
        session.pendingMode("build");

        runner.submit(new TurnRunner.TurnRequest(loop, env, "s1", null, "go", List::of, () -> false))
                .toCompletableFuture()
                .join();

        assertEquals("build", agentSession.lastMode());
        assertNull(session.pendingMode(), "the pending mode must be consumed");
        assertFalse(session.busy());
    }

    @Test
    void interruptedTurnLatchesTheCancelOfItsSubagents() {
        // the UI resets its interrupt flag when the next turn starts, so the cancel is pushed to
        // the sub-agents here, at turn end, while the flag still reads true
        final var env = new ShellEnv(
                new RecordingFrontend(),
                new FixedIo(true),
                new ShellSession()
                        .runtime(new SessionRuntime(
                                null,
                                new PermissionService(configuration, testWorkdir),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                testWorkdir,
                                new DisabledSandbox(testWorkdir))),
                null);
        final var latched = new AtomicReference<String>();
        final var interrupted = new AtomicBoolean(false);
        final var loop = new RecordingLoop();
        loop.onRun = () -> interrupted.set(true);
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSessionService(), recordingRegistry(latched));

        runner.submit(new TurnRunner.TurnRequest(
                        loop,
                        env,
                        "s1",
                        "coder",
                        "hi",
                        () -> List.of(new Message("user", null, "old", null, null, null)),
                        interrupted::get))
                .toCompletableFuture()
                .join();

        assertEquals("s1", latched.get(), "the turn's own sub-agents must be latched cancelled");
    }

    @Test
    void completedTurnLeavesSubagentsRunning() {
        final var env = new ShellEnv(
                new RecordingFrontend(),
                new FixedIo(true),
                new ShellSession()
                        .runtime(new SessionRuntime(
                                null,
                                new PermissionService(configuration, testWorkdir),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                testWorkdir,
                                new DisabledSandbox(testWorkdir))),
                null);
        final var latched = new AtomicReference<String>();
        final var interrupted = new AtomicBoolean(false);
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSessionService(), recordingRegistry(latched));

        runner.submit(new TurnRunner.TurnRequest(
                        new RecordingLoop(),
                        env,
                        "s1",
                        "coder",
                        "hi",
                        () -> List.of(new Message("user", null, "old", null, null, null)),
                        interrupted::get))
                .toCompletableFuture()
                .join();

        assertNull(latched.get(), "a turn which was not interrupted must not cancel sub-agents");
    }

    @Test
    void cancellationWakesABlockedTurnWithoutAffectingAnotherSession() throws Exception {
        final var started = new CountDownLatch(2);
        final var releaseOther = new CountDownLatch(1);
        final var stopped = new CountDownLatch(1);
        final var cancelled = new AtomicBoolean();
        final var otherInterrupted = new AtomicBoolean();
        final var latched = new AtomicReference<String>();
        final var loop = new RecordingLoop();
        loop.onRun = () -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (final InterruptedException e) {
                stopped.countDown();
                Thread.currentThread().interrupt();
            }
        };
        final var other = new RecordingLoop();
        other.onRun = () -> {
            started.countDown();
            try {
                releaseOther.await();
            } catch (final InterruptedException e) {
                otherInterrupted.set(true);
                Thread.currentThread().interrupt();
            }
        };
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSessionService(), recordingRegistry(latched));
        final var session = new ShellSession()
                .runtime(new SessionRuntime(
                        null,
                        new PermissionService(configuration, testWorkdir),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        testWorkdir,
                        new DisabledSandbox(testWorkdir)));
        final var first = runner.submit(new TurnRunner.TurnRequest(
                        loop,
                        new ShellEnv(new RecordingFrontend(), new FixedIo(true), session, null),
                        "cancel-me",
                        null,
                        "go",
                        List::of,
                        cancelled::get))
                .toCompletableFuture();
        final var second = runner.submit(new TurnRunner.TurnRequest(
                        other,
                        new ShellEnv(
                                new RecordingFrontend(),
                                new FixedIo(true),
                                new ShellSession()
                                        .runtime(new SessionRuntime(
                                                null,
                                                new PermissionService(configuration, testWorkdir),
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                testWorkdir,
                                                new DisabledSandbox(testWorkdir))),
                                null),
                        "keep-running",
                        null,
                        "go",
                        List::of,
                        () -> false))
                .toCompletableFuture();
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            cancelled.set(true);
            assertTrue(stopped.await(5, TimeUnit.SECONDS), "cancellation must wake a blocked tool/turn");
            assertTrue(first.get(5, TimeUnit.SECONDS));
            assertFalse(session.busy());
            assertEquals("cancel-me", latched.get());
            assertFalse(second.isDone(), "the other session must remain running");
            assertFalse(otherInterrupted.get());
        } finally {
            cancelled.set(true);
            releaseOther.countDown();
        }
        assertTrue(second.get(5, TimeUnit.SECONDS));
    }

    @Test
    void completedTurnDoesNotInterruptReusedWorker() throws Exception {
        try (final var executor = Executors.newSingleThreadExecutor()) {
            final var cancelled = new AtomicBoolean();
            final var env = new ShellEnv(
                    new RecordingFrontend(),
                    new FixedIo(true),
                    new ShellSession()
                            .runtime(new SessionRuntime(
                                    null,
                                    new PermissionService(configuration, testWorkdir),
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    testWorkdir,
                                    new DisabledSandbox(testWorkdir))),
                    null);
            final var runner = new TurnRunner(noIndexing(), executor, agentSessionService());
            final var watching = new CountDownLatch(1);
            final var watcher = new AtomicReference<Thread>();
            final var worker = new AtomicReference<Thread>();
            final var loop = new RecordingLoop();
            loop.onRun = () -> {
                worker.set(Thread.currentThread());
                try {
                    assertTrue(watching.await(5, TimeUnit.SECONDS), "cancellation watcher did not start polling");
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("turn interrupted before cancellation", e);
                }
            };
            runner.submit(new TurnRunner.TurnRequest(loop, env, "done", null, "go", List::of, () -> {
                        watcher.compareAndSet(null, Thread.currentThread());
                        watching.countDown();
                        return cancelled.get();
                    }))
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertFalse(watcher.get().isAlive(), "the watcher must stop before the completed turn releases its worker");
            cancelled.set(true);
            assertFalse(executor.submit(() -> {
                        assertSame(worker.get(), Thread.currentThread(), "the check must run on the reused worker");
                        return Thread.currentThread().isInterrupted();
                    })
                    .get(5, TimeUnit.SECONDS));
        }
    }

    /** Registry recording the sessions whose children a turn-end cancel asked to latch. */
    private static SubagentRegistry recordingRegistry(final AtomicReference<String> latched) {
        return new SubagentRegistry(null, null) {
            @Override
            public int cancelByParentSession(final String parentSessionId) {
                latched.set(parentSessionId);
                return 1;
            }
        };
    }

    /** Recording AgentSessionService: setMode records the argument instead of mutating real state. */
    private static final class RecordingAgentSessionService extends AgentSessionService {
        private String lastMode;

        RecordingAgentSessionService() {
            super(null, null, null, null, null, null, null, null, null, null);
        }

        @Override
        public ModeChange setMode(final String arg, final String sessionId, final SessionRuntime runtime) {
            lastMode = arg;
            return new ModeChange("mode: " + arg, null, null);
        }

        String lastMode() {
            return lastMode;
        }
    }

    /** Indexing service override with a fabricated in-flight run (total {@code total}). */
    private static MavenRepositoryKnowledgeService indexing(final int total) throws Exception {
        final var ctor = MavenRepositoryKnowledgeService.IndexRun.class.getDeclaredConstructor(
                Path.class, int.class, ChatSettings.class, List.class);
        ctor.setAccessible(true);
        final var run = ctor.newInstance(testWorkdir, total, null, List.of());
        return new MavenRepositoryKnowledgeService() {
            @Override
            public IndexRun currentIndex(final Path root) {
                return run;
            }
        };
    }

    /** Indexing service with no run in flight: the confirm gate is skipped. */
    private static MavenRepositoryKnowledgeService noIndexing() {
        return new MavenRepositoryKnowledgeService() {};
    }

    /** Default (do-nothing) recording session service for the non-mode tests. */
    private static AgentSessionService agentSessionService() {
        return new RecordingAgentSessionService();
    }

    private record FixedIo(boolean confirm) implements ShellIO {

        @Override
        public CompletionStage<Boolean> confirm(final String question) {
            return completedStage(confirm);
        }

        @Override
        public CompletionStage<Optional<String>> readLine(final String prompt) {
            return completedStage(Optional.empty());
        }

        @Override
        public CompletionStage<Optional<String>> pick(final String title, final List<String> options) {
            return completedStage(Optional.empty());
        }

        @Override
        public ApprovalGate approvalGate() {
            return null;
        }

        @Override
        public FeedbackGate feedbackGate() {
            return null;
        }
    }

    private static final class RecordingFrontend implements ShellFrontend {
        private final List<String> events = new ArrayList<>();

        List<String> events() {
            return events;
        }

        @Override
        public void status(final String message) {}

        @Override
        public void notice(final AgentEvent.Notice.Level level, final String message) {}

        @Override
        public void transcript(final String markdown) {}

        @Override
        public void error(final String message) {}

        @Override
        public void showThinking(final boolean value) {}

        @Override
        public void showToolOutput(final ToolOutputVisibility value) {}

        @Override
        public void beginTurn() {
            events.add("begin");
        }

        @Override
        public void endTurn() {
            events.add("end");
        }
    }

    private static final class RecordingLoop extends AgentLoop {
        private RecordingLoop() {
            super(testWorkdir, new DisabledSandbox(testWorkdir));
        }

        private final AtomicReference<String> prompt = new AtomicReference<>();
        private final AtomicReference<String> sessionId = new AtomicReference<>();
        private final AtomicReference<String> resumedSession = new AtomicReference<>();
        private final AtomicReference<String> turnId = new AtomicReference<>();
        private Runnable onRun = () -> {};

        AtomicReference<String> prompt() {
            return prompt;
        }

        AtomicReference<String> sessionId() {
            return sessionId;
        }

        AtomicReference<String> resumedSession() {
            return resumedSession;
        }

        @Override
        public String run(
                final String prompt,
                final String agentName,
                final String sessionId,
                final List<Message> history,
                final BooleanSupplier cancelled,
                final Supplier<String> queuedPrompt,
                final String explicitModel,
                final String turnId) {
            this.turnId.set(turnId);
            return run(prompt, agentName, sessionId, history, cancelled, queuedPrompt);
        }

        @Override
        public String resume(
                final String agentName,
                final String sessionId,
                final List<Message> history,
                final BooleanSupplier cancelled,
                final Supplier<String> queuedPrompt,
                final String explicitModel,
                final String turnId) {
            this.turnId.set(turnId);
            onRun.run();
            return resume(agentName, sessionId, history, cancelled, queuedPrompt);
        }

        @Override
        public String run(
                final String prompt,
                final String agentName,
                final String sessionId,
                final List<Message> history,
                final BooleanSupplier cancelled,
                final Supplier<String> queuedPrompt) {
            this.prompt.set(prompt);
            this.sessionId.set(sessionId);
            onRun.run();
            return null;
        }

        @Override
        public String resume(
                final String agentName,
                final String sessionId,
                final List<Message> history,
                final BooleanSupplier cancelled,
                final Supplier<String> queuedPrompt) {
            this.resumedSession.set(sessionId);
            return null;
        }
    }

    @Test
    void firstCodexUseRunsLoginAndRetriesTheTurn() {
        final var loop = new RecordingLoop();
        final var runs = new AtomicReference<>(0);
        loop.onRun = () -> {
            if (runs.updateAndGet(v -> v + 1) == 1) {
                throw new CodexNotAuthenticatedException("first-fail");
            }
        };
        final var captor = new CapturingLoginService();
        final var frontend = new RecordingFrontend();
        final var env = new ShellEnv(
                frontend,
                new FixedIo(true),
                new ShellSession()
                        .runtime(new SessionRuntime(
                                null,
                                new PermissionService(configuration, testWorkdir),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                testWorkdir,
                                new DisabledSandbox(testWorkdir))),
                null);
        final var runner = new TurnRunner(noIndexing(), EXECUTOR, agentSessionService(), null, captor);

        final var ran = runner.submit(new TurnRunner.TurnRequest(
                        loop,
                        env,
                        "s-codex",
                        "coder",
                        "hi",
                        () -> List.of(new Message("user", null, "old", null, null, null)),
                        () -> false))
                .toCompletableFuture()
                .join();

        assertTrue(ran, "the turn must complete after a successful interactive login");
        assertEquals(1, captor.signIns.get(), "the login flow must run exactly once");
        assertEquals("first-fail", captor.providerKey.get(), "the missing session provider must be signed in");
        assertEquals(2, runs.get(), "the turn body must run again after login");
    }

    /** A login service that records the call without performing a real network flow. */
    private static final class CapturingLoginService extends CodexLoginService {
        private final AtomicReference<Integer> signIns = new AtomicReference<>(0);
        private final AtomicReference<String> providerKey = new AtomicReference<>();

        private CapturingLoginService() {
            super(null, null, null);
        }

        @Override
        public CodexTokenStore signIn(
                final String provider,
                final boolean device,
                final Consumer<String> urlSink,
                final Predicate<Boolean> cancelled) {
            signIns.set(signIns.get() + 1);
            providerKey.set(provider);
            if (urlSink != null) {
                urlSink.accept("http://localhost:1/auth/callback");
            }
            return new CodexTokenStore("acc", "ref", "acct", System.currentTimeMillis() + 3600_000, "id");
        }
    }

    @AfterAll
    static void closeExecutor() {
        EXECUTOR.shutdownNow();
    }
}
