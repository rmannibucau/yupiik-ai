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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class DiffLayoutTest {
    private static final String EOF = "\\ No newline at end of file";

    @Test
    void previewKeepsSmallDiffSemanticsIncludingRealLineEndings() {
        final var samples = List.of("", "\n", "\n\n", "a", "a\n", "a\r\n", "\ufeffa\n", "a\nb\n", "b\na\n");
        for (final var before : samples) {
            for (final var after : samples) {
                assertEquals(DiffLayout.between(before, after), DiffLayout.preview(before, after));
            }
        }
        assertEquals(DiffLayout.between(null, "a"), DiffLayout.preview(null, "a"));
        assertEquals(List.of("(content unavailable)"), DiffLayout.preview("a", null));
    }

    @Test
    void previewTrimsLargeCommonRegionsBeforeComparisonLimits() {
        final var context = "x".repeat(69);
        final var prefix = (context + "\n").repeat(2100);
        final var suffix = (context + "\n").repeat(100);
        assertTrue(prefix.length() > DiffLayout.MAX_CHARS);
        assertEquals(
                List.of(
                        "@@ -2098,7 +2098,7 @@",
                        " " + context,
                        " " + context,
                        " " + context,
                        "-old",
                        "+new",
                        " " + context,
                        " " + context,
                        " " + context),
                DiffLayout.preview(prefix + "old\n" + suffix, prefix + "new\n" + suffix));
        assertEquals(
                List.of(
                        "@@ -2098,6 +2098,7 @@",
                        " " + context,
                        " " + context,
                        " " + context,
                        "+inserted",
                        " " + context,
                        " " + context,
                        " " + context),
                DiffLayout.preview(prefix + suffix, prefix + "inserted\n" + suffix));
        assertEquals(
                List.of(
                        "@@ -2098,7 +2098,6 @@",
                        " " + context,
                        " " + context,
                        " " + context,
                        "-deleted",
                        " " + context,
                        " " + context,
                        " " + context),
                DiffLayout.preview(prefix + "deleted\n" + suffix, prefix + suffix));
        assertEquals(List.of("(diff omitted: content limit)"), DiffLayout.between(prefix, prefix + "new\n"));
    }

    @Test
    void previewRetainsOriginalEofCrAndBomAtLargeCoordinates() {
        final var prefix = "same\n".repeat(3000);
        assertEquals(
                List.of("@@ -2998,4 +2998,4 @@", " same", " same", " same", "-last\r", EOF, "+last\r"),
                DiffLayout.preview(prefix + "last\r", prefix + "last\r\n"));
        assertEquals(
                List.of("@@ -1,4 +1,4 @@", "-\ufeffold\r", "+\ufeffnew\r", " same", " same", " same"),
                DiffLayout.preview("\ufeffold\r\n" + prefix, "\ufeffnew\r\n" + prefix));
        assertEquals(
                List.of("@@ -2998,3 +2998,4 @@", " same", " same", " same", "+"),
                DiffLayout.preview(prefix, prefix + "\n"));
    }

    @Test
    void previewBoundsCaptureBeforeIndexingEvenNewlineDenseInput() {
        final var captured = "\n".repeat(262_144);
        assertEquals(List.of("(no text changes)"), DiffLayout.preview(captured, captured));
        assertEquals(
                List.of("... partial: preview omitted: capture character limit (262144 per side)"),
                DiffLayout.preview(captured + "x", "new"));
        assertEquals(
                List.of("... partial: preview omitted: capture character limit (262144 per side)"),
                DiffLayout.preview("old", captured + "x"));
    }

    @Test
    void previewWorkLimitShowsExactHeadAndTailRatherThanDiffingClippedSnapshots() {
        final var prefix = "same\n".repeat(2100);
        final var out = DiffLayout.preview(prefix + "old\n".repeat(2001), prefix + "new\n".repeat(2001));
        assertEquals(
                "... partial: changed region exceeds line/work limit (2000 per side)"
                        + "; exact before/after excerpts only, not a complete diff",
                out.getFirst());
        assertTrue(out.contains("... partial before line 2101 (exact)"));
        assertTrue(out.contains("... partial before: lines 2104-4098 omitted"));
        assertTrue(out.contains("... partial after line 4101 (exact)"));
        assertEquals(6, out.stream().filter("-old"::equals).count());
        assertEquals(6, out.stream().filter("+new"::equals).count());
        assertTrue(out.stream().noneMatch(it -> it.startsWith("@@")));
        assertTrue(out.size() <= DiffLayout.MAX_OUTPUT_LINES);
        assertTrue(DiffLayout.split(out).stream().anyMatch(row -> row.metadata().startsWith("... partial:")));
        final var atLimit = DiffLayout.preview("old\n".repeat(2000), "new\n".repeat(2000));
        assertEquals(DiffLayout.between("old\n".repeat(2000), "new\n".repeat(2000)), atLimit);
        assertTrue(atLimit.contains("... deletions truncated"));
        assertTrue(atLimit.contains("... additions truncated"));
    }

    @Test
    void previewCharacterLimitNeverInventsAnEofForClippedLines() {
        final var longLine = "x".repeat(DiffLayout.MAX_CHARS + 1);
        final var out = DiffLayout.preview("head\r\n" + longLine + "\ntail", "new\r\nshort\nend\n");
        assertEquals(
                "... partial: changed region exceeds character limit (131072 per side)"
                        + "; exact before/after excerpts only, not a complete diff",
                out.getFirst());
        assertTrue(out.contains("-head\r"));
        assertTrue(out.contains("... partial before line 2 omitted: excerpt character limit"));
        assertTrue(out.contains("-tail"));
        assertTrue(out.contains("+end"));
        assertEquals(1, out.stream().filter(EOF::equals).count());
        assertTrue(out.stream().noneMatch(it -> it.startsWith("@@")));
        assertTrue(out.stream().noneMatch(it -> it.startsWith("-x")));
    }

    @Test
    void previewPartialCreationDeletionAndCombinedLimitsRemainExplicit() {
        final var text = "x".repeat(70) + "\n";
        final var captured = text.repeat(2001);
        final var creation = DiffLayout.preview(null, captured);
        assertTrue(creation.getFirst().contains("line/work limit (2000 per side) and character limit"));
        assertTrue(creation.contains("... partial before: no lines in changed region"));
        assertTrue(creation.contains("+" + text.stripTrailing()));
        final var deletion = DiffLayout.preview(captured, "");
        assertTrue(deletion.contains("... partial after: no lines in changed region"));
        assertTrue(deletion.contains("-" + text.stripTrailing()));
        assertTrue(creation.size() <= DiffLayout.MAX_OUTPUT_LINES);
        assertTrue(deletion.size() <= DiffLayout.MAX_OUTPUT_LINES);
    }

    @Test
    void previewRetainsExplicitOutputTruncationForLargeFilesWithManyChanges() {
        final var prefix = "same\n".repeat(3000);
        final var before = new StringBuilder(prefix);
        final var after = new StringBuilder(prefix);
        for (var i = 0; i < 100; i++) {
            before.append("old\n").append("context\n".repeat(7));
            after.append("new\n").append("context\n".repeat(7));
        }
        final var out = DiffLayout.preview(before.toString(), after.toString());
        assertTrue(out.size() <= DiffLayout.MAX_OUTPUT_LINES);
        assertEquals("... diff truncated", out.getLast());
        assertEquals("@@ -2998,7 +2998,7 @@", out.getFirst());
    }

    @Test
    void surroundingInsertionsAndDeletionsKeepTheMiddleUnchanged() {
        assertEquals(
                List.of("@@ -1,3 +1,5 @@", "+before", " a", " b", " c", "+after"),
                DiffLayout.between("a\nb\nc\n", "before\na\nb\nc\nafter\n"));
        assertEquals(
                List.of("@@ -1,5 +1,3 @@", "-before", " a", " b", " c", "-after"),
                DiffLayout.between("before\na\nb\nc\nafter\n", "a\nb\nc\n"));
        assertEquals(
                List.of("@@ -1,4 +1,4 @@", "-old", "+new", " a", " b", "-last", "+tail"),
                DiffLayout.between("old\na\nb\nlast\n", "new\na\nb\ntail\n"));
    }

    @Test
    void separatedChangesHaveIndependentCoordinatesAndThreeContextLines() {
        final var middle = "a\nb\nc\nd\ne\nf\ng\n";
        assertEquals(
                List.of("@@ -1,3 +1,4 @@", "+before", " a", " b", " c", "@@ -5,3 +6,4 @@", " e", " f", " g", "+after"),
                DiffLayout.between(middle, "before\n" + middle + "after\n"));
        assertEquals(
                List.of("@@ -1,4 +1,3 @@", "-before", " a", " b", " c", "@@ -6,4 +5,3 @@", " e", " f", " g", "-after"),
                DiffLayout.between("before\n" + middle + "after\n", middle));
        assertEquals(
                List.of("@@ -1,6 +1,8 @@", "+before", " a", " b", " c", " d", " e", " f", "+after"),
                DiffLayout.between("a\nb\nc\nd\ne\nf\n", "before\na\nb\nc\nd\ne\nf\nafter\n"));
    }

    @Test
    void repeatedLinesUseDeterministicDeletionFirstMatching() {
        assertEquals(List.of("@@ -1,3 +1,3 @@", "-a", " b", " a", "+b"), DiffLayout.between("a\nb\na\n", "b\na\nb\n"));
        assertEquals(
                List.of("@@ -1,3 +1,5 @@", "+before", " same", " same", " same", "+after"),
                DiffLayout.between("same\nsame\nsame\n", "before\nsame\nsame\nsame\nafter\n"));
    }

    @Test
    void manyHunksAndMissingNewlineMarkersStayWithinTheOutputBudget() {
        final var before = new StringBuilder();
        final var after = new StringBuilder();
        for (var i = 0; i < 100; i++) {
            before.append("old\n");
            after.append("new\n");
            before.append("context\n".repeat(7));
            after.append("context\n".repeat(7));
        }
        final var hunks = DiffLayout.between(before.toString(), after.toString());
        assertTrue(hunks.size() <= DiffLayout.MAX_OUTPUT_LINES);
        assertEquals("... diff truncated", hunks.getLast());
        final var replacement = DiffLayout.between("old\n".repeat(109) + "last", "new\n".repeat(109) + "tail");
        assertTrue(replacement.size() <= DiffLayout.MAX_OUTPUT_LINES);
        assertEquals(2, replacement.stream().filter(EOF::equals).count());
    }

    @Test
    void creationDeletionAndUpdateUseRealLineCounts() {
        assertEquals(List.of("@@ -0,0 +1,1 @@", "+a"), DiffLayout.between(null, "a\n"));
        assertEquals(List.of("@@ -1,1 +0,0 @@", "-a"), DiffLayout.between("a\n", ""));
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a", "+b"), DiffLayout.between("a\n", "b\n"));
        assertEquals(List.of("@@ -0,0 +1,1 @@", "+a", EOF), DiffLayout.between(null, "a"));
        assertEquals(List.of("@@ -1,1 +0,0 @@", "-a", EOF), DiffLayout.between("a", ""));
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a", EOF, "+b", EOF), DiffLayout.between("a", "b"));
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a", "+b", EOF), DiffLayout.between("a\n", "b"));
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a", EOF, "+b"), DiffLayout.between("a", "b\n"));
    }

    @Test
    void newlineOnlyChangesReplaceTheFinalRealLine() {
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a", EOF, "+a"), DiffLayout.between("a", "a\n"));
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a", "+a", EOF), DiffLayout.between("a\n", "a"));
        assertEquals(
                List.of("@@ -1,2 +1,2 @@", " first", "-last", EOF, "+last"),
                DiffLayout.between("first\nlast", "first\nlast\n"));
        assertEquals(
                List.of("@@ -1,2 +1,2 @@", " first", "-last", "+last", EOF),
                DiffLayout.between("first\nlast\n", "first\nlast"));
        assertEquals(List.of("@@ -1,1 +1,2 @@", "-a", EOF, "+a", "+b"), DiffLayout.between("a", "a\nb\n"));
        assertEquals(List.of("(no text changes)"), DiffLayout.between("a\n", "a\n"));
        assertEquals(List.of("(no text changes)"), DiffLayout.between("a", "a"));
    }

    @Test
    void emptyLinesAndCarriageReturnsRemainContent() {
        assertEquals(List.of("@@ -0,0 +1,1 @@", "+"), DiffLayout.between("", "\n"));
        assertEquals(List.of("@@ -1,1 +0,0 @@", "-"), DiffLayout.between("\n", ""));
        assertEquals(List.of("@@ -0,0 +1,2 @@", "+", "+"), DiffLayout.between(null, "\n\n"));
        assertEquals(List.of("@@ -1,1 +1,2 @@", " a", "+"), DiffLayout.between("a\n", "a\n\n"));
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a\r", "+a"), DiffLayout.between("a\r\n", "a\n"));
        assertEquals(List.of("@@ -1,1 +1,1 @@", "-a\r", EOF, "+a\r"), DiffLayout.between("a\r", "a\r\n"));
    }

    @Test
    void contextAndLimitsDoNotCountTheSplitSentinel() {
        assertEquals(
                List.of("@@ -2,4 +2,4 @@", " b", " c", " d", "-old", "+new"),
                DiffLayout.between("a\nb\nc\nd\nold\n", "a\nb\nc\nd\nnew\n"));
        assertEquals(
                List.of("@@ -1,2 +1,2 @@", "-old", "+new", " same", EOF), DiffLayout.between("old\nsame", "new\nsame"));
        // An unavailable EOF outside the context must not be annotated on an unrelated line.
        assertEquals(
                List.of("@@ -1,4 +1,4 @@", "-old", "+new", " a", " b", " c"),
                DiffLayout.between("old\na\nb\nc\nd\nlast", "new\na\nb\nc\nd\nlast"));
        assertEquals(
                List.of("(no text changes)"),
                DiffLayout.between("x\n".repeat(DiffLayout.MAX_LINES), "x\n".repeat(DiffLayout.MAX_LINES)));
        assertEquals(
                List.of("(diff omitted: line limit)"),
                DiffLayout.between("x\n".repeat(DiffLayout.MAX_LINES + 1), "new\n"));
        final var replacement = DiffLayout.between("old\n".repeat(2000), "new\n".repeat(2000));
        assertTrue(replacement.size() <= DiffLayout.MAX_OUTPUT_LINES);
        assertTrue(replacement.contains("... deletions truncated"));
        assertTrue(replacement.contains("... additions truncated"));
    }

    @Test
    void headerLikeContentIsPairedInsideNumberedHunksOnly() {
        assertEquals(
                List.of(
                        new DiffLayout.Row("", "", "--- a/one"),
                        new DiffLayout.Row("", "", "+++ b/one"),
                        new DiffLayout.Row("", "", "@@ -1,3 +1,3 @@"),
                        new DiffLayout.Row(" context", " context", ""),
                        new DiffLayout.Row("--- old", "+++ new", ""),
                        new DiffLayout.Row("---tail", "+++tail", ""),
                        new DiffLayout.Row("", "", "--- a/two"),
                        new DiffLayout.Row("", "", "+++ b/two"),
                        new DiffLayout.Row("", "", "@@ -1 +1 @@ function"),
                        new DiffLayout.Row("--- old", "+++ new", "")),
                DiffLayout.split(List.of(
                        "--- a/one",
                        "+++ b/one",
                        "@@ -1,3 +1,3 @@",
                        " context",
                        "--- old",
                        "---tail",
                        "+++ new",
                        "+++tail",
                        "--- a/two",
                        "+++ b/two",
                        "@@ -1 +1 @@ function",
                        "--- old",
                        "+++ new")));
    }

    @Test
    void headerLikeContentInPureAdditionAndDeletionHunks() {
        assertEquals(
                List.of(
                        new DiffLayout.Row("", "", "@@ -0,0 +1,1 @@"),
                        new DiffLayout.Row("", "+++ added", ""),
                        new DiffLayout.Row("", "", "--- a/next"),
                        new DiffLayout.Row("", "", "+++ b/next"),
                        new DiffLayout.Row("", "", "@@ -1,1 +0,0 @@"),
                        new DiffLayout.Row("--- removed", "", "")),
                DiffLayout.split(List.of(
                        "@@ -0,0 +1,1 @@", "+++ added", "--- a/next", "+++ b/next", "@@ -1,1 +0,0 @@", "--- removed")));
        assertEquals(
                List.of(new DiffLayout.Row("", "", "@@ -1,1 +1,1 @@"), new DiffLayout.Row("--- old", "+++ new", "")),
                DiffLayout.split(DiffLayout.between("-- old\n", "++ new\n")));
    }
}
