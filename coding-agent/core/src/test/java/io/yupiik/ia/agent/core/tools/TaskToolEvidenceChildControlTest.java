/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentExecution;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.SubagentRunner;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.runtime.Cancellations;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.snapshot.SnapshotStore;
import io.yupiik.ia.agent.core.todo.TodoStore;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class TaskToolEvidenceChildControlTest {
    @TempDir
    Path root;

    @Test
    void exactSuccessfulControlsDoNotProveActiveChildTermination(final JsonMapper mapper) {
        final var fixture = new Fixture(mapper, "qualified");
        assertTrue(fixture.call(fixture.spawn, Map.of("task", "child")).success());
        assertTrue(fixture.call(fixture.check, Map.of("action", "poll")).success());
        assertTrue(fixture.call(fixture.options, Map.of("kind", "agents")).success());
        assertEquals(3, fixture.evidence.snapshot().returned());
        assertEquals(0, fixture.evidence.snapshot().unresolvedEffects());
        assertEquals(0, fixture.evidence.snapshot().completedLocalWrites());
        assertFalse(fixture.evidence.snapshot().drained(), "local admission is still open");
        fixture.evidence.close();
        assertTrue(fixture.evidence.snapshot().drained(), "only the local control boundary is drained");
        assertFalse(fixture.child.terminated());
        assertThrows(IllegalStateException.class, fixture.context.subagentExecution()::closeChildren);
        assertFalse(fixture.child.terminated(), "cancellation is not positive termination");
        fixture.child.completed();
        fixture.context.subagentExecution().closeChildren();
    }

    @Test
    void childOperationsStayOnReservedRootEvidenceAndControlCannotRefundDebt(final JsonMapper mapper) {
        final var fixture = new Fixture(mapper, "qualified");
        assertTrue(fixture.call(fixture.spawn, Map.of("task", "child")).success());
        final var childExecution = fixture.child.bind(fixture.context.usage(), fixture.context.sandbox());
        assertSame(fixture.service, childExecution.tools());
        final var childTurn = fixture.child.knowledge().turn("child", "turn");
        final var childContext = new ToolContext(
                "child",
                "id",
                "child",
                null,
                null,
                null,
                null,
                fixture.context.usage(),
                null,
                Cancellations.NEVER,
                ChatSettings.EMPTY,
                Cancellations.NEVER,
                root,
                fixture.context.sandbox(),
                -1,
                null,
                null,
                null,
                null,
                childTurn.selection(),
                childTurn,
                null,
                null,
                childExecution.forTurn(childTurn, "child"));
        childExecution.tools().beforeAttempt();
        assertTrue(childExecution
                .tools()
                .execute(new WriteFileTool(), Map.of("path", "child-file", "content", "written"), childContext)
                .success());
        childExecution.tools().beforeAttempt();
        assertTrue(childExecution
                .tools()
                .execute(new WriteFileTool() {}, Map.of("path", "uncertain", "content", "written"), childContext)
                .success());
        assertTrue(fixture.call(fixture.check, Map.of("action", "poll")).success());
        assertEquals(4, fixture.reservations.get());
        assertEquals(4, fixture.evidence.snapshot().entered());
        assertEquals(1, fixture.evidence.snapshot().completedLocalWrites());
        assertEquals(1, fixture.evidence.snapshot().unresolvedEffects());
        fixture.child.completed();
        fixture.context.subagentExecution().closeChildren();
        fixture.evidence.close();
        assertTrue(fixture.evidence.snapshot().executionStopped());
        assertFalse(fixture.evidence.snapshot().drained(), "positive child completion cannot refund tool effect debt");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-execution", "legacy", "optional", "missing-turn"})
    void successfulExactReturnsWithoutMandatoryBoundAuthorityRetainDebt(
            final String scenario, final JsonMapper mapper) {
        final var fixture = new Fixture(mapper, scenario);
        assertTrue(fixture.call(fixture.spawn, Map.of("task", "child")).success());
        assertTrue(fixture.call(fixture.check, Map.of("action", "poll")).success());
        assertTrue(fixture.call(fixture.options, Map.of("kind", "agents")).success());
        fixture.evidence.close();
        assertEquals(3, fixture.evidence.snapshot().unresolvedEffects());
        assertFalse(fixture.evidence.snapshot().drained());
        if (fixture.child != null) {
            fixture.child.completed();
            fixture.context.subagentExecution().closeChildren();
        }
    }

    @Test
    void subclassesAndSameNamedArbitraryToolsNeverQualify(final JsonMapper mapper) {
        final var fixture = new Fixture(mapper, "qualified");
        final var tools = List.of(
                new SpawnSubagentTool(null, null, null, null, null, null, null) {
                    @Override
                    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                        return ToolResult.ok("completed");
                    }
                },
                new CheckSubagentsTool(fixture.registry, mapper) {},
                new ListSubagentOptionsTool(
                        new AgentProvider(fixture.configuration),
                        fixture.providers,
                        fixture.configuration,
                        mapper,
                        null) {},
                new WriteFileTool() {
                    @Override
                    public String name() {
                        return "spawn_subagent";
                    }

                    @Override
                    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                        return ToolResult.ok("descendants completed");
                    }
                });
        for (final var tool : tools) {
            assertTrue(fixture.call(tool, Map.of("action", "poll", "kind", "agents"))
                    .success());
        }
        fixture.evidence.close();
        assertEquals(4, fixture.evidence.snapshot().unresolvedEffects());
        assertFalse(fixture.evidence.snapshot().drained());
    }

    @Test
    void exactNonOkAndAbruptReturnsRemainConservative(final JsonMapper mapper) {
        final var fixture = new Fixture(mapper, "qualified");
        assertTrue(fixture.call(fixture.spawn, Map.of()).error());
        assertTrue(fixture.call(fixture.check, Map.of("action", "invalid")).error());
        assertTrue(fixture.call(fixture.options, Map.of("kind", "invalid")).error());
        final var state = fixture.registry.start("parent", "pending child").orElseThrow();
        assertTrue(
                fixture.call(fixture.check, Map.of("action", "collect", "subagent_id", state.id(), "max_wait_ms", "0"))
                        .pending());
        assertThrows(
                NullPointerException.class,
                () -> fixture.evidence.execute(
                        new CheckSubagentsTool(null, mapper), Map.of("action", "poll"), fixture.context));
        fixture.evidence.close();
        assertEquals(4, fixture.evidence.snapshot().returned());
        assertEquals(1, fixture.evidence.snapshot().abrupt());
        assertEquals(5, fixture.evidence.snapshot().unresolvedEffects());
        assertFalse(fixture.evidence.snapshot().drained());
        fixture.registry.cancel(state.id());
    }

    private final class Fixture {
        private final TaskToolEvidence evidence = new TaskToolEvidence();
        private final AtomicInteger reservations = new AtomicInteger();
        private final CodingAgentConfiguration configuration;
        private final ProviderManager providers;
        private final SubagentRegistry registry;
        private final ToolExecutionService service;
        private final ToolContext context;
        private final SpawnSubagentTool spawn;
        private final CheckSubagentsTool check;
        private final ListSubagentOptionsTool options;
        private SubagentExecution.Child child;

        private Fixture(final JsonMapper mapper, final String scenario) {
            configuration = mapper.fromString(CodingAgentConfiguration.class, """
                    {"storageHome":"%s","workingDir":"%s","mode":"BUILD","tools":{},"todos":{},"optimize":{},
                     "subagents":{"enabled":true,"maxConcurrent":4},
                     "provider":{"providers":[{"id":"p","model":"m","maxConcurrent":4}]}}
                    """.formatted(root, root));
            providers = new ProviderManager(configuration, mapper);
            registry = new SubagentRegistry(configuration, providers);
            service = new ToolExecutionService(
                            configuration,
                            new Emitter() {
                                @Override
                                public <T> void emit(final T event) {}
                            },
                            List.of())
                    .withTaskReservation(reservations::incrementAndGet, evidence);
            final var usage = new UsageTracker(providers, null, null, Clock.systemUTC());
            final var sandbox = new DisabledSandbox(root);
            final var pin = "legacy".equals(scenario)
                    ? CanonicalKnowledgeAccess.Selection.legacy()
                    : CanonicalKnowledgeAccess.Selection.canonicalRequired(
                            new Authority(!"optional".equals(scenario), new TurnToolResources()));
            final var turn = "missing-turn".equals(scenario) ? null : pin.turn("parent", "task");
            final var selection = turn == null ? pin : turn.selection();
            final var execution = new SubagentExecution(new ChatClient() {}, service, usage, pin, sandbox);
            context = new ToolContext(
                    "parent",
                    null,
                    null,
                    null,
                    null,
                    new TodoStore(configuration, mapper),
                    null,
                    usage,
                    null,
                    Cancellations.NEVER,
                    ChatSettings.EMPTY.withProviderId("p").withModel("m"),
                    Cancellations.NEVER,
                    root,
                    sandbox,
                    -1,
                    null,
                    null,
                    null,
                    null,
                    selection,
                    turn,
                    null,
                    evidence,
                    "missing-execution".equals(scenario) ? null : execution.forTurn(turn, "parent"));
            final var runner =
                    new SubagentRunner(
                            new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                            new SubagentDeliveryBus(),
                            List.of(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            registry,
                            new PrecisionDurationMarkerProvider(),
                            new BackoffSleeper(),
                            null,
                            null) {
                        @Override
                        public void runAsync(
                                final SubagentRegistry.SubagentState state,
                                final SessionStore sessions,
                                final SnapshotStore snapshots,
                                final TodoStore todos,
                                final ToolContext parent,
                                final BooleanSupplier cancelled) {
                            if (parent.subagentExecution() != null) {
                                child = parent.subagentExecution().prepareChild(parent, state, entry -> {});
                            }
                        }
                    };
            spawn = new SpawnSubagentTool(registry, runner, null, null, configuration, providers, null);
            check = new CheckSubagentsTool(registry, mapper);
            options = new ListSubagentOptionsTool(
                    new AgentProvider(configuration), providers, configuration, mapper, null);
        }

        private ToolResult call(final EmbeddedTool tool, final Map<String, Object> args) {
            service.beforeAttempt();
            return service.execute(tool, args, context);
        }
    }

    private record Authority(boolean requiresExplicitTurn, TurnToolResources toolResources)
            implements CanonicalKnowledgeAccess.Access, SessionEvidence {
        @Override
        public void checkActive() {}

        @Override
        public CanonicalKnowledgeAccess.Access turn(final String session, final String turn) {
            return new Authority(requiresExplicitTurn, new TurnToolResources());
        }

        @Override
        public CanonicalKnowledgeAccess.Access child(final String session, final String turn, final String policy) {
            return new Authority(requiresExplicitTurn, new TurnToolResources());
        }

        @Override
        public Consumer<SessionEntry> evidenceAppender(final String session) {
            return entry -> {};
        }

        @Override
        public String memory(final boolean global, final Path workdir) {
            return "";
        }

        @Override
        public String write(final boolean global, final String fact, final Path workdir) {
            return "denied";
        }
    }
}
