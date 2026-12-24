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
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.List;

/** Parses the metadata and body of skill Markdown, not arbitrary YAML documents. */
@ApplicationScoped
public class FrontmatterParser {
    private static final int BUFFER_SIZE = 8 * 1024;
    private static final int MAX_HEADER_CHARS = 256 * 1024;
    private static final int MAX_HEADER_LINES = 4 * 1024;
    private static final int MAX_BODY_SCAN_CHARS = 256 * 1024;

    /** The parsed metadata and Markdown body, without the frontmatter or a leading BOM. */
    public record ParsedSkill(String name, String description, String body) {}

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
    Metadata readMetadata(final Reader reader, final String fallbackName) throws IOException {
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
            if (line.isEmpty() || horizontalSpace(line.charAt(0)) || line.charAt(0) == '#') {
                continue;
            }
            final var colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            final var key = line.substring(0, colon).stripTrailing();
            switch (key) {
                case "name", "'name'", "\"name\"" -> {
                    final var value = scalar(lines, i, line.substring(colon + 1).stripLeading());
                    if (value != null && !value.isEmpty()) {
                        name = value;
                    }
                }
                case "description", "'description'", "\"description\"" -> {
                    final var value = scalar(lines, i, line.substring(colon + 1).stripLeading());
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

    private static boolean horizontalSpace(final char c) {
        return c == ' ' || c == '\t';
    }

    private static String scalar(final List<String> lines, final int index, final String first) {
        if (first.isEmpty() || first.charAt(0) == '#') {
            return plain(lines, index, "");
        }
        return switch (first.charAt(0)) {
            case '\'', '"' -> quoted(lines, index, first);
            case '|', '>' -> block(lines, index, first);
            default -> plain(lines, index, first);
        };
    }

    private static String plain(final List<String> lines, final int index, final String first) {
        final var value = new StringBuilder();
        var line = first;
        var blanks = 0;
        for (var row = index; ; row++) {
            final var comment = commentStart(line);
            final var part = line.substring(0, comment).stripTrailing();
            if (!part.isEmpty()) {
                // A mapping or sequence on a following line isn't a plain string continuation.
                if (unsupportedPlain(part)
                        || (row != index && (part.contains(": ") || part.contains(":\t") || part.endsWith(":")))) {
                    return null;
                }
                if (!value.isEmpty()) {
                    fold(value, blanks);
                }
                value.append(part);
                if (comment != line.length()) {
                    break;
                }
                blanks = 0;
            } else if (row != index) {
                if (comment != line.length()) {
                    break;
                }
                blanks++;
            }
            if (row + 1 == lines.size()) {
                break;
            }
            line = lines.get(row + 1);
            if (!line.isEmpty() && !horizontalSpace(line.charAt(0))) {
                break;
            }
            line = line.stripLeading();
        }
        return value.toString();
    }

    private static boolean unsupportedPlain(final String value) {
        if (value.isEmpty()) {
            return false;
        }
        return switch (value.charAt(0)) {
            case '[', ']', '{', '}', '!', '&', '*', '%', '@', '`', ',' -> true;
            case '-', '?', ':' -> value.length() == 1 || horizontalSpace(value.charAt(1));
            default -> false;
        };
    }

    private static int commentStart(final String line) {
        for (var i = 0; i < line.length(); i++) {
            if (line.charAt(i) == '#' && (i == 0 || horizontalSpace(line.charAt(i - 1)))) {
                return i;
            }
        }
        return line.length();
    }

    private static void fold(final StringBuilder value, final int blanks) {
        if (blanks == 0) {
            value.append(' ');
        } else {
            value.repeat('\n', blanks);
        }
    }

    private static String quoted(final List<String> lines, final int index, final String first) {
        final var quote = first.charAt(0);
        final var value = new StringBuilder();
        var line = first;
        var start = 1;
        var row = index;
        while (true) {
            final var end = line.stripTrailing().length();
            var escapedBreak = false;
            for (var i = start; i < end; i++) {
                final var c = line.charAt(i);
                if (c == quote) {
                    if (quote == '\'' && i + 1 < end && line.charAt(i + 1) == quote) {
                        value.append(quote);
                        i++;
                        continue;
                    }
                    return commentOrEnd(line, i + 1) ? value.toString() : null;
                }
                if (c != '\\' || quote != '"') {
                    value.append(c);
                    continue;
                }
                if (i + 1 == line.length()) {
                    escapedBreak = true;
                    break;
                }
                final var escaped = line.charAt(++i);
                final var digits =
                        switch (escaped) {
                            case 'x' -> 2;
                            case 'u' -> 4;
                            case 'U' -> 8;
                            default -> 0;
                        };
                if (digits != 0) {
                    final var codePoint = hexCodePoint(line, i + 1, digits);
                    if (codePoint < 0) {
                        return null;
                    }
                    value.appendCodePoint(codePoint);
                    i += digits;
                } else {
                    final var codePoint =
                            switch (escaped) {
                                case '0' -> '\0';
                                case 'a' -> 0x07;
                                case 'b' -> '\b';
                                case 't' -> '\t';
                                case 'n' -> '\n';
                                case 'v' -> 0x0b;
                                case 'f' -> '\f';
                                case 'r' -> '\r';
                                case 'e' -> 0x1b;
                                case ' ', '\t', '"', '/', '\\' -> escaped;
                                case 'N' -> 0x85;
                                case '_' -> 0xa0;
                                case 'L' -> 0x2028;
                                case 'P' -> 0x2029;
                                default -> -1;
                            };
                    if (codePoint < 0) {
                        return null;
                    }
                    value.append((char) codePoint);
                }
            }
            var blanks = 0;
            do {
                if (++row == lines.size()) {
                    return null;
                }
                line = lines.get(row);
                if (!line.isBlank()) {
                    break;
                }
                blanks++;
            } while (true);
            if (!horizontalSpace(line.charAt(0))) {
                return null;
            }
            if (escapedBreak) {
                value.repeat('\n', blanks);
            } else {
                fold(value, blanks);
            }
            line = line.stripLeading();
            start = 0;
        }
    }

    private static int hexCodePoint(final String line, final int start, final int digits) {
        if (line.length() - start < digits) {
            return -1;
        }
        var codePoint = 0;
        for (var i = start; i < start + digits; i++) {
            final var c = line.charAt(i);
            final var digit = c <= 0x7f ? Character.digit(c, 16) : -1;
            if (digit < 0) {
                return -1;
            }
            codePoint = 16 * codePoint + digit;
            if (!Character.isValidCodePoint(codePoint)) {
                return -1;
            }
        }
        return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE ? -1 : codePoint;
    }

    private static boolean commentOrEnd(final String line, final int start) {
        var i = start;
        while (i < line.length() && horizontalSpace(line.charAt(i))) {
            i++;
        }
        return i == line.length() || (i > start && line.charAt(i) == '#');
    }

    private static String block(final List<String> lines, final int index, final String header) {
        final var folded = header.charAt(0) == '>';
        var indent = 0;
        var chomp = ' ';
        var i = 1;
        for (; i < header.length(); i++) {
            final var c = header.charAt(i);
            if (indent == 0 && c >= '1' && c <= '9') {
                indent = c - '0';
            } else if (chomp == ' ' && (c == '+' || c == '-')) {
                chomp = c;
            } else {
                break;
            }
        }
        if (!commentOrEnd(header, i)) {
            return null;
        }
        if (indent == 0) {
            for (var row = index + 1; row < lines.size(); row++) {
                final var line = lines.get(row);
                final var spaces = indentation(line);
                if (spaces != line.length()) {
                    indent = spaces;
                    break;
                }
            }
            if (indent == 0) {
                indent = 1;
            }
        }

        final var value = new StringBuilder();
        var breaks = 0;
        var previousMoreIndented = false;
        for (var row = index + 1; row < lines.size(); row++) {
            final var line = lines.get(row);
            final var spaces = indentation(line);
            if (spaces < indent && spaces < line.length()) {
                break;
            }
            if (line.length() > indent) {
                final var moreIndented = spaces > indent || line.charAt(indent) == '\t';
                if (folded && !value.isEmpty() && !previousMoreIndented && !moreIndented) {
                    fold(value, breaks - 1);
                } else {
                    value.repeat('\n', breaks);
                }
                value.append(line, indent, line.length());
                breaks = 0;
                previousMoreIndented = moreIndented;
            }
            breaks++;
        }
        if (chomp == '+') {
            value.repeat('\n', breaks);
        } else if (chomp != '-' && !value.isEmpty() && breaks > 0) {
            value.append('\n');
        }
        return value.toString();
    }

    private static int indentation(final String line) {
        var spaces = 0;
        while (spaces < line.length() && line.charAt(spaces) == ' ') {
            spaces++;
        }
        return spaces;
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
