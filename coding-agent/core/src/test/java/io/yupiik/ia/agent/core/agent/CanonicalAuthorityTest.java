/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.codegraph.StructuralCodeGraph;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.MemoryReadEvent;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.runtime.Cancellations;
import io.yupiik.ia.agent.core.session.BeforeTurnEvent;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.ProviderRouteEvent;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.TurnEvidenceEvent;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
@Timeout(30)
class CanonicalAuthorityTest {
    private static SkillLocator locator(final EventSender events) {
        return new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser())), events);
    }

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
        void revocationDuringToolExecutionStopsTheNextModelRound(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var active = new AtomicBoolean(true);
            final var requests = new AtomicInteger();
            final var toolsCalled = new AtomicInteger();
            final var before = new AtomicInteger();
            final var events = AgentEventTestSupport.forwardTo(event -> {
                if (event instanceof BeforeTurnEvent admission) {
                    assertEquals("revoked-round", admission.sessionId());
                    if (!"accepted".equals(admission.turnId())) {
                        throw new SecurityException("Unknown turn");
                    }
                    before.incrementAndGet();
                } else if (event instanceof ProviderRouteEvent route && route.turnId() != null && !active.get()) {
                    throw new SecurityException("Session revoked");
                }
            });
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
                        locator(events),
                        new SubagentDeliveryBus(),
                        client,
                        tools,
                        new ToolExecutionService(configuration, events, List.of()),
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
                        events,
                        Clock.systemUTC(),
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        executor,
                        null,
                        null,
                        null,
                        null,
                        null);
                final var runtime = factory.create("revoked-round", "revoked-round", root, false);
                try {
                    assertThrows(
                            SecurityException.class,
                            () -> runtime.loop().run("inspect", null, "revoked-round", List.of(), Cancellations.NEVER));
                    assertEquals(0, requests.get());
                    runtime.loop()
                            .run(
                                    "inspect",
                                    null,
                                    "revoked-round",
                                    List.of(),
                                    Cancellations.NEVER,
                                    null,
                                    null,
                                    "accepted");
                    assertEquals(1, before.get());
                    assertEquals(1, requests.get());
                    assertEquals(1, toolsCalled.get());
                    assertFalse(active.get());
                } finally {
                    runtime.close();
                }
            }
        }

        @Test
        void evidenceIsBoundOnceAndCarriedThroughParallelToolSubmission(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var evidenceById = new ConcurrentHashMap<String, Evidence>();
            final var events = AgentEventTestSupport.forwardTo(event -> {
                if (event instanceof TurnEvidenceEvent request && request.turnId() != null) {
                    if (!"parallel".equals(request.sessionId())) {
                        throw new IllegalArgumentException("Turn is not bound to this session");
                    }
                    final var evidence = new Evidence(new TurnToolResources(), new CopyOnWriteArrayList<>());
                    assertNull(
                            evidenceById.putIfAbsent(request.turnId(), evidence), "Evidence looked up more than once");
                    request.respond(evidence);
                } else if (event instanceof MemoryReadEvent read && "parallel".equals(read.sessionId())) {
                    read.respond("- parallel-runtime-memory");
                }
            });
            final var store = new MemoryStore(configuration, events);
            final var ambient = new InMemorySessionStore(Clock.systemUTC());
            final var barrier = new CyclicBarrier(2);
            final var contexts = new CopyOnWriteArrayList<ToolContext>();
            final var tools = ToolRegistry.isolated(List.of(probe(context -> {
                contexts.add(context);
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                } catch (final Exception e) {
                    throw new IllegalStateException(e);
                }
                return ToolResult.ok(store.readProject(root, context.sessionId()));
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
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var graph = new StructuralCodeGraph() {
                    @Override
                    public void ensureReadyAsync(final Path workdir) {}
                };
                final var factory = new SessionRuntimeFactory(
                        locator(events),
                        new SubagentDeliveryBus(),
                        client,
                        tools,
                        new ToolExecutionService(configuration, events, List.of()),
                        configuration,
                        null,
                        ambient,
                        store,
                        new AgentProvider(configuration),
                        new ProviderManager(configuration, mapper),
                        new TodoPromptResolver(),
                        null,
                        graph,
                        null,
                        mapper,
                        events,
                        Clock.systemUTC(),
                        new PrecisionDurationMarkerProvider(),
                        new BackoffSleeper(),
                        executor,
                        null,
                        null,
                        null,
                        null,
                        null);
                final var runtime = factory.create("parallel", "parallel", root, false);
                try {
                    final var result = executor.submit(
                            () -> runtime.loop().run("inspect", null, "parallel", List.of(), Cancellations.NEVER));
                    assertEquals("done", result.get(10, TimeUnit.SECONDS));
                    assertEquals(2, contexts.size());
                    contexts.forEach(context -> {
                        assertNull(context.turnId());
                        assertNull(context.sessionEvidence());
                    });
                    final var ambientBefore = ambient.load("parallel");
                    final var cached = runtime.systemPromptBuilder().build("cached");
                    for (final var id : List.of("remember", "ordinary")) {
                        contexts.clear();
                        final var turn = id;
                        final var explicit = executor.submit(() -> runtime.loop()
                                .run("inspect", null, "parallel", List.of(), Cancellations.NEVER, null, null, turn));
                        assertEquals("done", explicit.get(10, TimeUnit.SECONDS));
                        assertEquals(2, contexts.size());
                        final var evidence = evidenceById.get(id);
                        for (final var context : contexts) {
                            assertEquals(id, context.turnId());
                            assertSame(evidence, context.sessionEvidence());
                        }
                        assertEquals(
                                List.of("user", "assistant", "tool", "tool", "assistant"),
                                evidence.entries().stream()
                                        .map(SessionEntry::role)
                                        .toList());
                        assertEquals("parallel", runtime.systemPromptBuilder().sessionId());
                        assertEquals(cached, runtime.systemPromptBuilder().build("unchanged"));
                    }
                    final var resume = "resume";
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
                    contexts.forEach(context -> assertEquals(resume, context.turnId()));
                    assertEquals(ambientBefore, ambient.load("parallel"), "Evidence must not reach the ambient store");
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
                                            "queue"));
                } finally {
                    runtime.close();
                }
            }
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

    private record Evidence(TurnToolResources toolResources, List<SessionEntry> entries) implements SessionEvidence {
        @Override
        public Consumer<SessionEntry> evidenceAppender(final String session) {
            assertEquals("parallel", session);
            return entries::add;
        }
    }
}
