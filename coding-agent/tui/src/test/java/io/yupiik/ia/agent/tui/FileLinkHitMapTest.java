/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tamboui.buffer.Buffer;
import dev.tamboui.buffer.Cell;
import dev.tamboui.layout.Rect;
import dev.tamboui.markdown.MarkdownStyles;
import dev.tamboui.style.Style;
import dev.tamboui.text.Line;
import dev.tamboui.text.Text;
import dev.tamboui.widgets.paragraph.Paragraph;
import io.yupiik.ia.agent.core.shell.links.LocalFileLink;
import org.junit.jupiter.api.Test;

class FileLinkHitMapTest {
    private final LocalFileLink target = new LocalFileLink("source.java", 2, 5);
    private final Style style = Style.EMPTY.withExtension(LocalFileLink.class, target);

    @Test
    void snapshotsAreImmutableAndUseScreenCoordinates() {
        final var buffer = Buffer.empty(new Rect(5, 3, 10, 2));
        buffer.setString(6, 3, "abc", style);
        final var map = FileLinkHitMap.snapshot(buffer);
        buffer.clear();
        assertEquals(target, map.at(6, 3).orElseThrow());
        assertEquals(target, map.at(8, 3).orElseThrow());
        assertTrue(map.at(5, 3).isEmpty());
        assertTrue(map.at(6, 4).isEmpty());
        assertTrue(map.at(-1, -1).isEmpty());
        assertTrue(FileLinkHitMap.snapshot(buffer).at(6, 3).isEmpty());
    }

    @Test
    void wideContinuationInheritsOnlyItsLeadingGlyph() {
        final var buffer = Buffer.empty(new Rect(0, 0, 12, 2));
        buffer.setString(1, 0, "\u754cX", style);
        final var map = FileLinkHitMap.snapshot(buffer);
        assertTrue(buffer.get(2, 0).isContinuation());
        assertEquals(target, map.at(1, 0).orElseThrow());
        assertEquals(target, map.at(2, 0).orElseThrow());
        assertEquals(target, map.at(3, 0).orElseThrow());
        buffer.set(4, 0, Cell.CONTINUATION);
        assertTrue(FileLinkHitMap.snapshot(buffer).at(4, 0).isEmpty());
    }

    @Test
    void coveredAndClippedTargetsCannotBeHit() {
        final var buffer = Buffer.empty(new Rect(0, 0, 8, 2));
        buffer.setString(0, 0, "target too long", style);
        // Overlay clears/replaces its cells; hidden source spans must not be used for hits.
        buffer.set(2, 0, new Cell(" ", Style.EMPTY));
        buffer.set(3, 0, new Cell("M", Style.EMPTY));
        final var map = FileLinkHitMap.snapshot(buffer);
        assertEquals(target, map.at(1, 0).orElseThrow());
        assertTrue(map.at(2, 0).isEmpty());
        assertTrue(map.at(3, 0).isEmpty());
        assertTrue(map.at(8, 0).isEmpty());
        buffer.clear();
        assertTrue(FileLinkHitMap.snapshot(buffer).at(1, 0).isEmpty());
    }

    @Test
    void wrappedMarkdownTargetsFollowRenderedRowsAndWideGlyphs() {
        final var rows = new MarkdownLines()
                .render("[ab \u754c cd ef gh](source.java#L2-L5)", 6, Style.EMPTY, MarkdownStyles.DEFAULTS);
        assertTrue(rows.size() > 1);
        final var area = new Rect(2, 1, 6, rows.size());
        final var buffer = Buffer.empty(new Rect(0, 0, 12, rows.size() + 2));
        Paragraph.builder().text(Text.from(rows.toArray(Line[]::new))).build().render(area, buffer);
        final var map = FileLinkHitMap.snapshot(buffer);
        var glyphs = 0;
        var continuations = 0;
        for (var y = area.y(); y < area.bottom(); y++) {
            for (var x = area.x(); x < area.right(); x++) {
                final var cell = buffer.get(x, y);
                if (!cell.symbol().isBlank() || cell.isContinuation()) {
                    assertEquals(target, map.at(x, y).orElseThrow(), "cell " + x + "," + y);
                    glyphs++;
                    if (cell.isContinuation()) {
                        continuations++;
                    }
                }
            }
        }
        assertTrue(glyphs > 6);
        assertEquals(1, continuations);
        assertTrue(map.at(area.right(), area.y()).isEmpty());
        assertTrue(map.at(area.x(), area.bottom()).isEmpty());
    }
}
