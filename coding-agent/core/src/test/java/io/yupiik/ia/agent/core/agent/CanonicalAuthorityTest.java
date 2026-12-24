/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.codegraph.StructuralCodeGraph;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess.Access;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess.Selection;
import io.yupiik.ia.agent.core.memory.MemoryCompactor;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.runtime.Cancellations;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.CanonicalSkillRequest;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.builtin.MemoryWriteTool;
import io.yupiik.ia.agent.core.tools.builtin.SkillTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
@Timeout(30)
class CanonicalAuthorityTest {
    private static final SkillLocator LOCATOR =
            new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser())), new Emitter() {
                @Override
                public <T> void emit(final T event) {
                    if (event instanceof CanonicalSkillRequest.Catalog catalog
                            && catalog.access() instanceof Pinned pin) {
                        pin.checkActive();
                        catalog.respond(List.of(new SkillLocator.SkillDescriptor(pin.id(), pin.id() + "-description")));
                    } else if (event instanceof CanonicalSkillRequest.Load load
                            && load.access() instanceof Pinned pin) {
                        pin.checkActive();
                        load.respond(
                                load.resource() == null && pin.id().equals(load.name()) ? pin.id() + "-body" : null);
                    }
                }
            });
    private static final Emitter NOOP = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };

    @Nested
    @FusionSupport(modules = Configured.Module.class)
    class Configured {
        @TempDir
        static Path root;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(Map.of(
                        "yca.workingDir",
                        root.toString(),
                        "yca.storageHome",
                        root.resolve("storage").toString(),
                        "yca.home",
                        root.resolve("home").toString(),
                        "yca.sandbox.enabled",
                        "false"));
            }
        }

        @Test
        void runtimeFactoryPinsPromptAndDisablesLearning(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var providers = new ProviderManager(configuration, mapper);
            final var store = new MemoryStore(configuration);
            final var tools = ToolRegistry.isolated(List.of());
            final var pin = Selection.canonicalRequired(new Pinned("runtime", true));
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var factory = new SessionRuntimeFactory(
                        LOCATOR,
                        new SubagentDeliveryBus(),
                        new ChatClient() {},
                        tools,
                        new ToolExecutionService(configuration, NOOP, List.of()),
                        configuration,
                        null,
                        new InMemorySessionStore(Clock.systemUTC()),
                        store,
                        new AgentProvider(configuration),
                        providers,
                        new TodoPromptResolver(),
                        null,
                        null,
                        null,
                        mapper,
                        NOOP,
                        Clock.systemUTC(),
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        executor,
                        null,
                        null,
                        null,
                        null,
                        null);
                final var runtime = factory.create("canonical", "canonical", root, false, pin);
                try {
                    assertSame(pin, runtime.knowledgeSelection());
                    assertSame(pin, runtime.systemPromptBuilder().knowledgeSelection());
                    assertTrue(runtime.systemPromptBuilder().build("remember").contains("runtime-memory"));
                    assertFalse(
                            runtime.loop().forceExtractNow(List.of(Message.user("remember this")), ChatSettings.EMPTY));
                    assertThrows(UnsupportedOperationException.class, () -> store.projectMemoryFile(root, pin));
                    assertThrows(UnsupportedOperationException.class, () -> store.globalFile(pin));
                    assertTrue(new MemoryCompactor(null, configuration, store, null, null)
                            .compactNow(root, pin)
                            .startsWith("unsupported-operation"));
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> new SessionRuntimeFactory.TaskRuntimeWiring(
                                    new ChatClient() {},
                                    runtime.systemPromptBuilder(),
                                    new AgentProvider(configuration),
                                    () -> {}));
                } finally {
                    runtime.close();
                }
                assertThrows(NullPointerException.class, () -> factory.create("missing", "missing", root, false, null));
            }
        }

        @Test
        void explicitPinSurvivesAsyncAndParallelTools(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var store = new MemoryStore(configuration);
            final var legacy = MemoryStore.projectFile(root);
            final var legacyBefore = Files.exists(legacy) ? Files.readString(legacy) : null;
            final var pin = Selection.canonicalRequired(new Pinned("alpha", true));
            final var later = new AtomicReference<Access>(new Pinned("wrong", true));
            try (final var registration = CanonicalKnowledgeAccess.install(configuration, later::get);
                    final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                assertNotNull(registration);
                final var prompt = prompt(configuration, store, pin);
                final var before = prompt.build("remember");
                assertTrue(before.contains("alpha-memory"), before);
                assertTrue(before.contains("alpha-description"), before);
                later.set(null); // a worker resolving ambient authority would now fail
                final var barrier = new CyclicBarrier(2);
                final EmbeddedTool tool = probe(context -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                    assertSame(pin, context.knowledgeSelection());
                    final var skill = new SkillTool(LOCATOR, configuration).execute(Map.of("name", "alpha"), context);
                    assertEquals("alpha-body", skill.output());
                    final var write = new MemoryWriteTool(store, null).execute(Map.of("fact", "directive"), context);
                    assertEquals("alpha-written", write.output());
                    return ToolResult.ok("alpha");
                });
                final var tools = ToolRegistry.isolated(List.of(tool));
                final var execution = execution(configuration, mapper, tools, pin);
                final var one =
                        executor.submit(() -> execution.runTool(call(), Cancellations.NEVER, ChatSettings.EMPTY));
                final var two =
                        executor.submit(() -> execution.runTool(call(), Cancellations.NEVER, ChatSettings.EMPTY));
                assertTrue(one.get(10, TimeUnit.SECONDS).success());
                assertTrue(two.get(10, TimeUnit.SECONDS).success());
                assertEquals(before, prompt.build("a later turn"));
                assertEquals(legacyBefore, Files.exists(legacy) ? Files.readString(legacy) : null);
            }
        }

        @Test
        void revokedAuthorityCannotReuseCachedPromptOrLaunchAnotherTool(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) {
            final var active = new AtomicBoolean(true);
            final var selection = Selection.canonicalRequired(new Pinned("revocable", true, active::get));
            final var prompt = prompt(configuration, new MemoryStore(configuration), selection);
            assertTrue(prompt.build("initial").contains("revocable-memory"));
            final var calls = new AtomicInteger();
            final var tools = ToolRegistry.isolated(List.of(probe(context -> {
                calls.incrementAndGet();
                return ToolResult.ok("executed");
            })));
            final var execution = execution(configuration, mapper, tools, selection);
            assertTrue(execution
                    .runTool(call(), Cancellations.NEVER, ChatSettings.EMPTY)
                    .success());
            active.set(false);
            assertThrows(SecurityException.class, () -> prompt.build("cached"));
            assertThrows(SecurityException.class, () -> prompt.memorySection("cached"));
            assertThrows(
                    SecurityException.class, () -> execution.runTool(call(), Cancellations.NEVER, ChatSettings.EMPTY));
            assertEquals(1, calls.get());
        }

        @Test
        void explicitToolTurnsAreIndependentAndValidatedBeforeDispatch(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var active = new AtomicBoolean(true);
            final var pin = Selection.canonicalRequired(new Pinned("turns", true, active::get));
            final var remember = pin.turn("parent", "remember");
            final var ordinary = pin.turn("parent", "ordinary");
            final var seen = new CopyOnWriteArrayList<ToolContext>();
            final var tools = ToolRegistry.isolated(List.of(probe(context -> {
                seen.add(context);
                return ToolResult.ok(context.knowledgeSelection().access().write(false, "fact", root));
            })));
            final var execution = execution(configuration, mapper, tools, pin);
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var first = executor.submit(
                        () -> execution.runTool(call(), Cancellations.NEVER, ChatSettings.EMPTY, remember));
                final var second = executor.submit(
                        () -> execution.runTool(call(), Cancellations.NEVER, ChatSettings.EMPTY, ordinary));
                assertEquals("turns-written", first.get(10, TimeUnit.SECONDS).output());
                assertEquals("denied", second.get(10, TimeUnit.SECONDS).output());
            }
            assertEquals(2, seen.size());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> execution.runTool(
                            call(), Cancellations.NEVER, ChatSettings.EMPTY, pin.turn("other", "remember")));
            final var otherRuntime = Selection.canonicalRequired(pin.access());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> execution.runTool(
                            call(), Cancellations.NEVER, ChatSettings.EMPTY, otherRuntime.turn("parent", "remember")));
            assertThrows(IllegalArgumentException.class, () -> pin.turn("parent", " "));
            active.set(false);
            assertThrows(
                    SecurityException.class,
                    () -> execution.runTool(call(), Cancellations.NEVER, ChatSettings.EMPTY, remember));
            assertEquals(2, seen.size());
        }

        @Test
        void missingAuthorityNeverFallsBack(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var store = new MemoryStore(configuration);
            final var file = MemoryStore.projectFile(root);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "- forbidden legacy memory\n");
            assertThrows(NullPointerException.class, () -> Selection.canonicalRequired(null));
            assertThrows(NullPointerException.class, () -> store.readProject(root, null));
            assertThrows(NullPointerException.class, () -> LOCATOR.skill(configuration, "legacy", root, null));
            try (final var registration = CanonicalKnowledgeAccess.install(configuration, () -> null)) {
                assertNotNull(registration);
                assertThrows(NullPointerException.class, () -> store.readProject(root));
                assertThrows(NullPointerException.class, () -> store.readProject(root, Selection.legacy()));
                assertThrows(NullPointerException.class, () -> LOCATOR.availableSkills(configuration, root));
                assertThrows(NullPointerException.class, () -> prompt(configuration, store, null));
            }

            final Access noChild = new Access() {
                @Override
                public String memory(final boolean global, final Path workdir) {
                    return "";
                }

                @Override
                public String write(final boolean global, final String fact, final Path workdir) {
                    return "denied";
                }
            };
            final var unsupported = Selection.canonicalRequired(noChild);
            assertTrue(LOCATOR.catalog(configuration, root, unsupported).isEmpty());
            assertTrue(LOCATOR.availableSkills(configuration, root, unsupported).isEmpty());
            assertTrue(LOCATOR.skillNames(configuration, root, unsupported).isEmpty());
            assertTrue(
                    LOCATOR.filesystemSkills(configuration, root, unsupported).isEmpty());
            assertNull(LOCATOR.skill(configuration, "legacy", root, unsupported));
            assertNull(LOCATOR.skillResource(configuration, "legacy", "example.md", root, unsupported));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> Selection.canonicalRequired(noChild).child("session", "turn", "policy"));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> Selection.canonicalRequired(noChild).turn("session", "turn"));
            final var registry = new SubagentRegistry(configuration, null);
            final var state = registry.start("parent", "denied child").orElseThrow();
            final var runner = new SubagentRunner(
                    LOCATOR,
                    new SubagentDeliveryBus(),
                    List.of(),
                    null,
                    null,
                    null,
                    configuration,
                    null,
                    null,
                    NOOP,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Clock.systemUTC(),
                    null,
                    registry,
                    null,
                    null,
                    null,
                    null);
            runner.runAsync(
                    state, null, null, null, context(Selection.canonicalRequired(noChild)), Cancellations.NEVER);
            state.awaitResult();
            assertFalse(state.result().success());
            assertTrue(state.result().error().contains("explicit qualified child execution"));
            assertEquals("- forbidden legacy memory\n", Files.readString(file));
        }

        @Test
        void revocationDuringToolExecutionStopsTheNextModelRound(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var active = new AtomicBoolean(true);
            final var requests = new AtomicInteger();
            final var toolsCalled = new AtomicInteger();
            final var selection = Selection.canonicalRequired(new Pinned("round-boundary", true, active::get));
            final var tools = ToolRegistry.isolated(List.of(probe(context -> {
                toolsCalled.incrementAndGet();
                active.set(false);
                return ToolResult.ok("Authority revoked during this operation");
            })));
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    assertEquals(1, requests.incrementAndGet(), "Revoked content must not reach another model round");
                    return new Message("assistant", null, null, List.of(call()), null, null);
                }
            };
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var factory = new SessionRuntimeFactory(
                        LOCATOR,
                        new SubagentDeliveryBus(),
                        client,
                        tools,
                        new ToolExecutionService(configuration, NOOP, List.of()),
                        configuration,
                        null,
                        new InMemorySessionStore(Clock.systemUTC()),
                        new MemoryStore(configuration),
                        new AgentProvider(configuration),
                        new ProviderManager(configuration, mapper),
                        new TodoPromptResolver(),
                        null,
                        null,
                        null,
                        mapper,
                        NOOP,
                        Clock.systemUTC(),
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        executor,
                        null,
                        null,
                        null,
                        null,
                        null);
                final var runtime = factory.create("revoked-round", "revoked-round", root, false, selection);
                try {
                    runtime.loop().run("inspect", null, "revoked-round", List.of(), Cancellations.NEVER);
                    assertEquals(1, requests.get());
                    assertEquals(1, toolsCalled.get());
                    assertFalse(active.get());
                } finally {
                    runtime.close();
                }
            }
        }

        @Test
        void queuedRuntimeTurnKeepsPinThroughParallelToolSubmission(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var pin = Selection.canonicalRequired(new Pinned("parallel-runtime", true));
            final var barrier = new CyclicBarrier(2);
            final var contexts = new CopyOnWriteArrayList<ToolContext>();
            final var tools = ToolRegistry.isolated(List.of(probe(context -> {
                contexts.add(context);
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                } catch (final Exception e) {
                    throw new IllegalStateException(e);
                }
                return ToolResult.ok(context.knowledgeSelection().access().memory(false, root));
            })));
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    assertTrue(
                            request.messages().getFirst().content().toString().contains("parallel-runtime-memory"));
                    return request.messages().stream().anyMatch(m -> "tool".equals(m.role()))
                            ? new Message("assistant", "done", null, null, null, null)
                            : new Message(
                                    "assistant",
                                    null,
                                    null,
                                    List.of(
                                            call(),
                                            new ToolCall(
                                                    "second-call",
                                                    "function",
                                                    new ToolCall.FunctionCall("probe", "{}"),
                                                    1)),
                                    null,
                                    null);
                }
            };
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                    final var registration = CanonicalKnowledgeAccess.install(configuration, () -> {
                        throw new IllegalStateException("worker must use the explicit runtime pin");
                    })) {
                assertNotNull(registration);
                final var graph = new StructuralCodeGraph() {
                    @Override
                    public void ensureReadyAsync(final Path workdir) {}
                };
                final var factory = new SessionRuntimeFactory(
                        LOCATOR,
                        new SubagentDeliveryBus(),
                        client,
                        tools,
                        new ToolExecutionService(configuration, NOOP, List.of()),
                        configuration,
                        null,
                        new InMemorySessionStore(Clock.systemUTC()),
                        new MemoryStore(configuration),
                        new AgentProvider(configuration),
                        new ProviderManager(configuration, mapper),
                        new TodoPromptResolver(),
                        null,
                        graph,
                        null,
                        mapper,
                        NOOP,
                        Clock.systemUTC(),
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        executor,
                        null,
                        null,
                        null,
                        null,
                        null);
                assertThrows(
                        IllegalStateException.class,
                        () -> factory.create("unbound", "unbound", root, false, Selection.legacy()));
                final var runtime = factory.create("parallel", "parallel", root, false, pin);
                try {
                    final var result = executor.submit(
                            () -> runtime.loop().run("inspect", null, "parallel", List.of(), Cancellations.NEVER));
                    assertEquals("done", result.get(10, TimeUnit.SECONDS));
                    assertEquals(2, contexts.size());
                    contexts.forEach(context -> assertSame(pin, context.knowledgeSelection()));
                    final var cached = runtime.systemPromptBuilder().build("cached");
                    for (final var id : List.of("remember", "ordinary")) {
                        contexts.clear();
                        final var turn = runtime.knowledgeTurn("parallel", id);
                        final var explicit = executor.submit(() -> runtime.loop()
                                .run("inspect", null, "parallel", List.of(), Cancellations.NEVER, null, null, turn));
                        assertEquals("done", explicit.get(10, TimeUnit.SECONDS));
                        assertEquals(2, contexts.size());
                        for (final var context : contexts) {
                            assertSame(turn, context.knowledgeTurn());
                            assertSame(turn.selection(), context.knowledgeSelection());
                            assertEquals(
                                    "remember".equals(id),
                                    ((Pinned) context.knowledgeSelection().access()).humanWrite());
                            assertEquals(
                                    "remember".equals(id) ? "parallel-runtime-written" : "denied",
                                    new MemoryWriteTool(new MemoryStore(configuration), null)
                                            .execute(Map.of("fact", "protected"), context)
                                            .output());
                        }
                        assertSame(pin, runtime.knowledgeSelection());
                        assertEquals(cached, runtime.systemPromptBuilder().build("unchanged"));
                    }
                    final var resume = runtime.knowledgeTurn("parallel", "resume");
                    contexts.clear();
                    assertEquals(
                            "done",
                            executor.submit(() -> runtime.loop()
                                            .resume(
                                                    null,
                                                    "parallel",
                                                    List.of(Message.user("inspect")),
                                                    Cancellations.NEVER,
                                                    null,
                                                    null,
                                                    resume))
                                    .get(10, TimeUnit.SECONDS));
                    assertEquals(2, contexts.size());
                    contexts.forEach(context -> assertSame(resume, context.knowledgeTurn()));
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> runtime.loop()
                                    .run(
                                            "inspect",
                                            null,
                                            "other-session",
                                            List.of(),
                                            Cancellations.NEVER,
                                            null,
                                            null,
                                            resume));
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> runtime.loop()
                                    .run(
                                            "inspect",
                                            null,
                                            "parallel",
                                            List.of(),
                                            Cancellations.NEVER,
                                            () -> "unrelated",
                                            null,
                                            resume));
                } finally {
                    runtime.close();
                }
            }
        }

        @Test
        void childAndNestedChildHaveDerivedPins(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var providers = new ProviderManager(configuration, mapper);
            final var registry = new SubagentRegistry(configuration, providers);
            final var runnerRef = new AtomicReference<SubagentRunner>();
            final var seen = new CopyOnWriteArrayList<ToolContext>();
            final var store = new MemoryStore(configuration);
            final var pin = Selection.canonicalRequired(new Pinned("root", true));
            final var client = new ChatClient() {
                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    final var system = request.messages().getFirst().content().toString();
                    assertTrue(system.contains("root/child") && system.contains("-memory"), system);
                    return request.messages().stream().anyMatch(m -> "tool".equals(m.role()))
                            ? new Message("assistant", "done", null, null, null, null)
                            : new Message("assistant", null, null, List.of(call()), null, null);
                }
            };
            final var tools = ToolRegistry.isolated(List.of(probe(context -> {
                seen.add(context);
                final var access = (Pinned) context.knowledgeSelection().access();
                assertFalse(access.humanWrite());
                assertEquals(
                        "denied",
                        new MemoryWriteTool(store, null)
                                .execute(Map.of("fact", "protected"), context)
                                .output());
                if (access.id().equals("root/child")) {
                    final var nested =
                            registry.start(context.sessionId(), "nested").orElseThrow();
                    runnerRef.get().runAsync(nested, null, null, null, context, Cancellations.NEVER);
                    try {
                        nested.awaitResult();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    assertTrue(nested.result().success(), nested.result().error());
                }
                return ToolResult.ok(access.id());
            })));
            final var executions = new ToolExecutionService(configuration, NOOP, List.of());
            final var usage = new UsageTracker(providers, client, null, Clock.systemUTC());
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                    final var registration = CanonicalKnowledgeAccess.install(configuration, () -> {
                        throw new IllegalStateException("must not resolve on worker");
                    })) {
                assertNotNull(registration);
                final var runner = new SubagentRunner(
                        LOCATOR,
                        new SubagentDeliveryBus(),
                        List.of(),
                        client,
                        tools,
                        executions,
                        configuration,
                        null,
                        store,
                        NOOP,
                        mapper,
                        new StructuralCodeGraph() {
                            @Override
                            public void ensureReadyAsync(final Path workdir) {}
                        },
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
                        null);
                runnerRef.set(runner);
                final var state = registry.start("parent", "child").orElseThrow();
                final var turn = pin.turn("parent", "remember");
                final var childParentContext = context(turn.selection(), turn, usage);
                runner.runAsync(
                        state,
                        new InMemorySessionStore(Clock.systemUTC()),
                        null,
                        null,
                        childParentContext.withSubagentExecution(new SubagentExecution(
                                client, executions, usage, turn.selection(), childParentContext.sandbox())),
                        Cancellations.NEVER);
                state.awaitResult();
                assertTrue(state.result().success(), state.result().error());
                assertEquals(
                        Set.of("root/child", "root/child/child"),
                        seen.stream()
                                .map(c -> ((Pinned) c.knowledgeSelection().access()).id())
                                .collect(Collectors.toSet()));
                assertEquals(2, seen.size());
                assertTrue(((Pinned) pin.access()).humanWrite());
            }
        }

        private SystemPromptBuilder prompt(
                final CodingAgentConfiguration configuration, final MemoryStore store, final Selection selection) {
            return new SystemPromptBuilder(
                    LOCATOR,
                    configuration,
                    store,
                    null,
                    null,
                    new AgentProvider(configuration),
                    null,
                    null,
                    null,
                    null,
                    root,
                    selection);
        }

        private ToolContext context(final Selection selection) {
            return context(selection, null);
        }

        private ToolContext context(final Selection selection, final CanonicalKnowledgeAccess.Turn turn) {
            return context(selection, turn, null);
        }

        private ToolContext context(
                final Selection selection, final CanonicalKnowledgeAccess.Turn turn, final UsageTracker usage) {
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
                    Cancellations.NEVER,
                    ChatSettings.EMPTY,
                    Cancellations.NEVER,
                    root,
                    new DisabledSandbox(root),
                    -1,
                    null,
                    null,
                    null,
                    null,
                    selection,
                    turn);
        }

        private ToolCallExecution execution(
                final CodingAgentConfiguration configuration,
                final JsonMapper mapper,
                final ToolRegistry tools,
                final Selection selection) {
            return new ToolCallExecution(
                    tools,
                    new ToolExecutionService(configuration, NOOP, List.of()),
                    null,
                    mapper,
                    NOOP,
                    new PrecisionDurationMarkerProvider(),
                    configuration,
                    null,
                    null,
                    null,
                    null,
                    null,
                    () -> "parent",
                    () -> null,
                    () -> null,
                    () -> root,
                    () -> null,
                    () -> null,
                    () -> Set.of("probe"),
                    () -> ChatSettings.EMPTY,
                    Cancellations.NEVER,
                    new DisabledSandbox(root),
                    selection);
        }
    }

    private static ToolCall call() {
        return new ToolCall("probe-call", "function", new ToolCall.FunctionCall("probe", "{}"), 0);
    }

    private static EmbeddedTool probe(final Function<ToolContext, ToolResult> action) {
        return new EmbeddedTool() {
            @Override
            public String name() {
                return "probe";
            }

            @Override
            public String description(final Path workdir) {
                return "Read pinned knowledge";
            }

            @Override
            public ToolCategory category() {
                return ToolCategory.READ;
            }

            @Override
            public Map<String, Object> schema() {
                return Map.of("type", "object");
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                return action.apply(context);
            }
        };
    }

    private record Pinned(String id, boolean humanWrite, BooleanSupplier active) implements Access {
        private Pinned(final String id, final boolean humanWrite) {
            this(id, humanWrite, () -> true);
        }

        @Override
        public void checkActive() {
            if (!active.getAsBoolean()) {
                throw new SecurityException("Canonical snapshot revoked");
            }
        }

        @Override
        public Access child(final String session, final String turn, final String policy) {
            return new Pinned(id + "/child", false, active);
        }

        @Override
        public Access turn(final String session, final String turn) {
            return new Pinned(id, humanWrite && "remember".equals(turn), active);
        }

        @Override
        public String memory(final boolean global, final Path workdir) {
            return "- " + id + "-memory";
        }

        @Override
        public String write(final boolean global, final String fact, final Path workdir) {
            return humanWrite ? id + "-written" : "denied";
        }
    }
}
