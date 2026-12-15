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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.FeedbackTiming;
import io.yupiik.ia.agent.core.llm.Message;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FeedbackTranscriptTest {
    private static final Pattern FIRST_ASSISTANT_HEADER = Pattern.compile("\\Q**[1000] Assistant**\\E");
    private static final Pattern SECOND_ASSISTANT_HEADER = Pattern.compile("\\Q**[3000] Assistant**\\E");

    @TempDir
    private static Path eventWorkdir;

    @Test
    void unfinishedTodosNoticeDoesNotRepeatTheTimedAnswer() {
        final var answer = "The streamed answer is complete.";
        final var warning = "Turn ended with unfinished todos";
        for (final var finalContent : List.of(answer, "The streamed answer")) {
            final var transcript = transcript();
            transcript.startUserTurn("hi");
            feedback(transcript, "text", 1000);
            transcript.onEvent(new AgentEvent.TextDelta(answer, "s", eventWorkdir));
            transcript.onEvent(AgentEvent.Notice.warn(warning, "s", eventWorkdir));
            transcript.onEvent(new AgentEvent.TurnDone(finalContent, "s", eventWorkdir));

            final var md = transcript.markdown("", "");
            assertEquals(1, FIRST_ASSISTANT_HEADER.split(md, -1).length - 1, md);
            assertEquals(1, md.split(Pattern.quote(answer), -1).length - 1, md);
            assertEquals(1, md.split(warning, -1).length - 1, md);
            assertTrue(md.endsWith("**[1000] Assistant**\n\n" + answer + "\n\n> ⚠ warning: " + warning), md);
        }
    }

    @Test
    void finalContentAfterNoticeAddsOnlyTheUnstreamedSuffix() {
        final var transcript = transcript();
        transcript.startUserTurn("hi");
        feedback(transcript, "text", 1000);
        transcript.onEvent(new AgentEvent.TextDelta("Streamed first paragraph.", "s", eventWorkdir));
        transcript.onEvent(AgentEvent.Notice.warn("careful", "s", eventWorkdir));
        transcript.onEvent(new AgentEvent.TurnDone("Streamed first paragraph.\n\nFinal paragraph.", "s", eventWorkdir));

        final var md = transcript.markdown("", "");
        assertEquals(1, md.split("Streamed first paragraph", -1).length - 1, md);
        assertEquals(1, md.split("Final paragraph", -1).length - 1, md);
        assertTrue(md.indexOf("careful") < md.indexOf("Final paragraph"), md);
    }

    @Test
    void identicalFinalTextInASeparateToolRoundIsNotSuppressed() {
        final var transcript = transcript();
        transcript.startUserTurn("hi");
        feedback(transcript, "text", 1000);
        transcript.onEvent(new AgentEvent.TextDelta("same answer", "s", eventWorkdir));
        transcript.onEvent(AgentEvent.Notice.warn("careful", "s", eventWorkdir));
        transcript.onEvent(new AgentEvent.ToolStarted("read", "{}", "s", eventWorkdir));
        transcript.onEvent(new AgentEvent.TurnDone("same answer", "s", eventWorkdir));

        final var md = transcript.markdown("", "");
        assertEquals(2, md.split("same answer", -1).length - 1, md);
    }

    @Test
    void reasoningSwitchesKeepExactFlushedBytesAndFinalDoesNotRepeatTheResponse() {
        final var text = "Continuing the host lifecycle wiring (mid-flight). Add the HopServer import:";
        for (final var finalContent : List.of(text, text.substring(38))) {
            final var transcript = transcript();
            transcript.startUserTurn("hi");
            feedback(transcript, "text", 1000);
            transcript.onEvent(new AgentEvent.TextDelta(text.substring(0, 6), "s", eventWorkdir));
            feedback(transcript, "thinking", 2000);
            transcript.onEvent(new AgentEvent.ThinkingDelta("synthetic one", "s", eventWorkdir));
            feedback(transcript, "text", 3000);
            transcript.onEvent(new AgentEvent.TextDelta(text.substring(6, 38), "s", eventWorkdir));
            feedback(transcript, "thinking", 4000);
            transcript.onEvent(new AgentEvent.ThinkingDelta("synthetic two", "s", eventWorkdir));
            feedback(transcript, "text", 5000);
            transcript.onEvent(new AgentEvent.TextDelta(text.substring(38), "s", eventWorkdir));
            transcript.onEvent(new AgentEvent.TurnDone(finalContent, "s", eventWorkdir));
            final var md = transcript.markdown("", "");
            assertEquals(1, md.split("HopServer import:", -1).length - 1, md);
            assertEquals(1, md.split("Contin", -1).length - 1, md);
            assertTrue(md.contains("Contin" + ConversationTranscript.CONTINUATION_BEGIN), md);
            assertTrue(md.contains("wiring (" + ConversationTranscript.CONTINUATION_BEGIN), md);
            assertTrue(md.indexOf("synthetic one") < md.indexOf("[3000] Assistant"), md);
            assertTrue(md.indexOf("synthetic two") < md.indexOf("[5000] Assistant"), md);
            assertFalse(ConversationTranscript.regions(md).stream()
                    .anyMatch(region -> region.text().contains("yca:continuation")));
        }
    }

    @Test
    void whitespaceOnlyFeedbackIsNotDiscardedAtReasoningSwitches() {
        final var transcript = transcript();
        transcript.startUserTurn("hi");
        feedback(transcript, "text", 1000);
        transcript.onEvent(new AgentEvent.TextDelta("alpha ", "s", eventWorkdir));
        feedback(transcript, "thinking", 2000);
        transcript.onEvent(new AgentEvent.ThinkingDelta("synthetic", "s", eventWorkdir));
        feedback(transcript, "text", 3000);
        transcript.onEvent(new AgentEvent.TextDelta(" \n\t", "s", eventWorkdir));
        feedback(transcript, "thinking", 4000);
        assertTrue(transcript.transcript().toString().contains("alpha " + ConversationTranscript.CONTINUATION_BEGIN));
        assertTrue(transcript
                .transcript()
                .toString()
                .contains(
                        ConversationTranscript.CONTINUATION_END + " \n\t" + ConversationTranscript.CONTINUATION_BEGIN));
    }

    @Test
    void invalidLegacyOffsetsReplayWholeChannelsWithoutInventingChronology() {
        for (final var offset : List.of(-1, 2, 200)) {
            final var transcript = transcript();
            final var message = new Message(
                    "assistant",
                    "whole answer",
                    null,
                    null,
                    null,
                    Map.of(
                            "thinking",
                            "synthetic reasoning",
                            Message.IDENTITY_KEY,
                            Map.of(
                                    "feedback",
                                    List.of(
                                            Map.of("kind", "text", "at", 1000, "offset", offset),
                                            Map.of("kind", "thinking", "at", 2000, "offset", 0)))));
            final var md = transcript.replay(List.of(message));
            assertTrue(md.contains("**Assistant**\n\nwhole answer"), md);
            assertTrue(md.contains("synthetic reasoning"), md);
            assertFalse(md.contains("[1000]"), md);
            assertFalse(md.contains(ConversationTranscript.CONTINUATION_BEGIN), md);
        }
    }

    private void feedback(final ConversationTranscript transcript, final String kind, final long at) {
        transcript.onEvent(new AgentEvent.FeedbackStarted(kind, at, "s", null, null, eventWorkdir));
    }

    @Test
    void captureNeverBuildsAContinuationAcrossActorChanges() {
        final var transcript = new ConversationTranscript(true);
        transcript.startUserTurn("hi");
        transcript.onEvent(new AgentEvent.FeedbackStarted("text", 1000, "s", "one", "Worker", eventWorkdir));
        transcript.onEvent(new AgentEvent.TextDelta("first actor", "s", "one", "Worker", eventWorkdir));
        transcript.onEvent(new AgentEvent.FeedbackStarted("thinking", 2000, "s", "two", "Worker", eventWorkdir));
        transcript.onEvent(new AgentEvent.ThinkingDelta("second actor reasoning", "s", "two", "Worker", eventWorkdir));
        transcript.onEvent(new AgentEvent.FeedbackStarted("text", 3000, "s", "two", "Worker", eventWorkdir));
        transcript.onEvent(new AgentEvent.TextDelta("second actor", "s", "two", "Worker", eventWorkdir));
        transcript.onEvent(new AgentEvent.TurnDone("second actor", "s", "two", "Worker", eventWorkdir));
        final var md = transcript.markdown("", "");
        assertFalse(md.contains(ConversationTranscript.CONTINUATION_BEGIN), md);
        assertEquals(2, Pattern.compile(Pattern.quote("**Assistant**")).split(md, -1).length - 1, md);
    }

    @Test
    void pendingFlushAndFinalKeepTheSameHeadingButNextFeedbackGetsANewOne() {
        final var transcript = transcript();
        transcript.startUserTurn("hi");
        transcript.onEvent(new AgentEvent.FeedbackStarted("text", 1000, "s", null, null, eventWorkdir));
        transcript.onEvent(new AgentEvent.TextDelta("first", "s", eventWorkdir));
        final var pending = transcript.markdown("", "");
        assertTrue(pending.contains("**[1000] Assistant**\n\nfirst"), pending);
        assertSame(pending, transcript.markdown("", ""));
        transcript.onEvent(new AgentEvent.ToolStarted("read", "{}", "s", eventWorkdir));
        transcript.onEvent(new AgentEvent.FeedbackStarted("thinking", 2000, "s", null, null, eventWorkdir));
        transcript.onEvent(new AgentEvent.ThinkingDelta("why", "s", eventWorkdir));
        assertEquals("[2000] Assistant - Thinking", transcript.thinkingLabel());
        transcript.onEvent(new AgentEvent.FeedbackStarted("text", 3000, "s", null, null, eventWorkdir));
        transcript.onEvent(new AgentEvent.TextDelta("last", "s", eventWorkdir));
        transcript.onEvent(new AgentEvent.TurnDone("last", "s", eventWorkdir));
        final var result = transcript.markdown("", "");
        assertEquals(1, FIRST_ASSISTANT_HEADER.split(result, -1).length - 1, result);
        assertEquals(1, SECOND_ASSISTANT_HEADER.split(result, -1).length - 1, result);
        assertTrue(result.indexOf("first") < result.indexOf("why"), result);
        assertTrue(result.indexOf("why") < result.indexOf("last"), result);
    }

    @Test
    void userHeadersCaptureIntegrationRatherThanSubmissionOrRedrawTime() {
        final var transcript = transcript();
        transcript.startUserTurn("same prompt");
        assertTrue(transcript.markdown("", "").contains("**You**"));
        transcript.onEvent(new AgentEvent.UserIntegrated("same prompt", 1000, null, "s", null, null, eventWorkdir));
        transcript.onEvent(new AgentEvent.UserIntegrated("same prompt", 3000, null, "s", null, null, eventWorkdir));
        transcript.onEvent(new AgentEvent.PromptIntegrated("same prompt", "s", eventWorkdir));
        final var rendered = transcript.markdown("", "");
        assertTrue(rendered.contains("**[1000] You**"), rendered);
        assertTrue(rendered.contains("**[3000] You**"), rendered);
        assertEquals(2, rendered.split("same prompt", -1).length - 1, rendered);
        assertSame(rendered, transcript.markdown("", ""));
    }

    @Test
    void replayUsesCapturedTimeAndLegacyNeverUsesNow() {
        final var transcript = transcript();
        final var timed =
                new Message("assistant", "answer", null, null, null, FeedbackTiming.stamp(null, "text", 1000));
        final var replay = transcript.replay(List.of(timed, Message.assistant("legacy", null)));
        assertTrue(replay.contains("**[1000] Assistant**\n\nanswer"), replay);
        assertTrue(replay.contains("**Assistant**\n\nlegacy"), replay);
    }

    private ConversationTranscript transcript() {
        final var transcript = new ConversationTranscript();
        transcript.setFeedbackLabelResolver(
                (identity, user, at) -> (at == null ? "" : "[" + at + "] ") + (user ? "You" : "Assistant"));
        return transcript;
    }

    @Test
    void childReportUsesCapturedChildIdentityAndLeavesTheParentTurn() {
        final var transcript = childTranscript();
        transcript.startUserTurn("question");
        transcript.onEvent(new AgentEvent.FeedbackStarted("text", 1000, "s", null, null, eventWorkdir));
        transcript.onEvent(new AgentEvent.TextDelta("parent answer", "s", eventWorkdir));
        transcript.onEvent(new AgentEvent.SubagentInvocationChanged(
                "succeeded",
                1,
                false,
                "child answer",
                "s",
                "child",
                "Worker",
                eventWorkdir,
                3000L,
                new Message.Identity("child-provider", "child-model", "worker")));
        final var rendered = transcript.markdown("", "");
        assertTrue(rendered.contains("**[3000] child-provider::child-model**"), rendered);
        assertTrue(rendered.contains("> subagent `Worker` succeeded"), rendered);
        assertTrue(rendered.indexOf("parent answer") < rendered.indexOf("[3000]"), rendered);
        assertTrue(rendered.indexOf("[3000]") < rendered.indexOf("child answer"), rendered);
        assertSame(rendered, transcript.markdown("", ""));
    }

    @Test
    void deliveryReplayUsesIntegrationTimeWhileLegacyChildIdentityStaysUnknown() {
        final var transcript = childTranscript();
        final var envelope = "<subagent sessionID=\"child\" state=\"completed\" description=\"Worker\">\n"
                + "child answer\n</subagent>";
        final var child = Message.withIdentity(Message.user(envelope), "child-provider", "child-model", "worker");
        final var integrated = new Message(
                child.role(),
                child.content(),
                child.name(),
                child.toolCalls(),
                child.toolCallId(),
                FeedbackTiming.stamp(child.others(), "user", 4000));
        final var rendered = transcript.replay(List.of(integrated, Message.user(envelope)));
        assertTrue(rendered.contains("**[4000] child-provider::child-model**"), rendered);
        assertTrue(rendered.contains("**Assistant**"), rendered);
        assertFalse(rendered.contains("parent-model"), rendered);
        assertFalse(rendered.contains("<subagent"), rendered);
        // UI projection must not rewrite the model-visible role or envelope.
        assertEquals("user", integrated.role());
        assertEquals(envelope, integrated.content());
    }

    private ConversationTranscript childTranscript() {
        final var transcript = new ConversationTranscript();
        transcript.setFeedbackLabelResolver((identity, user, at) -> {
            final var model = identity == null ? "parent-model" : identity.model();
            return (at == null ? "" : "[" + at + "] ")
                    + (model == null ? "Assistant" : identity == null ? model : identity.provider() + "::" + model);
        });
        return transcript;
    }
}
