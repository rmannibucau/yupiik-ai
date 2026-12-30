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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.events.ToolUsePreEvent;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Tool;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class CallerToolProjectionTest {
    @TempDir
    Path root;

    @Test
    void noSpawnRetainsCustomRegistryBehavior() {
        final var tool = sessionTool();
        final var wire = Tool.function(tool.name(), "custom wire declaration", tool.schema());
        final var base = new ToolRegistry(null) {
            @Override
            public List<EmbeddedTool> tools() {
                return List.of(tool);
            }

            @Override
            public EmbeddedTool tool(final String name) {
                return "session_alias".equals(name) ? tool : super.tool(name);
            }

            @Override
            public List<Tool> toWireTools(final Path workdir) {
                return List.of(wire);
            }

            @Override
            public List<Tool> toWireTools(final Path workdir, final Predicate<EmbeddedTool> filter) {
                return filter.test(tool) ? List.of(wire) : List.of();
            }
        };
        final var projected = base.forCaller(null);
        assertSame(base, projected);
        assertSame(tool, projected.tool("session_alias"));
        assertEquals(List.of(wire), projected.toWireTools(root));
        assertEquals(List.of(wire), projected.toWireTools(root, candidate -> candidate == tool));
        assertTrue(projected.toWireTools(root, candidate -> false).isEmpty());
        final var empty = ToolRegistry.isolated(List.of());
        assertSame(empty, empty.forCaller(null));
    }

    @Nested
    @FusionSupport(modules = ProjectionModule.class)
    class Configured {
        @Test
        void sessionSwitchAndExplicitProfileSelectionDoNotPinSharedTools(
                @Fusion final CodingAgentConfiguration configuration, final JsonMapper mapper) {
            final var providers = new ProviderManager(configuration, mapper);
            final var spawn = new SpawnSubagentTool(null, null, null, null, configuration, providers);
            final var sessionTool = sessionTool();
            final var base = ToolRegistry.isolated(List.of(spawn)).withTools(List.of(sessionTool));
            final var dispatched = new AtomicReference<EmbeddedTool>();
            final var context = new AtomicReference<ToolContext>();
            final var emitter = noopEmitter();
            final var execution = new ToolExecutionService(configuration, emitter, List.of()) {
                @Override
                public ToolResult execute(
                        final EmbeddedTool tool, final Map<String, Object> args, final ToolContext ctx) {
                    dispatched.set(tool);
                    context.set(ctx);
                    return ToolResult.ok("captured");
                }
            };
            final var loop = loop(configuration, mapper, providers, base, execution, emitter);
            try {
                final var a = new ChatSettings("caller-a", "model-a", null, null);
                final var b = new ChatSettings("caller-b", "model-b", null, null);
                loop.updateChatSettings(a);
                final var first = loop.effectiveToolRegistry();
                assertEquals(11, maxTurns(first));
                assertEquals(11, wireMaxTurns(loop, first));
                assertSame(sessionTool, first.tool("session_tool"));
                assertEquals(
                        sessionTool.schema(),
                        loop.wireTools(first).stream()
                                .filter(tool ->
                                        "session_tool".equals(tool.function().name()))
                                .findFirst()
                                .orElseThrow()
                                .function()
                                .parameters());
                assertNotSame(first, loop.effectiveToolRegistry(), "each projection is a fresh snapshot");
                loop.updateChatSettings(b);
                final var second = loop.effectiveToolRegistry();
                assertEquals(23, maxTurns(second));
                assertEquals(23, wireMaxTurns(loop, second));
                assertSame(sessionTool, second.tool("session_tool"));
                assertEquals(11, maxTurns(first), "another session/provider must not mutate an old snapshot");
                assertSame(spawn, base.tool("spawn_subagent"));
                assertFalse(properties(spawn.schema()).containsKey("max_turns"));
                assertFalse(properties(loop.effectiveToolRegistry(ChatSettings.EMPTY)
                                .tool("spawn_subagent")
                                .schema())
                        .containsKey("max_turns"));

                // A profile can explicitly select A while the live session remains on B.
                // A requested child destination is not the caller that owns max_turns policy.
                final var profileTools = loop.effectiveToolRegistry(a);
                final var call = new ToolCall(
                        "spawn",
                        "function",
                        new ToolCall.FunctionCall(
                                "spawn_subagent", "{\"task\":\"work\",\"model\":\"$caller-b/model-b\"}"),
                        0);
                final var outcome = loop.toolExecution.runTool(call, () -> false, a, null, profileTools);
                assertTrue(outcome.success(), outcome.output());
                assertSame(profileTools.tool("spawn_subagent"), dispatched.get());
                assertSame(profileTools, context.get().toolRegistry());
                assertSame(a, context.get().settings());
                assertEquals(11, maxTurns(context.get().toolRegistry()));
                assertEquals(11, wireMaxTurns(loop, context.get().toolRegistry()));
                assertEquals(b, loop.chatSettings());

                // Legacy host dispatch also projects from its explicit call settings, not the live tab.
                assertTrue(loop.runTool(call, () -> false, a).success());
                assertEquals(11, maxTurns(context.get().toolRegistry()));
                assertSame(context.get().toolRegistry().tool("spawn_subagent"), dispatched.get());
            } finally {
                loop.close();
            }
        }

        @Test
        void profileChangesCannotLiftTheToolCeilingDuringATurnOrAnAdmittedChildRun(
                @Fusion final CodingAgentConfiguration configuration, final JsonMapper mapper) throws IOException {
            final var path =
                    Files.createDirectories(root.resolve(".yca/agents")).resolve("review.md");
            Files.writeString(path, "---\nname: review\ntools: []\n---\nInspect only");
            final var emitter = noopEmitter();
            final var loop = loop(
                    configuration,
                    mapper,
                    new ProviderManager(configuration, mapper),
                    ToolRegistry.isolated(List.of(sessionTool())),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    emitter);
            try {
                final var profile = loop.selectAgent("review");
                Files.writeString(path, "---\nname: review\n---\nReplacement");
                assertTrue(loop.availableToolNames().isEmpty());
                loop.selectAgent("review");
                assertTrue(loop.availableToolNames().contains("session_tool"));
                Files.delete(path);
                assertThrows(IllegalArgumentException.class, () -> loop.selectAgent("review"));

                loop.admittedProfile = profile;
                assertEquals("Inspect only", loop.agentProvider.resolvePrompt(loop.selectAgent("review")));
                assertTrue(loop.availableToolNames().isEmpty());
            } finally {
                loop.close();
            }
        }

        @Test
        void resumeStillPassesPreToolPermissionGate(
                @Fusion final CodingAgentConfiguration configuration, final JsonMapper mapper) {
            final var providers = new ProviderManager(configuration, mapper);
            final var resumes = new AtomicInteger();
            final var gates = new AtomicInteger();
            try (final var children = new SubagentRegistry(configuration, providers)) {
                final var child = children.start("parent", "unfinished").orElseThrow();
                children.retain(child.id(), 1, resumes::incrementAndGet, () -> {});
                children.complete(child.id(), 1, SubagentRegistry.SubagentResult.budgetExhausted(null, "cap"));
                final var base = ToolRegistry.isolated(List.of(new CheckSubagentsTool(children, mapper)));
                final var emitter = new EventSender(new Emitter() {
                    @Override
                    public <T> void emit(final T event) {
                        if (event instanceof final ToolUsePreEvent gate) {
                            gates.incrementAndGet();
                            gate.result().forbid("resume denied");
                        }
                    }
                });
                final var execution = new ToolExecutionService(configuration, emitter, List.of());
                final var loop = loop(configuration, mapper, providers, base, execution, emitter);
                try {
                    loop.currentSessionId = "parent";
                    final var call = new ToolCall(
                            "resume",
                            "function",
                            new ToolCall.FunctionCall(
                                    "check_subagents",
                                    "{\"action\":\"resume\",\"subagent_id\":\"" + child.id() + "\"}"),
                            0);
                    final var outcome = loop.runTool(call, () -> false, ChatSettings.EMPTY);
                    assertFalse(outcome.success());
                    assertTrue(outcome.output().contains("resume denied"), outcome.output());
                    assertEquals(1, gates.get());
                    assertEquals(0, resumes.get());
                    assertEquals(1, child.invocation());
                    assertTrue(child.result().resumable());
                } finally {
                    loop.close();
                }
            }
        }
    }

    private AgentLoop loop(
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ProviderManager providers,
            final ToolRegistry registry,
            final ToolExecutionService execution,
            final EventSender emitter) {
        return new AgentLoop(
                new SubagentDeliveryBus(),
                null,
                registry,
                execution,
                configuration,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                emitter,
                mapper,
                null,
                providers,
                new AgentProvider(configuration, new FrontmatterParser(), registry, mapper),
                Clock.systemUTC(),
                null,
                null,
                null,
                null,
                root,
                new DisabledSandbox(root));
    }

    private static EventSender noopEmitter() {
        return new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        });
    }

    private static EmbeddedTool sessionTool() {
        return new EmbeddedTool() {
            @Override
            public String name() {
                return "session_tool";
            }

            @Override
            public String description(final Path workdir) {
                return "Session overlay tool";
            }

            @Override
            public ToolCategory category() {
                return ToolCategory.READ;
            }

            @Override
            public Map<String, Object> schema() {
                return Map.of("type", "object", "title", "session overlay");
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                return ToolResult.ok("session");
            }
        };
    }

    private static Map<?, ?> properties(final Map<String, Object> schema) {
        return (Map<?, ?>) schema.get("properties");
    }

    private static Object maxTurns(final ToolRegistry registry) {
        return ((Map<?, ?>) properties(registry.tool("spawn_subagent").schema()).get("max_turns")).get("default");
    }

    private static Object wireMaxTurns(final AgentLoop loop, final ToolRegistry registry) {
        final var wire = loop.wireTools(registry).stream()
                .filter(tool -> "spawn_subagent".equals(tool.function().name()))
                .findFirst()
                .orElseThrow()
                .function();
        return ((Map<?, ?>) properties(wire.parameters()).get("max_turns")).get("default");
    }

    public static class ProjectionModule extends ConfigurationTestModule {
        public ProjectionModule() {
            super(values());
        }

        private static Map<String, String> values() {
            final var values = new HashMap<String, String>();
            values.put("yca.subagents.enabled", "true");
            values.put("yca.subagents.maxContinues", "2");
            values.put("yca.provider.providers.length", "3");
            for (int i = 0; i < 3; i++) {
                final var prefix = "yca.provider.providers." + i + ".";
                values.put(
                        prefix + "id",
                        List.of("default", "caller-a", "caller-b").get(i));
                values.put(prefix + "model", "model");
                values.put(prefix + "maxConcurrent", "4");
                values.put(
                        prefix + "subagents.maxTurns", List.of("-1", "11", "23").get(i));
            }
            return values;
        }
    }
}
