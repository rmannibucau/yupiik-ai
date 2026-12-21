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

import java.nio.ByteBuffer;

/** Wire formatting for single-line messages and ping comments. */
public final class SseFrames {
    public static final String END_OF_EVENT = "\n\n";

    private static final ByteBuffer PING =
            ByteBuffer.wrap((": ping" + END_OF_EVENT).getBytes(UTF_8)).asReadOnlyBuffer();

    private SseFrames() {}

    /** Returns a read-only ping frame with independent position and limit. */
    public static ByteBuffer heartbeat() {
        return PING.duplicate();
    }

    public static ByteBuffer message(final long id, final String data) {
        return ByteBuffer.wrap(messageText(id, data).getBytes(UTF_8));
    }

    public static String messageText(final long id, final String data) {
        return messagePrefix(id) + data + END_OF_EVENT;
    }

    /** Starts a message whose single-line payload will be written directly to the response. */
    public static String messagePrefix(final long id) {
        return "id: " + id + "\nevent: message\ndata: ";
    }
}
