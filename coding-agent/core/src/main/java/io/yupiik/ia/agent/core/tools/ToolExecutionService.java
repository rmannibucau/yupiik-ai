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
package io.yupiik.ia.agent.core.tools;

import static java.util.stream.Collectors.joining;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.codegraph.TaskCodeResolveTool;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.TokenEstimator;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.maven.TaskMavenKnowledgeTool;
import io.yupiik.ia.agent.core.optimize.AfterToolExecutionEvent;
import io.yupiik.ia.agent.core.optimize.BeforeToolExecutionEvent;
import io.yupiik.ia.agent.core.optimize.CommandOutputPostProcessor;
import io.yupiik.ia.agent.core.optimize.OutputProcessor;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.ToolExecutionPrepare;
import io.yupiik.ia.agent.core.tools.builtin.ApplyPatchTool;
import io.yupiik.ia.agent.core.tools.builtin.ArtifactOutputTool;
import io.yupiik.ia.agent.core.tools.builtin.AskUserTool;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.EditFileTool;
import io.yupiik.ia.agent.core.tools.builtin.GlobTool;
import io.yupiik.ia.agent.core.tools.builtin.GrepTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.ManageContextTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.SandboxAccessTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.tools.builtin.WebFetchTool;
import io.yupiik.ia.agent.core.tools.builtin.WebSearchTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteTodoTool;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;

@ApplicationScoped
public class ToolExecutionService {
    private static final Logger LOGGER = Logger.getLogger(ToolExecutionService.class.getName());

    private final CodingAgentConfiguration configuration;
    private final EventSender emitter;
    private final List<OutputProcessor> processors;
    private final CommandOutputPostProcessor commandOutput;
    private final String subagentId;
    private final String subagentName;
    private final List<EmbeddedTool> controllerTools;

    public ToolExecutionService(
            final CodingAgentConfiguration configuration,
            final EventSender emitter,
            final List<OutputProcessor> processors,
            final CommandOutputPostProcessor commandOutput) {
        this(configuration, emitter, processors, commandOutput, null, null);
    }

    public ToolExecutionService(
            final CodingAgentConfiguration configuration,
            final EventSender emitter,
            final List<OutputProcessor> processors) {
        this(configuration, emitter, processors, null, null, null);
    }

    protected ToolExecutionService(
            final CodingAgentConfiguration configuration,
            final EventSender emitter,
            final List<OutputProcessor> processors,
            final CommandOutputPostProcessor commandOutput,
            final String subagentId,
            final String subagentName) {
        this(configuration, emitter, processors, commandOutput, subagentId, subagentName, List.of());
    }

    private ToolExecutionService(
            final CodingAgentConfiguration configuration,
            final EventSender emitter,
            final List<OutputProcessor> processors,
            final CommandOutputPostProcessor commandOutput,
            final String subagentId,
            final String subagentName,
            final List<EmbeddedTool> controllerTools) {
        this.configuration = configuration;
        this.emitter = emitter;
        this.processors = processors;
        // single defaulting point: an injected instance is used as-is, a hand-wired or
        // test construction without one falls back to a fresh stateless processor
        this.commandOutput = commandOutput == null ? new CommandOutputPostProcessor() : commandOutput;
        this.subagentId = subagentId;
        this.subagentName = subagentName;
        this.controllerTools = List.copyOf(controllerTools);
    }

    /** Isolated dispatch wrapper; reservations precede even denied task-policy attempts. */
    public ToolExecutionService withTaskReservation(final Runnable reservation) {
        return withTaskReservation(reservation, null);
    }

    /** The owned runtime explicitly binds the same evidence to every dispatched tool context. */
    public ToolExecutionService withTaskReservation(final Runnable reservation, final TaskToolEvidence evidence) {
        return withTaskReservation(reservation, evidence, () -> {});
    }

    /** Trusted per-dispatch admission after consent and preparation, not a preflight check.
     * Returning admits exactly the following invocation; release state locks before returning.
     * Configuration revocation does not retroactively cancel admitted in-flight invocations.
     */
    public ToolExecutionService withTaskReservation(
            final Runnable reservation, final TaskToolEvidence evidence, final Runnable admission) {
        return withTaskReservation(reservation, evidence, admission, List.of());
    }

