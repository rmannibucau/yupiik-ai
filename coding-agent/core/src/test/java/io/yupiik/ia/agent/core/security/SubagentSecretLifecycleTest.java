/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.SubagentRunner;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SecretRedactionMode;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SubagentSecretLifecycleTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @CsvSource({
        "false,false,false",
        "false,true,false",
        "true,false,false",
        "true,true,false",
        "false,false,true",
        "false,true,true",
        "true,false,true",
        "true,true,true"
    })
    void childOwnsAndAlwaysClearsItsProvenance(
            final boolean fail, final boolean closeRegistry, final boolean exhaust, final JsonMapper mapper)
            throws Exception {
        checkChildProvenance(fail, closeRegistry, exhaust, false, mapper);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void terminalVisibilityWaitsForSecretCleanup(final boolean fail, final JsonMapper mapper) throws Exception {
        checkChildProvenance(fail, false, false, true, mapper);
    }

    private void checkChildProvenance(
            final boolean fail,
            final boolean closeRegistry,
            final boolean exhaust,
            final boolean blockCleanup,
            final JsonMapper mapper)
            throws Exception {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                 "llm":{"maxIterations":2},"compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "pruning":{},"compression":{},"optimize":{},"todos":{},"tools":{},
                 "subagents":{"enabled":true,"maxConcurrent":4,"maxIterations":2,"maxContinues":2},"memory":{"mode":"AUTO"},"skills":{"enabled":false},"httpClient":{},
                 "provider":{"providers":[{"id":"p","model":"m","maxConcurrent":4,"contextWindow":32000,"outputTokens":1024}]}}
                """.formatted(root, root));
        final var vault = new SecretVault();
        final var modes = new SecretSessionModes();
        final var cleanupEntered = new CountDownLatch(1);
        final var allowCleanup = new CountDownLatch(1);
        final var redactor = new SecretRedactor(new SecretRegistry(configuration, List.of(), vault, List.of()), modes) {
            @Override
            public void closeSession(final String sessionId) {
                if (blockCleanup) {
                    cleanupEntered.countDown();
                    try {
                        assertTrue(allowCleanup.await(5, TimeUnit.SECONDS), "Secret cleanup was not released");
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
                super.closeSession(sessionId);
            }
        };
        vault.record("parent", "parent-fake", "parent-real");
        final SubagentSessionHook hook = origin -> {
            assertEquals(0, vault.count(origin.session()));
            assertEquals("parent-fake", redactor.restore("parent-fake", origin.session()));
            vault.record(origin.session(), "child-fake", "child-real");
            modes.set(origin.session(), SecretRedactionMode.REDACT);
            return new SubagentSessionHook.History() {
                @Override
                public void append(final SessionEntry entry) {
                    if (fail) {
                        throw new IllegalStateException("history failed");
                    }
                }

                @Override
                public void close() {}
            };
        };
        final var client = new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                return exhaust
                        ? Message.assistant(
                                "Continuing",
                                List.of(new ToolCall(
                                        "progress-" + request.messages().size(),
                                        "function",
                                        new ToolCall.FunctionCall("progress", "{}"),
                                        0)))
                        : Message.assistant("done", null);
            }
        };
        final var providers = new ProviderManager(configuration, mapper);
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        });
        final var registry = new SubagentRegistry(configuration, providers);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var runner = new SubagentRunner(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    new SubagentDeliveryBus(),
                    List.of(hook),
                    client,
                    ToolRegistry.isolated(List.of(progressTool())),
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
                    redactor,
                    null);
            final var state = registry.start("parent", "task").orElseThrow();
            runner.runAsync(state, null, null, null, ToolContext.empty(root, new DisabledSandbox(root)), () -> false);
            if (blockCleanup) {
                try {
                    assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS), "Terminal cleanup did not start");
                    assertEquals(1, vault.count(state.childSessionId()));
                    assertEquals(SecretRedactionMode.REDACT, modes.of(state.childSessionId()));
                    assertFalse(state.isDone(), "Terminal state must not precede secret cleanup");
                    assertNull(state.result(), "Terminal result must not precede secret cleanup");
                    assertTrue(registry.collect("parent", state.id()).isEmpty());
                    final var waiterEntered = new CountDownLatch(1);
                    final var awaited = executor.submit(() -> {
                        waiterEntered.countDown();
                        final var outcome = state.awaitResult();
                        assertEquals(0, vault.count(state.childSessionId()));
                        assertNull(modes.of(state.childSessionId()));
                        return outcome;
                    });
                    assertTrue(waiterEntered.await(5, TimeUnit.SECONDS));
                    assertFalse(awaited.isDone());
                    allowCleanup.countDown();
                    assertEquals(!fail, awaited.get(5, TimeUnit.SECONDS).success());
                } finally {
                    allowCleanup.countDown();
                }
            }
            state.awaitResult();
            // Collection synchronizes with registry completion, including terminal resource cleanup.
            final var result = registry.collect("parent", state.id()).orElseThrow();
            assertEquals(!fail && !exhaust, result.success());
            if (!fail && exhaust) {
                assertTrue(result.budgetExhausted(), "Expected partial budget outcome: " + result.error());
                assertTrue(result.resumable(), "Expected retained child continuation");
                assertEquals(1, vault.count(state.childSessionId()));
                assertEquals(SecretRedactionMode.REDACT, modes.of(state.childSessionId()));
                assertEquals("child-real", redactor.restore("child-fake", state.childSessionId()));
                assertEquals("parent-fake", redactor.restore("parent-fake", state.childSessionId()));
                if (closeRegistry) {
                    registry.close();
                } else {
                    registry.cancel("parent", state.id());
                }
                assertTrue(state.isCancelled());
                // The partial result is published before the worker exits. Cancellation may defer
                // retained-session cleanup to that worker, so wait for it before checking the vault.
                executor.shutdown();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Cancelled child worker did not exit");
            }
            assertEquals(0, vault.count(state.childSessionId()));
            assertNull(modes.of(state.childSessionId()));
            assertEquals("parent-real", redactor.restore("parent-fake", "parent"));
            assertEquals("child-fake", redactor.restore("child-fake", "parent"));
            assertFalse(state.childSessionId().equals("parent"));
        } finally {
            registry.close();
        }
    }

    private EmbeddedTool progressTool() {
        return new EmbeddedTool() {
            @Override
            public String name() {
                return "progress";
            }

            @Override
            public String description(final Path workdir) {
                return "Record bounded child progress";
            }

            @Override
            public ToolCategory category() {
                return ToolCategory.READ;
            }

            @Override
            public boolean readonly() {
                return true;
            }

            @Override
            public Map<String, Object> schema() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                return ToolResult.ok("Progress retained");
            }
        };
    }
}
