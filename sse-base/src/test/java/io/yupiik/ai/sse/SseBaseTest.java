/*
 * Copyright (c) 2026 - present - Yupiik SAS - https://www.yupiik.com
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
package io.yupiik.ai.sse;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SseBaseTest {
    @Test
    void framesUseExactUtf8AndHeartbeatStateIsIndependent() {
        final var frame = SseFrames.message(42, "{\"text\":\"caf\u00e9\"}");
        final var bytes = new byte[frame.remaining()];
        frame.get(bytes);
        assertArrayEquals("id: 42\nevent: message\ndata: {\"text\":\"caf\u00e9\"}\n\n".getBytes(UTF_8), bytes);

        final var first = SseFrames.heartbeat();
        final var second = SseFrames.heartbeat();
        assertTrue(first.isReadOnly());
        assertTrue(second.isReadOnly());
        first.get();
        first.limit(first.position());
        assertEquals(": ping\n\n", UTF_8.decode(second).toString());
    }

    @Test
    void typedParserHandlesBomFieldSpacingAndEventBoundaries() {
        final var parser = SseLineParser.withEventTypesAndBom(5);
        assertNull(parser.accept("\uFEFFevent: custom"));
        assertNull(parser.accept("data: a"));
        assertNull(parser.accept(": ping"));
        assertNull(parser.accept("data:  bc"));
        assertEquals(new SseLineParser.Event("custom", "a\n bc"), parser.accept(""));
        assertNull(parser.accept("\uFEFFdata: ignored"));
        assertNull(parser.accept(""));
        assertNull(parser.accept("data"));
        assertEquals(new SseLineParser.Event("message", ""), parser.accept(""));
    }

    @Test
    void dataOnlyParserLeavesBomAndEventTypesAlone() {
        final var parser = SseLineParser.dataOnly();
        assertNull(parser.accept("\uFEFFdata: ignored"));
        assertNull(parser.accept("event: custom"));
        assertFalse(parser.hasSeenData());
        assertNull(parser.accept("data:"));
        assertTrue(parser.hasSeenData());
        assertEquals(new SseLineParser.Event("message", ""), parser.accept(""));
        assertTrue(parser.hasSeenData());
    }

    @Test
    void discardsPartialEventsAndCountsSeparatorsTowardTheLimit() {
        final var parser = SseLineParser.withEventTypesAndBom(3);
        assertNull(parser.accept("event: custom"));
        assertNull(parser.accept("data: ab"));
        assertThrows(SseLineParser.EventTooLargeException.class, () -> parser.accept("data: c"));
        parser.discardPartialEvent();
        assertNull(parser.accept(""));
        assertNull(parser.accept("data: abc"));
        assertEquals(new SseLineParser.Event("message", "abc"), parser.accept(""));
    }

    @Test
    void demandAdditionSaturates() {
        assertEquals(3L, SseDemand.add(1, 2));
        assertEquals(Long.MAX_VALUE, SseDemand.add(Long.MAX_VALUE - 1, 1));
        assertEquals(Long.MAX_VALUE, SseDemand.add(Long.MAX_VALUE - 1, 2));
        assertEquals(Long.MAX_VALUE, SseDemand.add(Long.MAX_VALUE, 1));
        assertEquals(Long.MAX_VALUE, SseDemand.add(0, Long.MAX_VALUE));
    }
}
