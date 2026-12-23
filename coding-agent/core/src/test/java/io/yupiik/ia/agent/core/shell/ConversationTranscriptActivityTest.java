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

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.llm.Message;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConversationTranscriptActivityTest {
    private final JsonMapperImpl mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty());

    @TempDir
    private Path workdir;

    @AfterEach
    void closeMapper() {
        mapper.close();
    }

    @Test
    void registryCapturesUseTheBorrowedMapper() {
        final var closed = new AtomicBoolean();
        try (final var customMapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty()) {
            @Override
            public <A> A fromString(final Class<A> type, final String input) {
                return "{custom}".equals(input)
                        ? type.cast(Map.of("command", "configured command"))
                        : super.fromString(type, input);
            }

            @Override
            public void close() {
                closed.set(true);
                super.close();
            }
        }) {
            try (final var registry = new SubagentRegistry(null, null, null, customMapper)) {
                final var capture = registry.transcriptOf("child");
                capture.onEvent(new AgentEvent.ToolStarted("bash", "{custom}", "s", workdir));
                assertEquals(List.of("$ configured command"), lines(capture, false));
            }
            assertFalse(closed.get());
        }
    }

    @Test
    void chronologicalMessagesAndCallsExcludeSuccessfulOutputButKeepFullTranscript() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.startUserTurn("private task input");
        capture.onEvent(new AgentEvent.TextDelta("Inspecting sources", "s", "child", "Worker", workdir));
        capture.onEvent(new AgentEvent.ToolStarted("read", "{\"path\":\"src/App.java\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolStream("read", "file contents", "s", workdir));
        capture.onEvent(new AgentEvent.ToolFinished("read", "file contents", true, "s", workdir));
        capture.onEvent(new AgentEvent.TextDelta("Checking tests", "s", workdir));
        capture.onEvent(new AgentEvent.ToolStarted("bash", "{\"command\":\"mvn test\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolStream("bash", "$ mvn test\nBUILD SUCCESS", "s", workdir));
        capture.onEvent(new AgentEvent.ToolFinished("bash", "BUILD SUCCESS", true, "s", workdir));
        capture.onEvent(new AgentEvent.TextDelta("All done", "s", workdir));
        capture.onEvent(new AgentEvent.TurnDone("All done", "s", workdir));

        assertEquals(
                List.of("Inspecting sources", "read(src/App.java)", "Checking tests", "$ mvn test", "All done"),
                lines(capture, false));
        final var full = capture.markdown("", "");
        assertTrue(full.contains("private task input"));
        assertTrue(full.contains("file contents"));
        assertTrue(full.contains("BUILD SUCCESS"));
        assertFalse(capture.recentOutputTail(true).contains("private task input"));
    }

    @Test
    void reasoningTogglePreservesInlineAndExplicitReasoningWithoutConcatenatingMessages() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.ThinkingDelta("Explicit reasoning", "s", workdir));
        capture.onEvent(
                new AgentEvent.TextDelta("First message<think>Inline reasoning</think>Second message", "s", workdir));
        capture.onEvent(new AgentEvent.ToolStarted("glob", "{\"pattern\":\"**/*.java\"}", "s", workdir));
        assertEquals(List.of("First message", "Second message", "glob(**/*.java)"), lines(capture, false));
        assertEquals(
                List.of("Explicit reasoning", "First message", "Inline reasoning", "Second message", "glob(**/*.java)"),
                lines(capture, true));
        assertEquals(List.of("First message", "Second message", "glob(**/*.java)"), lines(capture, false));
    }

    @Test
    void finalOnlyAndExtendedAssistantMessagesAreIncludedOnce() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.TurnDone("<think>Plan</think>Answer", "s", workdir));
        assertEquals(List.of("Answer"), lines(capture, false));
        assertEquals(List.of("Plan", "Answer"), lines(capture, true));
        capture.onEvent(new AgentEvent.TextDelta("Next", "s", workdir));
        capture.onEvent(new AgentEvent.TurnDone("Next answer", "s", workdir));
        assertEquals(List.of("Answer", "Next answer"), lines(capture, false));
    }

    @Test
    void callsDecodeQuotedArgumentsAndCompactMultilineCommandsWithoutFileBodies() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.ToolStarted(
                "bash", "{ \"command\" : \"printf \\\"hello\\\"\\n  echo done\\t\" }", "s", workdir));
        capture.onEvent(new AgentEvent.ToolStarted("grep", "{\"pattern\":\"a\\\"b\",\"path\":\"src\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolStarted(
                "write_file", "{\"path\":\"out.txt\",\"content\":\"huge private body\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolStarted(
                "apply_patch",
                "{\"patch\":\"--- a/src/Main.java\\n+++ b/src/Main.java\\n@@ -1 +1 @@\\n-old\\n+private hunk body\"}",
                "s",
                workdir));
        capture.onEvent(new AgentEvent.ToolStarted("apply_patch", "{\"patch\":\"huge patch body\"}", "s", workdir));
        assertEquals(
                List.of(
                        "$ printf \"hello\" echo done",
                        "grep(a\"b in src)",
                        "write_file(out.txt)",
                        "apply_patch(src/Main.java)",
                        "apply_patch(requested patch)"),
                lines(capture, false));
    }

    @Test
    void structuredFailurePrefersStderrAndKeepsCallInFourLineTailAfterInterleavedActivity() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.ToolStarted("bash", "{\"command\":\"mvn test\"}", 1, "s", null, null, workdir));
        capture.onEvent(
                new AgentEvent.ToolStarted("bash", "{\"command\":\"git status\"}", 2, "s", null, null, workdir));
        capture.onEvent(
                new AgentEvent.ToolStream("bash", "successful stream noise".repeat(500), 2, "s", null, null, workdir));
        capture.onEvent(new AgentEvent.TextDelta("one\ntwo\nthree\nfour\nfive", "s", workdir));
        capture.onEvent(new AgentEvent.ToolFinished(
                "bash",
                "{\"exitCode\":2,\"stdout\":\"unhelpful stdout error\",\"stderr\":\"Compiler error: missing Widget\\nsecond detail\"}",
                false,
                false,
                1,
                "s",
                null,
                null,
                workdir));
        final var lines = lines(capture, false);
        assertEquals(
                List.of("four", "five", "$ mvn test [failed; exit 2]", "Compiler error: missing Widget"),
                lines.subList(lines.size() - 4, lines.size()));
        assertFalse(capture.recentOutputTail(true).contains("stdout"));
        assertFalse(capture.recentOutputTail(true).contains("stream noise"));
    }

    @Test
    void plainFailureFindsUsefulErrorInsteadOfTrailingMavenSummary() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.ToolStarted("bash", "{\"command\":\"mvn test\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolFinished(
                "bash",
                "[INFO] Scanning projects\n[ERROR] src/App.java:[3,7] cannot find symbol Widget\n"
                        + "[INFO] BUILD FAILURE\n[ERROR] Failed to execute goal compiler:compile\n"
                        + "[ERROR] Re-run Maven using the -X switch\nExit code: 1",
                false,
                "s",
                workdir));
        final var tail = lines(capture, false);
        assertEquals("$ mvn test [failed; execution exit code: 1]", tail.get(tail.size() - 2));
        assertEquals("[ERROR] src/App.java:[3,7] cannot find symbol Widget", tail.getLast());
        assertFalse(capture.recentOutputTail(false).contains("BUILD FAILURE"));
    }

    @Test
    void pendingIsNotFailedAndFinishWithoutStartStillShowsFailure() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.ToolStarted("check_subagents", "{\"action\":\"collect\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolFinished(
                "check_subagents", "still running", false, true, -1, "s", null, null, workdir));
        assertEquals(List.of("check_subagents(collect)"), lines(capture, false));
        capture.onEvent(new AgentEvent.ToolFinished("read", "Permission denied", false, "s", workdir));
        assertEquals(
                List.of("check_subagents(collect)", "read(?) [failed]", "Permission denied"), lines(capture, false));
    }

    @Test
    void bashNonzeroExitIsFailureEvenWhenDispatchSucceeded() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.ToolStarted("bash", "{\"command\":\"mvn test\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolFinished(
                "bash",
                "[ERROR] COMPILATION ERROR :\n"
                        + "[ERROR] src/App.java: cannot find symbol Widget\n[INFO] BUILD FAILURE\nExit code: 1",
                true,
                "s",
                workdir));
        final var tail = lines(capture, false);
        assertEquals(
                List.of(
                        "$ mvn test [failed; execution exit code: 1]",
                        "[ERROR] src/App.java: cannot find symbol Widget"),
                tail);
        assertFalse(
                capture.transcript().toString().contains("`bash` failed:"),
                "the activity projection must not change full transcript semantics");
    }

    @Test
    void emptyStderrFallsBackToUsefulStdoutAndMissingOutputStillMarksFailure() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.ToolFinished(
                "read", "{\"stderr\":\" \",\"stdout\":\"error: missing file\"}", false, "s", workdir));
        assertEquals(List.of("read(?) [failed]", "error: missing file"), lines(capture, false));
        capture.onEvent(new AgentEvent.ToolFinished("read", null, false, "s", workdir));
        assertEquals("read(?) [failed]", lines(capture, false).getLast());
    }

    @Test
    void streamedInlineReasoningIsNotDuplicatedAtTurnDone() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.TextDelta("<think>Plan</think>Answer", "s", workdir));
        capture.onEvent(new AgentEvent.TurnDone("<think>Plan</think>Answer", "s", workdir));
        assertEquals(List.of("Plan", "Answer"), lines(capture, true));
        assertEquals(List.of("Answer"), lines(capture, false));
    }

    @Test
    void projectionIsBoundedEvenWithHugeCommandsFailuresAndAssistantMessages() {
        final var capture = new ConversationTranscript(true, mapper);
        capture.onEvent(new AgentEvent.TextDelta("answer\n".repeat(2000), "s", workdir));
        capture.onEvent(new AgentEvent.ThinkingDelta("thought\n".repeat(2000), "s", workdir));
        capture.onEvent(
                new AgentEvent.ToolStarted("bash", "{\"command\":\"echo " + "x".repeat(10000) + "\"}", "s", workdir));
        capture.onEvent(new AgentEvent.ToolFinished("bash", "error: " + "y".repeat(10000), false, "s", workdir));
        for (final var thinking : List.of(false, true)) {
            assertTrue(capture.recentOutputTail(thinking).length() <= 4096);
            final var tail = lines(capture, thinking);
            assertTrue(tail.get(tail.size() - 2).startsWith("$ echo "));
            assertTrue(tail.get(tail.size() - 2).endsWith(" [failed]"));
            assertTrue(tail.getLast().startsWith("error: "));
            assertTrue(tail.getLast().length() <= 240);
        }
    }

    @Test
    void projectionIsCaptureOnlyAndClearsOnTextResetClearAndResetWithoutReplayingHistory() {
        final var parent = new ConversationTranscript();
        parent.onEvent(new AgentEvent.TextDelta("parent answer", "s", workdir));
        parent.onEvent(new AgentEvent.ToolStarted("read", "{\"path\":\"file\"}", "s", workdir));
        parent.onEvent(new AgentEvent.ToolFinished("read", "boom", false, "s", workdir));
        assertEquals("", parent.recentOutputTail(true));
        final var capture = new ConversationTranscript(true, mapper);
        for (var reset = 0; reset < 3; reset++) {
            capture.onEvent(new AgentEvent.TextDelta("old answer", "s", workdir));
            capture.onEvent(new AgentEvent.ToolStarted("read", "{\"path\":\"file\"}", "s", workdir));
            if (reset == 0) {
                capture.onEvent(new AgentEvent.TextReset("s", workdir));
            } else if (reset == 1) {
                capture.clearConversation();
            } else {
                capture.reset();
            }
            assertEquals("", capture.recentOutputTail(false));
            assertEquals("", capture.recentOutputTail(true));
        }
        capture.replay(List.of(Message.user("task"), Message.assistant("history", List.of())));
        capture.appendTranscript("raw transcript");
        assertEquals("", capture.recentOutputTail(true));
        capture.onEvent(new AgentEvent.TextDelta("fresh answer", "s", "child", "Worker", workdir));
        assertEquals(List.of("fresh answer"), lines(capture, false));
    }

    private List<String> lines(final ConversationTranscript capture, final boolean thinking) {
        return capture.recentOutputTail(thinking)
                .lines()
                .map(String::strip)
                .filter(it -> !it.isEmpty())
                .toList();
    }
}
