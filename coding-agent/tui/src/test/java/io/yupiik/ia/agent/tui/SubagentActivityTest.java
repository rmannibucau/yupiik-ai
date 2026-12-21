/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.tui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SubagentActivityTest {
    private final List<String> children =
            IntStream.range(0, 12).mapToObj(Integer::toString).toList();

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 4, 10})
    void configuredMaximumIsNotCappedAtFour(final int count) {
        final var activity = new SubagentActivity();
        assertTrue(activity.rolling());
        assertEquals(children.subList(0, count), activity.visible(children, count, 100, id -> 5, 0, false));
    }

    @Test
    void physicalHeightCanReduceMaximumAndHideOnTinyScreens() {
        final var activity = new SubagentActivity();
        assertEquals(children.subList(0, 2), activity.visible(children, 10, 11, id -> 5, 0, false));
        assertEquals(List.of("0"), activity.visible(children, 10, 5, id -> 5, 0, false));
        assertTrue(activity.visible(children, 10, 1, id -> 5, 0, false).isEmpty());
        assertEquals(children.subList(0, 10), activity.visible(children, 10, 51, id -> 5, 0, false));
    }

    @Test
    void compactCardsUseActualHeightAndAdaptToStreamingAndReasoningVisibility() {
        final var activity = new SubagentActivity();
        final var active = children.subList(0, 4);
        assertEquals(active, activity.visible(active, 4, 5, id -> 1, 0, false));
        assertEquals(List.of("0", "1"), activity.visible(active, 4, 5, id -> 2, 1, false));
        assertEquals(List.of("0"), activity.visible(active, 4, 5, id -> 5, 2, false));
        assertEquals(active, activity.visible(active, 4, 5, id -> 1, 3, false));
        assertEquals(List.of("0", "1"), activity.visible(active, 2, 5, id -> 1, 4, false));
    }

    @Test
    void rotationRechecksHeightOfTheNewPage() {
        final var activity = new SubagentActivity();
        assertEquals(List.of("0", "1"), activity.visible(children, 2, 5, id -> 1, 0, false));
        assertEquals(List.of("2"), activity.visible(children, 2, 5, id -> id.equals("2") ? 5 : 1, 10_000, false));
        assertEquals(List.of("3", "4"), activity.visible(children, 2, 5, id -> 1, 20_000, false));
    }

    @Test
    void rotatesAtTenSecondsAndManualNavigationRestartsClock() {
        final var activity = new SubagentActivity();
        final var active = children.subList(0, 6);
        assertEquals(List.of("0", "1"), activity.visible(active, 2, 100, id -> 5, 0, false));
        assertEquals(List.of("0", "1"), activity.visible(active, 2, 100, id -> 5, 9_999, false));
        assertEquals(List.of("2", "3"), activity.visible(active, 2, 100, id -> 5, 10_000, false));
        assertTrue(activity.command("previous", 11_000));
        assertEquals(List.of("0", "1"), activity.visible(active, 2, 100, id -> 5, 20_999, false));
        assertEquals(List.of("2", "3"), activity.visible(active, 2, 100, id -> 5, 21_000, false));
        activity.command("next", 22_000);
        assertEquals(List.of("4", "5"), activity.visible(active, 2, 100, id -> 5, 22_000, false));
        activity.command("next", 22_001);
        assertEquals(List.of("0", "1"), activity.visible(active, 2, 100, id -> 5, 22_001, false));
    }

    @Test
    void removalReplacesOnlyVacatedSlotAndSpawnDoesNotShuffleSurvivors() {
        final var activity = new SubagentActivity();
        activity.visible(children.subList(0, 4), 2, 100, id -> 5, 0, false);
        assertEquals(List.of("2", "1"), activity.visible(List.of("1", "2", "3"), 2, 100, id -> 5, 1, false));
        assertEquals(List.of("2", "1"), activity.visible(List.of("4", "3", "2", "1"), 2, 100, id -> 5, 2, false));
        assertEquals(List.of("2", "3"), activity.visible(List.of("2", "3", "4"), 2, 100, id -> 5, 3, false));
        assertEquals(List.of("4"), activity.visible(List.of("4"), 2, 100, id -> 5, 4, false));
        assertTrue(activity.visible(List.of(), 2, 100, id -> 5, 5, false).isEmpty());
    }

    @Test
    void explicitAndInteractionPauseDoNotCatchUpAfterResume() {
        final var activity = new SubagentActivity();
        activity.visible(children, 2, 100, id -> 5, 0, false);
        activity.command("pause", 1);
        assertTrue(activity.paused());
        assertEquals(List.of("0", "1"), activity.visible(children, 2, 100, id -> 5, 60_000, false));
        activity.command("resume", 60_001);
        assertFalse(activity.paused());
        assertEquals(List.of("0", "1"), activity.visible(children, 2, 100, id -> 5, 69_000, false));
        assertEquals(List.of("0", "1"), activity.visible(children, 2, 100, id -> 5, 80_000, true));
        assertEquals(List.of("0", "1"), activity.visible(children, 2, 100, id -> 5, 89_999, false));
        assertEquals(List.of("2", "3"), activity.visible(children, 2, 100, id -> 5, 90_000, false));
    }

    @Test
    void separateModeIsLocalAndDoesNotNavigateAnywhere() {
        final var activity = new SubagentActivity();
        activity.visible(children, 4, 100, id -> 5, 0, false);
        assertTrue(activity.command("separate", 1));
        assertFalse(activity.rolling());
        assertTrue(activity.visible(children, 4, 100, id -> 5, 2, false).isEmpty());
        assertTrue(new SubagentActivity().rolling());
        assertTrue(activity.command("rolling", 3));
        assertEquals(children.subList(0, 4), activity.visible(children, 4, 100, id -> 5, 4, false));
        assertFalse(activity.command("unknown", 5));
    }

    @Test
    void oldChildrenNeverReturnAfterChurnAndEmptyState() {
        final var activity = new SubagentActivity();
        for (int i = 0; i < 10_000; i++) {
            assertEquals(List.of("child-" + i), activity.visible(List.of("child-" + i), 10, 100, id -> 5, i, false));
        }
        assertTrue(activity.visible(List.of(), 10, 100, id -> 5, 10_000, false).isEmpty());
        activity.command("next", 20_000);
        assertEquals(List.of("new"), activity.visible(List.of("new"), 10, 100, id -> 5, 20_001, false));
    }

    @Test
    void projectsActualBoundedTailWithoutChangingFullCaptureOrPendingText() {
        final var capture = new ConversationTranscript(true);
        capture.startUserTurn("task is not output");
        assertTrue(SubagentActivity.recentOutput(capture, false).isEmpty());
        final var history = "old output\n".repeat(10_000) + "one\ntwo\nthree\nfour\nfive\n";
        output(capture, history);
        assertEquals(List.of("two", "three", "four", "five"), SubagentActivity.recentOutput(capture, false));
        output(capture, "streamed last line");
        assertEquals(
                List.of("three", "four", "five", "streamed last line"), SubagentActivity.recentOutput(capture, false));
        assertEquals(history + "streamed last line", capture.pending().toString());
        output(capture, "x".repeat(100_000));
        final var result = SubagentActivity.recentOutput(capture, false);
        assertEquals(1, result.size());
        assertEquals(240, result.getFirst().length());
        assertTrue(capture.recentOutputTail(false).length() <= 4096);
    }

    @Test
    void hiddenThoughtsStayHiddenEvenWhenTailStartsInsideThoughtBlock() {
        final var capture = new ConversationTranscript(true);
        output(capture, "older answer\n<think>" + "private reasoning\n".repeat(10_000) + "</think>\nvisible answer\n");
        assertEquals(List.of("older answer", "visible answer"), SubagentActivity.recentOutput(capture, false));
        assertTrue(SubagentActivity.recentOutput(capture, true).contains("private reasoning"));
    }

    @Test
    void liveToolCommandAppearsWithoutRawOutputAndDoesNotMutateTheCapture() {
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var capture = new ConversationTranscript(true, mapper);
            final var workdir = Path.of(".").toAbsolutePath().normalize();
            capture.onEvent(new AgentEvent.ToolStarted(
                    "bash", "{\"command\":\"mvn test\"}", 1L, "session", "child", "worker", workdir));
            capture.onEvent(new AgentEvent.ToolStream(
                    "bash", "actual tool output\u0007", "session", "child", "worker", workdir));
            final var before = capture.markdown("", "");
            assertEquals(List.of("$ mvn test"), SubagentActivity.recentOutput(capture, false));
            assertEquals(before, capture.markdown("", ""));
            capture.clearConversation();
            assertTrue(SubagentActivity.recentOutput(capture, true).isEmpty());
            output(capture, "fresh output");
            capture.reset();
            assertTrue(SubagentActivity.recentOutput(capture, false).isEmpty());
        }
    }

    private static void output(final ConversationTranscript capture, final String text) {
        capture.onEvent(new AgentEvent.TextDelta(
                text,
                "session",
                "child",
                "worker",
                Path.of(".").toAbsolutePath().normalize()));
    }
}
