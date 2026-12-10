/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools;

import io.yupiik.ia.agent.core.codegraph.TaskCodeResolveTool;
import io.yupiik.ia.agent.core.maven.TaskMavenKnowledgeTool;
import io.yupiik.ia.agent.core.sandbox.LinuxSandbox;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.tools.builtin.ApplyPatchTool;
import io.yupiik.ia.agent.core.tools.builtin.ArtifactOutputTool;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.EditFileTool;
import io.yupiik.ia.agent.core.tools.builtin.GlobTool;
import io.yupiik.ia.agent.core.tools.builtin.GrepTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
import io.yupiik.ia.agent.core.tools.custom.CustomExecutableTool;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Explicit, single-runtime evidence for calls routed through ToolExecutionService.
 * The ToolContext binding is immutable; this owner-local accumulator has no ambient lookup or reset.
 * It grants no permission and is not evidence for calls made without that binding.
 *
 * <p>Exact synchronous Java file implementations qualify for local completion. The exact artifact
 * output implementation qualifies only for callback return and requires independent controller receipts.
 * Exact successful child-control returns qualify only for local control-boundary completion when
 * explicitly bound to child execution in a mandatory canonical task turn. They neither prove descendant
 * termination nor retire descendant effect debt; the owner must separately drain child resources and
 * retain child tool operations on its reserved execution service and evidence.
 * Subclasses (including DI proxies),
 * extensions, unqualified subprocesses, HTTP and other delegation retain effect debt even on OK: returning does not
 * prove their external effects have ended. Non-OK mutable results and abrupt local exits retain debt,
 * including when a multi-file operation reports some completed mutations. Exact read-only returns
 * do not establish mutations. Mediated callback failures are recorded separately and require the
 * controller's independent effect receipts. Output text and mutation
 * lists never establish completion. An exact custom adapter can qualify only its own successful,
 * uncancelled synchronous simple-json invocation. The Bestie proxy uses controller-accepted
 * results, independently checked against durable receipts at completion.
 * No paths, arguments, output or exception details are retained.</p>
 *
 * <p>Exact Bash can retire only its own zero-exit synchronous operation with the bundled Linux
 * command owner's offline or identity-bound mediated Git local namespace-and-cleanup receipt.
 * Git bridge effects require independent controller evidence, not this local receipt.
 * Neither Bash's OK status (also used for
 * nonzero exits) nor a body return is such a receipt. This never clears prior operation debt.</p>
 *
 * <p>This is not a whole-task termination receipt. The owner must also account for dispatchers,
 * resources, providers, descendants and any effects outside this boundary.</p>
 */
public final class TaskToolEvidence implements AutoCloseable {
    private static final ScopedValue<CommandReceipt> COMMAND_RECEIPT = ScopedValue.newInstance();

    private static final class CommandReceipt {
        private final ToolContext context;
        private final Thread owner = Thread.currentThread();
        private boolean completed;

        private CommandReceipt(final ToolContext context) {
            this.context = context;
        }
    }

    /** Observe the sandbox-owned handle on the executing Bash stack, after successful cleanup. */
    public static void recordBashCompletion(final ToolContext context, final Sandbox.Command command) {
        if (!COMMAND_RECEIPT.isBound()) {
            return;
        }
        final var receipt = COMMAND_RECEIPT.get();
        if (receipt.owner != Thread.currentThread()
                || receipt.context != context
                || context.sandbox().getClass() != SessionSandbox.class) {
            return;
        }
        final var policy = context.sandbox().taskPolicy();
        receipt.completed = policy != null
                && policy.credentials().isEmpty()
                && (LinuxSandbox.completedOfflineEffects(command)
                        || LinuxSandbox.completedMediatedGitLocalEffects(command, policy.git()));
    }

    private final ReentrantLock lock = new ReentrantLock();
    private boolean closed;
    private long entered;
    private long active;
    private long returned;
    private long abrupt;
    private long completedLocalWrites;
    private long unresolvedEffects;
    private long mediatedCallbackFailures;

