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

import io.yupiik.ia.agent.core.agent.AgentEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SubagentFeedbackBufferTest {
    private static final Path WORKDIR = Path.of(".").toAbsolutePath().normalize();
    private final List<SubagentFeedbackBuffer.Block> blocks = new ArrayList<>();
    private final SubagentFeedbackBuffer buffer =
            new SubagentFeedbackBuffer((event, at) -> "model-" + event.subagentId() + "@" + at, blocks::add);

    @Test
    void interleavedTokensBecomeWholeAttributedBlocksWithCapturedTime() {
        start("a", "text", 1000);
        start("b", "text", 2000);
        text("a", "hello ");
        text("b", "other ");
        text("a", "world");
        text("b", "child");
        assertTrue(blocks.isEmpty());
        buffer.accept(new AgentEvent.TurnDone("", "s", "b", "B", WORKDIR), true);
        assertEquals(1, blocks.size());
        assertEquals("other child", blocks.getFirst().text());
        assertEquals("model-b@2000", blocks.getFirst().label());
        assertEquals(2000L, blocks.getFirst().at());
        buffer.accept(new AgentEvent.ToolStarted("read", "{}", 1, "s", "a", "A", WORKDIR), true);
        assertEquals("hello world", blocks.getLast().text());
        assertEquals("model-a@1000", blocks.getLast().label());
        assertEquals(1000L, blocks.getLast().at());
        buffer.flushAll();
        assertEquals(2, blocks.size(), "semantic flush must not repeat final blocks");
    }

    @Test
    void paragraphsAndCapacityPublishBeforeTaskCompletionWithoutLoss() {
        start("a", "text", 1000);
        text("a", "first paragraph\n\nnext");
        assertEquals(
                List.of("first paragraph\n\n"),
                blocks.stream().map(SubagentFeedbackBuffer.Block::text).toList());
        final var oversized = "x".repeat(40000);
        text("a", oversized);
        assertTrue(blocks.size() >= 3, "capacity must flush while the task is still running");
        assertTrue(blocks.stream().allMatch(it -> it.text().length() <= 16 * 1024));
        buffer.flushAll();
        assertEquals(
                "first paragraph\n\nnext" + oversized,
                blocks.stream().map(SubagentFeedbackBuffer.Block::text).reduce("", String::concat));
        assertTrue(blocks.stream().allMatch(it -> Long.valueOf(1000).equals(it.at())));
    }

    @Test
    void paragraphBoundaryAcrossTokensPublishesTheCompleteBlock() {
        start("a", "text", 1000);
        text("a", "first paragraph\n");
        text("a", "\nnext");
        assertEquals(
                List.of("first paragraph\n\n"),
                blocks.stream().map(SubagentFeedbackBuffer.Block::text).toList());
        buffer.flushAll();
        assertEquals(
                List.of("first paragraph\n\n", "next"),
                blocks.stream().map(SubagentFeedbackBuffer.Block::text).toList());
        assertTrue(blocks.stream().allMatch(it -> Long.valueOf(1000).equals(it.at())));
    }

    @Test
    void feedbackKindChangeFlushesAndHiddenThinkingNeverLeaks() {
        start("a", "text", 1000);
        text("a", "answer");
        start("a", "thinking", 2000);
        buffer.accept(new AgentEvent.ThinkingDelta("reasoning", "s", "a", "A", WORKDIR), true);
        start("a", "text", 3000);
        assertEquals(
                List.of("text", "thinking"),
                blocks.stream().map(SubagentFeedbackBuffer.Block::kind).toList());
        text("a", "more");
        buffer.accept(new AgentEvent.FeedbackStarted("thinking", 4000, "s", "a", "A", WORKDIR), false);
        buffer.accept(new AgentEvent.ThinkingDelta("private", "s", "a", "A", WORKDIR), false);
        buffer.flushAll();
        assertEquals(
                List.of("answer", "reasoning", "more"),
                blocks.stream().map(SubagentFeedbackBuffer.Block::text).toList());
    }

    @Test
    void actorLimitEvictsByFlushingAndDisposalFlushesOnlyItsSession() {
        for (int i = 0; i < 65; i++) {
            text("child-" + i, "value-" + i);
        }
        assertEquals(1, blocks.size());
        buffer.accept(new AgentEvent.TextDelta("other session", "other", "a", "A", WORKDIR), true);
        buffer.flushSession("s");
        assertEquals(65, blocks.size());
        buffer.flushSession("other");
        assertEquals(66, blocks.size());
        assertEquals("other session", blocks.getLast().text());
        buffer.flushAll();
        assertEquals(66, blocks.size());
    }

    @Test
    void parentTurnFlushPreservesAnActiveChildsCapturedFeedbackMetadata() {
        start("a", "text", 1000);
        text("a", "early");
        buffer.flushAvailable();
        text("a", "late");
        buffer.accept(new AgentEvent.SubagentCompleted("done", true, "s", "a", "A", WORKDIR), true);
        assertEquals(
                List.of("early", "late"),
                blocks.stream().map(SubagentFeedbackBuffer.Block::text).toList());
        assertTrue(blocks.stream().allMatch(it -> Long.valueOf(1000).equals(it.at())));
        assertTrue(blocks.stream().allMatch(it -> "model-a@1000".equals(it.label())));
        buffer.flushAll();
        assertEquals(2, blocks.size());
    }

    @Test
    void resetDiscardsOnlyThatChildsPendingTextAndParentEventsStayUntouched() {
        text("a", "obsolete");
        text("b", "retained");
        assertTrue(buffer.accept(new AgentEvent.TextReset("s", "a", "A", WORKDIR), true));
        assertFalse(buffer.accept(new AgentEvent.TextDelta("parent", "s", WORKDIR), true));
        assertFalse(buffer.accept(new AgentEvent.TurnDone("parent", "s", WORKDIR), true));
        buffer.flushAll();
        assertEquals(
                List.of("retained"),
                blocks.stream().map(SubagentFeedbackBuffer.Block::text).toList());
    }

    private void start(final String id, final String kind, final long at) {
        assertTrue(buffer.accept(new AgentEvent.FeedbackStarted(kind, at, "s", id, id.toUpperCase(), WORKDIR), true));
    }

    private void text(final String id, final String text) {
        assertTrue(buffer.accept(new AgentEvent.TextDelta(text, "s", id, id.toUpperCase(), WORKDIR), true));
    }
}
