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
package io.yupiik.ia.agent.core.shell;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.cli.CliDiffRenderer;
import io.yupiik.ia.agent.core.cli.MarkdownColorizer;
import io.yupiik.ia.agent.core.cli.ToolPresenter;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/**
 * Headless frontend of the {@code run} command. Discrete events (tool
 * lifecycle, notices, errors) go through {@code java.util.logging} so levels
 * and inline formatting are handled by the log manager (yupiik-logging-jul);
 * the two continuous streams stay raw - the answer on stdout (it is the
 * command product) and the reasoning stream on stderr when enabled.
 */
public class RunShellFrontend implements ShellFrontend {
    // Intentionally spans turns/replays: children can finish after the parent's turn ends.
    private final SubagentLifecycle subagentLifecycle = new SubagentLifecycle();
    private final Stdout stdout;
    private final Stderr stderr;

    private static final Logger LOGGER = Logger.getLogger(RunShellFrontend.class.getName());
    private static final ReentrantLock FORMATTER_LOCK = new ReentrantLock();

    private final boolean showThinking;
    private final ToolOutputVisibility showToolOutput;
    private final ToolPresenter presenter;
    private final ToolInvocations toolCalls = new ToolInvocations();
    private boolean stderrNeedsNewline;
    private SubagentOutputMode subagentOutput = SubagentOutputMode.SEPARATE;
    private final SubagentFeedbackBuffer childFeedback =
            new SubagentFeedbackBuffer(this::feedbackPrefix, this::renderChildBlock);
    private final InlineSubagentTools inlineTools = new InlineSubagentTools(this::renderInlineTool);
    private final MarkdownColorizer plainDiff = new MarkdownColorizer(false);
    private BiFunction<String, String, String> diffRedactor = (text, session) -> text;

    /** Binds the owning runtime's redaction boundary for execution-time file diffs. */
    public synchronized void diffRedactor(final BiFunction<String, String, String> redactor) {
        diffRedactor = Objects.requireNonNull(redactor, "redactor");
    }

    /** Command-local presentation; never reads the global TUI/web activity limit. */
    public synchronized void subagentOutput(final SubagentOutputMode mode) {
        childFeedback.flushAll();
        inlineTools.drain(call -> true);
        subagentOutput = Objects.requireNonNull(mode, "mode");
    }

    private void renderChildBlock(final SubagentFeedbackBuffer.Block block) {
        ensureStderrNewline();
        log(
                Level.INFO,
                subagentPrefix(block.event()) + block.label() + block.kind() + ":\n" + block.text(),
                block.at());
    }

    private void renderInlineTool(final InlineSubagentTools.Block block) {
        ensureStderrNewline();
        final var message = "[" + block.name() + "] " + block.text();
        if (block.displayOnly()) {
            // Execution-time file content and private diagnostics must not enter JUL handlers.
            stderr.stream().println(message);
        } else {
            log(block.warning() ? Level.WARNING : Level.INFO, message);
        }
    }

    private List<String> renderInlineDiff(final List<String> lines, final String language) {
        return CliDiffRenderer.render(lines, language, DiffViewMode.SIMPLE, 120, false, plainDiff);
    }

    private volatile BiFunction<AgentEvent, Long, String> eventFeedbackLabel;

    /** Labels discrete feedback logs only; the stdout product remains raw. */
    public void eventFeedbackLabel(final BiFunction<AgentEvent, Long, String> renderer) {
        eventFeedbackLabel = renderer;
    }

    private String feedbackPrefix(final AgentEvent event, final Long at) {
        final var renderer = eventFeedbackLabel;
        final var label = renderer == null ? "" : renderer.apply(event, at);
        return label.isBlank() ? "" : label + " ";
    }
    /**
     * Actor owning the open (newline-less) stderr line, {@code null} when none:
     * a spawned sub-agent streams on its own thread while the parent turn keeps
     * going, so a thought delta from a different actor must not be appended to
     * the line the current one left mid-thought.
     */
    private String stderrLineOwner;

