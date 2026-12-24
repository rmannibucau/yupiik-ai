/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentExecution;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SessionRuntimeFactorySubagentBindingTest {
    @TempDir
    static Path root;

    @TempDir
    Path scratchRoot;

    private static final Emitter NOOP = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };

    @ParameterizedTest
    @ValueSource(strings = {"task", "task-final-admission", "task-distinct-pin", "task-unwired", "canonical"})
    void bindsExactRootInstancesBeforePublication(final String path, final JsonMapper mapper) throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var configurationInstance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = configurationInstance.instance();
            final var client = new ChatClient() {};
            final var selectedClient = new ChatClient() {};
            final var reserved = new AtomicReference<ToolExecutionService>();
            final var service = new ToolExecutionService(configuration, NOOP, List.of()) {
                @Override
                public ToolExecutionService withTaskReservation(
                        final Runnable reservation, final TaskToolEvidence evidence, final Runnable finalAdmission) {
                    final var result = super.withTaskReservation(reservation, evidence, finalAdmission);
                    reserved.set(result);
                    return result;
                }
            };
            final var factory = factory(configuration, mapper, client, service);
            final var selection = selection();
            final SessionRuntime runtime;
            final ChatClient effectiveClient;
            if ("canonical".equals(path)) {
                runtime = factory.create("session", "session", root, false, selection);
                effectiveClient = client;
            } else if ("task-unwired".equals(path)) {
                runtime = factory.createTask("session", "session", List.of(), configuration.sandbox(), policy());
                effectiveClient = client;
            } else {
                final var prompt = new SystemPromptBuilder(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        configuration,
                        new MemoryStore(configuration),
                        null,
                        null,
                        new AgentProvider(configuration),
                        new ProviderManager(configuration, mapper),
                        new TodoPromptResolver(),
                        null,
                        null,
                        root,
                        "task-distinct-pin".equals(path)
                                ? new CanonicalKnowledgeAccess.Selection(true, selection.access())
                                : selection);
                runtime = factory.createTask(
                        "session",
                        "session",
                        List.of(),
                        configuration.sandbox(),
                        policy(),
                        new SessionRuntimeFactory.TaskRuntimeWiring(
                                selectedClient,
                                prompt,
                                new AgentProvider(configuration),
                                () -> {},
                                selection,
                                null,
                                null,
                                "task-final-admission".equals(path) ? () -> {} : null));
                effectiveClient = selectedClient;
                assertNotSame(
                        service,
                        reserved.get(),
                        "Task binding must use the reserved wrapper, not the injected service");
            }
            try {
                final var effectiveService = reserved.get() == null ? service : reserved.get();
                final var pin = runtime.knowledgeSelection();
                // A valid second install must be rejected: a missing factory install would accept it.
                assertThrows(
                        IllegalStateException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        effectiveClient, effectiveService, runtime.usage(), pin, runtime.sandbox())));
                // Every identity is checked before the one-shot guard, including equal-but-distinct pins.
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        new ChatClient() {},
                                        effectiveService,
                                        runtime.usage(),
                                        pin,
                                        runtime.sandbox())));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        effectiveClient,
                                        new ToolExecutionService(configuration, NOOP, List.of()),
                                        runtime.usage(),
                                        pin,
                                        runtime.sandbox())));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        effectiveClient,
                                        effectiveService,
                                        new UsageTracker(null, null, null, Clock.systemUTC()),
                                        pin,
                                        runtime.sandbox())));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        effectiveClient,
                                        effectiveService,
                                        runtime.usage(),
                                        new CanonicalKnowledgeAccess.Selection(pin.canonicalRequired(), pin.access()),
                                        runtime.sandbox())));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> runtime.loop()
                                .subagentExecution(new SubagentExecution(
                                        effectiveClient,
                                        effectiveService,
                                        runtime.usage(),
                                        pin,
                                        new DisabledSandbox(root))));
                assertTrue(runtime.loop().availableToolNames().isEmpty(), "Binding cannot widen an empty tool ceiling");
                if (!"canonical".equals(path)) {
                    assertEquals(Set.of(), runtime.sandbox().taskPolicy().tools());
                }
            } finally {
                runtime.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"conversation", "local-plan", "local-build"})
    void foregroundStillCannotAcquireDelegationFromCanonicalWiring(final String path, final JsonMapper mapper)
            throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var configurationInstance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = configurationInstance.instance();
            final var client = new ChatClient() {};
            final var reserved = new AtomicReference<ToolExecutionService>();
            final var service = new ToolExecutionService(configuration, NOOP, List.of()) {
                @Override
                public ToolExecutionService withTaskReservation(
                        final Runnable reservation, final TaskToolEvidence evidence, final Runnable finalAdmission) {
                    final var result = super.withTaskReservation(reservation, evidence, finalAdmission);
                    reserved.set(result);
                    return result;
                }
            };
            final var factory = factory(configuration, mapper, client, service);
            final var selection = selection();
            final var runtime = "conversation".equals(path)
                    ? factory.createForegroundConversation("session", root, client, selection, "persona")
                    : factory.createForegroundLocal(
                            "session",
                            client,
                            selection,
                            "persona",
                            List.of(),
                            policy("local-build".equals(path) ? AgentMode.BUILD : AgentMode.PLAN),
                            () -> {},
                            null);
            try {
                assertTrue(runtime.loop().availableToolNames().isEmpty());
                // A first explicit install succeeds only if the factory left foreground unbound.
                // This test-only handoff does not add tools to its empty ceiling.
                runtime.loop()
                        .subagentExecution(new SubagentExecution(
                                client,
                                reserved.get(),
                                runtime.usage(),
                                runtime.knowledgeSelection(),
                                runtime.sandbox()));
                assertTrue(runtime.loop().availableToolNames().isEmpty());
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void ordinaryLegacyRuntimeRemainsOptIn(final JsonMapper mapper) {
        try (final var container =
                        ConfiguringContainer.of().register(new Module()).start();
                final var configurationInstance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = configurationInstance.instance();
            final var client = new ChatClient() {};
            final var service = new ToolExecutionService(configuration, NOOP, List.of());
            final var runtime = factory(configuration, mapper, client, service).create("session", root, false);
            try {
                runtime.loop()
                        .subagentExecution(new SubagentExecution(
                                client, service, runtime.usage(), runtime.knowledgeSelection(), runtime.sandbox()));
            } finally {
                runtime.close();
            }
        }
    }

    private TaskSandboxPolicy policy() throws Exception {
        return policy(AgentMode.BUILD);
    }

    private TaskSandboxPolicy policy(final AgentMode mode) throws Exception {
        return new TaskSandboxPolicy(
                "scope",
                mode,
                root,
                root,
                Files.createTempDirectory(scratchRoot, "scope-"),
                Set.of(),
                List.of(),
                List.of(),
                false);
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
        });
    }

    private static SessionRuntimeFactory factory(
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ChatClient client,
            final ToolExecutionService service) {
        return new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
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
