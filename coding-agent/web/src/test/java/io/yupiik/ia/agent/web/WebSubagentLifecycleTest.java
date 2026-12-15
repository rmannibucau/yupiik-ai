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

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestWebJsonMapper.class)
class WebSubagentLifecycleTest {
    @Test
    void restoredInvocationGuardsTheFirstLiveEvent(@TempDir final Path workdir, final JsonMapper mapper) {
        final var broker = new SseBroker(mapper, new SecretRedactor(null, null));
        final var frames = new ArrayList<byte[]>();
        broker.subscribe("parent", frames::add);
        final var frontend = new WebShellFrontend("parent", broker, new ConversationTranscript(), mapper);
        frontend.restoreSubagentInvocations(List.of(new AgentEvent.SubagentInvocationChanged(
                "continuing", 2, false, null, "parent", "child", "Worker", workdir)));
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "failed", 1, false, "stale", "parent", "child", "Worker", workdir));
        frontend.onEvent(
                new AgentEvent.SubagentCompleted("legacy", false, false, "parent", "child", "Worker", null, workdir));
        assertEquals(0, frames.size());
        frontend.onEvent(new AgentEvent.SubagentInvocationChanged(
                "succeeded", 2, false, "done", "parent", "child", "Worker", workdir));
        assertEquals(1, frames.size());
    }

    @Test
    void onlyAdvancingInvocationStatesReachTheStream(@TempDir final Path workdir, final JsonMapper mapper) {
        final var broker = new SseBroker(mapper, new SecretRedactor(null, null));
        final var frames = new ArrayList<byte[]>();
        broker.subscribe("parent", frames::add);
        final var frontend = new WebShellFrontend("parent", broker, new ConversationTranscript(), mapper);
        final var exhausted = new AgentEvent.SubagentInvocationChanged(
                "budget_exhausted", 1, true, "partial", "parent", "child", "Worker", workdir);
        final var continuing = new AgentEvent.SubagentInvocationChanged(
                "continuing", 2, false, null, "parent", "child", "Worker", workdir);
        frontend.onEvent(exhausted);
        frontend.onEvent(exhausted);
        frontend.onEvent(continuing);
        frontend.onEvent(exhausted);
        frontend.onEvent(new AgentEvent.SubagentStarted("task", "parent", "child", "Worker", workdir));
        frontend.onEvent(new AgentEvent.SubagentCompleted(
                "old failure", false, false, "parent", "child", "Worker", null, workdir));
        frontend.onEvent(continuing);
        final var events = frames.stream()
                .map(frame -> mapper.fromString(
                        WebEventDto.class,
                        new String(frame, StandardCharsets.UTF_8)
                                .substring("event: agent\ndata: ".length())
                                .stripTrailing()))
                .toList();
        assertEquals(
                List.of("subagent-invocation-changed", "subagent-invocation-changed"),
                events.stream().map(WebEventDto::type).toList());
        assertEquals(1L, ((Number) events.getFirst().data().get("invocation")).longValue());
        assertEquals("budget_exhausted", events.getFirst().data().get("state"));
        assertEquals(true, events.getFirst().data().get("resumable"));
        assertEquals(2L, ((Number) events.getLast().data().get("invocation")).longValue());
        assertEquals("continuing", events.getLast().data().get("state"));
    }
}
