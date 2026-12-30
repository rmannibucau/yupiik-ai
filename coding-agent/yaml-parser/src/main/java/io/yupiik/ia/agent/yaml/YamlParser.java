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
package io.yupiik.ia.agent.yaml;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** A bounded subset of YAML for metadata mappings, not a general YAML implementation. */
public final class YamlParser {
    private static final int MAX_DEPTH = 32;
    private static final int MAX_LINES = 4 * 1024;
    private static final int MAX_CHARS = 256 * 1024;
    private static final Pattern NUMBER =
            Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final Pattern OTHER_NUMBER = Pattern.compile("[+-]?(?:0x[0-9a-f]+|0o[0-7]+|\\.inf|\\.nan)");

    private YamlParser() {
        // Utility class.
    }

    /**
     * Parses header lines (without fences) as a mapping, or returns {@code null} for malformed
     * structure or duplicate keys. Supports block and flow collections and string, numeric,
     * boolean and null scalars. Tags, anchors and aliases are not interpreted; unsupported scalar
     * values are represented by null.
     * Accepts at most 4,096 lines and 256 Ki UTF-16 code units (including line separators).
     */
    public static Map<String, Object> parseMapping(final List<String> lines) {
        if (lines.size() > MAX_LINES) {
            return null;
        }
        var remaining = MAX_CHARS - Math.max(0, lines.size() - 1);
        for (final var line : lines) {
            remaining -= line.length();
            if (remaining < 0) {
                return null;
            }
        }
        try {
            final var block = new Block(lines);
            block.skipTrivia();
            if (block.row == lines.size()) {
                return new LinkedHashMap<>();
            }
            final var first = lines.get(block.row);
            if (first.stripLeading().startsWith("{")) {
                return new Flow(String.join("\n", lines.subList(block.row, lines.size()))).rootMapping();
            }
            final var mapping = block.mapping(YamlScalars.indentation(first), 0, null);
            if (block.row != lines.size()) {
                return null;
            }
            return mapping;
        } catch (final InvalidYaml invalid) {
            return null;
        }
    }

    /** Reads one scalar using the historical skill behavior (plain values are always strings). */
    public static String readString(final List<String> lines, final int index, final String first) {
        return YamlScalars.scalar(lines, index, first);
    }

    private static final class Block {
        private final List<String> lines;
        private int row;

        private Block(final List<String> lines) {
            this.lines = lines;
        }

        private Map<String, Object> mapping(final int indent, final int depth, final String firstEntry) {
            checkDepth(depth);
            final var map = new LinkedHashMap<String, Object>();
            if (firstEntry != null) {
                entry(map, firstEntry, indent, depth);
            }
            while (row < lines.size()) {
                final var line = lines.get(row);
                if (YamlScalars.trivia(line)) {
                    row++;
                    continue;
                }
                final var currentIndent = YamlScalars.indentation(line);
                if (currentIndent < indent || (currentIndent == indent && dash(line.substring(indent)))) {
                    break;
                }
                if (currentIndent != indent || line.charAt(indent) == '\t') {
                    throw new InvalidYaml();
                }
                entry(map, line.substring(indent), indent, depth);
            }
            return map;
        }

        private void entry(final Map<String, Object> map, final String text, final int indent, final int depth) {
            final var colon = blockColon(text);
            if (colon < 0) {
                throw new InvalidYaml();
            }
            final var name = key(text.substring(0, colon));
            checkNewKey(map, name);
            map.put(name, value(text.substring(colon + 1).stripLeading(), indent, depth, true));
        }

        private List<Object> sequence(final int indent, final int depth) {
            checkDepth(depth);
            final var list = new ArrayList<>();
            while (row < lines.size()) {
                final var line = lines.get(row);
                if (YamlScalars.trivia(line)) {
                    row++;
                    continue;
                }
                if (YamlScalars.indentation(line) != indent || !dash(line.substring(indent))) {
                    break;
                }
                var start = indent + 1;
                while (start < line.length() && YamlScalars.horizontalSpace(line.charAt(start))) {
                    start++;
                }
                final var item = line.substring(start);
                if (compactMapping(item)) {
                    list.add(mapping(start, depth + 1, item));
                } else {
                    list.add(value(item, indent, depth, false));
                }
            }
            return list;
        }

