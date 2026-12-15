/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJournalIdentifierValidationTest {
    @TempDir
    private Path directory;

    @Test
    void opaqueIdentifiersKeepTheirAsciiGrammarAndLengthBoundsAcrossRestart() {
        final var journal = new BestieJournal(directory.resolve("state"));
        final var valid = List.of("A", "Z", "a", "z", "0", "9", "A-_09azAZ", "z" + "_-".repeat(31) + "9");
        long revision = 0;
        for (final var id : valid) {
            final var entry = journal.commit(id, revision++, id, id, id.getBytes(UTF_8));
            assertEquals(id, entry.transactionId());
            assertEquals(id, entry.kind());
            assertEquals(id, entry.entityId());
            assertArrayEquals(
                    id.getBytes(UTF_8), journal.readBlob(entry.digests().getFirst()));
        }
        final var before = journal.snapshot();
        for (final var invalid : Arrays.asList(
                null,
                "",
                "-a",
                "_a",
                "a".repeat(65),
                " a",
                "a ",
                "a.b",
                "a/b",
                "a\\b",
                "a:b",
                "@",
                "[",
                "`",
                "{",
                "a\n",
                "a\r",
                "a\t",
                "a\u0000",
                "a\u007f",
                "a\u0080",
                "a\u00e9",
                "a\ud800",
                "a\udc00",
                "a\uffff")) {
            assertInvalid(() -> journal.commit(invalid, before.revision(), "kind", "entity", new byte[0]));
            assertInvalid(() -> journal.commit("transaction", before.revision(), invalid, "entity", new byte[0]));
            assertInvalid(() -> journal.commit("transaction", before.revision(), "kind", invalid, new byte[0]));
        }
        assertEquals(before, journal.snapshot(), "Invalid identifiers cannot append or change revisions");
        journal.checkpoint();
        assertEquals(before, new BestieJournal(directory.resolve("state")).snapshot());
    }

    @Test
    void contentDigestsRemainExactly64LowercaseHexCharacters() {
        final var journal = new BestieJournal(directory.resolve("state"));
        for (final var valid : List.of("0".repeat(64), "f".repeat(64), "0123456789abcdef".repeat(4))) {
            assertEquals(
                    "not-ready",
                    assertThrows(BestieJournal.JournalException.class, () -> journal.readBlob(valid))
                            .code(),
                    "A syntactically valid digest still needs a committed reference");
        }
        final var before = journal.snapshot();
        for (final var invalid : Arrays.asList(
                null, "", "0".repeat(63), "0".repeat(65), "A".repeat(64), "F".repeat(64), "g".repeat(64))) {
            assertInvalid(() -> journal.readBlob(invalid));
        }
        for (final var character : new char[] {
            '/', ':', '@', 'G', '`', 'g', '{', '-', '_', '\n', '\r', '\t', '\0', '\u007f', '\u0080', '\u00e9', '\ud800',
            '\udc00', '\uffff'
        }) {
            assertInvalid(() -> journal.readBlob(character + "0".repeat(63)));
            assertInvalid(() -> journal.readBlob("0".repeat(31) + character + "0".repeat(32)));
            assertInvalid(() -> journal.readBlob("0".repeat(63) + character));
        }
        assertEquals(before, journal.snapshot());
    }

    private void assertInvalid(final Runnable operation) {
        assertEquals(
                "invalid-definition",
                assertThrows(BestieJournal.JournalException.class, operation::run)
                        .code());
    }
}
