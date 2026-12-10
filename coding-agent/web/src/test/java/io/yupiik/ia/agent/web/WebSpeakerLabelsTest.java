/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.cli.FormatDatePromptHelper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.SpeakerLabels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@FusionSupport(modules = WebSpeakerLabelsTest.LabelsModule.class)
@ExtendWith(TestWebJsonMapper.class)
class WebSpeakerLabelsTest {
    public static class LabelsModule extends WebConfigurationTestModule {
        public LabelsModule() {
            super(
                    Map.of(
                            "yca.labels.userTemplate",
                                    "User {{sessionId}}{{#if timestampKnown}} {{formatDate \"yyyy\"}}{{/if}}",
                            "yca.labels.assistantTemplate",
                                    "{{sessionId}} {{provider}} {{model.name}} {{agent}} {{#if timestampKnown}}{{formatDate \"yyyy\"}}{{/if}}"));
        }
    }

    @Test
    void childLabelsMatchLiveAndReplayWithCapturedIdentityAndTime(
            @TempDir final Path workdir,
            final JsonMapper mapper,
            @Fusion final CodingAgentConfiguration configuration) {
        final var labels =
                new SpeakerLabels(List.of(new FormatDatePromptHelper(Clock.systemUTC())), configuration, null);
        final var at = Instant.parse("2000-01-01T12:00:00Z").toEpochMilli();
        final var identity = new Message.Identity("child-provider", "child-model", "child-agent");
        final var marker = new AgentEvent.SubagentInvocationChanged(
                "budget_exhausted", 1, true, "## Partial", "parent", "child", "Worker", workdir, at, identity);
        final var replay =
                WebReplay.replay("parent", List.of(), labels, List.of(marker)).getFirst();
        assertEquals(
                "child child-provider child-model child-agent 2000",
                replay.data().get("speakerLabel"));
        assertEquals(at, replay.data().get("startedAt"));
        assertEquals("child-model", replay.data().get("model"));

        final var broker = new SseBroker(mapper, new SecretRedactor(null, null));
        final var frames = new ArrayList<byte[]>();
        broker.subscribe("parent", frames::add);
        final var frontend = new WebShellFrontend("parent", broker, new ConversationTranscript(), mapper, labels);
        frontend.onEvent(marker);
        frontend.onEvent(marker);
        frontend.onEvent(new AgentEvent.SubagentCompleted(
                "stale", false, false, "parent", "child", "Worker", "wrong-model", workdir, at, identity));
        assertEquals(1, frames.size());
        final var live = mapper.fromString(
                WebEventDto.class,
                new String(frames.getFirst(), StandardCharsets.UTF_8)
                        .substring("event: agent\ndata: ".length())
                        .stripTrailing());
        assertEquals(replay.data().get("speakerLabel"), live.data().get("speakerLabel"));
        assertEquals(at, ((Number) live.data().get("startedAt")).longValue());
        final var completed = WebEventDto.withSpeakerLabels(
                new AgentEvent.SubagentCompleted(
                        "done", true, false, "parent", "child", "Worker", "old-model", workdir, at, identity),
                labels);
        assertEquals(
                replay.data(), WebEventDto.withSpeakerLabels(marker, labels).data());
        assertEquals(replay.data().get("speakerLabel"), completed.data().get("speakerLabel"));
        assertEquals("child-model", completed.data().get("model"));
    }

    @Test
    void userIntegrationBroadcastsCapturedTimeAndIdentityLabelWithoutAnotherUserEvent(
            @TempDir final Path workdir, final JsonMapper mapper) {
        final var identity = new Message.Identity("provider", "model", "agent");
        final var transcript = new ConversationTranscript();
        transcript.setFeedbackLabelResolver((captured, user, at) -> {
            assertEquals(identity, captured);
            assertEquals(true, user);
            return captured.model() + " at " + at;
        });
        final var broker = new SseBroker(mapper, new SecretRedactor(null, null));
        final var frames = new ArrayList<byte[]>();
        try {
            broker.subscribe("s1", frames::add);
            final var frontend = new WebShellFrontend("s1", broker, transcript, mapper);
            frontend.onEvent(new AgentEvent.UserIntegrated("same", 123, identity, "s1", null, null, workdir));
            frontend.onEvent(new AgentEvent.PromptIntegrated("same", "s1", workdir));
            assertEquals(2, frames.size());
            final var live = mapper.fromString(
                    WebEventDto.class,
                    new String(frames.getFirst(), StandardCharsets.UTF_8)
                            .substring("event: agent\ndata: ".length())
                            .stripTrailing());
            assertEquals("user-integrated", live.type());
            assertEquals("same", live.message());
            assertEquals(123, ((Number) live.data().get("startedAt")).longValue());
            assertEquals("model at 123", live.data().get("speakerLabel"));
            assertFalse(live.data().containsKey("pendingIntegration"));
        } finally {
            broker.close();
        }
    }

    @Test
    void unknownChildTimeAndIdentityStayUnknownAndReplayKnowsUserSession(
            @TempDir final Path workdir, @Fusion final CodingAgentConfiguration configuration) {
        final var labels =
                new SpeakerLabels(List.of(new FormatDatePromptHelper(Clock.systemUTC())), configuration, null);
        final var marker = new AgentEvent.SubagentInvocationChanged(
                "succeeded", 1, false, "done", "parent", "child", "Worker", workdir);
        final var dto =
                WebReplay.replay("parent", List.of(), labels, List.of(marker)).getFirst();
        assertEquals("child", dto.data().get("speakerLabel"));
        assertFalse(dto.data().containsKey("startedAt"));
        assertFalse(dto.data().containsKey("model"));
        assertEquals(
                "User parent",
                WebReplay.replay("parent", List.of(Message.user("hello")), labels)
                        .getFirst()
                        .data()
                        .get("speakerLabel"));
    }
}