        private Object value(final String text, final int indent, final int depth, final boolean mappingValue) {
            final var line = row++;
            if (text.isEmpty() || text.startsWith("#")) {
                skipTrivia();
                if (row == lines.size()) {
                    return null;
                }
                final var next = lines.get(row);
                final var nextIndent = YamlScalars.indentation(next);
                if (dash(next.substring(nextIndent))
                        && (nextIndent > indent || (mappingValue && nextIndent == indent))) {
                    return sequence(nextIndent, depth + 1);
                }
                return nextIndent > indent ? mapping(nextIndent, depth + 1, null) : null;
            }

            final var first = text.charAt(0);
            // Collect only continuation lines; never let a scalar decoder read the next sibling.
            while (row < lines.size()) {
                final var next = lines.get(row);
                final var spaces = YamlScalars.indentation(next);
                if (spaces == next.length() || spaces > indent) {
                    row++;
                } else if ((first == '[' || first == '{')
                        && spaces == indent
                        && (next.charAt(spaces) == ']' || next.charAt(spaces) == '}')) {
                    row++;
                    break;
                } else {
                    break;
                }
            }
            final var scalarLines = lines.subList(line, row);
            return switch (first) {
                case '[', '{' -> {
                    final var source = scalarLines.size() == 1
                            ? text
                            : text + '\n' + String.join("\n", scalarLines.subList(1, scalarLines.size()));
                    yield new Flow(source).rootValue(depth + 1);
                }
                case '\'', '"' -> scalar(YamlScalars.quoted(scalarLines, 0, text, true), mappingValue);
                case '|', '>' -> scalar(YamlScalars.block(scalarLines, 0, text, indent, true), mappingValue);
                default -> {
                    final var plain =
                            text.substring(0, YamlScalars.commentStart(text)).stripTrailing();
                    if (YamlScalars.unsupportedPlain(plain)) {
                        if (mappingValue && !YamlScalars.onlyTrivia(scalarLines, 1)) {
                            throw new InvalidYaml();
                        }
                        yield null;
                    }
                    if (blockColon(plain) >= 0) {
                        throw new InvalidYaml();
                    }
                    yield typed(scalar(YamlScalars.plain(scalarLines, 0, text, true), mappingValue));
                }
            };
        }

        private void skipTrivia() {
            while (row < lines.size() && YamlScalars.trivia(lines.get(row))) {
                row++;
            }
        }
    }

    private static final class Flow {
        private final String source;
        private int offset;

        private Flow(final String source) {
            this.source = source;
        }

        private Map<String, Object> rootMapping() {
            skipTrivia();
            final var map = mapping(0);
            end();
            return map;
        }

        private Object rootValue(final int depth) {
            final var value = value(depth, false);
            end();
            return value;
        }

        private void end() {
            skipTrivia();
            if (offset != source.length()) {
                throw new InvalidYaml();
            }
        }

        private Map<String, Object> mapping(final int depth) {
            checkDepth(depth);
            require('{');
            final var map = new LinkedHashMap<String, Object>();
            while (!take('}')) {
                final var name = key(token(true));
                checkNewKey(map, name);
                require(':');
                map.put(name, value(depth + 1, false));
                if (!take(',')) {
                    require('}');
                    break;
                }
            }
            return map;
        }

        private List<Object> sequence(final int depth) {
            checkDepth(depth);
            require('[');
            final var list = new ArrayList<>();
            while (!take(']')) {
                list.add(value(depth + 1, true));
                if (!take(',')) {
                    require(']');
                    break;
                }
            }
            return list;
        }

        private Object value(final int depth, final boolean sequenceItem) {
            skipTrivia();
            if (offset == source.length()) {
                throw new InvalidYaml();
            }
            return switch (source.charAt(offset)) {
                case '{' -> mapping(depth);
                case '[' -> sequence(depth);
                default -> {
                    final var token = token(false);
                    if (sequenceItem && take(':')) {
                        checkDepth(depth);
                        final var entry = new LinkedHashMap<String, Object>();
                        entry.put(key(token), value(depth + 1, false));
                        yield entry;
                    }
                    if (sequenceItem && token.isEmpty()) {
                        throw new InvalidYaml();
                    }
                    if (token.isEmpty()
                            || token.startsWith("|")
                            || token.startsWith(">")
                            || YamlScalars.unsupportedPlain(token)) {
                        yield null;
                    }
                    yield quoted(token) ? scalar(decodeQuote(token), !sequenceItem) : typed(token);
                }
            };
        }

        private String token(final boolean key) {
            skipTrivia();
            final var start = offset;
            if (offset < source.length() && quote(source.charAt(offset))) {
                offset = quoteEnd(source, offset);
            }
            while (offset < source.length()) {
                final var c = source.charAt(offset);
                if (flowDelimiter(c)
                        || (c == ':' && (key || separator(source, offset + 1, true)))
                        || (c == '#' && (offset == start || Character.isWhitespace(source.charAt(offset - 1))))) {
                    break;
                }
                offset++;
            }
            return source.substring(start, offset).strip();
        }

