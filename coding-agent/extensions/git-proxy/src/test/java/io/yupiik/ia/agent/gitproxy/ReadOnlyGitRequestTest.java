/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

class ReadOnlyGitRequestTest {
    private static final String TYPE = "application/x-git-upload-pack-request";

    @Test
    void exactReadOperationsOnly() throws Exception {
        final var discovery =
                ReadOnlyGitRequest.parse("opaque-1.git/info/refs", "GET", "service=git-upload-pack", null, null);
        assertEquals("opaque-1", discovery.alias());
        assertTrue(discovery.discovery());
        assertArrayEquals(new byte[0], discovery.body(null, null, null));
        final var upload = ReadOnlyGitRequest.parse(
                "opaque-1.git/git-upload-pack", "POST", null, TYPE + "; charset=binary", "version=2");
        assertFalse(upload.discovery());
        assertEquals("version=2", upload.protocol());
        assertArrayEquals(new byte[] {1, 2}, upload.body(new ByteArrayInputStream(new byte[] {1, 2}), "2", null));
    }

    @Test
    void rejectsPathsUrlsWritesAndQueryInjectionWithoutEchoingContent() {
        for (final var suffix : List.of(
                "../private.git/info/refs",
                "a%2fb.git/info/refs",
                "a.git/%69nfo/refs",
                "https://host/a.git/info/refs",
                "a.git/git-receive-pack",
                "a.git/HEAD",
                "a.git/info/refs/",
                "a.git//info/refs")) {
            assertFalse(ReadOnlyGitRequest.matches(suffix));
            final var failure = assertThrows(
                    ReadOnlyGitRequest.Rejected.class,
                    () -> ReadOnlyGitRequest.parse(suffix, "GET", "service=git-upload-pack", null, null));
            assertEquals(404, failure.status());
            assertFalse(failure.toString().contains(suffix));
        }
        for (final var query : List.of(
                "service=git-receive-pack", "service=git-upload-pack&url=https://other", "service=git%2dupload-pack")) {
            assertEquals(
                    405,
                    assertThrows(
                                    ReadOnlyGitRequest.Rejected.class,
                                    () -> ReadOnlyGitRequest.parse("a.git/info/refs", "GET", query, null, null))
                            .status());
        }
        assertEquals(
                405,
                assertThrows(
                                ReadOnlyGitRequest.Rejected.class,
                                () -> ReadOnlyGitRequest.parse("a.git/git-upload-pack", "CONNECT", null, TYPE, null))
                        .status());
        assertEquals(
                405,
                assertThrows(
                                ReadOnlyGitRequest.Rejected.class,
                                () -> ReadOnlyGitRequest.parse("a.git/git-upload-pack", "POST", "x=y", TYPE, null))
                        .status());
        assertEquals(
                415,
                assertThrows(
                                ReadOnlyGitRequest.Rejected.class,
                                () -> ReadOnlyGitRequest.parse(
                                        "a.git/git-upload-pack", "POST", null, "text/plain", null))
                        .status());
        assertEquals(
                400,
                assertThrows(
                                ReadOnlyGitRequest.Rejected.class,
                                () -> ReadOnlyGitRequest.parse(
                                        "a.git/git-upload-pack", "POST", null, TYPE, "version=3"))
                        .status());
    }

    @Test
    void boundsDeclaredActualAndExpandedBodies() throws Exception {
        final var upload = ReadOnlyGitRequest.parse("a.git/git-upload-pack", "POST", null, TYPE, null);
        for (final var length : List.of("-1", "65537", "9999999999", "invalid")) {
            assertThrows(IOException.class, () -> upload.body(new ByteArrayInputStream(new byte[0]), length, null));
        }
        assertThrows(IOException.class, () -> upload.body(new ByteArrayInputStream(new byte[65537]), null, null));
        final var compressed = new ByteArrayOutputStream();
        try (final var gzip = new GZIPOutputStream(compressed)) {
            gzip.write(new byte[65537]);
        }
        assertThrows(
                IOException.class, () -> upload.body(new ByteArrayInputStream(compressed.toByteArray()), null, "gzip"));
        assertThrows(ReadOnlyGitRequest.Rejected.class, () -> upload.body(null, null, "br"));
        assertThrows(IOException.class, () -> upload.body(null, null, null));
    }
}
