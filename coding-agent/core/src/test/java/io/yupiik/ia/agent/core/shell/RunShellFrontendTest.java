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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.cli.ToolPresenter;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.tools.FileMutation;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

@ExtendWith(TestJsonMapper.class)
@ResourceLock("java.util.logging")
class RunShellFrontendTest {
    private static final Pattern PARENT_DELTA = Pattern.compile(".*P\\d+ .*");
    private static final Pattern CHILD_DELTA = Pattern.compile(".*C\\d+ .*");

    @TempDir
    private static Path eventWorkdir;

    @Test
    void inlineKeepsPrivateDiffsOutOfLogsAndTheParentProductUntouched() {
        final var frontend = new RunShellFrontend(true, ToolOutputVisibility.COLLAPSED, presenter, stdout, stderr);
        frontend.subagentOutput(SubagentOutputMode.INLINE);
        frontend.diffRedactor((text, session) -> "s".equals(session) && "secret\n".equals(text) ? "filtered" : text);
        frontend.onEvent(new AgentEvent.TextDelta("exact ", "s", eventWorkdir));
        frontend.onEvent(new AgentEvent.ThinkingDelta("parent thought", "s", eventWorkdir));
        frontend.onEvent(new AgentEvent.ThinkingDelta("child thought", "s", "a", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("child answer", "s", "a", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStarted("write", "{}", 4, "s", "a", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolFilesChanged(
                "write",
                List.of(
                        new FileMutation(
                                eventWorkdir.resolve("public.txt"),
                                FileMutation.Kind.CREATE,
                                new FileMutation.Content(null, "new line\n")),
                        new FileMutation(
                                eventWorkdir.resolve("private.txt"),
                                FileMutation.Kind.CREATE,
                                new FileMutation.Content(null, "secret\n"))),
                4,
                "s",
                "a",
                "Worker",
                eventWorkdir));
        frontend.onEvent(
                new AgentEvent.ToolDiagnostic("write", "private diagnostic", 4, "s", "a", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolFinished(
                "write", "tool content\nsecond line", true, false, 4, "s", "a", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("product", "s", eventWorkdir));
        frontend.endTurn();

        assertEquals("exact product", out.toString(StandardCharsets.UTF_8));
        assertTrue(logs.contains("INFO [Worker] thinking:\nchild thought"), logs.toString());
        assertTrue(logs.contains("INFO [Worker] text:\nchild answer"), logs.toString());
        assertTrue(logs.contains("INFO [Worker] #4 write result:\ntool content\nsecond line"), logs.toString());
        final var display = err.toString(StandardCharsets.UTF_8);
        assertTrue(display.startsWith("parent thought\n[Worker] #4 write file changes:\n"), display);
        assertTrue(display.contains("+new line"), display);
        assertTrue(display.contains("exact diff unavailable") && !display.contains("secret"), display);
        assertTrue(display.contains("[Worker] #4 write diagnostic:\nprivate diagnostic\n"), display);
        assertFalse(logs.stream().anyMatch(line -> line.contains("private diagnostic") || line.contains("+new line")));
    }

    @Test
    void groupedChildBlocksNeverInterleaveAndUseOriginalFeedbackTimes() {
        final var frontend = new RunShellFrontend(true, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
        frontend.subagentOutput(SubagentOutputMode.GROUPED);
        frontend.eventFeedbackLabel((event, at) -> "[" + at + "] model-for-" + event.subagentId());
        frontend.onEvent(new AgentEvent.FeedbackStarted("text", 1000, "s", "a", "Alpha", eventWorkdir));
        frontend.onEvent(new AgentEvent.FeedbackStarted("text", 2000, "s", "b", "Beta", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("alpha ", "s", "a", "Alpha", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("beta ", "s", "b", "Beta", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("answer", "s", "a", "Alpha", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("answer", "s", "b", "Beta", eventWorkdir));
        assertTrue(logs.isEmpty());
        frontend.onEvent(new AgentEvent.ToolStarted("read", "{}", 1, "s", "a", "Alpha", eventWorkdir));
        assertEquals(List.of("INFO [Alpha] [1000] model-for-a text:\nalpha answer"), logs);
        frontend.onEvent(new AgentEvent.TurnDone("", "s", "b", "Beta", eventWorkdir));
        assertEquals("INFO [Beta] [2000] model-for-b text:\nbeta answer", logs.getLast());
        assertEquals(List.of(1000L, 2000L), logTimes);
        frontend.onEvent(new AgentEvent.TextDelta("exact\nproduct", "s", eventWorkdir));
        frontend.onEvent(new AgentEvent.FeedbackStarted("thinking", 3000, "s", "a", "Alpha", eventWorkdir));
        frontend.onEvent(new AgentEvent.ThinkingDelta("final thought", "s", "a", "Alpha", eventWorkdir));
        frontend.disposeSession("s");
        assertEquals("INFO [Alpha] [3000] model-for-a thinking:\nfinal thought", logs.getLast());
        assertEquals(3000L, logTimes.getLast());
        frontend.endTurn();
        assertEquals(3, logs.size(), "final blocks must not be dropped or repeated");
        assertEquals("exact\nproduct", out.toString(StandardCharsets.UTF_8));
        assertEquals(
                "", err.toString(StandardCharsets.UTF_8), "child feedback goes through stderr logging, not raw writes");
    }

    @Test
    void concurrentGroupedChildrenPublishOneContiguousBlockPerVoice() throws InterruptedException {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
        frontend.subagentOutput(SubagentOutputMode.GROUPED);
        final var barrier = new CyclicBarrier(2);
        final var threads = new ArrayList<Thread>();
        for (final var id : List.of("a", "b")) {
            threads.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 20; i++) {
                    try {
                        barrier.await();
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                    frontend.onEvent(new AgentEvent.TextDelta(id + i + " ", "s", id, id, eventWorkdir));
                }
                frontend.onEvent(new AgentEvent.TurnDone("", "s", id, id, eventWorkdir));
            }));
        }
        for (final var thread : threads) {
            thread.join();
        }
        assertEquals(2, logs.size(), logs.toString());
        for (final var id : List.of("a", "b")) {
            final var expected = new StringBuilder("INFO [" + id + "] text:\n");
            for (int i = 0; i < 20; i++) {
                expected.append(id).append(i).append(' ');
            }
            assertTrue(logs.contains(expected.toString()), logs.toString());
        }
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void childDiagnosticsNeverContaminateTheRawStdoutProductInEitherMode() {
        for (final var mode : SubagentOutputMode.values()) {
            out.reset();
            logs.clear();
            final var frontend = new RunShellFrontend(true, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
            frontend.subagentOutput(mode);
            frontend.onEvent(new AgentEvent.TextDelta("raw ", "s", eventWorkdir));
            frontend.onEvent(new AgentEvent.TextDelta("child ", "s", "a", "Alpha", eventWorkdir));
            frontend.onEvent(new AgentEvent.TextDelta("text", "s", "a", "Alpha", eventWorkdir));
            frontend.onEvent(new AgentEvent.ThinkingDelta("child thought", "s", "a", "Alpha", eventWorkdir));
            frontend.onEvent(new AgentEvent.TextDelta("product\n", "s", eventWorkdir));
            if (mode == SubagentOutputMode.SEPARATE) {
                assertEquals(3, logs.size(), "compatibility mode emits child diagnostics immediately");
            } else {
                assertEquals(1, logs.size(), "kind change flushes the joined text, thinking remains buffered");
                assertTrue(logs.getFirst().contains("child text"), logs.toString());
            }
            frontend.endTurn();
            assertEquals("raw product\n", out.toString(StandardCharsets.UTF_8));
            assertTrue(String.join("\n", logs).contains("child thought"), logs.toString());
            assertEquals("", err.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void registryBindingFencesCallbacksFromPriorLifetimeEvenWhenSessionIdIsReused() {
        final var sinks = new ArrayList<Consumer<AgentEvent>>();
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr) {
            @Override
            public Consumer<AgentEvent> bindSession(final String id) {
                final var sink = super.bindSession(id);
                sinks.add(sink);
                return sink;
            }
        };
        final var registry = new ShellRegistry(new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        }));
        final var env = new ShellEnv(frontend, null, new ShellSession().sessionId("same"), null);
        registry.register(env);
        registry.onEvent(new AgentEvent.SubagentInvocationChanged(
                "succeeded", 5, false, "completed", "same", "child", "Worker", eventWorkdir));
        registry.register(env); // idempotent registration is not a new display generation.
        registry.onEvent(new AgentEvent.SubagentInvocationChanged(
                "running", 1, false, "obsolete", "same", "child", "Worker", eventWorkdir));
        assertEquals(1, logs.size());
        assertEquals(1, sinks.size());
        registry.unregister(env);
        registry.register(env);
        sinks.getFirst().accept(new AgentEvent.TextDelta("obsolete callback", "same", eventWorkdir));
        registry.onEvent(new AgentEvent.TextDelta("new owner", "same", eventWorkdir));
        registry.onEvent(new AgentEvent.SubagentInvocationChanged(
                "running", 1, false, "fresh", "same", "child", "Worker", eventWorkdir));
        assertEquals("new owner", out.toString(StandardCharsets.UTF_8));
        assertEquals(2, logs.size());
        registry.unregister(env);
    }

    @Test
    void registryDisposesAndRebindsRunOwnerWithoutBreakingSubclassMetricsDispatch() {
        final var delivered = new ArrayList<AgentEvent>();
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr) {
            @Override
            public void onEvent(final AgentEvent event) {
                super.onEvent(event);
                delivered.add(event);
            }
        };
        final var registry = new ShellRegistry(new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        }));
        for (int i = 0; i < 130; i++) {
            final var id = "session-" + i;
            final var env = new ShellEnv(frontend, null, new ShellSession().sessionId(id), null);
            registry.register(env);
            registry.onEvent(new AgentEvent.SubagentInvocationChanged(
                    "running", 1, false, "live", id, "child", "Worker", eventWorkdir));
            frontend.endTurn();
            frontend.beginTurn();
            registry.onEvent(new AgentEvent.SubagentInvocationChanged(
                    "succeeded", 1, false, "late terminal", id, "child", "Worker", eventWorkdir));
            registry.onEvent(new AgentEvent.SubagentInvocationChanged(
                    "running", 1, false, "obsolete", id, "child", "Worker", eventWorkdir));
            registry.unregister(env);
            registry.onEvent(new AgentEvent.TextDelta("retired bus work", id, eventWorkdir));
            frontend.onEvent(new AgentEvent.TextDelta("retired direct work", id, eventWorkdir));
        }
        assertEquals(260, logs.size());
        assertEquals(520, delivered.size());
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void lateTerminalSurvivesTurnAndReplayWhileDisposalFencesOldSessionOnly() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
        frontend.beginTurn();
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "running", 1, false, null, "s1", "child", "Worker", eventWorkdir));
        frontend.endTurn();
        frontend.onReplay("history");
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "succeeded", 1, false, "late terminal", "s1", "child", "Worker", eventWorkdir));
        assertEquals(2, logs.size());
        assertTrue(logs.getLast().contains("late terminal"));
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "running", 1, false, "stale", "s1", "child", "Worker", eventWorkdir));
        assertEquals(2, logs.size());
        frontend.disposeSession("s1");
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "running", 1, false, "disposed", "s1", "unseen", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("disposed", "s1", eventWorkdir));
        assertEquals(2, logs.size());
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "running", 1, false, "new session", "s2", "child", "Worker", eventWorkdir));
        assertEquals(3, logs.size());
        assertTrue(logs.getLast().contains("new session"));
    }

    @Test
    void diagnosticBypassesLoggingAndStdoutAndRemainsVisibleWithHiddenTools() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
        frontend.onEvent(new AgentEvent.ToolDiagnostic(
                "mcp_example", "private failure\nsecond line", 42, "s1", "child", "Worker", eventWorkdir));
        final var stderr = err.toString(StandardCharsets.UTF_8);
        assertTrue(stderr.contains("private failure\nsecond line"), stderr);
        assertTrue(stderr.contains("[Worker]"), stderr);
        assertTrue(stderr.contains("#42"), stderr);
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertTrue(logs.isEmpty(), logs.toString());
    }

    @Test
    void responseMarkersUseCapturedJulTimeWithoutChangingTheStdoutProduct() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
        frontend.onEvent(new AgentEvent.FeedbackStarted("text", 1000, "s1", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("exact", "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("\nproduct", "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.FeedbackStarted("thinking", 2000, "s1", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.FeedbackStarted("text", 3000, "s1", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("!", "s1", eventWorkdir));
        assertEquals("exact\nproduct!", out.toString(StandardCharsets.UTF_8));
        assertEquals(List.of("INFO text response started", "INFO text response started"), logs);
        assertEquals(List.of(1000L, 3000L), logTimes);
    }

    @Test
    void invocationLifecycleLogsNeutralBudgetsAndIgnoresOldAndDuplicateEvents() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "budget_exhausted", 1, true, "partial", "s1", "child", "Worker", eventWorkdir));
        assertTrue(logs.getFirst().startsWith("INFO "), logs.toString());
        assertTrue(logs.getFirst().contains("budget_exhausted (invocation 1, resumable)"), logs.toString());
        final var next = new AgentEvent.SubagentInvocationChanged(
                "continuing", 2, false, "next", "s1", "child", "Worker", eventWorkdir);
        frontend.onEvent(next);
        frontend.onEvent(next);
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "failed", 1, false, "late", "s1", "child", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.SubagentCompleted("legacy", false, "s1", "child", "Worker", eventWorkdir));
        assertEquals(2, logs.size());
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    private ToolPresenter presenter;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final List<String> logs = new ArrayList<>();
    private final List<Long> logTimes = new ArrayList<>();
    private Handler handler;
    private Level previousLevel;
    private boolean previousUseParentHandlers;

    @BeforeEach
    void capture(final JsonMapper mapper) {
        presenter = new ToolPresenter(mapper);
        handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                logs.add(record.getLevel() + " " + record.getMessage());
                logTimes.add(record.getInstant().toEpochMilli());
            }

            @Override
            public void flush() {
                // no-op
            }

            @Override
            public void close() {
                // no-op
            }
        };
        final var logger = Logger.getLogger(RunShellFrontend.class.getName());
        logger.addHandler(handler);
        // isolate the JVM-wide JUL logger for the duration of the test: classes run in parallel
        // (same fork) and a parent handler's level/filter could swallow the records before they
        // reach this handler, or leave the logger level changed for the following tests
        previousLevel = logger.getLevel();
        previousUseParentHandlers = logger.getUseParentHandlers();
        logger.setLevel(Level.INFO);
        logger.setUseParentHandlers(false);
    }

    @AfterEach
    void restore() {
        final var logger = Logger.getLogger(RunShellFrontend.class.getName());
        logger.removeHandler(handler);
        logger.setLevel(previousLevel);
        logger.setUseParentHandlers(previousUseParentHandlers);
    }

    @Test
    void configuredChildFeedbackAndLifecycleLabelsStayOffStdoutAndKeepEventTimes() {
        final var frontend = new RunShellFrontend(true, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
        frontend.eventFeedbackLabel((event, at) -> "[" + at + "] " + event.subagentId());
        frontend.onEvent(new AgentEvent.FeedbackStarted("text", 1000, "s", "child", "Worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "succeeded", 1, false, "result", "s", "child", "Worker", eventWorkdir, 3000L, null));
        frontend.onEvent(new AgentEvent.TextDelta("raw answer", "s", eventWorkdir));
        assertEquals("raw answer", out.toString(StandardCharsets.UTF_8));
        assertTrue(logs.getFirst().contains("[1000] child text response started"), logs.toString());
        assertTrue(logs.getLast().contains("[3000] child [subagent] succeeded"), logs.toString());
        assertEquals(List.of(1000L, 3000L), logTimes);
    }

    @Test
    void answerStreamsOnStdoutAndEventsAreLogged() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.COLLAPSED, presenter, stdout, stderr);

        frontend.onEvent(new AgentEvent.TextDelta("hel", "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.TextDelta("lo", "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStarted("read", "{}", "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolFinished("read", "out", true, "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.Status("working", "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.Error("boom", "s1", eventWorkdir));

        assertEquals("hello", out.toString(StandardCharsets.UTF_8));
        final var joined = String.join("\n", logs);
        assertTrue(joined.contains("read started"), joined);
        assertTrue(joined.contains("INFO working"), joined);
        assertTrue(joined.contains("SEVERE boom"), joined);
        assertFalse(joined.contains("[read] out"), "tool output must not print when showToolOutput is off");
    }

    @Test
    void toolOutputPrintsOnceWhenNotStreamedAndEnabled() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.SHOWN, presenter, stdout, stderr);

        frontend.onEvent(new AgentEvent.ToolFinished("read", "line1\nline2", true, "s1", eventWorkdir));

        assertEquals(2, logs.size());
        assertTrue(logs.get(1).contains("line1\nline2"), logs.toString());
    }

    @Test
    void streamedToolOutputIsNotReprinted() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.SHOWN, presenter, stdout, stderr);

        frontend.onEvent(new AgentEvent.ToolStream("bash", "streamed line", "s1", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolFinished("bash", "streamed line", true, "s1", eventWorkdir));

        assertEquals(2, logs.size());
        assertTrue(logs.get(0).contains("streamed line"), logs.get(0));
    }

    @Test
    void failuresAndNoticesUseTheRightLevels() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.COLLAPSED, presenter, stdout, stderr);

        frontend.onEvent(new AgentEvent.ToolFinished("bash", "oops", false, "s1", eventWorkdir));
        frontend.onEvent(AgentEvent.Notice.warn("careful", "s1", eventWorkdir));

        final var joined = String.join("\n", logs);
        assertTrue(joined.contains("WARNING bash failed"), joined);
        assertTrue(joined.contains("WARNING careful"), joined);
    }

    @Test
    void thinkingStreamStaysRawOnStderrWhenEnabled() {
        final var frontend = new RunShellFrontend(true, ToolOutputVisibility.COLLAPSED, presenter, stdout, stderr);

        frontend.onEvent(new AgentEvent.ThinkingDelta("thinking...", "s1", eventWorkdir));

        assertEquals("thinking...", err.toString(StandardCharsets.UTF_8));
    }

    /**
     * Regression test for garbled reasoning: a spawned sub-agent streams on its own
     * thread while the parent turn keeps going, and thought deltas carry no trailing
     * newline. The open stderr line is therefore owned by one actor at a time.
     */
    @Test
    void concurrentThoughtsNeverShareALine() throws InterruptedException {
        final var frontend = new RunShellFrontend(true, ToolOutputVisibility.COLLAPSED, presenter, stdout, stderr);
        for (int i = 0; i < 200; i++) {
            final var barrier = new CyclicBarrier(2);
            final var parent = Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();
                } catch (final Exception e) {
                    return;
                }
                for (int j = 0; j < 20; j++) {
                    frontend.onEvent(new AgentEvent.ThinkingDelta("P" + j + " ", "s1", eventWorkdir));
                }
            });
            final var child = Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();
                } catch (final Exception e) {
                    return;
                }
                for (int j = 0; j < 20; j++) {
                    frontend.onEvent(new AgentEvent.ThinkingDelta("C" + j + " ", "s1", "sub-1", "kid", eventWorkdir));
                }
            });
            parent.join();
            child.join();
        }

        final var lines = err.toString(StandardCharsets.UTF_8).split("\n", -1);
        assertTrue(lines.length > 2, "the race produced no reasoning to check");
        for (final var line : lines) {
            // P*/C* are the per-actor delta tokens, one line may only carry one voice
            final var parent2 = PARENT_DELTA.matcher(line).matches();
            final var child2 = CHILD_DELTA.matcher(line).matches();
            assertFalse(parent2 && child2, () -> "two thoughts spliced into one line: \"" + line + "\"");
        }
    }

    @Test
    void hiddenAndCollapsedRespectSuccessfulStreamsAndFinalVisibility() {
        for (final var visibility : List.of(ToolOutputVisibility.HIDDEN, ToolOutputVisibility.COLLAPSED)) {
            logs.clear();
            final var frontend = new RunShellFrontend(false, visibility, presenter, stdout, stderr);
            frontend.onEvent(new AgentEvent.ToolStarted(
                    "bash", "{\"command\":\"secret request\"}", 9, "s", null, null, eventWorkdir));
            frontend.onEvent(new AgentEvent.ToolStream("bash", "secret output\n", 9, "s", null, null, eventWorkdir));
            frontend.onEvent(new AgentEvent.ToolFinished(
                    "bash", "secret result", true, false, 9, "s", null, null, eventWorkdir));
            final var joined = String.join("\n", logs);
            assertFalse(joined.contains("secret"), joined);
            if (visibility == ToolOutputVisibility.HIDDEN) {
                assertTrue(logs.isEmpty(), joined);
            } else {
                assertTrue(joined.contains("#9 bash done"), joined);
            }
        }
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void failuresRemainDiagnosticRegardlessOfVisibilityButPendingIsNotFailure() {
        for (final var visibility : ToolOutputVisibility.values()) {
            logs.clear();
            final var frontend = new RunShellFrontend(false, visibility, presenter, stdout, stderr);
            frontend.onEvent(new AgentEvent.ToolStarted(
                    "bash", "{\"command\":\"private command\"}", 9, "s", null, null, eventWorkdir));
            frontend.onEvent(new AgentEvent.ToolStream("bash", "error body\n", 9, "s", null, null, eventWorkdir));
            frontend.onEvent(new AgentEvent.ToolFinished(
                    "bash", "error body\nlast diagnostic", false, false, 9, "s", null, null, eventWorkdir));
            final var joined = String.join("\n", logs);
            assertTrue(joined.contains("WARNING #9 bash failed"), joined);
            assertTrue(joined.contains("error body"), joined);
            assertTrue(joined.contains("last diagnostic"), joined);
            if (!visibility.shown()) {
                assertFalse(joined.contains("private command"), joined);
            }
            logs.clear();
            frontend.onEvent(new AgentEvent.ToolFinished(
                    "bash", "pending body\nExit code: 7", false, true, 10, "s", null, null, eventWorkdir));
            assertFalse(logs.stream().anyMatch(it -> it.startsWith("WARNING")), logs.toString());
            if (visibility == ToolOutputVisibility.HIDDEN) {
                assertTrue(logs.isEmpty(), logs.toString());
            }
        }
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void collapsedActivityKeepsRequestSummaryAndNonzeroExitIsSeparate() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.COLLAPSED, presenter, stdout, stderr);
        frontend.onEvent(
                new AgentEvent.ToolStarted("read", "{\"path\":\"pom.xml\"}", 3, "s", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolFinished(
                "bash", "output\nExit code: 7", true, false, 4, "s", null, null, eventWorkdir));
        final var joined = String.join("\n", logs);
        assertTrue(joined.contains("#3 read started (pom.xml)"), joined);
        assertTrue(joined.contains("INFO #4 bash done"), joined);
        assertTrue(joined.contains("WARNING #4 bash execution exit code: 7"), joined);
        assertFalse(joined.contains("bash failed"), joined);
    }

    @Test
    void perInvocationStreamsKeepWhitespaceAndDoNotDropFinalDiagnostics() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.SHOWN, presenter, stdout, stderr);
        frontend.onEvent(new AgentEvent.ToolStarted("bash", "{}", 1, "s", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStarted("bash", "{}", 2, "s", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStarted("bash", "{}", 1, "s", "kid", "worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStream("bash", "  same", 1, "s", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStream("bash", "  \n\tend", 1, "s", null, null, eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStream("bash", "child", 1, "s", "kid", "worker", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolFinished(
                "bash", "  same  \n\tend\nDIAGNOSTIC", false, false, 1, "s", null, null, eventWorkdir));
        frontend.onEvent(
                new AgentEvent.ToolFinished("bash", "second output", true, false, 2, "s", null, null, eventWorkdir));
        frontend.onEvent(
                new AgentEvent.ToolFinished("bash", "child", false, true, 1, "s", "kid", "worker", eventWorkdir));
        final var joined = String.join("\n", logs);
        assertTrue(joined.contains("output:   same  "), joined);
        assertTrue(joined.contains("output: \tend"), joined);
        assertTrue(joined.contains("DIAGNOSTIC"), joined);
        assertTrue(joined.contains("#2 bash result:\nsecond output"), joined);
        assertTrue(joined.contains("INFO [worker] #1 bash pending"), joined);
        assertFalse(joined.contains("WARNING [worker]"), joined);
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void legacyFallbackIsPerNameAndActorAndRemainderFlushesOnEndTurn() {
        final var frontend = new RunShellFrontend(false, ToolOutputVisibility.SHOWN, presenter, stdout, stderr);
        frontend.onEvent(new AgentEvent.ToolStarted("bash", "{}", "s", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStream("bash", "trailing  ", "s", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolStarted("read", "{}", "s", eventWorkdir));
        frontend.onEvent(new AgentEvent.ToolFinished("read", "read result", true, "s", eventWorkdir));
        frontend.endTurn();
        final var joined = String.join("\n", logs);
        assertTrue(joined.contains("read result"), joined);
        assertTrue(joined.contains("output: trailing  "), joined);
    }

    private final Stdout stdout = new Stdout(new PrintStream(out, true, StandardCharsets.UTF_8));
    private final Stderr stderr = new Stderr(new PrintStream(err, true, StandardCharsets.UTF_8));
}
