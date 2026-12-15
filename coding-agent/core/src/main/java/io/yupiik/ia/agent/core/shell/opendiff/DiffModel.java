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
package io.yupiik.ia.agent.core.shell.opendiff;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** A lossless line-oriented view of a Git unified diff, without executing Git or accessing files. */
public record DiffModel(List<File> files) {
    private static final Pattern HEADER =
            Pattern.compile("^diff --git (\"(?:\\\\.|[^\"])*\"|a/.*?) (\"(?:\\\\.|[^\"])*\"|b/.*)$");
    private static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*$");

    public DiffModel {
        files = List.copyOf(files);
    }

    public record File(String oldPath, String newPath, List<Line> lines) {
        public File {
            lines = List.copyOf(lines);
        }

        public String path() {
            return "/dev/null".equals(newPath) ? oldPath : newPath;
        }

        /** Pairs each contiguous replacement block by index, not by text similarity. */
        public List<Row> splitRows() {
            final var rows = new ArrayList<Row>();
            var index = 0;
            while (index < lines.size()) {
                final var line = lines.get(index);
                if (!line.kind().equals("delete") && !line.kind().equals("add")) {
                    rows.add(new Row(line, line));
                    index++;
                    continue;
                }
                final var removed = new ArrayList<Line>();
                final var added = new ArrayList<Line>();
                while (index < lines.size()) {
                    final var change = lines.get(index);
                    if (change.kind().equals("delete")) {
                        removed.add(change);
                    } else if (change.kind().equals("add")) {
                        added.add(change);
                    } else {
                        break;
                    }
                    index++;
                }
                for (var i = 0; i < Math.max(removed.size(), added.size()); i++) {
                    rows.add(new Row(
                            i < removed.size() ? removed.get(i) : null, i < added.size() ? added.get(i) : null));
                }
            }
            return List.copyOf(rows);
        }
    }

    /** kind is one of meta, hunk, context, delete, add. Numbers are absent for metadata. */
    public record Line(String kind, Integer oldNumber, Integer newNumber, String text, boolean noNewline) {}

    public record Row(Line left, Line right) {}

    public static DiffModel parse(final String raw) {
        final var files = new ArrayList<File>();
        var lines = new ArrayList<Line>();
        var oldPath = "";
        var newPath = "";
        var started = false;
        var inHunk = false;
        var oldNumber = 0;
        var newNumber = 0;
        for (final var text : (raw == null ? "" : raw).lines().toList()) {
            if (text.startsWith("diff --git ")) {
                if (started) {
                    files.add(new File(oldPath, newPath, lines));
                }
                lines = new ArrayList<>();
                final var header = HEADER.matcher(text);
                oldPath = header.matches() ? path(header.group(1)) : text.substring(11);
                newPath = header.matches() ? path(header.group(2)) : oldPath;
                started = true;
                inHunk = false;
            }
            if (!started) {
                started = true; // Also tolerate standalone unified patches and diagnostic text.
            }
            if (text.equals("\\ No newline at end of file") && !lines.isEmpty()) {
                final var previous = lines.removeLast();
                lines.add(new Line(previous.kind(), previous.oldNumber(), previous.newNumber(), previous.text(), true));
                continue;
            }
            final var hunk = HUNK.matcher(text);
            if (hunk.matches()) {
                try {
                    oldNumber = Integer.parseInt(hunk.group(1));
                    newNumber = Integer.parseInt(hunk.group(2));
                    inHunk = true;
                    lines.add(new Line("hunk", null, null, text, false));
                    continue;
                } catch (final NumberFormatException invalid) {
                    inHunk = false; // Malformed or out-of-range headers remain visible metadata.
                }
            }
            if (inHunk && !text.isEmpty()) {
                switch (text.charAt(0)) {
                    case ' ' -> {
                        lines.add(new Line("context", oldNumber++, newNumber++, text.substring(1), false));
                        continue;
                    }
                    case '-' -> {
                        lines.add(new Line("delete", oldNumber++, null, text.substring(1), false));
                        continue;
                    }
                    case '+' -> {
                        lines.add(new Line("add", null, newNumber++, text.substring(1), false));
                        continue;
                    }
                    default -> inHunk = false;
                }
            }
            if (text.startsWith("--- ")) {
                oldPath = path(text.substring(4));
            } else if (text.startsWith("+++ ")) {
                newPath = path(text.substring(4));
            } else if (text.startsWith("rename from ")) {
                oldPath = unquote(text.substring(12));
            } else if (text.startsWith("rename to ")) {
                newPath = unquote(text.substring(10));
            }
            lines.add(new Line("meta", null, null, text, false));
        }
        if (started) {
            files.add(new File(oldPath, newPath, lines));
        }
        return new DiffModel(files);
    }

    /** Decodes Git's C-quoted UTF-8 paths, including octal byte escapes. */
    private static String unquote(final String raw) {
        if (!raw.startsWith("\"") || !raw.endsWith("\"")) {
            return raw;
        }
        final var bytes = raw.substring(1, raw.length() - 1).getBytes(StandardCharsets.UTF_8);
        final var decoded = new ByteArrayOutputStream(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            int ch = Byte.toUnsignedInt(bytes[i]);
            if (ch == '\\' && i + 1 < bytes.length) {
                ch = Byte.toUnsignedInt(bytes[++i]);
                if (ch >= '0' && ch <= '7') {
                    var octal = ch - '0';
                    for (int digit = 1;
                            digit < 3 && i + 1 < bytes.length && bytes[i + 1] >= '0' && bytes[i + 1] <= '7';
                            digit++) {
                        octal = octal * 8 + bytes[++i] - '0';
                    }
                    ch = octal;
                } else {
                    ch = switch (ch) {
                        case 'a' -> 7;
                        case 'b' -> '\b';
                        case 't' -> '\t';
                        case 'n' -> '\n';
                        case 'v' -> 11;
                        case 'f' -> '\f';
                        case 'r' -> '\r';
                        default -> ch;
                    };
                }
            }
            decoded.write(ch);
        }
        return decoded.toString(StandardCharsets.UTF_8);
    }

    private static String path(final String raw) {
        final var value = unquote(raw);
        return value.startsWith("a/") || value.startsWith("b/") ? value.substring(2) : value;
    }
}