    public RunShellFrontend(
            final boolean showThinking,
            final ToolOutputVisibility showToolOutput,
            final ToolPresenter presenter,
            final Stdout stdout,
            final Stderr stderr) {
        this.stdout = stdout;
        this.stderr = stderr;
        this.presenter = presenter;
        this.showThinking = showThinking;
        this.showToolOutput = showToolOutput;
    }

    @Override
    public synchronized void status(final String message) {
        ensureStderrNewline();
        LOGGER.info(message);
    }

    @Override
    public synchronized void notice(final AgentEvent.Notice.Level level, final String message) {
        ensureStderrNewline();
        log(
                switch (level) {
                    case ERROR -> Level.SEVERE;
                    case WARN -> Level.WARNING;
                    case INFO -> Level.INFO;
                },
                message);
    }

    @Override
    public void transcript(final String markdown) {
        stdout.stream().print(markdown);
    }

    @Override
    public synchronized void error(final String message) {
        ensureStderrNewline();
        LOGGER.severe(message);
    }

    @Override
    public void showThinking(final boolean value) {
        // fixed by the run configuration
    }

    @Override
    public void showToolOutput(final ToolOutputVisibility value) {
        // fixed by the run configuration
    }

    @Override
    public synchronized Consumer<AgentEvent> bindSession(final String sessionId) {
        childFeedback.flushAll();
        inlineTools.drain(call -> true);
        subagentLifecycle.reset();
        final var generation = subagentLifecycle.generation();
        return event -> {
            synchronized (this) {
                if (generation == subagentLifecycle.generation() && sessionId.equals(event.sessionId())) {
                    onEvent(event);
                }
            }
        };
    }

    /** Releases a session's lifecycle tuples and fences future late events for it. */
    @Override
    public synchronized void disposeSession(final String sessionId) {
        childFeedback.flushSession(sessionId);
        inlineTools.drain(call -> sessionId.equals(call.session()));
        subagentLifecycle.disposeSession(sessionId);
    }

