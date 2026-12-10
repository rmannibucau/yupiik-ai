/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SessionRuntimeFactoryForegroundControlTest {
    @TempDir
    private Path root;

    @TempDir
    private Path scratchRoot;

    private final ChatClient client = new ChatClient() {};
    private static final Emitter NOOP = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };

    @Test
    void existingEntryPointsRejectArbitraryControls(final JsonMapper mapper) throws Exception {
        withFactory(mapper, (factory, configuration) -> {
            final List<EmbeddedTool> tools = List.of(new Control("confirmed_task"));
            final var policy = policy(AgentMode.BUILD, Set.of("confirmed_task"), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> factory.createForegroundLocal(
                            "session", client, selection(), "", tools, policy, () -> {}, null));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> factory.createForegroundDelegating(
                            "session", client, selection(), "", tools, policy, () -> {}, null));
        });
    }

    @Test
    void rejectsPlanAndEmptyControls(final JsonMapper mapper) throws Exception {
        withFactory(mapper, (factory, configuration) -> {
            final List<EmbeddedTool> controls = List.of(new Control("confirmed_task"));
            final var plan = policy(AgentMode.PLAN, Set.of("confirmed_task"), List.of(), false);
            final var build = policy(AgentMode.BUILD, Set.of("confirmed_task"), List.of(), false);
            assertThrows(IllegalArgumentException.class, () -> managed(factory, controls, controls, plan, false));
            assertThrows(IllegalArgumentException.class, () -> managed(factory, controls, List.of(), build, false));
        });
    }

    @Test
    void requiresExactInstanceNotEqualSubstitute(final JsonMapper mapper) throws Exception {
        withFactory(mapper, (factory, configuration) -> {
            final var control = new Control("confirmed_task");
            final var substitute = new Control("confirmed_task");
            assertEquals(control, substitute, "Record equality must not confer controller authority");
            final var policy = policy(AgentMode.BUILD, Set.of("confirmed_task"), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class, () -> managed(factory, List.of(), List.of(control), policy, false));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(factory, List.of(substitute), List.of(control), policy, false));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(factory, List.of(control, substitute), List.of(control), policy, false));
        });
    }

    @Test
    void rejectsDuplicateBindingsAndPolicyMismatch(final JsonMapper mapper) throws Exception {
        withFactory(mapper, (factory, configuration) -> {
            final var control = new Control("confirmed_task");
            final var other = new Control("other_control");
            final var policy = policy(AgentMode.BUILD, Set.of("confirmed_task"), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(factory, List.of(control), List.of(control, control), policy, false));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(
                            factory, List.of(control), List.of(control, new Control(control.name())), policy, false));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(factory, List.of(control, other), List.of(control), policy, false));
            final var tooWide = policy(AgentMode.BUILD, Set.of("confirmed_task", "other_control"), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(factory, List.of(control), List.of(control), tooWide, false));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(factory, List.of(control, other), List.of(control), tooWide, false));
            final var tooNarrow = policy(AgentMode.BUILD, Set.of(), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> managed(factory, List.of(control), List.of(control), tooNarrow, false));
        });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "read",
                "glob",
                "grep",
                "write_file",
                "edit_file",
                "apply_patch",
                "spawn_subagent",
                "check_subagents",
                "list_subagent_options"
            })
    void rejectsBuiltinShadowing(final String name, final JsonMapper mapper) throws Exception {
        withFactory(mapper, (factory, configuration) -> {
            final List<EmbeddedTool> controls = List.of(new Control(name));
            final var policy = policy(AgentMode.BUILD, Set.of(name), List.of(), false);
            assertThrows(IllegalArgumentException.class, () -> managed(factory, controls, controls, policy, false));
            assertThrows(IllegalArgumentException.class, () -> managed(factory, controls, controls, policy, true));
            if ("read".equals(name)) {
                final List<EmbeddedTool> builtin = List.of(new ReadFileTool(configuration));
                assertThrows(IllegalArgumentException.class, () -> managed(factory, builtin, builtin, policy, false));
            }
        });
    }

    @Test
    void rejectsNetworkAndRepositoryControl(final JsonMapper mapper) throws Exception {
        withFactory(mapper, (factory, configuration) -> {
            final List<EmbeddedTool> controls = List.of(new Control("confirmed_task"));
            for (final var policy : List.of(
                    policy(AgentMode.BUILD, Set.of("confirmed_task"), List.of("example.org"), false),
                    policy(AgentMode.BUILD, Set.of("confirmed_task"), List.of(), true))) {
                assertThrows(IllegalArgumentException.class, () -> managed(factory, controls, controls, policy, false));
                assertThrows(IllegalArgumentException.class, () -> managed(factory, controls, controls, policy, true));
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registersOnlyExplicitBindings(final boolean delegating, final JsonMapper mapper) throws Exception {
        withFactory(mapper, (factory, configuration) -> {
            final var control = new Control("confirmed_task");
            final var controls = new ArrayList<EmbeddedTool>(List.of(control));
            final var tools = new ArrayList<EmbeddedTool>(List.of(new ReadFileTool(configuration), control));
            final var policy = policy(AgentMode.BUILD, Set.of("read", "confirmed_task"), List.of(), false);
            final var authorized = new AtomicBoolean();
            try (final var evidence = new TaskToolEvidence()) {
                final var runtime = factory.createForegroundManaged(
                        "session",
                        client,
                        selection(),
                        "persona",
                        tools,
                        controls,
                        policy,
                        () -> authorized.set(true),
                        evidence,
                        delegating);
                try {
                    controls.clear();
                    tools.clear();
                    assertEquals(
                            Set.of("read", "confirmed_task"), runtime.loop().availableToolNames());
                    assertSame(policy, runtime.sandbox().taskPolicy());
                    assertFalse(authorized.get(), "Factory creation must not consume tool authorization");
                    assertTrue(
                            delegating
                                    ? SessionRuntimeFactory.foregroundDelegatingIdle(runtime)
                                    : SessionRuntimeFactory.foregroundLocalIdle(runtime));
                } finally {
                    runtime.close();
                }
            }
            final var runtime = factory.createForegroundLocal(
                    "next",
                    client,
                    selection(),
                    "",
                    List.of(),
                    policy(AgentMode.BUILD, Set.of(), List.of(), false),
                    () -> {},
                    null);
            try {
                assertEquals(Set.of(), runtime.loop().availableToolNames(), "No ambient controller registration");
            } finally {
                runtime.close();
            }
        });
    }

    private SessionRuntime managed(
            final SessionRuntimeFactory factory,
            final List<EmbeddedTool> tools,
            final List<EmbeddedTool> controls,
            final TaskSandboxPolicy policy,
            final boolean delegating) {
        return factory.createForegroundManaged(
                "session", client, selection(), "", tools, controls, policy, () -> {}, null, delegating);
    }

    private TaskSandboxPolicy policy(
            final AgentMode mode, final Set<String> names, final List<String> domains, final boolean repositoryControl)
            throws Exception {
        return new TaskSandboxPolicy(
                "scope",
                mode,
                root,
                root,
                Files.createTempDirectory(scratchRoot, "scope-"),
                names,
                List.of(),
                domains,
                repositoryControl);
    }

    private void withFactory(final JsonMapper mapper, final Scenario scenario) throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module(root)).start();
                final var instance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = instance.instance();
            final var factory = new SessionRuntimeFactory(
                    new SubagentDeliveryBus(),
                    client,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, NOOP, List.of()),
                    configuration,
                    null,
                    null,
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
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            scenario.run(factory, configuration);
        }
    }

    private static CanonicalKnowledgeAccess.Selection selection() {
        return CanonicalKnowledgeAccess.Selection.canonicalRequired(new CanonicalKnowledgeAccess.Access() {
            @Override
            public boolean requiresExplicitTurn() {
                return true;
            }

            @Override
            public void checkActive() {}

            @Override
            public String memory(final boolean global, final Path workdir) {
                return "";
            }

            @Override
            public String write(final boolean global, final String fact, final Path workdir) {
                return "denied";
            }

            @Override
            public List<CanonicalKnowledgeAccess.Skill> skills(final Path workdir) {
                return List.of();
            }

            @Override
            public String skill(final String id, final Path workdir) {
                return "";
            }
        });
    }

    private record Control(String name) implements EmbeddedTool {
        @Override
        public String description(final Path workdir) {
            return "Explicit controller test tool";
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
            throw new AssertionError("Factory tests must not execute controller actions");
        }
    }

    @FunctionalInterface
    private interface Scenario {
        void run(SessionRuntimeFactory factory, CodingAgentConfiguration configuration) throws Exception;
    }

    private static class Module extends ConfigurationTestModule {
        private Module(final Path root) {
            super(Map.of(
                    "yca.workingDir",
                    root.toString(),
                    "yca.storageHome",
                    root.resolve("storage").toString(),
                    "yca.compaction.enabled",
                    "false",
                    "yca.memory.mode",
                    "NEVER"));
        }
    }
}
