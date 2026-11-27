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
package io.yupiik.ia.agent.core.shell;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Pure, bounded text diff layout; never reads files or guesses unavailable content. */
public final class DiffLayout {
    public static final int MAX_CHARS = 131_072;
    public static final int MAX_LINES = 2_000;
    public static final int MAX_OUTPUT_LINES = 240;
    private static final Pattern HUNK =
            Pattern.compile("@@ -[0-9]+(?:,([0-9]{1,9}))? \\+[0-9]+(?:,([0-9]{1,9}))? @@.*");

    private DiffLayout() {}

    /**
     * Line-level LCS diff, with three context lines. Input limits bound the matching table to
     * four million short cells (about 8 MB), even for unrelated or repetitive files.
     * A null old text is only appropriate for a confirmed creation.
     */
    public static List<String> between(final String oldText, final String newText) {
        final var before = oldText == null ? "" : oldText;
        if (newText == null) {
            return List.of("(content unavailable)");
        }
        if (before.length() > MAX_CHARS || newText.length() > MAX_CHARS) {
            return List.of("(diff omitted: content limit)");
        }
        final var oldLines = lines(before);
        final var newLines = lines(newText);
        if (oldLines.size() > MAX_LINES || newLines.size() > MAX_LINES) {
            return List.of("(diff omitted: line limit)");
        }
        var prefix = 0;
        while (prefix < oldLines.size()
                && prefix < newLines.size()
                && oldLines.get(prefix).equals(newLines.get(prefix))) {
            prefix++;
        }
        if (prefix == oldLines.size() && prefix == newLines.size()) {
            return List.of("(no text changes)");
        }
        var oldEnd = oldLines.size();
        var newEnd = newLines.size();
        while (oldEnd > prefix && newEnd > prefix && oldLines.get(oldEnd - 1).equals(newLines.get(newEnd - 1))) {
            oldEnd--;
            newEnd--;
        }
        return hunks(edits(oldLines, newLines, prefix, oldEnd, newEnd));
    }

    private static List<Edit> edits(
            final List<Line> before, final List<Line> after, final int prefix, final int oldEnd, final int newEnd) {
        final var oldSize = oldEnd - prefix;
        final var newSize = newEnd - prefix;
        // LCS lengths cannot exceed MAX_LINES, so a signed short is sufficient.
        final var matches = new short[oldSize + 1][newSize + 1];
        for (var old = oldSize - 1; old >= 0; old--) {
            for (var next = newSize - 1; next >= 0; next--) {
                matches[old][next] = (short)
                        (before.get(prefix + old).equals(after.get(prefix + next))
                                ? 1 + matches[old + 1][next + 1]
                                : Math.max(matches[old + 1][next], matches[old][next + 1]));
            }
        }
        final var result = new ArrayList<Edit>(before.size() + after.size());
        for (var i = 0; i < prefix; i++) {
            result.add(new Edit(' ', before.get(i)));
        }
        var old = 0;
        var next = 0;
        while (old < oldSize || next < newSize) {
            if (old < oldSize && next < newSize && before.get(prefix + old).equals(after.get(prefix + next))) {
                result.add(new Edit(' ', before.get(prefix + old)));
                old++;
                next++;
            } else if (old < oldSize && (next == newSize || matches[old + 1][next] >= matches[old][next + 1])) {
                // Prefer deletions on ties, keeping replacement runs in unified-diff order.
                result.add(new Edit('-', before.get(prefix + old++)));
            } else {
                result.add(new Edit('+', after.get(prefix + next++)));
            }
        }
        for (var i = oldEnd; i < before.size(); i++) {
            result.add(new Edit(' ', before.get(i)));
        }
        return result;
    }

