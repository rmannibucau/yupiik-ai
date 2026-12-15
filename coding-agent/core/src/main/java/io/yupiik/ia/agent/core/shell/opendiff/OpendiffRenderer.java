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

import io.yupiik.fusion.framework.handlebars.HandlebarsCompiler;
import io.yupiik.fusion.framework.handlebars.spi.Template;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.OpendiffConfiguration;
import io.yupiik.language.tokenizer.Kind;
import io.yupiik.language.tokenizer.SyntaxHighlighter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Produces standalone offline HTML; owns neither the mapper nor any filesystem/process resources. */
public final class OpendiffRenderer {
    private final OpendiffConfiguration config;
    private final JsonMapper mapper;
    private final Template template;
    private final SyntaxHighlighter highlighter = new SyntaxHighlighter();

    public OpendiffRenderer(final OpendiffConfiguration config, final JsonMapper mapper) {
        this.config = Objects.requireNonNull(config, "config");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        template = new HandlebarsCompiler()
                .compile(new HandlebarsCompiler.CompilationContext(
                        new HandlebarsCompiler.Settings(), config.template()));
    }

    /**
     * Raw diff, branch, status, paths, and session metadata are untrusted data, never templates.
     * Template/CSS/script/HTML configuration is trusted operator-owned code.
     * @throws IllegalArgumentException if the diff exceeds the configured UTF-8 byte limit
     */
    public String render(
            final String raw,
            final String branch,
            final List<String> untracked,
            final String status,
            final String sessionId,
            final String sessionTitle) {
        final var source = text(raw);
        if (source.length() > config.maxDiffBytes()
                || source.getBytes(StandardCharsets.UTF_8).length > config.maxDiffBytes()) {
            throw new IllegalArgumentException("Diff exceeds maxDiffBytes (" + config.maxDiffBytes() + ")");
        }
        final var diff = DiffModel.parse(source);
        final var files = diff.files().stream().map(this::fileContext).toList();
        final var stat = Map.of(
                "files",
                files.size(),
                "additions",
                diff.files().stream()
                        .flatMap(file -> file.lines().stream())
                        .filter(line -> "add".equals(line.kind()))
                        .count(),
                "deletions",
                diff.files().stream()
                        .flatMap(file -> file.lines().stream())
                        .filter(line -> "delete".equals(line.kind()))
                        .count());
        final var structured = Map.<String, Object>of("files", files, "stat", stat);
        final var context = new LinkedHashMap<String, Object>();
        context.put("raw", source);
        context.put("files", files);
        context.put("stat", stat);
        context.put("diff", structured);
        context.put("diffJson", scriptJson(mapper.toString(structured)));
        context.put("singleHtml", html(diff, false));
        context.put("splitHtml", html(diff, true));
        context.put("branch", text(branch));
        context.put("status", text(status));
        context.put(
                "untracked",
                untracked == null
                        ? List.of()
                        : untracked.stream().map(OpendiffRenderer::text).toList());
        context.put("sessionId", text(sessionId));
        context.put("sessionTitle", text(sessionTitle));
        context.put("css", config.css());
        context.put("script", config.script());
        context.put("topHtml", config.topHtml());
        context.put("bottomHtml", config.bottomHtml());
        return template.render(context);
    }

    private Map<String, Object> fileContext(final DiffModel.File file) {
        return Map.of(
                "path", file.path(),
                "oldPath", file.oldPath(),
                "newPath", file.newPath(),
                "lines", file.lines().stream().map(this::lineContext).toList(),
                "splitRows",
                        file.splitRows().stream()
                                .map(row -> Map.of("left", lineContext(row.left()), "right", lineContext(row.right())))
                                .toList());
    }

    private Map<String, Object> lineContext(final DiffModel.Line line) {
        if (line == null) {
            return Map.of();
        }
        final var context = new LinkedHashMap<String, Object>();
        context.put("kind", line.kind());
        context.put("oldNumber", line.oldNumber());
        context.put("newNumber", line.newNumber());
        context.put("text", line.text());
        context.put("noNewline", line.noNewline());
        return context;
    }

