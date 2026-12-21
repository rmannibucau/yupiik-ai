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

/** Incremental SSE framing. Only a blank line dispatches an event; EOF does not flush a partial event. */
public final class SseLineParser {
    private static final String MESSAGE = "message";

    private final long maximumDataSize;
    private final boolean readEventTypes;
    private boolean stripBom;
    private boolean seenData;
    private boolean hasData;
    private String type = MESSAGE;
    private StringBuilder data = new StringBuilder();

    private SseLineParser(final long maximumDataSize, final boolean readEventTypes, final boolean stripBom) {
        this.maximumDataSize = maximumDataSize;
        this.readEventTypes = readEventTypes;
        this.stripBom = stripBom;
    }

    /** Reads only data fields, without stripping a BOM or imposing a data size limit. */
    public static SseLineParser dataOnly() {
        return new SseLineParser(Long.MAX_VALUE, false, false);
    }

    /** Reads data and event fields, with a data size limit and optional BOM on the first line. */
    public static SseLineParser withEventTypesAndBom(final int maximumDataSize) {
        if (maximumDataSize <= 0) {
            throw new IllegalArgumentException("SSE maximum size must be positive");
        }
        return new SseLineParser(maximumDataSize, true, true);
    }

    /** Whether any data field, including an empty one, has occurred in this stream. */
    public boolean hasSeenData() {
        return seenData;
    }

    /** Accepts a line without its terminator. Returns the completed event, or null if none is ready. */
    public Event accept(final String rawLine) {
        final var line = stripBom && rawLine.startsWith("\uFEFF") ? rawLine.substring(1) : rawLine;
        stripBom = false;
        if (line.isEmpty()) {
            final var event = hasData ? new Event(type.isEmpty() ? MESSAGE : type, data.toString()) : null;
            discardPartialEvent();
            return event;
        }
        if (line.charAt(0) == ':') {
            return null;
        }
        final var colon = line.indexOf(':');
        final var field = colon < 0 ? line : line.substring(0, colon);
        if ("data".equals(field)) {
            final var value = fieldValue(line, colon);
            if ((long) data.length() + value.length() + (hasData ? 1 : 0) > maximumDataSize) {
                throw new EventTooLargeException();
            }
            if (hasData) {
                data.append('\n');
            }
            data.append(value);
            hasData = true;
            seenData = true;
        } else if (readEventTypes && "event".equals(field)) {
            type = fieldValue(line, colon);
        }
        return null;
    }

    /** Drops pending data and event type without resetting stream-level state. */
    public void discardPartialEvent() {
        if (hasData) {
            data = new StringBuilder();
            hasData = false;
        }
        type = MESSAGE;
    }

    private static String fieldValue(final String line, final int colon) {
        if (colon < 0) {
            return "";
        }
        final var start = colon + 1;
        return line.substring(start < line.length() && line.charAt(start) == ' ' ? start + 1 : start);
    }

    public record Event(String type, String data) {}

    public static final class EventTooLargeException extends IllegalStateException {
        private EventTooLargeException() {
            super("SSE event exceeds maximum size");
        }
    }
}
