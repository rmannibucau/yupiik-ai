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
package io.yupiik.ia.agent.core.skills;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.yaml.YamlParser;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Extracts bounded frontmatter and the body from Markdown, including skill metadata. */
@ApplicationScoped
public class FrontmatterParser {
    private static final int BUFFER_SIZE = 8 * 1024;
    private static final int MAX_HEADER_CHARS = 256 * 1024;
    private static final int MAX_HEADER_LINES = 4 * 1024;
    private static final int MAX_BODY_SCAN_CHARS = 256 * 1024;

    /** The parsed metadata and Markdown body, without the frontmatter or a leading BOM. */
    public record ParsedSkill(String name, String description, String body) {}

    /** Structured metadata and the untouched Markdown following its closing fence. */
    public record Document(Map<String, Object> metadata, String body) {}

    /**
     * Parses a leading frontmatter mapping using the same fence and size rules as skills.
     * Returns {@code null} if there is no header or the header cannot be parsed as a mapping.
     */
    public Document parseDocument(final String raw) {
        final var start = raw.startsWith("\uFEFF") ? 1 : 0;
        final var lines = new ArrayList<String>();
        final var bodyStart = header(raw, start, lines);
        if (bodyStart == start) {
            return null;
        }
        final var metadata = YamlParser.parseMapping(lines);
        return metadata == null ? null : new Document(metadata, raw.substring(bodyStart));
    }

    /**
     * Reads top-level name and description as strings (plain, quoted, literal or folded).
     * Other entries and unsupported or malformed scalar forms are ignored. The header must
     * open with a standalone {@code ---} and close with {@code ---} or {@code ...}, with at
     * most 4,096 metadata lines and 256 Ki UTF-16 code units including the fences. Otherwise
     * the input is treated as Markdown. Body whitespace and line endings are preserved.
     */
    public ParsedSkill parse(final String raw, final String fallbackName) {
        final var start = raw.startsWith("\uFEFF") ? 1 : 0;
        final var lines = new ArrayList<String>();
        final var bodyStart = header(raw, start, lines);
        final var metadata = bodyStart == start ? new Metadata(fallbackName, "") : metadata(lines, fallbackName);
        final var body = raw.substring(bodyStart);
        return new ParsedSkill(
                metadata.name(),
                metadata.description().isEmpty() ? firstMeaningfulLine(body) : metadata.description(),
                body);
    }

    /**
     * Reads discovery metadata without loading the body. If a body fallback is needed,
     * inspects at most 256 Ki UTF-16 code units of Markdown. Does not close the reader.
     */
    protected Metadata readMetadata(final Reader reader, final String fallbackName) throws IOException {
        final var input = new MetadataInput(reader);
        if (input.peek() == '\uFEFF') {
            input.advance();
        }
        final var start = input.position;
        final var prefix = new StringBuilder();
        while (prefix.length() < 3 && input.peek() == '-') {
            prefix.append('-');
            input.advance();
        }
        final var afterDashes = input.peek();
        if (prefix.length() != 3 || (afterDashes != -1 && !lineBreak((char) afterDashes))) {
            return new Metadata(fallbackName, bodyDescription(input, prefix));
        }

        input.skipLineBreak();
        final var lines = readHeader(input, start + MAX_HEADER_CHARS);
        if (lines == null) {
            // An unclosed or oversized header is Markdown, and its opening fence is the first meaningful line.
            return new Metadata(fallbackName, "---");
        }
        final var metadata = metadata(lines, fallbackName);
        return metadata.description().isEmpty()
                ? new Metadata(metadata.name(), bodyDescription(input, new StringBuilder()))
                : metadata;
    }

    private static List<String> readHeader(final MetadataInput input, final int limit) throws IOException {
        final var lines = new ArrayList<String>();
        final var line = new StringBuilder();
        while (input.position < limit && input.peek() != -1) {
            line.setLength(0);
            final var fenceOnly = lines.size() == MAX_HEADER_LINES;
            while (input.position < limit) {
                final var c = input.peek();
                if (c == -1 || lineBreak((char) c)) {
                    break;
                }
                if (fenceOnly && (line.length() == 3 || (c != '-' && c != '.'))) {
                    return null;
                }
                line.append((char) c);
                input.advance();
            }
            final var closing = "---".contentEquals(line) || "...".contentEquals(line);
            if ((fenceOnly && !closing) || (input.position == limit && (!closing || input.peek() != -1))) {
                break;
            }
            input.skipLineBreak();
            if (input.position > limit) {
                break;
            }
            if (closing) {
                return lines;
            }
            lines.add(line.toString());
        }
        return null;
    }