        private void skipTrivia() {
            while (offset < source.length()) {
                final var c = source.charAt(offset);
                if (c == '#') {
                    while (offset < source.length() && source.charAt(offset) != '\n') {
                        offset++;
                    }
                } else if (Character.isWhitespace(c)) {
                    offset++;
                } else {
                    break;
                }
            }
        }

        private boolean take(final char c) {
            skipTrivia();
            if (offset < source.length() && source.charAt(offset) == c) {
                offset++;
                return true;
            }
            return false;
        }

        private void require(final char c) {
            if (!take(c)) {
                throw new InvalidYaml();
            }
        }
    }

    private static boolean dash(final String text) {
        return text.startsWith("-") && separator(text, 1, false);
    }

    private static boolean compactMapping(final String item) {
        if (item.isEmpty() || "|>#".contains(item.substring(0, 1)) || YamlScalars.unsupportedPlain(item)) {
            return false;
        }
        try {
            return blockColon(item) >= 0;
        } catch (final InvalidYaml invalid) {
            // A malformed quoted item is still an item, not a mapping key.
            return false;
        }
    }

    private static int blockColon(final String text) {
        if (quoted(text)) {
            var end = quoteEnd(text, 0);
            while (end < text.length() && YamlScalars.horizontalSpace(text.charAt(end))) {
                end++;
            }
            return end < text.length() && text.charAt(end) == ':' && separator(text, end + 1, false) ? end : -1;
        }
        for (var i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '#' && (i == 0 || YamlScalars.horizontalSpace(text.charAt(i - 1)))) {
                break;
            }
            if (text.charAt(i) == ':' && separator(text, i + 1, false)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean separator(final String text, final int index, final boolean flow) {
        return index == text.length()
                || Character.isWhitespace(text.charAt(index))
                || (flow && flowDelimiter(text.charAt(index)));
    }

    private static boolean flowDelimiter(final char c) {
        return switch (c) {
            case ',', '[', ']', '{', '}' -> true;
            default -> false;
        };
    }

    private static String key(final String raw) {
        final var text = raw.strip();
        if (text.isEmpty() || YamlScalars.unsupportedPlain(text) || text.equals("<<")) {
            throw new InvalidYaml();
        }
        return quoted(text) ? scalar(decodeQuote(text), true) : text;
    }

    private static void checkNewKey(final Map<String, Object> map, final String name) {
        if (map.containsKey(name)) {
            throw new InvalidYaml();
        }
    }

    private static String scalar(final String value, final boolean strict) {
        if (value == null && strict) {
            throw new InvalidYaml();
        }
        return value;
    }

    private static Object typed(final String value) {
        if (value == null) {
            return null;
        }
        final var lower = value.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "null", "~" -> null;
            case "true" -> Boolean.TRUE;
            case "false" -> Boolean.FALSE;
            default -> {
                if (NUMBER.matcher(value).matches()) {
                    // Do not spend unbounded arithmetic work converting large numeric tokens.
                    if (value.length() <= 128) {
                        try {
                            yield new BigDecimal(value);
                        } catch (final NumberFormatException invalid) {
                            // For example, an exponent outside BigDecimal's range.
                        }
                    }
                    yield null;
                }
                yield OTHER_NUMBER.matcher(lower).matches() ? null : value;
            }
        };
    }

    private static boolean quoted(final String text) {
        return !text.isEmpty() && quote(text.charAt(0));
    }

    private static boolean quote(final char c) {
        return c == '\'' || c == '"';
    }

    private static int quoteEnd(final String text, final int start) {
        final var quote = text.charAt(start);
        for (var i = start + 1; i < text.length(); i++) {
            final var c = text.charAt(i);
            if (c == '\\' && quote == '"') {
                i++;
            } else if (c == quote) {
                if (quote == '\'' && i + 1 < text.length() && text.charAt(i + 1) == quote) {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }
        throw new InvalidYaml();
    }

    private static String decodeQuote(final String text) {
        final var lines = text.lines().toList();
        return YamlScalars.quoted(lines, 0, lines.getFirst(), true);
    }

    private static void checkDepth(final int depth) {
        if (depth > MAX_DEPTH) {
            throw new InvalidYaml();
        }
    }

    private static final class InvalidYaml extends RuntimeException {
        private InvalidYaml() {
            super(null, null, false, false);
        }
    }
}
