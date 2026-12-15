/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell;

import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentExecution;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.builtin.ApplyPatchTool;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.EditFileTool;
import io.yupiik.ia.agent.core.tools.builtin.GlobTool;
import io.yupiik.ia.agent.core.tools.builtin.GrepTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SessionRuntimeFactoryForegroundDelegatingTest {
    @TempDir
    static Path root;

    @TempDir
    Path scratchRoot;

    private static final Emitter NOOP = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };

    @ParameterizedTest
    @EnumSource(AgentMode.class)
    void bindsExactExecutionAndRetainsTaskResources(final AgentMode mode, final JsonMapper mapper) throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var instance = container.lookup(CodingAgentConfiguration.class);
                final var evidence = new TaskToolEvidence()) {
            final var configuration = instance.instance();
            final var client = new ChatClient() {};
            final var reserved = new AtomicReference<ToolExecutionService>();
            final var admission = new AtomicReference<Runnable>();
            final var observedEvidence = new AtomicReference<TaskToolEvidence>();
            final var service = new ToolExecutionService(configuration, NOOP, List.of()) {
                @Override
                public ToolExecutionService withTaskReservation(
                        final Runnable reservation, final TaskToolEvidence supplied, final Runnable finalAdmission) {
                    admission.set(finalAdmission);
                    observedEvidence.set(supplied);
                    final var result = super.withTaskReservation(reservation, supplied, finalAdmission);
                    reserved.set(result);
                    return result;
                }
            };
            final var tools = tools(configuration, mapper, mode);
            final var policy = policy(mode, names(tools), List.of(), false);
            final var selection = selection(true);
            final var authorized = new AtomicBoolean();
            final var closed = new AtomicBoolean();
            final var runtime = factory(configuration, mapper, client, service)
                    .createForegroundDelegating(
                            "session",
                            client,
                            selection,
                            "persona",
                            tools,
                            policy,
                            () -> authorized.set(true),
                            evidence);
            try {
                assertEquals(names(tools), runtime.loop().availableToolNames());
                assertSame(policy, runtime.sandbox().taskPolicy());
                assertTrue(runtime.sandbox().enabled());
                assertFalse(SessionRuntimeFactory.foregroundLocalIdle(runtime));
                assertSame(evidence, observedEvidence.get());
                assertNotSame(service, reserved.get());
                assertFalse(authorized.get());
                admission.get().run();
                assertTrue(authorized.get());
                assertThrows(
                        IllegalStateException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        client,
                                        reserved.get(),
                                        runtime.usage(),
                                        runtime.knowledgeSelection(),
                                        runtime.sandbox())));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        client,
                                        service,
                                        runtime.usage(),
                                        runtime.knowledgeSelection(),
                                        runtime.sandbox())));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        new ChatClient() {},
                                        reserved.get(),
                                        runtime.usage(),
                                        runtime.knowledgeSelection(),
                                        runtime.sandbox())));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        client, reserved.get(), runtime.usage(), selection(true), runtime.sandbox())));
                runtime.sandbox().own(() -> closed.set(true));
                assertFalse(closed.get());
            } finally {
                runtime.close();
            }
            assertTrue(closed.get(), "The runtime must retain real task resource ownership");
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "spawn_subagent",
                "check_subagents",
                "list_subagent_options",
                "read",
                "bash",
                "http",
                "integration",
                "artifact_output"
            })
    void rejectsNamedSpoofsAndExtraCapabilities(final String name, final JsonMapper mapper) throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var instance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = instance.instance();
            final var factory = factory(
                    configuration,
                    mapper,
                    new ChatClient() {},
                    new ToolExecutionService(configuration, NOOP, List.of()));
            final var tool = new NamedTool(name);
            final var policy = policy(AgentMode.BUILD, Set.of(name), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> factory.createForegroundDelegating(
                            "session",
                            new ChatClient() {},
                            selection(true),
                            "",
                            List.of(tool),
                            policy,
                            () -> {},
                            null));
        }
    }

    @Test
    void rejectsSubclassDuplicatesAndUnadmittedTools(final JsonMapper mapper) throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var instance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = instance.instance();
            final var client = new ChatClient() {};
            final var factory =
                    factory(configuration, mapper, client, new ToolExecutionService(configuration, NOOP, List.of()));
            final var spawn = new SpawnSubagentTool(null, null, null, null, configuration);
            final List<List<EmbeddedTool>> rejected = List.of(
                    List.of(new SpawnSubagentTool(null, null, null, null, configuration) {}),
                    List.of(new CheckSubagentsTool(null, mapper) {}),
                    List.of(new ListSubagentOptionsTool(null, null, configuration, mapper) {}),
                    List.of(new ReadFileTool(configuration) {}),
                    List.of(spawn, spawn));
            for (final var tools : rejected) {
                final var policy = policy(AgentMode.BUILD, names(tools), List.of(), false);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> factory.createForegroundDelegating(
                                "session", client, selection(true), "", tools, policy, () -> {}, null));
            }
            final var write = new WriteFileTool();
            final var plan = policy(AgentMode.PLAN, Set.of(write.name()), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> factory.createForegroundDelegating(
                            "session", client, selection(true), "", List.of(write), plan, () -> {}, null));
            final var extraCeiling =
                    policy(AgentMode.BUILD, Set.of("spawn_subagent", "check_subagents"), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> factory.createForegroundDelegating(
                            "session", client, selection(true), "", List.of(spawn), extraCeiling, () -> {}, null));
            final var unadmitted = policy(AgentMode.BUILD, Set.of(), List.of(), false);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> factory.createForegroundDelegating(
                            "session", client, selection(true), "", List.of(spawn), unadmitted, () -> {}, null));
        }
    }

    @Test
    void requiresExplicitCanonicalTurnAndRestrictedMandatoryPolicy(final JsonMapper mapper) throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var instance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = instance.instance();
            final var client = new ChatClient() {};
            final var factory =
                    factory(configuration, mapper, client, new ToolExecutionService(configuration, NOOP, List.of()));
            final var policy = policy(AgentMode.PLAN, Set.of(), List.of(), false);
            assertThrows(
                    NullPointerException.class,
                    () -> factory.createForegroundDelegating(
                            "session", client, selection(true), "", List.of(), null, () -> {}, null));
            assertThrows(
                    NullPointerException.class,
                    () -> factory.createForegroundDelegating(
                            "session", client, selection(true), "", List.of(), policy, null, null));
            for (final var pin : List.of(selection(false), CanonicalKnowledgeAccess.Selection.legacy())) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> factory.createForegroundDelegating(
                                "session", client, pin, "", List.of(), policy, () -> {}, null));
            }
            for (final var forbidden : List.of(
                    policy(AgentMode.PLAN, Set.of(), List.of("example.org"), false),
                    policy(AgentMode.PLAN, Set.of(), List.of(), true))) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> factory.createForegroundDelegating(
                                "session", client, selection(true), "", List.of(), forbidden, () -> {}, null));
            }
        }
    }

    private List<EmbeddedTool> tools(
            final CodingAgentConfiguration configuration, final JsonMapper mapper, final AgentMode mode) {
        final var tools = new ArrayList<EmbeddedTool>(List.of(
                new ReadFileTool(configuration),
                new GlobTool(configuration),
                new GrepTool(configuration),
                new SpawnSubagentTool(null, null, null, null, configuration),
                new CheckSubagentsTool(null, mapper),
                new ListSubagentOptionsTool(null, null, configuration, mapper)));
        if (mode == AgentMode.BUILD) {
            tools.add(new WriteFileTool());
            tools.add(new EditFileTool());
            tools.add(new ApplyPatchTool(configuration));
        }
        return tools;
    }

    @Test
    void persistentDelegatingIdleRequiresEveryChildSandboxToBePositivelyDrained(final JsonMapper mapper)
            throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var instance = container.lookup(CodingAgentConfiguration.class);
                final var evidence = new TaskToolEvidence()) {
            final var configuration = instance.instance();
            final var client = new ChatClient() {};
            final var service = new ToolExecutionService(configuration, NOOP, List.of());
            final var runtime = factory(configuration, mapper, client, service)
                    .createForegroundDelegating(
                            "session",
                            client,
                            selection(true),
                            "",
                            List.of(),
                            policy(AgentMode.PLAN, Set.of(), List.of(), false),
                            () -> {},
                            evidence);
            try {
                assertTrue(SessionRuntimeFactory.foregroundDelegatingIdle(runtime));
                assertFalse(runtime.sandbox().resourcesDrained(), "Persistent idle is not terminal closure");
                final var sandbox = (SessionSandbox) runtime.sandbox();
                final var child = sandbox.child(
                        new TaskSandboxPolicy(
                                "child",
                                AgentMode.PLAN,
                                root,
                                root,
                                sandbox.createChildScratch(),
                                Set.of(),
                                List.of(),
                                List.of(),
                                false),
                        new PermissionService(configuration, NOOP, root));
                assertFalse(SessionRuntimeFactory.foregroundDelegatingIdle(runtime), "An open child is not drained");
                child.close();
                assertTrue(SessionRuntimeFactory.foregroundDelegatingIdle(runtime));
                final var uncertain = sandbox.child(
                        new TaskSandboxPolicy(
                                "child",
                                AgentMode.PLAN,
                                root,
                                root,
                                sandbox.createChildScratch(),
                                Set.of(),
                                List.of(),
                                List.of(),
                                false),
                        new PermissionService(configuration, NOOP, root));
                uncertain.own(() -> {
                    throw new IllegalStateException("Unproven resource closure");
                });
                uncertain.close();
                assertFalse(SessionRuntimeFactory.foregroundDelegatingIdle(runtime));
            } finally {
                runtime.close();
            }
            assertFalse(runtime.sandbox().resourcesDrained(), "Closing the root cannot erase child resource debt");
        }
    }

    private static Set<String> names(final List<EmbeddedTool> tools) {
        return tools.stream().map(EmbeddedTool::name).collect(toSet());
    }

    private TaskSandboxPolicy policy(
            final AgentMode mode, final Set<String> tools, final List<String> domains, final boolean repositoryControl)
            throws Exception {
        return new TaskSandboxPolicy(
                "scope",
                mode,
                root,
                root,
                Files.createTempDirectory(scratchRoot, "scope-"),
                tools,
                List.of(),
                domains,
                repositoryControl);
    }

    private static CanonicalKnowledgeAccess.Selection selection(final boolean explicit) {
        return CanonicalKnowledgeAccess.Selection.canonicalRequired(new CanonicalKnowledgeAccess.Access() {
            @Override
            public boolean requiresExplicitTurn() {
                return explicit;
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

    private static SessionRuntimeFactory factory(
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ChatClient client,
            final ToolExecutionService service) {
        return new SessionRuntimeFactory(
                new SubagentDeliveryBus(),
                client,
                ToolRegistry.isolated(List.of()),
                service,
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
    }

    private record NamedTool(String name) implements EmbeddedTool {
        @Override
        public String description(final Path workdir) {
            return "spoof";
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
            throw new AssertionError("Must not execute");
        }
    }

    private static class Module extends ConfigurationTestModule {
        private Module() {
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
