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
package io.yupiik.ai.mcp.client;

import io.yupiik.ai.mcp.client.io.LimitedLineReader;
import io.yupiik.ai.sse.SseLineParser;
import io.yupiik.ai.sse.SseLineParser.Event;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** SSE framing only; all JSON payloads are decoded by JsonMapper. */
final class McpSseReader {
    private final BufferedReader reader;
    private final SseLineParser parser;

    McpSseReader(final InputStream input, final int maximumSize) {
        parser = SseLineParser.withEventTypesAndBom(maximumSize);
        reader = new LimitedLineReader(new InputStreamReader(input, StandardCharsets.UTF_8), maximumSize);
    }

    Event next() throws IOException {
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                final var event = parser.accept(line);
                if (event != null) {
                    return event;
                }
            }
            return null; // An incomplete event is not dispatched.
        } catch (final SseLineParser.EventTooLargeException overflow) {
            throw new IOException("MCP SSE event exceeds maximum size", overflow);
        } finally {
            parser.discardPartialEvent();
        }
    }
}
