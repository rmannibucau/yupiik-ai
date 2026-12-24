/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.ToolExecutionPrepare;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolExecutionServiceForegroundControlTest {
    @TempDir
    private Path root;

    @TempDir
    private Path scratch;

    @Test
    void exactRootBindingRetainsPreparationAdmissionCancellationAndUnknownEffectEvidence() throws Exception {
        withConfiguration(configuration -> {
            final var events = new ArrayList<String>();
            final var emitter = emitter(event -> {
                if (event instanceof ToolExecutionPrepare) {
                    events.add("prepare");
                }
            });
            final var permissions = new PermissionService(configuration, emitter, null, root);
            final var evidence = new TaskToolEvidence();
            try (evidence;
                    final var sandbox = sandbox(configuration, permissions, AgentMode.BUILD, Set.of("control"))) {
                final var tool = new Control("control", context -> {
                    events.add("body");
                    assertSame(evidence, context.taskToolEvidence());
                    assertTrue(context.isCancelled());
                    assertTrue(context.isCallCancelled());
                    assertEquals(1, evidence.snapshot().active());
                });
                final var controls = new ArrayList<EmbeddedTool>(List.of(tool));
                final var service = new ToolExecutionService(configuration, emitter, List.of())
                        .withTaskReservation(
                                () -> events.add("reserve"), evidence, () -> events.add("admit"), controls);
                controls.clear();
                final var borrowed = context(sandbox, permissions, null, null);
                service.beforeAttempt();
                final var result = service.execute(tool, Map.of(), borrowed);
                assertTrue(result.success(), result.output());
                assertEquals(List.of("reserve", "prepare", "admit", "body"), events);
                assertNull(borrowed.taskToolEvidence());
                assertEquals(1, evidence.snapshot().entered());
                assertEquals(1, evidence.snapshot().returned());
                assertEquals(0, evidence.snapshot().active());
                assertEquals(
                        1, evidence.snapshot().unresolvedEffects(), "Controller trust must not retire effect debt");
                assertFalse(ToolExecutionService.admittedTaskTool(tool, sandbox.taskPolicy()));
            }
            assertFalse(evidence.snapshot().drained());
        });
    }

    @Test
    void unboundEqualSubstitutionChildrenPlanAndMissingToolPolicyAreDenied() throws Exception {
        withConfiguration(configuration -> {
            final var events = new ArrayList<String>();
            final var emitter = emitter(event -> {
                if (event instanceof ToolExecutionPrepare) {
                    events.add("prepare");
                }
            });
            final Consumer<ToolContext> body = context -> events.add("body");
            final var tool = new Control("control", body);
            final var substitute = new Control("control", body);
            assertEquals(tool, substitute, "Equality is deliberately insufficient");
            final var base = new ToolExecutionService(configuration, emitter, List.of());
            try (final var evidence = new TaskToolEvidence()) {
                final var bound = base.withTaskReservation(
                        () -> events.add("reserve"), evidence, () -> events.add("admit"), List.of(tool));
                for (final var mode : List.of(AgentMode.BUILD, AgentMode.PLAN)) {
                    final var permissions = new PermissionService(configuration, emitter, null, root);
                    try (final var sandbox = sandbox(configuration, permissions, mode, Set.of("control"))) {
                        final var rootContext = context(sandbox, permissions, null, null);
                        assertDenied(bound, substitute, rootContext, "tool-ceiling");
                        assertDenied(bound, tool, context(sandbox, permissions, "child", null), "tool-ceiling");
                        assertDenied(bound, tool, context(sandbox, permissions, null, "child"), "tool-ceiling");
                        assertDenied(base, tool, rootContext, "tool-ceiling");
                        assertDenied(
                                base.withTaskReservation(() -> {}, evidence, () -> {}),
                                tool,
                                rootContext,
                                "tool-ceiling");
                        assertDenied(bound.withTaskReservation(() -> {}, evidence), tool, rootContext, "tool-ceiling");
                        if (mode == AgentMode.PLAN) {
                            assertDenied(bound, tool, rootContext, "tool-ceiling");
                        }
                    }
                }
                final var permissions = new PermissionService(configuration, emitter, null, root);
                try (final var sandbox = sandbox(configuration, permissions, AgentMode.BUILD, Set.of())) {
                    assertDenied(bound, tool, context(sandbox, permissions, null, null), "tool-ceiling");
                }
                final var ordinaryPermissions = new PermissionService(configuration, emitter, null, root);
                try (final var sandbox = new SessionSandbox(
                        configuration.sandbox().withEnabled(true),
                        root,
                        root,
                        ordinaryPermissions,
                        Files.createTempDirectory(scratch, "ordinary-"))) {
                    assertDenied(bound, tool, context(sandbox, ordinaryPermissions, null, null), "not sandbox-adapted");
                }
                assertFalse(events.isEmpty());
                assertTrue(events.stream().allMatch("reserve"::equals), events.toString());
                assertEquals(0, evidence.snapshot().entered());
            }
        });
    }

    @Test
    void bindingDoesNotBypassPermissionsRevocationPreparationOrFinalAdmission() throws Exception {
        withConfiguration(configuration -> {
            for (final var stage : List.of("permission", "revoked", "prepare", "admit")) {
                final var events = new ArrayList<String>();
                final var emitter = emitter(event -> {
                    if (event instanceof ToolExecutionPrepare) {
                        events.add("prepare");
                        if (stage.equals("prepare")) {
                            throw new IllegalStateException("preparation denied");
                        }
                    }
                });
                final var permissions = new PermissionService(configuration, emitter, null, root);
                final var tool = new Control(
                        stage.equals("permission") ? "denied_control" : "control", context -> events.add("body"));
                try (final var evidence = new TaskToolEvidence();
                        final var sandbox = sandbox(configuration, permissions, AgentMode.BUILD, Set.of(tool.name()))) {
                    final var service = new ToolExecutionService(configuration, emitter, List.of())
                            .withTaskReservation(
                                    () -> events.add("reserve"),
                                    evidence,
                                    () -> {
                                        events.add("admit");
                                        throw new IllegalStateException("admission denied");
                                    },
                                    List.of(tool));
                    if (stage.equals("revoked")) {
                        sandbox.revoke();
                    }
                    assertDenied(
                            service,
                            tool,
                            context(sandbox, permissions, null, null),
                            stage.equals("permission")
                                    ? "permission"
                                    : stage.equals("revoked") ? "revoked" : "Tool control failed.");
                    assertEquals(
                            stage.equals("permission") || stage.equals("revoked")
                                    ? List.of("reserve")
                                    : stage.equals("prepare")
                                            ? List.of("reserve", "prepare")
                                            : List.of("reserve", "prepare", "admit"),
                            events);
                    assertEquals(0, evidence.snapshot().entered());
                }
            }
        });
    }

    private void assertDenied(
            final ToolExecutionService service,
            final EmbeddedTool tool,
            final ToolContext context,
            final String reason) {
        service.beforeAttempt();
        final var result = service.execute(tool, Map.of(), context);
        assertFalse(result.success(), result.output());
        assertTrue(result.output().contains(reason), result.output());
    }

    private SessionSandbox sandbox(
            final CodingAgentConfiguration configuration,
            final PermissionService permissions,
            final AgentMode mode,
            final Set<String> tools)
            throws Exception {
        return new SessionSandbox(
                configuration.sandbox().withEnabled(true),
                permissions,
                new TaskSandboxPolicy(
                        "scope",
                        mode,
                        root,
                        root,
                        Files.createTempDirectory(scratch, "scope-"),
                        tools,
                        List.of(),
                        List.of(),
                        false));
    }

    private ToolContext context(
            final Sandbox sandbox,
            final PermissionService permissions,
            final String subagentId,
            final String subagentName) {
        return new ToolContext(
                "session",
                subagentId,
                subagentName,
                permissions,
                null,
                null,
                null,
                null,
                null,
                () -> true,
                null,
                () -> true,
                root,
                sandbox);
    }

    private EventSender emitter(final Consumer<Object> observer) {
        return new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                observer.accept(event);
            }
        });
    }

    private void withConfiguration(final Scenario scenario) throws Exception {
        try (final var container =
                        ConfiguringContainer.of().register(new Module(root)).start();
                final var instance = container.lookup(CodingAgentConfiguration.class)) {
            scenario.run(instance.instance());
        }
    }

    private record Control(String name, Consumer<ToolContext> body) implements EmbeddedTool {
        @Override
        public String description(final Path workdir) {
            return "Explicit foreground control";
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
            body.accept(context);
            return ToolResult.ok("controlled");
        }
    }

    @FunctionalInterface
    private interface Scenario {
        void run(CodingAgentConfiguration configuration) throws Exception;
    }

    private static class Module extends ConfigurationTestModule {
        private Module(final Path root) {
            super(Map.of(
                    "yca.workingDir",
                    root.toString(),
                    "yca.storageHome",
                    root.resolve("storage").toString(),
                    "yca.permissions.deny",
                    "denied_control"));
        }
    }
}
