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
package io.yupiik.ia.agent.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestWebJsonMapper.class)
class WebTitleChangedTest {
    @Test
    void broadcastsToOwningSessionWithoutChangingTranscript(@TempDir final Path workdir, final JsonMapper mapper) {
        final var broker = new SseBroker(mapper);
        final var frames = new ArrayList<byte[]>();
        final var other = new ArrayList<byte[]>();
        broker.subscribe("session", frames::add);
        broker.subscribe("other", other::add);
        final var transcript = new ConversationTranscript();
        transcript.appendTranscript("Existing conversation");
        final var before = transcript.markdown("", "");

        new WebShellFrontend("session", broker, transcript, mapper)
                .onEvent(new AgentEvent.TitleChanged("Generated title", "session", workdir));

        assertEquals(before, transcript.markdown("", ""));
        assertTrue(other.isEmpty());
        assertEquals(1, frames.size());
        final var frame = new String(frames.getFirst(), StandardCharsets.UTF_8);
        assertTrue(frame.startsWith("event: agent\ndata: "), frame);
        final var dto = mapper.fromString(
                WebEventDto.class, frame.substring(frame.indexOf("data: ") + 6).strip());
        assertEquals("title-changed", dto.type());
        assertEquals("session", dto.sessionId());
        assertEquals("Generated title", dto.message());
    }
}
