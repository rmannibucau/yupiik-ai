/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SubagentSessionHookTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void observesRealAppendBoundariesOnParallelWorkersAndAlwaysCloses(
            final boolean appendFails, final JsonMapper mapper) throws Exception {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                 "llm":{"maxIterations":2},"compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "pruning":{},"compression":{},"optimize":{},"todos":{},"tools":{},
                 "subagents":{"enabled":true,"maxConcurrent":4},"memory":{"mode":"AUTO"},"skills":{"enabled":false},"httpClient":{},
                 "provider":{"providers":[{"id":"p","model":"m","maxConcurrent":4,"contextWindow":32000,"outputTokens":1024}]}}
                """.formatted(root, root));
        final var calls = new AtomicInteger();
        final var closed = new AtomicInteger();
        final var entries = new CopyOnWriteArrayList<SessionEntry>();
        final var origins = new CopyOnWriteArrayList<SubagentSessionHook.Origin>();
        final SubagentSessionHook hook = origin -> {
            origins.add(origin);
            assertEquals(root, origin.workdir());
            return new SubagentSessionHook.History() {
                @Override
                public void append(final SessionEntry entry) {
                    entries.add(entry);
                    if (appendFails && "assistant".equals(entry.role())) {
                        throw new IllegalStateException("Evidence append failed");
                    }
                }

                @Override
                public void close() {
                    closed.incrementAndGet();
                }
            };
        };
        final var client = new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                calls.incrementAndGet();
                return new Message("assistant", "actual child response", null, null, null, null);
            }
        };
        final var providers = new ProviderManager(configuration, mapper);
        final var registry = new SubagentRegistry(configuration, providers);
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        });
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var runner = new SubagentRunner(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    new SubagentDeliveryBus(),
                    List.of(hook),
                    client,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    configuration,
                    null,
                    new MemoryStore(configuration),
                    emitter,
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
                    null);
            final var first = registry.start("parent-a", "first real task").orElseThrow();
            final var second = registry.start("parent-b", "second real task").orElseThrow();
            final var context = ToolContext.empty(root, new DisabledSandbox(root));
            runner.runAsync(first, null, null, null, context, () -> false);
            runner.runAsync(second, null, null, null, context, () -> false);
            first.awaitResult();
            second.awaitResult();
            assertEquals(!appendFails, first.result().success(), first.result().error());
            assertEquals(
                    !appendFails, second.result().success(), second.result().error());
            final var cancelled =
                    registry.start("cancelled-parent", "must never start").orElseThrow();
            runner.runAsync(cancelled, null, null, null, context, () -> true);
            cancelled.awaitResult();
            assertTrue(cancelled.result().cancelled());
        }
        assertEquals(2, calls.get(), "No extractor or observer model calls");
        assertEquals(2, closed.get());
        assertEquals(2, origins.size());
        assertEquals(4, entries.size());
        assertEquals(
                2,
                entries.stream()
                        .filter(e -> "assistant".equals(e.role()) && "actual child response".equals(e.content()))
                        .count());
        assertTrue(entries.stream().noneMatch(e -> e.event() != null));
    }
}