    @Override
    public synchronized void onEvent(final AgentEvent event) {
        if (!subagentLifecycle.accept(event)) {
            return;
        }
        final var inline = subagentOutput == SubagentOutputMode.INLINE;
        if (subagentOutput != SubagentOutputMode.SEPARATE && childFeedback.accept(event, showThinking, inline)) {
            return;
        }
        if (inline && inlineTools.accept(event, showToolOutput, presenter, diffRedactor, this::renderInlineDiff)) {
            return;
        }
        final var prefix = subagentPrefix(event);
        if (event instanceof AgentEvent.SubagentInvocationChanged changed) {
            ensureStderrNewline();
            log(
                    "failed".equals(changed.state()) ? Level.WARNING : Level.INFO,
                    prefix + feedbackPrefix(event, changed.occurredAt()) + "[subagent] " + changed.state()
                            + " (invocation " + changed.invocation()
                            + ", " + (changed.resumable() ? "resumable" : "not resumable") + ")"
                            + (changed.summary() == null
                                    ? ""
                                    : ": " + ConversationTranscript.firstLine(changed.summary())),
                    changed.occurredAt());
        } else if (event instanceof AgentEvent.SubagentCompleted completed && (inline || eventFeedbackLabel != null)) {
            ensureStderrNewline();
            log(
                    completed.success() || completed.cancelled() ? Level.INFO : Level.WARNING,
                    prefix + feedbackPrefix(event, completed.occurredAt()) + "[subagent] "
                            + (completed.success() ? "completed" : completed.cancelled() ? "cancelled" : "failed")
                            + (completed.summary() == null
                                    ? ""
                                    : ": " + ConversationTranscript.firstLine(completed.summary())),
                    completed.occurredAt());
        } else if (event instanceof AgentEvent.FeedbackStarted started) {
            if ("text".equals(started.kind()) || showThinking) {
                ensureStderrNewline();
                log(
                        Level.INFO,
                        prefix + feedbackPrefix(event, started.startedAt()) + started.kind() + " response started",
                        started.startedAt());
            }
        } else if (event instanceof final AgentEvent.TextDelta t) {
            if (t.subagentId() == null) {
                stdout.stream().print(t.delta());
            } else {
                // Child answers are diagnostics, never part of the command's stdout product.
                ensureStderrNewline();
                log(Level.INFO, prefix + t.delta());
            }
        } else if (event instanceof final AgentEvent.ThinkingDelta t) {
            if (showThinking && t.subagentId() != null) {
                ensureStderrNewline();
                log(Level.INFO, prefix + t.delta());
            } else if (showThinking) {
                // a second voice must not splice into the line the current one left
                // open: close it so both thoughts stay readable
                if (stderrNeedsNewline && !Objects.equals(stderrLineOwner, t.subagentId())) {
                    ensureStderrNewline();
                }
                stderr.stream().print(prefix + t.delta());
                stderrNeedsNewline = !t.delta().endsWith("\n");
                stderrLineOwner = t.subagentId();
            }
        } else if (event instanceof final AgentEvent.ToolStarted t) {
            final var call = toolCalls.start(t);
            if (showToolOutput != ToolOutputVisibility.HIDDEN) {
                ensureStderrNewline();
                LOGGER.info(prefix + call.header() + " started" + call.summary(presenter, showToolOutput));
                if (showToolOutput.shown()) {
                    for (final var line : presenter.request(t.name(), t.args(), Integer.MAX_VALUE)) {
                        LOGGER.info(prefix + "  request: " + line);
                    }
                }
            }
        } else if (event instanceof final AgentEvent.ToolStream t) {
            final var call = toolCalls.find(t.name(), t.ordinal(), t.sessionId(), t.subagentId());
            if (showToolOutput.shown()) {
                ensureStderrNewline();
                for (final var line : call.append(t.fragment())) {
                    LOGGER.info(prefix + call.header() + " output: " + line);
                }
            }
        } else if (event instanceof final AgentEvent.ToolDiagnostic t) {
            ensureStderrNewline();
            final var call = toolCalls.find(t.name(), t.ordinal(), t.sessionId(), t.subagentId());
            // Private display data: bypass JUL and never append to the call's output buffer.
            stderr.stream().println(prefix + call.header() + " diagnostic:\n" + t.detail());
        } else if (event instanceof final AgentEvent.ToolFinished t) {
            final var call = toolCalls.find(t.name(), t.ordinal(), t.sessionId(), t.subagentId());
            final var failure = !t.success() && !t.pending();
            final var execution = t.pending() ? "" : presenter.executionDiagnostic(t.name(), t.output());
            try {
                if (showToolOutput != ToolOutputVisibility.HIDDEN || failure || !execution.isEmpty()) {
                    ensureStderrNewline();
                    if (showToolOutput.shown()) {
                        final var rest = call.flush();
                        if (!rest.isEmpty()) {
                            LOGGER.info(prefix + call.header() + " output: " + rest);
                        }
                    }
                    final var state = t.pending() ? "pending" : t.success() ? "done" : "failed";
                    final var level = !t.success() && !t.pending() ? Level.WARNING : Level.INFO;
                    if (showToolOutput != ToolOutputVisibility.HIDDEN || failure) {
                        log(level, prefix + call.header() + " " + state);
                    }
                    if (!execution.isEmpty()) {
                        log(Level.WARNING, prefix + call.header() + " " + execution);
                    }
                    if (showToolOutput.shown() || failure) {
                        final var remaining = call.remaining(t.output());
                        if (!remaining.isEmpty()) {
                            log(level, prefix + call.header() + " result:\n" + remaining);
                        }
                    }
                }
            } finally {
                toolCalls.remove(call);
            }
        } else if (event instanceof final AgentEvent.Compacted c) {
            ensureStderrNewline();
            final var tokens = c.tokens();
            final var shrink =
                    MetricsFormat.shrink(tokens == null ? 0 : tokens.before(), tokens == null ? 0 : tokens.after());
            LOGGER.info(() -> prefix + "context " + String.join(", ", c.kinds()) + " applied ("
                    + c.mode().toLowerCase(Locale.ROOT) + ")" + (shrink.isEmpty() ? "" : ", " + shrink));
        } else if (event
                instanceof
                AgentEvent.Notice(
                        var level,
                        String message,
                        var finishReason,
                        String sessionId,
                        String subagentId,
                        String subagentName,
                        Throwable cause,
                        var compaction,
                        var _)) {
            notice(level, prefix + message);
        } else if (event
                instanceof
                AgentEvent.Pause(
                        AgentEvent.Pause.Kind kind,
                        String message,
                        long durationMs,
                        String sessionId,
                        String subagentId,
                        String subagentName,
                        var _)) {
            if (kind.notification()) {
                log(kind == AgentEvent.Pause.Kind.RETRY ? Level.WARNING : Level.INFO, prefix + message);
            }
        } else if (event
                instanceof
                AgentEvent.Status(String message, String sessionId, String subagentId, String subagentName, var _)) {
            status(prefix + message);
        } else if (event
                instanceof
                AgentEvent.Error(String message, String sessionId, String subagentId, String subagentName, var _)) {
            error(prefix + message);
        }
    }