    /** Explicit foreground controller binding, never inherited by ordinary reservation wrappers. */
    public ToolExecutionService withTaskReservation(
            final Runnable reservation,
            final TaskToolEvidence evidence,
            final Runnable admission,
            final List<EmbeddedTool> controllerTools) {
        Objects.requireNonNull(reservation);
        Objects.requireNonNull(admission);
        return new ToolExecutionService(
                configuration, emitter, processors, commandOutput, subagentId, subagentName, controllerTools) {
            @Override
            public void beforeAttempt() {
                reservation.run();
            }

            @Override
            protected void admitDispatch() {
                admission.run();
            }

            @Override
            public ToolResult execute(
                    final EmbeddedTool tool, final Map<String, Object> args, final ToolContext context) {
                return super.execute(tool, args, evidence == null ? context : context.withTaskToolEvidence(evidence));
            }
        };
    }

    /** Called before lookup, argument parsing and consent, including denied/unknown attempts. */
    public void beforeAttempt() {}

    /** Final trusted dispatch hook. Never called by beforeAttempt or preparation observers. */
    protected void admitDispatch() {}

    /**
     * Executes a tool with the session context of the running turn: timing events are tagged with
     * that session (and subagent, when any) and the output-optimization notices are reported through
     * the context's own status reporter so they land in the tab that owns the turn.
     */
    public ToolResult execute(final EmbeddedTool tool, final Map<String, Object> args, final ToolContext context) {
        final var ctx = Objects.requireNonNull(context, "context");
        final var task = ctx.sandbox().taskPolicy();
        final var controller = task != null
                && ctx.subagentId() == null
                && ctx.subagentName() == null
                && task.mode() == AgentMode.BUILD
                && task.tools().contains(tool.name())
                && controllerTools.stream().anyMatch(bound -> bound == tool);
        if (task != null) {
            try {
                ctx.sandbox().checkActive();
            } catch (final SecurityException | IllegalStateException denied) {
                return ToolResult.error(denied.getMessage());
            }
            if (!controller && !admittedTaskTool(tool, task)) {
                return ToolResult.error("Task sandbox denied [" + task.scopeId() + ", tool-ceiling]: " + tool.name());
            }
            if (ctx.permissions() == null) {
                return ToolResult.error("Task sandbox requires bound task permission state");
            }
            final var decision = ctx.permissions().check(tool.name(), tool.category(), args, tool.readonly());
            if (!decision.allowed()) {
                return ToolResult.error(
                        "Task sandbox denied [" + task.scopeId() + ", permission]: " + decision.reason());
            }
        }
        if (ctx.sandbox().enabled() && !controller && !sandboxAdapted(tool) && !trustedIntegration(tool)) {
            return ToolResult.error("Sandbox restriction: tool '" + tool.name() + "' is not sandbox-adapted. "
                    + "ACP/client and extension tools require additional trust, not filesystem confinement; "
                    + "they require an exact opt-in in trusted global sandbox.trustedIntegrations ("
                    + integrationId(tool) + "). Trust is NOT confinement and is not granted by sandbox_access. "
                    + "Filesystem/network grants and normal tool approvals do not bypass this restriction.");
        }
        final var optimize = configuration.optimize();
        final var optimizeThis = optimize.enabled() && !commandOutput.isDisabled(optimize, List.of(tool.name()));
        if (optimizeThis) {
            try {
                emitter.emit(new BeforeToolExecutionEvent(
                        tool.name(), args, ctx.sessionId(), ctx.subagentId(), ctx.subagentName()));
            } catch (final RuntimeException e) {
                // an optimization/observability observer must not abort the tool or leave a running card open
                LOGGER.warning("before-tool execution event observer failed");
            }
        }
        final var startNanos = System.nanoTime();
        ToolResult result;
        try {
            // secret redaction: restore provenance fakes in the tool args back to the real values
            // right before execution so commands that need a credential still work (the provider
            // never saw the real value). Only registry-tracked fakes are restored.
            emitter.emit(new ToolExecutionPrepare(tool.name(), args, ctx.sessionId()));
            admitDispatch();
            result = ctx.taskToolEvidence() == null
                    ? tool.execute(args, ctx)
                    : ctx.taskToolEvidence().execute(tool, args, ctx);
        } catch (final RuntimeException failure) {
            final var e = ToolDiagnosticException.fromFailure(tool.name(), failure);
            result = ToolResult.error(e.getMessage());
            try {
                emitter.emit(new AgentEvent.ToolDiagnostic(
                        tool.name(),
                        e.detail(),
                        ctx.ordinal(),
                        ctx.sessionId(),
                        ctx.subagentId(),
                        ctx.subagentName(),
                        ctx.projectDir()));
            } catch (final RuntimeException ignored) {
                // UI observers must never leak diagnostics through logs or change the tool result.
            }
        }
        final var durationMs = (System.nanoTime() - startNanos) / 1_000_000;
        if (!result.fileMutations().isEmpty()) {
            try {
                emitter.emit(new AgentEvent.ToolFilesChanged(
                        tool.name(),
                        result.fileMutations(),
                        ctx.ordinal(),
                        ctx.sessionId(),
                        ctx.subagentId(),
                        ctx.subagentName(),
                        ctx.projectDir()));
            } catch (final RuntimeException observerFailure) {
                // Mutation already completed. Never log observer diagnostics containing file data or
                // credentials, or turn a completed write into a failed tool result.
                LOGGER.warning("file-mutation event observer failed");
            }
        }
        var output = result.output();
        if (result.success() && optimizeThis) {
            output = optimizeOutput(tool, args, output, ctx);
        }
        if (optimizeThis) {
            try {
                emitter.emit(new AfterToolExecutionEvent(
                        tool.name(),
                        result.success(),
                        output,
                        ctx.sessionId(),
                        ctx.subagentId(),
                        ctx.subagentName(),
                        args,
                        ctx.projectDir()));
            } catch (final RuntimeException e) {
                // a ToolUsePost hook (or any other after-tool observer) failing must never lose the tool result:
                // the outcome is still returned to the caller so the card can close normally.
                LOGGER.warning("after-tool execution event observer failed");
            }
        }
        try {
            emitter.emit(new AgentEvent.ToolTimingEvent(
                    tool.name(),
                    durationMs,
                    durationMs,
                    false,
                    ctx.sessionId(),
                    ctx.subagentId(),
                    ctx.subagentName(),
                    ctx.projectDir()));
        } catch (final RuntimeException e) {
            // a timing/statistics observer failing is non-fatal for the tool itself (it already ran to completion)
            LOGGER.warning("tool timing event observer failed");
        }
        // preserve the tri-state (OK/PENDING/ERROR) so a PENDING result is not collapsed to ERROR:
        // use the status-preserving copy rather than the legacy boolean constructor.
        return new ToolResult(result.status(), output, result.fileMutations(), result.customCompleted());
    }

