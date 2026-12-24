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
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.PermissionMode;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.todo.TodoItem;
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
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class SubagentRunnerRetentionTest {
    @TempDir
    Path root;

    @Test
    void lifecycleUsesEmissionClockAndResolvedChildIdentity(final JsonMapper mapper) {
        final var now = new AtomicLong(100);
        final var clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                if (!getZone().equals(zone)) {
                    throw new IllegalArgumentException("Only UTC is supported");
                }
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(now.get());
            }
        };
        final var events = new ArrayList<AgentEvent>();
        try (final var fixture = fixture(
                mapper,
                client(request -> {
                    now.set(500);
                    return Message.assistant("done", null);
                }),
                List.of(),
                clock,
                events)) {
            final var state = fixture.registry
                    .start(new AgentRunSpec("parent", "task", "Worker", null, null, 1, null, null))
                    .orElseThrow();
            fixture.start(state, () -> false);
            final var started = events.stream()
                    .filter(AgentEvent.SubagentInvocationChanged.class::isInstance)
                    .map(AgentEvent.SubagentInvocationChanged.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(100L, started.occurredAt());
            assertNull(started.identity(), "routing has not resolved yet");
            now.set(300);
            fixture.executor.runNext();
            final var resolved = fixture.registry.identityOf(state.id()).orElseThrow();
            final var identity = new Message.Identity(resolved.provider(), resolved.model(), null);
            final var completed = events.stream()
                    .filter(AgentEvent.SubagentCompleted.class::isInstance)
                    .map(AgentEvent.SubagentCompleted.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(500L, completed.occurredAt());
            assertEquals(identity, completed.identity());
            final var terminal = events.stream()
                    .filter(AgentEvent.SubagentInvocationChanged.class::isInstance)
                    .map(AgentEvent.SubagentInvocationChanged.class::cast)
                    .toList()
                    .getLast();
            assertEquals(500L, terminal.occurredAt());
            assertEquals(identity, terminal.identity());
            assertEquals(identity, fixture.bus.drain("parent").getFirst().identity());
            // The registry-only completion-before-push path carries the same child identity.
            try (final var recoveredBus = new SubagentDeliveryBus(fixture.registry)) {
                assertEquals(identity, recoveredBus.drain("parent").getFirst().identity());
            }
        }
    }

    @Test
    void resumesSameChildHistoryTodosAndCeilingsWithRestoredHardCap(final JsonMapper mapper) {
        final var requests = new ArrayList<ChatCompletionRequest>();
        final var contexts = new ArrayList<ToolContext>();
        final var tools = new ArrayList<EmbeddedTool>();
        tools.add(tool("write_file", contexts, "wrote first artifact"));
        final var rounds = new AtomicInteger();
        final var client = client(request -> {
            requests.add(request);
            final var round = rounds.incrementAndGet();
            return round < 4 ? call("write_file", "call-" + round) : Message.assistant("finished", null);
        });
        try (final var fixture = fixture(mapper, client, tools)) {
            final var state = fixture.registry
                    .start(new AgentRunSpec("parent", "finish the task", "child", null, null, 1, null, null))
                    .orElseThrow();
            fixture.start(state, () -> false);
            fixture.executor.runNext();
            final var partial = state.result();
            assertTrue(partial.budgetExhausted(), partial.error());
            assertTrue(partial.resumable());
            assertTrue(partial.summary().contains("wrote first artifact"), partial.summary());
            assertFalse(partial.fullConversation().contains("[no result]"));
            assertEquals(List.of("out.txt"), partial.artifacts());
            assertEquals(1, fixture.closedHistories.get());
            assertEquals(1, fixture.bus.drain("parent").size());

            // Availability can widen between invocations; the child's effective ceiling cannot.
            tools.add(tool("new_tool", new ArrayList<>(), "must not be offered"));
            assertTrue(fixture.registry.resume("parent", state.id(), 1).admitted());
            fixture.executor.runNext();
            assertTrue(state.result().success(), state.result().error());
            assertEquals(2, state.result().invocation());
            assertEquals(4, requests.size(), "continuation must restore the configured cap of three");
            assertEquals(2, fixture.closedHistories.get());
            assertEquals(List.of("out.txt"), state.result().artifacts());
            assertTrue(requests.get(1).messages().stream()
                    .anyMatch(m -> "tool".equals(m.role()) && "wrote first artifact".equals(m.content())));
            assertTrue(requests.get(1).messages().stream()
                    .anyMatch(m -> "user".equals(m.role())
                            && m.content() instanceof String text
                            && text.contains("Do not repeat completed work")));
            assertTrue(requests.get(1).tools().stream()
                    .noneMatch(t -> "new_tool".equals(t.function().name())));
            assertEquals(contexts.getFirst().sessionId(), contexts.getLast().sessionId());
            assertEquals(state.childSessionId(), contexts.getLast().sessionId());
            assertSame(contexts.getFirst().todos(), contexts.getLast().todos());
            assertSame(contexts.getFirst().permissions(), contexts.getLast().permissions());
            assertEquals(
                    List.of(new TodoItem("finish", "in_progress")),
                    contexts.getLast().todos().all());
            assertEquals(1, fixture.bus.drain("parent").size());
        }
    }

    @Test
    void cancelledQueuedContinuationCannotPublishStaleSuccess(final JsonMapper mapper) {
        final var requests = new AtomicInteger();
        final var tools = new ArrayList<EmbeddedTool>();
        tools.add(tool("write_file", new ArrayList<>(), "saved work"));
        try (final var fixture = fixture(
                mapper,
                client(request -> {
                    requests.incrementAndGet();
                    return call("write_file", "first");
                }),
                tools)) {
            final var state = fixture.registry
                    .start(new AgentRunSpec("parent", "task", null, null, null, 1, null, null))
                    .orElseThrow();
            fixture.start(state, () -> false);
            fixture.executor.runNext();
            fixture.bus.drain("parent");
            assertTrue(fixture.registry.resume("parent", state.id(), 1).admitted());
            assertTrue(state.cancel());
            fixture.executor.runNext();
            assertEquals(1, requests.get(), "cancelled continuation must not call the provider");
            assertTrue(state.isCancelled());
            final var deliveries = fixture.bus.drain("parent");
            assertEquals(1, deliveries.size(), "cancellation is delivered once, never stale worker progress");
            assertTrue(deliveries.getFirst().result().cancelled());
            assertEquals(2, deliveries.getFirst().invocation());
            assertFalse(fixture.registry.resume("parent", state.id(), 2).admitted());
        }
    }

    @Test
    void resumedChildCannotInheritLaterParentConsentRelaxation(final JsonMapper mapper) {
        final var contexts = new ArrayList<ToolContext>();
        final var tools = new ArrayList<EmbeddedTool>();
        tools.add(tool("write_file", contexts, "saved work"));
        try (final var fixture =
                fixture(mapper, client(request -> call("write_file", "round-" + contexts.size())), tools)) {
            final var permission = new PermissionService(null, null, root);
            permission.setMode(AgentMode.BUILD);
            final var state = fixture.registry
                    .start(new AgentRunSpec("parent", "task", null, null, null, 1, null, null))
                    .orElseThrow();
            final var context = new ToolContext(
                    "parent",
                    null,
                    null,
                    permission,
                    null,
                    null,
                    null,
                    null,
                    null,
                    () -> false,
                    null,
                    () -> false,
                    root,
                    new DisabledSandbox(root),
                    null);
            fixture.runner.runAsync(state, null, null, null, context, () -> false);
            permission.setPermissionMode(PermissionMode.YOLO);
            fixture.executor.runNext();
            assertTrue(state.result().budgetExhausted());
            assertEquals(PermissionMode.ASK, contexts.getFirst().permissions().permissionMode());
            permission.setPermissionMode(PermissionMode.FULL_YOLO);
            assertTrue(fixture.registry.resume("parent", state.id(), 1).admitted());
            fixture.executor.runNext();
            assertEquals(PermissionMode.ASK, contexts.getLast().permissions().permissionMode());
        }
    }

    @Test
    void oversizedToolBlockIsDroppedAsAWholeBeforeReplay(final JsonMapper mapper) {
        final var requests = new ArrayList<ChatCompletionRequest>();
        final var tools = new ArrayList<EmbeddedTool>();
        tools.add(tool("write_file", new ArrayList<>(), "x".repeat(300_000)));
        try (final var fixture = fixture(
                mapper,
                client(request -> {
                    requests.add(request);
                    return requests.size() == 1 ? call("write_file", "huge") : Message.assistant("done", null);
                }),
                tools)) {
            final var state = fixture.registry
                    .start(new AgentRunSpec("parent", "task", null, null, null, 1, null, null))
                    .orElseThrow();
            fixture.start(state, () -> false);
            fixture.executor.runNext();
            assertTrue(state.result().budgetExhausted());
            assertTrue(state.result().summary().length() <= 16_384);
            fixture.bus.drain("parent");
            assertTrue(fixture.registry.resume("parent", state.id(), 1).admitted());
            fixture.executor.runNext();
            assertTrue(state.result().success(), state.result().error());
            assertTrue(requests.getLast().messages().stream()
                    .noneMatch(m -> "tool".equals(m.role())
                            || m.toolCalls() != null && !m.toolCalls().isEmpty()));
            assertEquals(List.of("out.txt"), state.result().artifacts(), "history trimming must not lose artifacts");
        }
    }

    private Fixture fixture(final JsonMapper mapper, final ChatClient client, final List<EmbeddedTool> tools) {
        return fixture(mapper, client, tools, Clock.systemUTC(), new ArrayList<>());
    }

    private Fixture fixture(
            final JsonMapper mapper,
            final ChatClient client,
            final List<EmbeddedTool> tools,
            final Clock clock,
            final List<AgentEvent> events) {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                 "llm":{"maxIterations":20},"compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                 "pruning":{},"compression":{},"optimize":{},"todos":{},"tools":{},
                 "subagents":{"enabled":true,"maxConcurrent":4,"maxIterations":3,"maxContinues":2},
                 "memory":{"mode":"AUTO"},"skills":{"enabled":false},"httpClient":{},
                 "provider":{"providers":[{"id":"p","model":"m","maxConcurrent":4,"contextWindow":1000000,"outputTokens":1024}]}}
                """.formatted(root, root));
        final var providers = new ProviderManager(configuration, mapper);
        final var registry = new SubagentRegistry(configuration, providers);
        final var bus = new SubagentDeliveryBus();
        final var executor = new QueuedExecutor();
        final var closedHistories = new AtomicInteger();
        final SubagentSessionHook hook = origin -> new SubagentSessionHook.History() {
            private boolean closed;

            @Override
            public void append(final SessionEntry entry) {
                assertFalse(closed, "closed invocation observer must not receive resumed entries");
            }

            @Override
            public void close() {
                assertFalse(closed);
                closed = true;
                closedHistories.incrementAndGet();
            }
        };
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                if (event instanceof AgentEvent agentEvent) {
                    events.add(agentEvent);
                }
            }
        });
        final var toolRegistry = new ToolRegistry(null) {
            @Override
            public List<EmbeddedTool> tools() {
                return List.copyOf(tools);
            }

            @Override
            public EmbeddedTool tool(final String name) {
                return tools.stream()
                        .filter(t -> t.name().equals(name))
                        .findFirst()
                        .orElse(null);
            }
        };
        final var executions = new ToolExecutionService(null, null, null, null, null, null) {
            @Override
            public ToolResult execute(
                    final EmbeddedTool tool, final Map<String, Object> args, final ToolContext context) {
                return tool.execute(args, context);
            }
        };
        final var runner = new SubagentRunner(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                bus,
                List.of(hook),
                client,
                toolRegistry,
                executions,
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
                clock,
                executor,
                registry,
                new PrecisionDurationMarkerProvider(),
                new BackoffSleeper(),
                null,
                null);
        return new Fixture(runner, registry, bus, executor, closedHistories);
    }

    private ChatClient client(final Function<ChatCompletionRequest, Message> response) {
        return new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                return response.apply(request);
            }
        };
    }

    private Message call(final String name, final String id) {
        return new Message(
                "assistant",
                "Making progress",
                null,
                List.of(new ToolCall(id, "function", new ToolCall.FunctionCall(name, "{\"path\":\"out.txt\"}"), 0)),
                null,
                null);
    }

    private EmbeddedTool tool(final String name, final List<ToolContext> contexts, final String output) {
        return new EmbeddedTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description(final Path workdir) {
                return "test tool";
            }

            @Override
            public ToolCategory category() {
                return ToolCategory.READ;
            }

            @Override
            public Map<String, Object> schema() {
                return Map.of();
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                contexts.add(context);
                context.todos().replace(List.of(new TodoItem("finish", "in_progress")));
                return ToolResult.ok(output);
            }
        };
    }

    private final class Fixture implements AutoCloseable {
        private final SubagentRunner runner;
        private final SubagentRegistry registry;
        private final SubagentDeliveryBus bus;
        private final QueuedExecutor executor;
        private final AtomicInteger closedHistories;

        private Fixture(
                final SubagentRunner runner,
                final SubagentRegistry registry,
                final SubagentDeliveryBus bus,
                final QueuedExecutor executor,
                final AtomicInteger closedHistories) {
            this.runner = runner;
            this.registry = registry;
            this.bus = bus;
            this.executor = executor;
            this.closedHistories = closedHistories;
        }

        private void start(final SubagentRegistry.SubagentState state, final BooleanSupplier cancelled) {
            runner.runAsync(state, null, null, null, ToolContext.empty(root, new DisabledSandbox(root)), cancelled);
        }

        @Override
        public void close() {
            registry.close();
            bus.close();
            executor.close();
        }
    }

    private static final class QueuedExecutor extends AbstractExecutorService {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        private final AtomicBoolean closed = new AtomicBoolean();

        private void runNext() {
            tasks.removeFirst().run();
        }

        @Override
        public void execute(final Runnable command) {
            tasks.addLast(command);
        }

        @Override
        public void shutdown() {
            closed.set(true);
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            final var pending = List.copyOf(tasks);
            tasks.clear();
            return pending;
        }

        @Override
        public boolean isShutdown() {
            return closed.get();
        }

        @Override
        public boolean isTerminated() {
            return closed.get() && tasks.isEmpty();
        }

        @Override
        public boolean awaitTermination(final long timeout, final TimeUnit unit) {
            return isTerminated();
        }
    }
}
