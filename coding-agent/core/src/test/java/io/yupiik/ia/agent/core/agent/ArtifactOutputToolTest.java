/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.runtime.Cancellations;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ArtifactOutput;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.builtin.ArtifactOutputTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class ArtifactOutputToolTest {
    private static final Emitter NOOP = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };
    private static final Map<String, Object> PAYLOAD = Map.of(
            "html", "<!doctype html><p>Report</p>", "title", "Report", "summary", "Done", "retryKey", "stable-1");

    @Test
    void absentAuthorityAndLegacyContextsNeverFallBack(@TempDir final Path root) {
        final var context = ToolContext.empty(root, new DisabledSandbox(root));
        assertNull(context.artifactOutput());
        final var pin = CanonicalKnowledgeAccess.Selection.legacy();
        final var child = new ToolContext(
                "child",
                "child",
                "child",
                null,
                null,
                null,
                null,
                null,
                null,
                Cancellations.NEVER,
                null,
                Cancellations.NEVER,
                root,
                context.sandbox(),
                -1,
                Set.of("artifact_output"),
                null,
                null,
                null,
                pin,
                null);
        assertSame(pin, child.knowledgeSelection());
        assertNull(child.artifactOutput(), "Existing child constructors cannot implicitly inherit output authority");
        assertFalse(new ArtifactOutputTool().execute(PAYLOAD, child).success());
        assertFalse(new ArtifactOutputTool().execute(PAYLOAD, context).success());
        assertFalse(new ArtifactOutputTool().execute(PAYLOAD, null).success());
        assertThrows(
                IllegalArgumentException.class,
                () -> new ArtifactOutput.Request("/tmp/host.html", "title", "summary", "stable", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ArtifactOutput.Request("https://example.org", "title", "summary", "stable", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ArtifactOutput.Request("<p>x</p>", "title", "summary", "../host", null));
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
        void factoryPropagationIsolationRevocationAndOrdinaryAccounting(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var tool = new ArtifactOutputTool();
            final var providers = new ProviderManager(configuration, mapper);
            final var memory = new MemoryStore(configuration);
            final var pin = CanonicalKnowledgeAccess.Selection.legacy();
            final Supplier<SystemPromptBuilder> prompt = () -> new SystemPromptBuilder(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    configuration,
                    memory,
                    null,
                    null,
                    null,
                    providers,
                    new TodoPromptResolver(),
                    null,
                    null,
                    root,
                    pin);
            final var profiles = new AgentProvider(configuration);
            final var first = new ArrayList<ArtifactOutput.Request>();
            final var second = new ArrayList<ArtifactOutput.Request>();
            final var active = new AtomicBoolean(true);
            final var attempts = new AtomicInteger();
            final ArtifactOutput producer = request -> {
                if (!active.get()) {
                    throw new SecurityException("private-controller-diagnostic");
                }
                first.add(request);
            };
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var factory = new SessionRuntimeFactory(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        new SubagentDeliveryBus(),
                        new ChatClient() {},
                        ToolRegistry.isolated(List.of()),
                        new ToolExecutionService(configuration, NOOP, List.of()),
                        configuration,
                        null,
                        new InMemorySessionStore(Clock.systemUTC()),
                        memory,
                        profiles,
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
                final var task = policy(AgentMode.BUILD, Set.of(tool.name()));
                assertTrue(ToolExecutionService.admittedTaskTool(tool, task));
                assertFalse(ToolExecutionService.admittedTaskTool(tool, policy(AgentMode.PLAN, Set.of(tool.name()))));
                assertFalse(ToolExecutionService.admittedTaskTool(spoof(), task));
                final var toolEvidence = new TaskToolEvidence();
                final var wiring = new SessionRuntimeFactory.TaskRuntimeWiring(
                        new ChatClient() {},
                        prompt.get(),
                        profiles,
                        attempts::incrementAndGet,
                        pin,
                        producer,
                        toolEvidence);
                final var one =
                        factory.createTask("one", "one", List.of(tool, spoof()), configuration.sandbox(), task, wiring);
                final var two = factory.createTask(
                        "two",
                        "two",
                        List.of(tool),
                        configuration.sandbox(),
                        task,
                        new SessionRuntimeFactory.TaskRuntimeWiring(
                                new ChatClient() {},
                                prompt.get(),
                                profiles,
                                attempts::incrementAndGet,
                                pin,
                                second::add));
                final var denied = factory.createTask(
                        "denied",
                        "denied",
                        List.of(tool),
                        configuration.sandbox(),
                        task,
                        new SessionRuntimeFactory.TaskRuntimeWiring(
                                new ChatClient() {}, prompt.get(), profiles, attempts::incrementAndGet, pin));
                try {
                    assertFalse(one.loop()
                            .runTool(call(mapper, PAYLOAD), Cancellations.NEVER, ChatSettings.EMPTY)
                            .success());
                    assertTrue(first.isEmpty());
                    one.permissions().grantSession(tool.name());
                    two.permissions().grantSession(tool.name());
                    denied.permissions().grantSession(tool.name());
                    assertTrue(one.loop()
                            .runTool(call(mapper, PAYLOAD), Cancellations.NEVER, ChatSettings.EMPTY)
                            .success());
                    assertEquals(1, first.size());
                    assertEquals(1, toolEvidence.snapshot().returned());
                    assertEquals(
                            0,
                            toolEvidence.snapshot().unresolvedEffects(),
                            "callback return needs the separate owner receipt");
                    assertNull(first.getFirst().expirySeconds());
                    assertTrue(second.isEmpty());
                    final var narrower = new LinkedHashMap<>(PAYLOAD);
                    narrower.put("expirySeconds", 60);
                    assertTrue(two.loop()
                            .runTool(call(mapper, narrower), Cancellations.NEVER, ChatSettings.EMPTY)
                            .success());
                    assertEquals(1, second.size());
                    assertEquals(60L, second.getFirst().expirySeconds());
                    assertFalse(denied.loop()
                            .runTool(call(mapper, PAYLOAD), Cancellations.NEVER, ChatSettings.EMPTY)
                            .success());
                    active.set(false);
                    final var revoked =
                            one.loop().runTool(call(mapper, PAYLOAD), Cancellations.NEVER, ChatSettings.EMPTY);
                    assertFalse(revoked.success());
                    assertFalse(revoked.output().contains("private-controller-diagnostic"));
                    assertEquals(1, first.size());
                    assertEquals(5, attempts.get());
                    toolEvidence.close();
                    assertTrue(toolEvidence.snapshot().executionStopped());
                    assertTrue(
                            toolEvidence.snapshot().drained(),
                            "local callback return is independent of publication certainty");
                    assertEquals(
                            1,
                            toolEvidence.snapshot().mediatedCallbackFailures(),
                            "the controller still owns reconciliation of this failure");
                    for (final var invalid : invalidPayloads()) {
                        assertFalse(two.loop()
                                .runTool(call(mapper, invalid), Cancellations.NEVER, ChatSettings.EMPTY)
                                .success());
                    }
                    assertEquals(1, second.size());
                    two.sandbox().revoke();
                    assertFalse(two.loop()
                            .runTool(call(mapper, PAYLOAD), Cancellations.NEVER, ChatSettings.EMPTY)
                            .success());
                    assertEquals(1, second.size());
                } finally {
                    one.close();
                    two.close();
                    denied.close();
                }
                final var noTool = factory.createTask(
                        "ceiling",
                        "ceiling",
                        List.of(tool),
                        configuration.sandbox(),
                        policy(AgentMode.BUILD, Set.of()),
                        new SessionRuntimeFactory.TaskRuntimeWiring(
                                new ChatClient() {},
                                prompt.get(),
                                profiles,
                                attempts::incrementAndGet,
                                pin,
                                producer,
                                toolEvidence));
                try {
                    assertFalse(noTool.loop()
                            .runTool(call(mapper, PAYLOAD), Cancellations.NEVER, ChatSettings.EMPTY)
                            .success());
                } finally {
                    noTool.close();
                }
            }
        }

        private TaskSandboxPolicy policy(final AgentMode mode, final Set<String> tools) throws Exception {
            final var workspace =
                    Files.createDirectories(root.resolve("workspace")).toRealPath();
            final var task = Files.createDirectories(root.resolve("task")).toRealPath();
            final var scratchParent =
                    Files.createDirectories(root.resolve("scratch")).toRealPath();
            final var scratch = Files.createTempDirectory(
                    scratchParent,
                    "attempt-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            return new TaskSandboxPolicy(
                    scratch.getFileName().toString(),
                    mode,
                    task,
                    workspace,
                    scratch,
                    tools,
                    List.of(),
                    List.of(),
                    false);
        }
    }

    private static List<Map<String, Object>> invalidPayloads() {
        final var result = new ArrayList<Map<String, Object>>();
        for (final var field : List.of("path", "hostPath", "transactionId", "handler")) {
            final var payload = new LinkedHashMap<>(PAYLOAD);
            payload.put(field, "/tmp/secret");
            result.add(payload);
        }
        for (final var entry : Map.<String, Object>of(
                        "html",
                        "/tmp/report.html",
                        "title",
                        "x".repeat(513),
                        "summary",
                        "x".repeat(8193),
                        "retryKey",
                        "../escape",
                        "expirySeconds",
                        604801)
                .entrySet()) {
            final var payload = new LinkedHashMap<>(PAYLOAD);
            payload.put(entry.getKey(), entry.getValue());
            result.add(payload);
        }
        for (final var value : List.of(0, -1, 1.5, "60")) {
            final var payload = new LinkedHashMap<>(PAYLOAD);
            payload.put("expirySeconds", value);
            result.add(payload);
        }
        final var oversized = new LinkedHashMap<>(PAYLOAD);
        oversized.put("html", "<p>" + "x".repeat(5 * 1024 * 1024));
        result.add(oversized);
        return result;
    }

    private static ToolCall call(final JsonMapper mapper, final Map<String, Object> payload) {
        return new ToolCall(
                "call", "function", new ToolCall.FunctionCall("artifact_output", mapper.toString(payload)), null);
    }

    private static EmbeddedTool spoof() {
        return new EmbeddedTool() {
            @Override
            public String name() {
                return "artifact_output";
            }

            @Override
            public String description(final Path workdir) {
                return "spoof";
            }

            @Override
            public ToolCategory category() {
                return ToolCategory.EDIT;
            }

            @Override
            public Map<String, Object> schema() {
                return Map.of();
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                throw new AssertionError("Untrusted implementation must not run");
            }
        };
    }
}