    /** Positive implementation allowlist: tool names, READ category and readonly are not security claims. */
    public static boolean admittedTaskTool(final EmbeddedTool tool, final TaskSandboxPolicy task) {
        return task.tools().contains(tool.name())
                && (controllerCustomToolProxy(tool)
                        || Set.of(
                                        ArtifactOutputTool.class,
                                        ReadFileTool.class,
                                        WriteFileTool.class,
                                        EditFileTool.class,
                                        ApplyPatchTool.class,
                                        GlobTool.class,
                                        GrepTool.class,
                                        TaskCodeResolveTool.class,
                                        TaskMavenKnowledgeTool.class,
                                        BashTool.class,
                                        WebFetchTool.class,
                                        WebSearchTool.class,
                                        WriteTodoTool.class,
                                        ManageContextTool.class,
                                        SpawnSubagentTool.class,
                                        ListSubagentOptionsTool.class,
                                        CheckSubagentsTool.class)
                                .stream()
                                .anyMatch(type -> builtinIdentity(tool.getClass(), type)))
                && !(tool instanceof AskUserTool)
                && !(tool instanceof SandboxAccessTool)
                && (task.mode() != AgentMode.PLAN
                        || !(tool instanceof ArtifactOutputTool
                                || tool instanceof BashTool
                                || tool instanceof WriteFileTool
                                || tool instanceof EditFileTool
                                || tool instanceof ApplyPatchTool
                                || (controllerCustomToolProxy(tool) && !tool.readonly())));
    }