    private String html(final DiffModel diff, final boolean split) {
        if (diff.files().isEmpty()) {
            return "<p>No tracked changes.</p>";
        }
        final var out = new StringBuilder();
        for (final var file : diff.files()) {
            final var language = highlighter.guessLanguage(file.path());
            out.append("<section><h2>")
                    .append(escape(file.path()))
                    .append("</h2><table class=\"")
                    .append(split ? "split" : "single")
                    .append(
                            split
                                    ? "\"><colgroup><col class=\"gutter\"><col class=\"cell\"><col class=\"gutter\"><col class=\"cell\"></colgroup><tbody>"
                                    : "\"><colgroup><col class=\"gutter\"><col class=\"gutter\"><col><col></colgroup><tbody>");
            if (split) {
                for (final var row : file.splitRows()) {
                    if (row.left() != null && isMeta(row.left())) {
                        metadata(out, row.left());
                    } else {
                        out.append("<tr>");
                        number(out, row.left() == null ? null : row.left().oldNumber());
                        code(out, row.left(), language, 1, false);
                        number(out, row.right() == null ? null : row.right().newNumber());
                        code(out, row.right(), language, 1, false);
                        out.append("</tr>");
                    }
                }
            } else {
                for (final var line : file.lines()) {
                    if (isMeta(line)) {
                        metadata(out, line);
                    } else {
                        out.append("<tr>");
                        number(out, line.oldNumber());
                        number(out, line.newNumber());
                        code(out, line, language, 2, true);
                        out.append("</tr>");
                    }
                }
            }
            out.append("</tbody></table></section>");
        }
        return out.toString();
    }

    private boolean isMeta(final DiffModel.Line line) {
        return line.kind().equals("meta") || line.kind().equals("hunk");
    }

    private void metadata(final StringBuilder out, final DiffModel.Line line) {
        out.append("<tr class=\"")
                .append(line.kind())
                .append("\"><td colspan=\"4\"><pre>")
                .append(escape(line.text()))
                .append("</pre></td></tr>");
    }

    private void number(final StringBuilder out, final Integer number) {
        out.append("<td class=\"number\">");
        if (number != null) {
            out.append(number);
        }
        out.append("</td>");
    }

    private void code(
            final StringBuilder out,
            final DiffModel.Line line,
            final String language,
            final int colspan,
            final boolean prefix) {
        out.append("<td colspan=\"")
                .append(colspan)
                .append("\" class=\"code ")
                .append(line == null ? "empty" : line.kind())
                .append("\"><pre>");
        if (line != null) {
            if (prefix) {
                out.append(line.kind().equals("add") ? '+' : line.kind().equals("delete") ? '-' : ' ');
            }
            out.append(highlight(language, line.text()));
            if (line.noNewline()) {
                out.append("<span class=\"marker\">\\ No newline at end of file</span>");
            }
        }
        out.append("</pre></td>");
    }

    private String highlight(final String language, final String source) {
        // Bound per-line tokenizer work, and retain readable text for unknown languages or failures.
        if (language == null || source.length() > 10_000) {
            return escape(source);
        }
        try {
            final var out = new StringBuilder();
            for (final var token : highlighter.highlight(language, source)) {
                if (token.kind() == Kind.PLAIN || token.kind() == Kind.OPERATOR) {
                    out.append(escape(token.text()));
                } else {
                    out.append("<span class=\"token ")
                            .append(token.kind().name().toLowerCase(Locale.ROOT))
                            .append("\">")
                            .append(escape(token.text()))
                            .append("</span>");
                }
            }
            return out.toString();
        } catch (final RuntimeException failure) {
            return escape(source);
        }
    }

    private static String text(final String value) {
        return value == null ? "" : value;
    }

    private static String escape(final String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String scriptJson(final String value) {
        return value.replace("&", "\\u0026")
                .replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }
}
