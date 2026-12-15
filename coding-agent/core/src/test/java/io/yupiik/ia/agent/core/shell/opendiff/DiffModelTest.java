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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class DiffModelTest {
    @Test
    void multipleFilesHunksAndIndexedPairing() {
        final var model = DiffModel.parse("""
                diff --git a/One.java b/One.java
                index 123..456 100644
                --- a/One.java
                +++ b/One.java
                @@ -7,4 +10,3 @@ method
                 context
                -first
                -second
                +replacement
                 tail
                @@ -30 +40,2 @@
                -old
                +new
                +extra
                diff --git a/two.txt b/two.txt
                --- /dev/null
                +++ b/two.txt
                @@ -0,0 +1 @@
                +hello
                """);
        assertEquals(2, model.files().size());
        final var file = model.files().getFirst();
        assertEquals("One.java", file.path());
        final var code = file.lines().stream()
                .filter(line -> line.oldNumber() != null || line.newNumber() != null)
                .toList();
        assertEquals(new DiffModel.Line("context", 7, 10, "context", false), code.getFirst());
        assertEquals(new DiffModel.Line("delete", 8, null, "first", false), code.get(1));
        assertEquals(new DiffModel.Line("add", null, 11, "replacement", false), code.get(3));
        assertEquals(new DiffModel.Line("context", 10, 12, "tail", false), code.get(4));
        final var rows = file.splitRows().stream()
                .filter(row ->
                        row.left() == null || row.right() == null || row.left().oldNumber() != null)
                .toList();
        assertEquals("first", rows.get(1).left().text());
        assertEquals("replacement", rows.get(1).right().text());
        assertEquals("second", rows.get(2).left().text());
        assertNull(rows.get(2).right());
        assertEquals(30, rows.get(4).left().oldNumber());
        assertEquals(40, rows.get(4).right().newNumber());
        assertNull(rows.get(5).left());
        assertEquals(41, rows.get(5).right().newNumber());
        assertEquals("/dev/null", model.files().get(1).oldPath());
        assertEquals(1, model.files().get(1).lines().getLast().newNumber());
    }

    @Test
    void newlineMarkersRemainAttachedAndDoNotBreakReplacementPairing() {
        final var file = DiffModel.parse("""
                diff --git a/a.txt b/a.txt
                --- a/a.txt
                +++ b/a.txt
                @@ -1 +1 @@
                -old
                \\ No newline at end of file
                +new
                \\ No newline at end of file
                """).files().getFirst();
        final var row = file.splitRows().getLast();
        assertTrue(row.left().noNewline());
        assertTrue(row.right().noNewline());
        assertEquals("old", row.left().text());
        assertEquals("new", row.right().text());
        assertEquals(6, file.lines().size());
    }

    @Test
    void renameBinaryDeletionAndQuotedPaths() {
        final var model = DiffModel.parse("""
                diff --git a/old name.txt b/new name.txt
                similarity index 100%
                rename from old name.txt
                rename to new name.txt
                diff --git a/picture.png b/picture.png
                Binary files a/picture.png and b/picture.png differ
                diff --git "a/deleted file.txt" "b/deleted file.txt"
                deleted file mode 100644
                --- "a/deleted file.txt"
                +++ /dev/null
                @@ -1 +0,0 @@
                -gone
                """);
        assertEquals("old name.txt", model.files().getFirst().oldPath());
        assertEquals("new name.txt", model.files().getFirst().path());
        assertTrue(model.files().get(1).lines().getLast().text().startsWith("Binary files"));
        assertEquals("deleted file.txt", model.files().getLast().path());
        assertEquals(1, model.files().getLast().lines().getLast().oldNumber());
        assertNull(model.files().getLast().lines().getLast().newNumber());
    }

    @Test
    void toleratesEmptyMalformedAndHeaderLikeContent() {
        assertEquals(List.of(), DiffModel.parse(null).files());
        assertEquals(List.of(), DiffModel.parse("").files());
        final var file = DiffModel.parse("""
                --- a/a
                +++ b/a
                @@ -1 +1 @@
                --- looks like a header
                +++ also content
                @@ -99999999999999999999 +1 @@
                diagnostic
                """).files().getFirst();
        assertEquals("a", file.path());
        assertEquals("-- looks like a header", file.lines().get(3).text());
        assertEquals("delete", file.lines().get(3).kind());
        assertEquals("++ also content", file.lines().get(4).text());
        assertEquals("meta", file.lines().get(5).kind());
    }

    @Test
    void decodesGitQuotedPathsAndRenames() {
        final var model = DiffModel.parse("diff --git \"a/caf\\303\\251\\told.txt\" \"b/caf\\303\\251\\tnew.txt\"\n"
                + "rename from \"caf\\303\\251\\told.txt\"\nrename to \"caf\\303\\251\\tnew.txt\"\n");
        assertEquals("caf\u00e9\told.txt", model.files().getFirst().oldPath());
        assertEquals("caf\u00e9\tnew.txt", model.files().getFirst().newPath());
    }

    @Test
    void immutableCollections() {
        final var model = DiffModel.parse("diagnostic");
        assertThrows(UnsupportedOperationException.class, () -> model.files().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> model.files().getFirst().lines().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> model.files().getFirst().splitRows().clear());
    }
}
