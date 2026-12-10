/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell.links;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalFileLinkTest {
    @TempDir
    Path root;

    @Test
    void resolvesPathsAgainstTheOwningSessionWithoutFilesystemAccess() {
        assertEquals(root.resolve("src/A.java"), parse("./src/../src/A.java").resolve(root));
        assertEquals(root.getParent().resolve("outside"), parse("../outside").resolve(root));
        assertEquals(
                root.resolve("not-created"),
                parse(root.resolve("not-created").toString()).resolve(root));
        assertEquals(
                root.resolve("space + plus.txt"), parse("space%20+%20plus.txt").resolve(root));
        assertEquals(root.resolve("%20.txt"), parse("%2520.txt").resolve(root));
        assertEquals("caf\u00e9.txt", parse("caf%C3%A9.txt").path());
        assertEquals(
                root.resolve("a.txt"),
                parse(root.resolve("a.txt").toUri().toString()).resolve(root));
    }

    @Test
    void extractsSourceLocationsBeforeDecodingTheFileName() {
        assertEquals(new LocalFileLink("src/A.java", 12, 14), parse("src/A.java#L12-L14"));
        assertEquals(new LocalFileLink("src/A.java", 12, 14), parse("src/A.java#L12-14"));
        assertEquals(new LocalFileLink("src/A.java", 12, 12), parse("src/A.java:12:8"));
        assertEquals(new LocalFileLink("src/A.java", 12, 12), parse("src/A.java:12"));
        assertEquals(new LocalFileLink("docs.md", null, null), parse("docs.md#introduction"));
        assertEquals(new LocalFileLink("a#L12.txt", null, null), parse("a%23L12.txt"));
        assertEquals(new LocalFileLink("./a:12", null, null), parse("./a%3A12"));
    }

    @Test
    void rejectsRemoteExecutableMalformedAndControlDestinations() {
        for (final var invalid : List.of(
                "",
                " ",
                "#heading",
                "?query",
                "https://example.test/a",
                "mailto:a@b",
                "javascript:alert(1)",
                "data:text/html,x",
                "vscode://file/a",
                "//host/share",
                "\\\\host\\share",
                "file://host/a",
                "file://localhost/a",
                "file:relative.txt",
                "file:////host/a",
                "a?query",
                "a%00.txt",
                "a\n.txt",
                "a%1B.txt",
                "a%",
                "a%zz",
                "a%C0%AF",
                "%2F%2Fhost/share",
                "javascript%3Aalert(1)",
                "a#L10-L2",
                "a#L9999999999999999999")) {
            assertTrue(LocalFileLink.parse(invalid).isEmpty(), invalid);
        }
        assertTrue(LocalFileLink.parse(null).isEmpty());
    }

    private LocalFileLink parse(final String target) {
        return LocalFileLink.parse(target).orElseThrow(() -> new AssertionError(target));
    }
}
