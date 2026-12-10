/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tamboui.markdown.MarkdownStyles;
import dev.tamboui.style.Style;
import io.yupiik.ia.agent.core.shell.links.LocalFileLink;
import org.junit.jupiter.api.Test;

class MarkdownLocalFileLinksTest {
    private final MarkdownLines renderer = new MarkdownLines();

    @Test
    void wrappedCodeLabelPreservesLocalMetadataWithoutNativeHyperlink() {
        final var target = new LocalFileLink("src/My File.java", 2, 4);
        final var rows = renderer.render(
                "[**first** `second` third fourth](src/My%20File.java#L2-L4)", 9, Style.EMPTY, MarkdownStyles.DEFAULTS);
        assertTrue(rows.size() > 1);
        for (final var row : rows) {
            for (final var span : row.spans()) {
                if (!span.content().isBlank()) {
                    assertEquals(
                            target, span.style().extension(LocalFileLink.class).orElseThrow());
                    assertTrue(span.style().hyperlink().isEmpty());
                }
            }
        }
    }

    @Test
    void tablesAlsoCarryLinkMetadataOnCodeLabels() {
        final var rows = renderer.render(
                "| file |\n| --- |\n| [`source`](file:///tmp/source.java:7) |",
                60,
                Style.EMPTY,
                MarkdownStyles.DEFAULTS);
        final var span = rows.stream()
                .flatMap(row -> row.spans().stream())
                .filter(s -> s.content().contains("source"))
                .findFirst()
                .orElseThrow();
        assertEquals(
                new LocalFileLink("/tmp/source.java", 7, 7),
                span.style().extension(LocalFileLink.class).orElseThrow());
        assertTrue(span.style().hyperlink().isEmpty());
    }

    @Test
    void onlyWebAndMailLinksHaveNativeHyperlinks() {
        for (final var url : new String[] {"https://example.test/a", "http://example.test", "mailto:a@example.test"}) {
            final var span = renderer.render("[label](" + url + ")", 80, Style.EMPTY, MarkdownStyles.DEFAULTS)
                    .getFirst()
                    .spans()
                    .getFirst();
            assertTrue(span.style().hyperlink().isPresent(), url);
            assertTrue(span.style().extension(LocalFileLink.class).isEmpty(), url);
        }
        for (final var url :
                new String[] {"javascript:alert(1)", "data:text/plain,test", "ftp://example.test/a", "#section"}) {
            final var span = renderer.render("[label](" + url + ")", 80, Style.EMPTY, MarkdownStyles.DEFAULTS)
                    .getFirst()
                    .spans()
                    .getFirst();
            assertEquals(Style.EMPTY, span.style(), url);
        }
    }

    @Test
    void codeFencesAreNotActionableMarkdown() {
        final var rows =
                renderer.render("```text\n[label](file:///tmp/example)\n```", 80, Style.EMPTY, MarkdownStyles.DEFAULTS);
        assertFalse(rows.isEmpty());
        assertTrue(rows.stream()
                .flatMap(row -> row.spans().stream())
                .allMatch(span -> span.style().extension(LocalFileLink.class).isEmpty()
                        && span.style().hyperlink().isEmpty()));
    }
}