    private static List<String> hunks(final List<Edit> edits) {
        final var out = new ArrayList<String>();
        var cursor = 0;
        var old = 0;
        var next = 0;
        while (cursor < edits.size()) {
            var change = cursor;
            while (change < edits.size() && edits.get(change).kind() == ' ') {
                change++;
            }
            if (change == edits.size()) {
                break;
            }
            final var start = Math.max(cursor, change - 3);
            var lastChange = change;
            for (var i = change + 1; i < edits.size() && i - lastChange <= 7; i++) {
                if (edits.get(i).kind() != ' ') {
                    lastChange = i;
                }
            }
            final var end = Math.min(edits.size(), lastChange + 4);
            while (cursor < start) {
                final var kind = edits.get(cursor++).kind();
                old += kind == '+' ? 0 : 1;
                next += kind == '-' ? 0 : 1;
            }
            final var oldStart = old;
            final var newStart = next;
            for (var i = start; i < end; i++) {
                final var kind = edits.get(i).kind();
                old += kind == '+' ? 0 : 1;
                next += kind == '-' ? 0 : 1;
            }
            final var oldCount = old - oldStart;
            final var newCount = next - newStart;
            out.add("@@ -" + (oldCount == 0 ? oldStart : oldStart + 1) + "," + oldCount + " +"
                    + (newCount == 0 ? newStart : newStart + 1) + "," + newCount + " @@");
            var run = 0;
            char previous = ' ';
            for (var i = start; i < end; i++) {
                final var edit = edits.get(i);
                run = edit.kind() == previous ? run + 1 : 1;
                previous = edit.kind();
                if (edit.kind() == ' ' || run <= 110) {
                    append(out, String.valueOf(edit.kind()), edit.line());
                } else if (run == 111) {
                    out.add(edit.kind() == '-' ? "... deletions truncated" : "... additions truncated");
                }
            }
            cursor = end;
        }
        if (out.size() > MAX_OUTPUT_LINES) {
            var keep = MAX_OUTPUT_LINES - 1;
            // Never separate an unterminated source line from its EOF annotation.
            if (out.get(keep).equals("\\ No newline at end of file")) {
                keep--;
            }
            out.subList(keep, out.size()).clear();
            out.add("... diff truncated");
        }
        return List.copyOf(out);
    }

    private record Edit(char kind, Line line) {}

    private static void append(final List<String> out, final String prefix, final Line line) {
        out.add(prefix + line.text());
        if (!line.terminated()) {
            out.add("\\ No newline at end of file");
        }
    }

    private record Line(String text, boolean terminated) {}

    private static List<Line> lines(final String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        // Only the terminal split sentinel is synthetic. CR and real empty lines are content.
        final var parts = text.split("\n", -1);
        final var terminated = text.endsWith("\n");
        final var size = parts.length - (terminated ? 1 : 0);
        final var result = new ArrayList<Line>(size);
        for (var i = 0; i < size; i++) {
            result.add(new Line(parts[i], i < size - 1 || terminated));
        }
        return result;
    }

    /** A split row: empty cells are gaps; metadata is kept outside the two code columns. */
    public record Row(String left, String right, String metadata) {}

    /** Pairs deletion/addition runs; pure additions and deletions retain an empty opposite cell. */
    public static List<Row> split(final List<String> lines) {
        final var rows = new ArrayList<Row>();
        var oldRemaining = 0;
        var newRemaining = 0;
        for (var i = 0; i < Math.min(lines.size(), MAX_OUTPUT_LINES); ) {
            final var line = lines.get(i);
            if (line.startsWith("@@ ")) {
                final var hunk = HUNK.matcher(line);
                oldRemaining = 0;
                newRemaining = 0;
                if (hunk.matches()) {
                    oldRemaining = hunk.group(1) == null ? 1 : Integer.parseInt(hunk.group(1));
                    newRemaining = hunk.group(2) == null ? 1 : Integer.parseInt(hunk.group(2));
                }
            }
            if (line.startsWith("-") && (oldRemaining > 0 || !line.startsWith("--- "))) {
                final var deleted = new ArrayList<String>();
                final var added = new ArrayList<String>();
                while (i < Math.min(lines.size(), MAX_OUTPUT_LINES)
                        && lines.get(i).startsWith("-")
                        && (oldRemaining > 0 || !lines.get(i).startsWith("--- "))) {
                    deleted.add(lines.get(i++));
                    oldRemaining = Math.max(0, oldRemaining - 1);
                }
                while (i < Math.min(lines.size(), MAX_OUTPUT_LINES)
                        && lines.get(i).startsWith("+")
                        && (newRemaining > 0 || !lines.get(i).startsWith("+++"))) {
                    added.add(lines.get(i++));
                    newRemaining = Math.max(0, newRemaining - 1);
                }
                for (var j = 0; j < Math.max(deleted.size(), added.size()); j++) {
                    rows.add(new Row(
                            j < deleted.size() ? deleted.get(j) : "", j < added.size() ? added.get(j) : "", ""));
                }
            } else if (line.startsWith("+") && (newRemaining > 0 || !line.startsWith("+++"))) {
                rows.add(new Row("", line, ""));
                newRemaining = Math.max(0, newRemaining - 1);
                i++;
            } else if (line.startsWith(" ")) {
                rows.add(new Row(line, line, ""));
                oldRemaining = Math.max(0, oldRemaining - 1);
                newRemaining = Math.max(0, newRemaining - 1);
                i++;
            } else {
                rows.add(new Row("", "", line));
                i++;
            }
        }
        return List.copyOf(rows);
    }
}