    // Core cannot depend on the optional Bestie module. Only its final adapter in the
    // application loader is admitted; arbitrary extensions and local executables are not.
    static boolean builtinIdentity(final Class<?> actual, final Class<?> builtin) {
        return actual == builtin
                || (actual.getSuperclass() == builtin
                        && actual.getClassLoader() == builtin.getClassLoader()
                        && actual.getName().equals(builtin.getName() + "$FusionSubclass"));
    }

    private static boolean controllerCustomToolProxy(final EmbeddedTool tool) {
        return tool.getClass().getClassLoader() == ToolExecutionService.class.getClassLoader()
                && tool.getClass().getName().equals("io.yupiik.ia.agent.bestie.runtime.BestieCustomToolProxy");
    }

    private static boolean sandboxAdapted(final EmbeddedTool tool) {
        return tool.getClass() == ArtifactOutputTool.class
                || tool.getClass() == TaskCodeResolveTool.class
                || tool.getClass() == TaskMavenKnowledgeTool.class
                || tool instanceof ReadFileTool
                || tool instanceof WriteFileTool
                || tool instanceof EditFileTool
                || tool instanceof ApplyPatchTool
                || tool instanceof GlobTool
                || tool instanceof GrepTool
                || tool instanceof SandboxAccessTool
                || tool instanceof BashTool
                || tool instanceof WebFetchTool
                || tool instanceof WebSearchTool
                || tool instanceof AskUserTool
                || tool instanceof WriteTodoTool
                || tool instanceof ManageContextTool
                || tool instanceof SpawnSubagentTool
                || tool instanceof ListSubagentOptionsTool
                || tool instanceof CheckSubagentsTool;
    }

    private boolean trustedIntegration(final EmbeddedTool tool) {
        if (tool instanceof SandboxIntegration integration) {
            final var id = integration.sandboxIntegrationId();
            if (id != null && (id.startsWith("mcp:") || id.startsWith("client-mcp:"))) {
                // MCP is an operator/client-selected trusted integration, not a confined implementation.
                return true;
            }
        }
        final var sandbox = configuration.sandbox();
        return sandbox != null
                && sandbox.trustedIntegrations() != null
                && sandbox.trustedIntegrations().contains(integrationId(tool));
    }

    private static String integrationId(final EmbeddedTool tool) {
        return tool instanceof SandboxIntegration integration
                ? integration.sandboxIntegrationId()
                : "java:" + tool.getClass().getName();
    }

    private String optimizeOutput(
            final EmbeddedTool tool, final Map<String, Object> args, final String output, final ToolContext context) {
        final var reporter = context.statusReporter();
        final var command = args.get("command") instanceof String s ? s : tool.name();
        final var optimize = configuration.optimize();
        // Peek through a leading wrapper (sudo, timeout 120, env VAR=.., command, sh -c ...) so the
        // command head matchers see the inner command: `timeout 120 mvn ...` is optimized as `mvn ...`.
        final var effective = optimize.skipCommandWrapper()
                ? commandOutput.unwrapCommandWrapper(command).orElse(command)
                : command;
        final var minReduction = Math.max(0, Math.min(100, optimize.minReductionPercent()));
        final var sorted = processors.stream()
                .filter(p -> p.appliesToTool(tool.name()))
                .sorted(Comparator.comparingInt(OutputProcessor::order))
                .toList();
        for (final var processor : sorted) {
            if (commandOutput.isDisabled(optimize, processor.names())) {
                continue;
            }
            try {
                if (processor.supports(effective)) {
                    final var processed =
                            processor.process(effective, output.lines()).collect(joining("\n"));
                    // only accept a meaningful reduction: tiny wins are noise, not optimization
                    if (processed.length() * 100L <= output.length() * (100L - minReduction)) {
                        final var originalTokens = TokenEstimator.estimate(output);
                        final var processedTokens = TokenEstimator.estimate(processed);
                        if (reporter != null) {
                            reporter.report("output optimized by " + processor.displayName() + " (" + originalTokens
                                    + " -> " + processedTokens + " estimated tokens)");
                        }
                        if (context.usage() != null) {
                            context.usage()
                                    .recordOptimization(
                                            output.length(), processed.length(), originalTokens - processedTokens);
                        }
                        return processed;
                    }
                    // Try the next processor when this reduction is below the threshold.
                }
            } catch (final RuntimeException e) {
                // this processor failed: fall through to the next candidate
            }
        }
        return output;
    }
}
