/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
@Timeout(30)
class SubagentExecutionTest {
    @TempDir
    Path root;

    @TempDir
    Path scratchRoot;

    private static final Emitter NOOP = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };

    @ParameterizedTest
    @ValueSource(
            strings = {"qualified", "missing", "exhausted", "cancelled", "history-close", "history-append", "startup"})
    void realWorkerUsesOnlyExplicitRootInfrastructure(final String scenario, final JsonMapper mapper) throws Exception {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                 "llm":{"maxIterations":4},"compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "pruning":{},"compression":{},"optimize":{},"todos":{},"tools":{},
                 "subagents":{"enabled":true,"maxConcurrent":4},"memory":{"mode":"AUTO"},"skills":{"enabled":false},"httpClient":{},
                 "provider":{"providers":[{"id":"p","model":"m","maxConcurrent":4,"contextWindow":32000,"outputTokens":1024}]}}
                """.formatted(root, root));
        final var providers = new ProviderManager(configuration, mapper);
        final var registry = new SubagentRegistry(configuration, providers);
        final var runner = new AtomicReference<SubagentRunner>();
        final var seen = new CopyOnWriteArrayList<ToolContext>();
        final var states = new CopyOnWriteArrayList<SubagentRegistry.SubagentState>();
        final var calls = new AtomicInteger();
        final var reservations = new AtomicInteger();
        final var histories = new AtomicInteger();
        final var historyEntries = new CopyOnWriteArrayList<SessionEntry>();
        final var cancelled = new AtomicBoolean();
        final var rootUsage = new UsageTracker(providers, null, null, Clock.systemUTC());
        final var pin = CanonicalKnowledgeAccess.Selection.canonicalRequired(new Authority(0, true));
        final var sandboxClosed = new AtomicInteger();
        final var scratch = Files.createTempDirectory(scratchRoot, "child-scratch-");
        final Sandbox sandbox = "startup".equals(scenario)
                ? new Boundary(root, scratch, false, sandboxClosed)
                : new DisabledSandbox(root);
        final var qualified = new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancellation) {
                calls.incrementAndGet();
                if ("cancelled".equals(scenario)) {
                    cancelled.set(true);
                }
                return request.messages().stream().anyMatch(m -> "tool".equals(m.role()))
                        ? new Message("assistant", "done", null, null, null, null)
                        : new Message("assistant", null, null, List.of(call()), null, null);
            }
        };
        final var tools = ToolRegistry.isolated(List.of(new ReadFileTool(configuration) {
            @Override
            public String name() {
                return "probe";
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                seen.add(context);
                final var authority = context.knowledgeSelection().access();
                final var depth = authority.memory(false, root).endsWith("2") ? 2 : 1;
                assertNull(context.artifactOutput());
                assertNotNull(context.subagentExecution());
                assertSame(qualified, context.subagentExecution().client());
                assertSame(rootUsage, context.subagentExecution().rootUsage());
                assertEquals("denied", authority.write(false, "fact", root));
                if (depth == 2) {
                    final var denied =
                            registry.start(context.sessionId(), "too deep").orElseThrow();
                    runner.get().runAsync(denied, null, null, null, context, () -> false);
                    assertTrue(denied.isDone());
                    assertFalse(denied.result().success());
                    assertTrue(denied.result().error().contains("depth ceiling"));
                } else if (depth == 1 && "qualified".equals(scenario)) {
                    final var nested =
                            registry.start(context.sessionId(), "grandchild").orElseThrow();
                    states.add(nested);
                    runner.get().runAsync(nested, null, null, null, context, () -> false);
                    try {
                        nested.awaitResult();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    assertTrue(nested.result().success(), nested.result().error());
                }
                return ToolResult.ok("observed");
            }
        }));
        final var executions = new ToolExecutionService(configuration, NOOP, List.of()).withTaskReservation(() -> {
            if ("exhausted".equals(scenario)) {
                throw new IllegalStateException("shared root tool budget exhausted");
            }
            reservations.incrementAndGet();
        });
        final SubagentSessionHook hook = origin -> new SubagentSessionHook.History() {
            @Override
            public void append(final SessionEntry entry) {
                historyEntries.add(entry);
                if ("history-append".equals(scenario) && "assistant".equals(entry.role())) {
                    throw new IllegalStateException("history append failed");
                }
            }

            @Override
            public void close() {
                histories.incrementAndGet();
                if ("history-close".equals(scenario)) {
                    throw new IllegalStateException("history close failed");
                }
            }
        };
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            runner.set(new SubagentRunner(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    new SubagentDeliveryBus() {
                        @Override
                        public void open(final String session) {
                            if ("startup".equals(scenario)) {
                                throw new IllegalStateException("child startup rejected");
                            }
                            super.open(session);
                        }
                    },
                    List.of(hook),
                    new ChatClient() {
                        @Override
                        public Message stream(
                                final ChatCompletionRequest request,
                                final Consumer<PauseEvent> pauses,
                                final Consumer<LlmStreamEvent> deltas,
                                final BooleanSupplier cancellation) {
                            fail("Global client must never execute canonical children");
                            return null;
                        }
                    },
                    tools,
                    new ToolExecutionService(configuration, NOOP, List.of()) {
                        @Override
                        public void beforeAttempt() {
                            fail("Global execution service must never reserve canonical tools");
                        }
                    },
                    configuration,
                    null,
                    new MemoryStore(configuration),
                    NOOP,
                    mapper,
                    null,
                    providers,
                    null,
                    new AgentProvider(configuration),
                    new TodoPromptResolver(),
                    null,
                    Clock.systemUTC(),
                    executor,
                    registry,
                    new PrecisionDurationMarkerProvider(),
                    new BackoffSleeper(),
                    null,
                    null));
            final var turn = pin.turn("parent", "remember");
            final var context = new ToolContext(
                    "parent",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    rootUsage,
                    null,
                    cancelled::get,
                    ChatSettings.EMPTY,
                    cancelled::get,
                    root,
                    sandbox,
                    -1,
                    Set.of("probe"),
                    null,
                    tools,
                    null,
                    turn.selection(),
                    turn,
                    null);
            final var capability = new SubagentExecution(qualified, executions, rootUsage, pin, sandbox);
            final var state = registry.start("parent", "child").orElseThrow();
            runner.get()
                    .runAsync(
                            state,
                            null,
                            null,
                            null,
                            "missing".equals(scenario)
                                    ? context
                                    : context.withSubagentExecution(capability.forTurn(turn, "parent")),
                            cancelled::get);
            state.awaitResult();
            if ("qualified".equals(scenario)) {
                assertTrue(state.result().success(), state.result().error());
                assertTrue(
                        calls.get() >= 4 && calls.get() <= 5,
                        "Two rounds per child plus at most one finalization request for a late child outcome; no memory extraction calls");
                assertEquals(2, reservations.get(), "Children reserve against the same root wrapper");
                assertEquals(2, histories.get(), "Both histories close before positive completion");
                assertEquals(
                        2,
                        historyEntries.stream()
                                .filter(entry -> "tool".equals(entry.role()))
                                .count(),
                        "Explicit evidence must notify each child's session hooks exactly once per tool");
                assertEquals(
                        Set.of("canonical memory 1", "canonical memory 2"),
                        seen.stream()
                                .map(c -> c.knowledgeSelection().access().memory(false, root))
                                .collect(Collectors.toSet()));
                final var resources = ((Authority) turn.selection().access()).resources;
                resources.close();
                assertTrue(resources.drained());
            } else {
                assertFalse(state.result().success());
                if ("missing".equals(scenario)) {
                    assertTrue(state.result().error().contains("explicit qualified child execution"));
                    assertEquals(0, calls.get());
                    assertEquals(0, histories.get());
                } else if ("cancelled".equals(scenario)) {
                    assertTrue(state.result().cancelled());
                    assertEquals(1, histories.get());
                } else if ("exhausted".equals(scenario)) {
                    assertEquals(0, reservations.get());
                    assertTrue(seen.isEmpty());
                } else if ("startup".equals(scenario)) {
                    assertTrue(
                            state.result().error().contains("child startup rejected"),
                            state.result().error());
                    assertEquals(1, sandboxClosed.get(), "Only the child-owned boundary closes");
                    assertEquals(0, calls.get());
                    assertEquals(0, histories.get());
                } else if ("history-append".equals(scenario)) {
                    assertEquals(1, calls.get(), "Observer failure must stop model continuation");
                    assertEquals(0, reservations.get());
                    assertEquals(1, histories.get());
                } else {
                    assertTrue(state.result().error().contains("history close failed"));
                    assertEquals(1, histories.get());
                }
            }
        }
    }

    @Test
    void executorPropagatesImmutableCapabilityAndRejectsCrossRuntimeBinding(final JsonMapper mapper) {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD","tools":{},
                 "optimize":{},"compression":{},"llm":{"maxIterations":4},"pruning":{},"todos":{}}
                """.formatted(root, root));
        final var pin = CanonicalKnowledgeAccess.Selection.canonicalRequired(new Authority(0, true));
        final var sandbox = new DisabledSandbox(root);
        final var usage = new UsageTracker(null, null, null, Clock.systemUTC());
        final var client = new ChatClient() {};
        final var seen = new AtomicReference<ToolContext>();
        final var tools = ToolRegistry.isolated(List.of(new ReadFileTool(configuration) {
            @Override
            public String name() {
                return "probe";
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                seen.set(context);
                return ToolResult.ok("bound");
            }
        }));
        final var service = new ToolExecutionService(configuration, NOOP, List.of());
        final var execution = new ToolCallExecution(
                tools,
                service,
                null,
                mapper,
                NOOP,
                new PrecisionDurationMarkerProvider(),
                configuration,
                null,
                null,
                null,
                usage,
                null,
                () -> "parent",
                () -> null,
                () -> null,
                () -> root,
                () -> null,
                () -> Set.of("probe"),
                () -> Set.of("probe"),
                () -> ChatSettings.EMPTY,
                () -> false,
                sandbox,
                pin);
        final var turn = pin.turn("parent", "remember");
        final var unqualified = execution.runTool(call(), () -> false, ChatSettings.EMPTY, turn);
        assertTrue(unqualified.success(), unqualified.output());
        assertNull(seen.get().subagentExecution());
        final var capability = new SubagentExecution(client, service, usage, pin, sandbox);
        assertThrows(
                IllegalArgumentException.class,
                () -> capability.checkBinding(new ChatClient() {}, service, usage, pin, sandbox));
        assertThrows(
                IllegalArgumentException.class,
                () -> execution.subagentExecution(new SubagentExecution(
                        client, new ToolExecutionService(configuration, NOOP, List.of()), usage, pin, sandbox)));
        execution.subagentExecution(capability);
        assertThrows(IllegalStateException.class, () -> execution.subagentExecution(capability));
        assertTrue(
                execution.runTool(call(), () -> false, ChatSettings.EMPTY, turn).success());
        assertSame(turn.selection(), seen.get().knowledgeSelection());
        assertSame(client, seen.get().subagentExecution().client());
        assertSame(service, seen.get().subagentExecution().tools());
        assertSame(usage, seen.get().subagentExecution().rootUsage());
    }

    @Test
    void repeatedChildCompletionRetiresAuthorityAndRootAlsoOwnsExplicitTurnChildren(final JsonMapper mapper)
            throws Exception {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD","tools":{}}
                """.formatted(root, root));
        final var service = new ToolExecutionService(configuration, NOOP, List.of());
        final var usage = new UsageTracker(null, null, null, Clock.systemUTC());
        final var sandbox = new DisabledSandbox(root);
        final var pin = CanonicalKnowledgeAccess.Selection.canonicalRequired(new Authority(0, true));
        final var execution = new SubagentExecution(new ChatClient() {}, service, usage, pin, sandbox);
        for (var i = 0; i < 50; i++) {
            final var turn = pin.turn("parent", "turn-" + i);
            final var scoped = execution.forTurn(turn, "parent");
            final var context = childContext(usage, sandbox, turn);
            final var state = new SubagentRegistry.SubagentState("child-" + i, "parent", "task", 0);
            final var child = scoped.prepareChild(context, state, entry -> {});
            assertNotNull(child.knowledge());
            child.completed();
            child.completed();
            child.close();
            assertTrue(child.terminated());
            assertFalse(state.isCancelled());
            assertThrows(IllegalStateException.class, child::knowledge);
            assertThrows(IllegalStateException.class, () -> child.bind(usage, sandbox));
            final var resources = ((SessionEvidence) turn.selection().access()).toolResources();
            resources.close();
            assertTrue(resources.drained());
        }
        final var turn = pin.turn("parent", "live");
        final var scoped = execution.forTurn(turn, "parent");
        final var state = new SubagentRegistry.SubagentState("live", "parent", "task", 0);
        final var child = scoped.prepareChild(childContext(usage, sandbox, turn), state, entry -> {});
        assertThrows(IllegalStateException.class, execution::closeChildren);
        assertTrue(state.isCancelled(), "Root disposal must also close explicitly scoped turn children");
        assertFalse(child.terminated(), "Cancelled state is not termination evidence");
        child.completed();
        execution.closeChildren();
        assertThrows(
                IllegalStateException.class,
                () -> scoped.prepareChild(childContext(usage, sandbox, turn), state, entry -> {}));
    }

    @Test
    void failedTurnRegistrationLeavesNoRootChildDebt(final JsonMapper mapper) {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD","tools":{}}
                """.formatted(root, root));
        final var usage = new UsageTracker(null, null, null, Clock.systemUTC());
        final var sandbox = new DisabledSandbox(root);
        final var pin = CanonicalKnowledgeAccess.Selection.canonicalRequired(new Authority(0, true));
        final var execution = new SubagentExecution(
                new ChatClient() {}, new ToolExecutionService(configuration, NOOP, List.of()), usage, pin, sandbox);
        for (var i = 0; i < 25; i++) {
            final var turn = pin.turn("parent", "closed-" + i);
            ((SessionEvidence) turn.selection().access()).toolResources().close();
            final var scoped = execution.forTurn(turn, "parent");
            final var state = new SubagentRegistry.SubagentState("failed-" + i, "parent", "task", 0);
            assertThrows(
                    IllegalStateException.class,
                    () -> scoped.prepareChild(childContext(usage, sandbox, turn), state, entry -> {}));
        }
        execution.closeChildren();
    }

    @Test
    void closeDuringChildDerivationCannotPublishAnUnownedChild(final JsonMapper mapper) throws Exception {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD","tools":{}}
                """.formatted(root, root));
        final var usage = new UsageTracker(null, null, null, Clock.systemUTC());
        final var sandbox = new DisabledSandbox(root);
        final var service = new ToolExecutionService(configuration, NOOP, List.of());
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var i = 0; i < 25; i++) {
                final var entered = new CountDownLatch(1);
                final var release = new CountDownLatch(1);
                final var authority = new Authority(0, true, () -> {
                    entered.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                });
                final var pin = CanonicalKnowledgeAccess.Selection.canonicalRequired(authority);
                final var execution = new SubagentExecution(new ChatClient() {}, service, usage, pin, sandbox);
                final var context = new ToolContext(
                        "parent",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        usage,
                        null,
                        () -> false,
                        ChatSettings.EMPTY,
                        () -> false,
                        root,
                        sandbox,
                        -1,
                        null,
                        null,
                        null,
                        null,
                        pin,
                        null,
                        null);
                final var state = new SubagentRegistry.SubagentState("racing", "parent", "task", 0);
                final var construction = executor.submit(() -> assertThrows(
                        IllegalStateException.class, () -> execution.prepareChild(context, state, entry -> {})));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    execution.closeChildren();
                } finally {
                    release.countDown();
                }
                construction.get(5, TimeUnit.SECONDS);
                execution.closeChildren();
            }
        }
    }

    private ToolContext childContext(
            final UsageTracker usage, final Sandbox sandbox, final CanonicalKnowledgeAccess.Turn turn) {
        return new ToolContext(
                "parent",
                null,
                null,
                null,
                null,
                null,
                null,
                usage,
                null,
                () -> false,
                ChatSettings.EMPTY,
                () -> false,
                root,
                sandbox,
                -1,
                null,
                null,
                null,
                null,
                turn.selection(),
                turn,
                null);
    }

    private static ToolCall call() {
        return new ToolCall("probe-call", "function", new ToolCall.FunctionCall("probe", "{}"), 0);
    }

    private static final class Boundary implements Sandbox {
        private final Path root;
        private final Path scratch;
        private final boolean owned;
        private final AtomicInteger closed;

        private Boundary(final Path root, final Path scratch, final boolean owned, final AtomicInteger closed) {
            this.root = root;
            this.scratch = scratch;
            this.owned = owned;
            this.closed = closed;
        }

        @Override
        public Sandbox approvalView(final PermissionService permissions) {
            return new Boundary(root, scratch, true, closed);
        }

        @Override
        public TaskSandboxPolicy taskPolicy() {
            return owned
                    ? new TaskSandboxPolicy(
                            "child-startup", AgentMode.PLAN, root, root, scratch, Set.of(), List.of(), List.of(), false)
                    : null;
        }

        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public Path tempDir() {
            return root;
        }

        @Override
        public void requireRead(final Path path) {}

        @Override
        public void requireWrite(final Path path) {}

        @Override
        public void requireNetwork(final URI uri) {}

        @Override
        public void request(final String kind, final String target, final boolean write) {}

        @Override
        public Command launch(final ProcessBuilder builder) {
            throw new AssertionError("No native command is permitted");
        }

        @Override
        public void revoke() {}

        @Override
        public void close() {
            assertTrue(owned, "The parent boundary must never close here");
            closed.incrementAndGet();
        }
    }

    private static final class Authority implements CanonicalKnowledgeAccess.Access, SessionEvidence {
        private final int depth;
        private final boolean remember;
        private final Runnable childDerivation;
        private final TurnToolResources resources = new TurnToolResources();

        private Authority(final int depth, final boolean remember) {
            this(depth, remember, () -> {});
        }

        private Authority(final int depth, final boolean remember, final Runnable childDerivation) {
            this.depth = depth;
            this.remember = remember;
            this.childDerivation = childDerivation;
        }

        @Override
        public boolean requiresExplicitTurn() {
            return true;
        }

        @Override
        public CanonicalKnowledgeAccess.Access turn(final String session, final String turn) {
            return new Authority(depth, depth == 0 && remember);
        }

        @Override
        public CanonicalKnowledgeAccess.Access child(final String session, final String turn, final String policy) {
            childDerivation.run();
            if (depth >= 2) {
                throw new SecurityException("Child depth ceiling reached");
            }
            return new Authority(depth + 1, false);
        }

        @Override
        public void checkActive() {}

        @Override
        public String memory(final boolean global, final Path workdir) {
            return "canonical memory " + depth;
        }

        @Override
        public String write(final boolean global, final String fact, final Path workdir) {
            return remember ? "remembered" : "denied";
        }

        @Override
        public Consumer<SessionEntry> evidenceAppender(final String session) {
            return entry -> {};
        }

        @Override
        public TurnToolResources toolResources() {
            return resources;
        }
    }
}