    private static String bodyDescription(final MetadataInput input, final StringBuilder prefix) throws IOException {
        var lineStart = 0;
        while (prefix.length() < MAX_BODY_SCAN_CHARS && input.peek() != -1) {
            final var c = (char) input.peek();
            if (lineBreak(c)) {
                final var meaningful = meaningfulLine(prefix.substring(lineStart));
                if (meaningful != null) {
                    return meaningful;
                }
                lineStart = prefix.length() + 1;
            }
            prefix.append(c);
            input.advance();
        }
        // A capped scan can end partway through a supplementary code point.
        if (prefix.length() == MAX_BODY_SCAN_CHARS && Character.isHighSurrogate(prefix.charAt(prefix.length() - 1))) {
            prefix.setLength(prefix.length() - 1);
        }
        final var meaningful = meaningfulLine(prefix.substring(lineStart));
        return meaningful == null ? prefix.toString().strip() : meaningful;
    }

    record Metadata(String name, String description) {}

    private static Metadata metadata(final List<String> lines, final String fallbackName) {
        var name = fallbackName;
        var description = "";
        for (var i = 0; i < lines.size(); i++) {
            final var line = lines.get(i);
            if (line.isEmpty() || (line.charAt(0) == ' ' || line.charAt(0) == '\t') || line.charAt(0) == '#') {
                continue;
            }
            final var colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            final var key = line.substring(0, colon).stripTrailing();
            switch (key) {
                case "name", "'name'", "\"name\"" -> {
                    final var value = YamlParser.readString(
                            lines, i, line.substring(colon + 1).stripLeading());
                    if (value != null && !value.isEmpty()) {
                        name = value;
                    }
                }
                case "description", "'description'", "\"description\"" -> {
                    final var value = YamlParser.readString(
                            lines, i, line.substring(colon + 1).stripLeading());
                    if (value != null) {
                        description = value;
                    }
                }
                default -> {
                    // No need to parse unrelated metadata, including its nested entries.
                }
            }
        }
        return new Metadata(name, description);
    }

    private static int header(final String raw, final int start, final List<String> lines) {
        if (!marker(raw, start, raw.length(), "---")) {
            return start;
        }
        final var limit = start + Math.min(MAX_HEADER_CHARS, raw.length() - start);
        var offset = afterLine(raw, start + 3);
        while (offset < limit) {
            var end = offset;
            while (end < limit && !lineBreak(raw.charAt(end))) {
                end++;
            }
            if (end == limit && end != raw.length()) {
                break;
            }
            final var next = afterLine(raw, end);
            if (next > limit) {
                break;
            }
            if (end - offset == 3 && (raw.startsWith("---", offset) || raw.startsWith("...", offset))) {
                return next;
            }
            if (lines.size() == MAX_HEADER_LINES) {
                break;
            }
            lines.add(raw.substring(offset, end));
            offset = next;
        }
        return start;
    }

    private static boolean marker(final String raw, final int start, final int end, final String marker) {
        return end - start >= marker.length()
                && raw.startsWith(marker, start)
                && (end - start == marker.length() || lineBreak(raw.charAt(start + marker.length())));
    }

    private static int afterLine(final String raw, final int end) {
        if (end == raw.length()) {
            return end;
        }
        return raw.charAt(end) == '\r' && end + 1 < raw.length() && raw.charAt(end + 1) == '\n' ? end + 2 : end + 1;
    }

    private static boolean lineBreak(final char c) {
        return c == '\n' || c == '\r';
    }

    private static String firstMeaningfulLine(final String content) {
        final var lines = content.lines().iterator();
        while (lines.hasNext()) {
            final var meaningful = meaningfulLine(lines.next());
            if (meaningful != null) {
                return meaningful;
            }
        }
        return content.strip();
    }

    private static String meaningfulLine(final String line) {
        final var stripped = line.strip();
        return stripped.isEmpty() || stripped.startsWith("#") ? null : stripped;
    }

    private static final class MetadataInput {
        private final Reader reader;
        private final char[] buffer = new char[BUFFER_SIZE];
        private int offset;
        private int size;
        private int position;

        private MetadataInput(final Reader reader) {
            this.reader = reader;
        }

        private int peek() throws IOException {
            if (offset == size) {
                size = reader.read(buffer, 0, buffer.length);
                offset = 0;
            }
            return size < 0 ? -1 : buffer[offset];
        }

        private void advance() {
            offset++;
            position++;
        }

        private void skipLineBreak() throws IOException {
            final var c = peek();
            if (c == '\r' || c == '\n') {
                advance();
                if (c == '\r' && peek() == '\n') {
                    advance();
                }
            }
        }
    }
}