    @Override
    public synchronized void endTurn() {
        childFeedback.flushAvailable();
        inlineTools.flushAvailable();
        if (showToolOutput.shown()) {
            for (final var call : toolCalls.active()) {
                final var rest = call.flush();
                if (!rest.isEmpty()) {
                    ensureStderrNewline();
                    LOGGER.info(call.header() + " output: " + rest);
                }
            }
        }
        ensureStderrNewline();
    }

    private void log(final Level level, final String message) {
        LOGGER.log(level, message);
    }

    private void log(final Level level, final String message, final Long at) {
        final var record =
                eventFeedbackLabel == null ? new LogRecord(level, message) : new LabeledFeedbackRecord(level, message);
        if (at != null) {
            record.setInstant(Instant.ofEpochMilli(at));
        }
        record.setLoggerName(LOGGER.getName());
        if (eventFeedbackLabel != null) {
            configureFeedbackFormatters();
        }
        LOGGER.log(record);
    }

    // Keep JUL records (including their original time) available to file/telemetry handlers.
    // Only the stock presentation of labeled records omits its redundant wall-clock prefix.
    private static void configureFeedbackFormatters() {
        if (System.getProperty("java.util.logging.config.file") != null
                || System.getProperty("java.util.logging.config.class") != null) {
            return;
        }
        FORMATTER_LOCK.lock();
        try {
            for (Logger logger = LOGGER;
                    logger != null;
                    logger = logger.getUseParentHandlers() ? logger.getParent() : null) {
                for (final var handler : logger.getHandlers()) {
                    final var formatter = handler.getFormatter();
                    if (formatter != null
                            && (formatter.getClass() == SimpleFormatter.class
                                    || formatter
                                            .getClass()
                                            .getName()
                                            .equals("io.yupiik.logging.jul.formatter.InlineFormatter"))) {
                        handler.setFormatter(new FeedbackFormatter(formatter));
                    }
                }
            }
        } finally {
            FORMATTER_LOCK.unlock();
        }
    }

    private static final class LabeledFeedbackRecord extends LogRecord {
        private LabeledFeedbackRecord(final Level level, final String message) {
            super(level, message);
        }
    }

    private static final class FeedbackFormatter extends Formatter {
        private final Formatter delegate;

        private FeedbackFormatter(final Formatter delegate) {
            this.delegate = delegate;
        }

        @Override
        public String format(final LogRecord record) {
            return record instanceof LabeledFeedbackRecord
                    ? formatMessage(record) + System.lineSeparator()
                    : delegate.format(record);
        }

        @Override
        public String getHead(final Handler handler) {
            return delegate.getHead(handler);
        }

        @Override
        public String getTail(final Handler handler) {
            return delegate.getTail(handler);
        }
    }

    /**
     * The reasoning stream writes to stderr without a trailing newline; before a
     * discrete event line is emitted, terminate the open thought line so tool/status
     * lines are not glued to the thinking output.
     */
    private void ensureStderrNewline() {
        if (stderrNeedsNewline) {
            stderr.stream().println();
            stderrNeedsNewline = false;
            stderrLineOwner = null;
        }
    }

    private String subagentPrefix(final AgentEvent event) {
        final var subagentId = event.subagentId();
        final var subagentName = event.subagentName();
        if (subagentId != null) {
            final var displayName =
                    subagentName != null ? subagentName : subagentId.substring(0, Math.min(8, subagentId.length()));
            return "[" + displayName + "] ";
        }
        return "";
    }
}
