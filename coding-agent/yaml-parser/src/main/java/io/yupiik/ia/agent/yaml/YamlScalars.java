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

import java.util.List;

final class YamlScalars {
    private YamlScalars() {
        // Utility class.
    }

    static boolean horizontalSpace(final char c) {
        return c == ' ' || c == '\t';
    }

    static String scalar(final List<String> lines, final int index, final String first) {
        if (first.isEmpty() || first.charAt(0) == '#') {
            return plain(lines, index, "", false);
        }
        return switch (first.charAt(0)) {
            case '\'', '"' -> quoted(lines, index, first, false);
            case '|', '>' -> block(lines, index, first, 0, false);
            default -> plain(lines, index, first, false);
        };
    }

    static String plain(final List<String> lines, final int index, final String first, final boolean complete) {
        final var value = new StringBuilder();
        var line = first;
        var blanks = 0;
        var row = index;
        for (; ; row++) {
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
        return !complete || onlyTrivia(lines, row + 1) ? value.toString() : null;
    }

    static boolean unsupportedPlain(final String value) {
        if (value.isEmpty()) {
            return false;
        }
        return switch (value.charAt(0)) {
            case '[', ']', '{', '}', '!', '&', '*', '%', '@', '`', ',' -> true;
            case '-', '?', ':' -> value.length() == 1 || horizontalSpace(value.charAt(1));
            default -> false;
        };
    }

    static int commentStart(final String line) {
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

    static String quoted(final List<String> lines, final int index, final String first, final boolean complete) {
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
                    return commentOrEnd(line, i + 1) && (!complete || onlyTrivia(lines, row + 1))
                            ? value.toString()
                            : null;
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

    static String block(
            final List<String> lines,
            final int index,
            final String header,
            final int parentIndent,
            final boolean complete) {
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
                    indent = spaces - parentIndent;
                    break;
                }
            }
            if (indent <= 0) {
                indent = 1;
            }
        }

        indent += parentIndent;
        final var value = new StringBuilder();
        var breaks = 0;
        var previousMoreIndented = false;
        for (var row = index + 1; row < lines.size(); row++) {
            final var line = lines.get(row);
            final var spaces = indentation(line);
            if (spaces < indent && spaces < line.length()) {
                if (complete && !onlyTrivia(lines, row)) {
                    return null;
                }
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

    static boolean trivia(final String line) {
        final var text = line.stripLeading();
        return text.isEmpty() || text.startsWith("#");
    }

    static boolean onlyTrivia(final List<String> lines, final int start) {
        for (var row = start; row < lines.size(); row++) {
            if (!trivia(lines.get(row))) {
                return false;
            }
        }
        return true;
    }

    static int indentation(final String line) {
        var spaces = 0;
        while (spaces < line.length() && line.charAt(spaces) == ' ') {
            spaces++;
        }
        return spaces;
    }
}
