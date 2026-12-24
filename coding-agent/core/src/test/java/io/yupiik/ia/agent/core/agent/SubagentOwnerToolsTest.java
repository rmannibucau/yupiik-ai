/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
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
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
@Timeout(20)
class SubagentOwnerToolsTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(strings = {"owner-only", "ordinary", "legacy"})
    void childAndGrandchildUseTheSameDiscoveryAndDispatchExclusion(final String mode, final JsonMapper mapper)
            throws Exception {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
            {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
             "llm":{"maxIterations":4},"compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
             "pruning":{},"compression":{},"optimize":{},"todos":{},"tools":{},
             "subagents":{"enabled":true,"maxConcurrent":4},"memory":{"mode":"AUTO"},
             "skills":{"enabled":false},"httpClient":{},
             "provider":{"providers":[{"id":"p","model":"m","contextWindow":32000,"outputTokens":1024}]}}
            """.formatted(root, root));
        final var ownerOnly = "owner-only".equals(mode);
        final var providers = new ProviderManager(configuration, mapper);
        final var children = new SubagentRegistry(configuration, providers);
        final var runner = new AtomicReference<SubagentRunner>();
        final var ownerCalls = new AtomicInteger();
        final var requests = new CopyOnWriteArrayList<ChatCompletionRequest>();
        final var contexts = new CopyOnWriteArrayList<ToolContext>();
        final var states = new CopyOnWriteArrayList<SubagentRegistry.SubagentState>();
        final var owner = new Probe("owner_console", (args, context) -> {
            ownerCalls.incrementAndGet();
            return ToolResult.ok("owner executed");
        });
        final var delegate = new Probe("probe", (args, context) -> {
            contexts.add(context);
            if (contexts.size() == 1) {
                // Explicitly request owner authority again from the already-filtered child registry.
                final var nested = children.start(new AgentRunSpec(
                                context.sessionId(),
                                "grandchild",
                                null,
                                null,
                                null,
                                4,
                                Set.of("owner_console", "probe"),
                                context.allowedTools()))
                        .orElseThrow();
                states.add(nested);
                runner.get().runAsync(nested, null, null, null, context, () -> false);
                try {
                    nested.awaitResult();
                } catch (final InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
            }
            return ToolResult.ok("probe executed");
        });
        final var tools = ToolRegistry.isolated(List.of(owner, delegate));
        final var emitter = new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        };
        final var executions = new ToolExecutionService(configuration, emitter, List.of());
        final var client = new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                requests.add(request);
                if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) {
                    return Message.assistant("done", List.of());
                }
                return Message.assistant(null, List.of(call("owner_console"), call("probe")));
            }
        };
        final var usage = new UsageTracker(providers, client, null, Clock.systemUTC());
        final var pin = CanonicalKnowledgeAccess.Selection.legacy();
        final var sandbox = new DisabledSandbox(root);
        final var controls = new ArrayList<EmbeddedTool>();
        if (ownerOnly) {
            controls.add(owner);
        }
        final var capability = ownerOnly
                ? new SubagentExecution(client, executions, usage, pin, sandbox, controls)
                : new SubagentExecution(client, executions, usage, pin, sandbox);
        controls.clear(); // caller mutation cannot remove the exclusion
        final var parent = new ToolContext(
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
                Set.of("owner_console", "probe"),
                null,
                tools,
                null,
                pin,
                null,
                null);
        final var context = "legacy".equals(mode) ? parent : parent.withSubagentExecution(capability);
        try (client;
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            runner.set(new SubagentRunner(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    new SubagentDeliveryBus(),
                    List.of(),
                    client,
                    tools,
                    executions,
                    configuration,
                    null,
                    null,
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
                    children,
                    new PrecisionDurationMarkerProvider(),
                    new BackoffSleeper(),
                    null,
                    null));
            assertSame(owner, tools.tool("owner_console"));
            assertTrue(tools.toWireTools(root).stream()
                    .anyMatch(tool -> "owner_console".equals(tool.function().name())));
            assertTrue(executions.execute(owner, Map.of(), parent).success());
            final var child = children.start(new AgentRunSpec(
                            "parent",
                            "child",
                            null,
                            null,
                            null,
                            4,
                            Set.of("owner_console", "probe"),
                            parent.allowedTools()))
                    .orElseThrow();
            states.add(child);
            runner.get().runAsync(child, null, null, null, context, () -> false);
            child.awaitResult();
            assertEquals(2, states.size(), "Both real descendants must run");
            states.forEach(
                    state -> assertTrue(state.result().success(), state.result().error()));
            assertEquals(2, contexts.size());
            assertEquals(ownerOnly ? 1 : 3, ownerCalls.get(), "Only explicit bindings deny descendant execution");
            for (final var observed : contexts) {
                assertEquals(!ownerOnly, observed.toolRegistry().tool("owner_console") != null);
                assertEquals(!ownerOnly, observed.toolRegistry().describe(root).contains("owner_console"));
                assertEquals(!ownerOnly, observed.allowedTools().contains("owner_console"));
            }
            assertEquals(
                    2,
                    requests.stream()
                            .filter(request -> request.messages().stream()
                                    .anyMatch(message -> "owner_console".equals(message.toolCallId())))
                            .map(ChatCompletionRequest::sessionId)
                            .distinct()
                            .count(),
                    "Each descendant must receive its owner-tool result");
            for (final var request : requests) {
                assertEquals(
                        !ownerOnly,
                        request.tools().stream()
                                .anyMatch(tool ->
                                        "owner_console".equals(tool.function().name())));
                request.messages().stream()
                        .filter(message -> "owner_console".equals(message.toolCallId()))
                        .forEach(message -> assertEquals(
                                ownerOnly,
                                message.others() != null
                                        && Boolean.TRUE.equals(message.others().get("is_error"))));
            }
            // Descendant exclusion must not mutate the root registry or its dispatch.
            assertSame(owner, tools.tool("owner_console"));
            assertTrue(executions.execute(owner, Map.of(), parent).success());
            capability.closeChildren();
        }
    }

    private static ToolCall call(final String name) {
        return new ToolCall(name, "function", new ToolCall.FunctionCall(name, "{}"), 0);
    }

    private record Probe(String name, BiFunction<Map<String, Object>, ToolContext, ToolResult> action)
            implements EmbeddedTool {
        @Override
        public String description(final Path workdir) {
            return name;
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
            return action.apply(args, context);
        }
    }
}