    /**
     * Actual invocation boundary, used after admission and preparation by ToolExecutionService.
     * There is deliberately no public enter/exit receipt that a cancelled Future can release.
     * The lock is never held while the body runs. Closing concurrently fences later admissions,
     * but does not interrupt, await, or pretend to complete any admitted body.
     */
    public ToolResult execute(final EmbeddedTool tool, final Map<String, Object> args, final ToolContext context) {
        Objects.requireNonNull(tool, "tool");
        if (context.taskToolEvidence() != this) {
            throw new IllegalArgumentException("Tool context does not bind this execution evidence");
        }
        final var type = tool.getClass();
        final var localWrite =
                type == WriteFileTool.class || type == EditFileTool.class || type == ApplyPatchTool.class;
        final var localRead = type == ReadFileTool.class
                || type == GlobTool.class
                || type == GrepTool.class
                || type == TaskCodeResolveTool.class
                || type == TaskMavenKnowledgeTool.class;
        // This certifies only callback return. The owner MUST separately validate the controller's
        // publication receipt; it is never proof that a remote publication completed.
        final var mediatedOutput = type == ArtifactOutputTool.class;
        final var localChildControl = (type == SpawnSubagentTool.class
                        || type == CheckSubagentsTool.class
                        || type == ListSubagentOptionsTool.class)
                && context.subagentExecution() != null
                && context.knowledgeSelection().canonicalRequired()
                && context.knowledgeSelection().access().requiresExplicitTurn()
                && context.knowledgeTurn() != null;
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Task tool execution evidence is closed");
            }
            entered++;
            active++;
        } finally {
            lock.unlock();
        }

        var didReturn = false;
        var completed = false;
        try {
            final var localCommand =
                    new CommandReceipt(ToolExecutionService.builtinIdentity(type, BashTool.class) ? context : null);
            // Mask any enclosing invocation even when this invocation is not Bash.
            final var result = ScopedValue.where(COMMAND_RECEIPT, localCommand).call(() -> tool.execute(args, context));
            didReturn = true;
            // Metadata alone is not authority: arbitrary tools cannot manufacture a completion receipt.
            // Core cannot depend on the optional Bestie module. Match its final adapter in our loader.
            final var custom = type == CustomExecutableTool.class
                    || type.getClassLoader() == TaskToolEvidence.class.getClassLoader()
                            && type.getName().equals("io.yupiik.ia.agent.bestie.runtime.BestieCustomToolProxy");
            final var customCompleted = custom
                    && result != null
                    && result.success()
                    && result.customCompleted()
                    && !context.isCancelled()
                    && !context.isCallCancelled()
                    && !Thread.currentThread().isInterrupted();
            completed = result != null
                    && (localRead
                            || mediatedOutput
                            || customCompleted
                            || result.success()
                                    && (localWrite
                                            || localChildControl
                                            || localCommand.completed
                                                    && !context.isCancelled()
                                                    && !context.isCallCancelled()
                                                    && !Thread.currentThread().isInterrupted()));
            return result;
        } finally {
            // Only the executing stack can retire active work, including on Error. A throw is not
            // a successful return and leaves irreversible ambiguous-effect debt.
            lock.lock();
            try {
                active--;
                if (didReturn) {
                    returned++;
                } else {
                    abrupt++;
                }
                if (mediatedOutput && !completed) {
                    // Only the controller can distinguish a definite denial from an uncertain commit.
                    // Preserve this observation separately; callers must require its effect receipt.
                    mediatedCallbackFailures++;
                } else if (!completed) {
                    unresolvedEffects++;
                } else if (localWrite) {
                    completedLocalWrites++;
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /** Nonblocking, idempotent admission fence; does not clear active execution or effect debt. */
    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
        } finally {
            lock.unlock();
        }
    }

    /** Immutable, internally consistent observation; no mutable execution handles escape. */
    public Snapshot snapshot() {
        lock.lock();
        try {
            return new Snapshot(
                    closed,
                    entered,
                    active,
                    returned,
                    abrupt,
                    completedLocalWrites,
                    unresolvedEffects,
                    mediatedCallbackFailures);
        } finally {
            lock.unlock();
        }
    }

    public record Snapshot(
            boolean closed,
            long entered,
            long active,
            long returned,
            long abrupt,
            long completedLocalWrites,
            long unresolvedEffects,
            long mediatedCallbackFailures) {
        /** Only this fenced invocation boundary is drained, never remote or whole-task work. */
        public boolean drained() {
            return executionStopped() && unresolvedEffects == 0;
        }

        /** Local body termination and effect certainty are independent observations. */
        public boolean executionStopped() {
            return closed && active == 0;
        }
    }
}
