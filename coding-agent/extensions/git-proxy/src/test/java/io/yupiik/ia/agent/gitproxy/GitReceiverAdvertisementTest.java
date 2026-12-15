/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitReceiverAdvertisementTest {
    private static final String REF = "refs/heads/topic";
    private static final String BASE = "a".repeat(40);
    private static final String CAPS =
            "report-status report-status-v2 delete-refs side-band-64k quiet atomic ofs-delta object-format=sha1"
                    + " agent=git/2.50.0";

    @Test
    void exactSelectedHeadDoesNotSelectOtherRefsOrAdvertisedCapabilities() throws Exception {
        final var bytes = response(BASE + ' ' + REF + '\0' + CAPS + '\n', "b".repeat(40) + " refs/tags/v1\n");
        final var advertisement = GitReceiverAdvertisement.parse(bytes);
        assertEquals(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), advertisement.digest());
        Arrays.fill(bytes, (byte) '!');
        assertDoesNotThrow(() -> advertisement.requireHead(REF, BASE));
        assertThrows(IOException.class, () -> advertisement.requireHead(REF, "b".repeat(40)));
        assertThrows(IOException.class, () -> advertisement.requireHead("refs/heads/other", BASE));
        assertThrows(IOException.class, () -> advertisement.requireHead(null, BASE));
        assertThrows(IOException.class, () -> advertisement.requireHead(REF, null));
    }

    @Test
    void everyTruncationAndInputOrRefCountOverflowFailsClosed() throws Exception {
        final var bytes = response(BASE + ' ' + REF + '\0' + CAPS + '\n');
        for (int length = 0; length < bytes.length; length++) {
            final var truncated = Arrays.copyOf(bytes, length);
            assertThrows(IOException.class, () -> GitReceiverAdvertisement.parse(truncated));
        }
        assertThrows(IOException.class, () -> GitReceiverAdvertisement.parse(null));
        assertThrows(IOException.class, () -> GitReceiverAdvertisement.parse(new byte[1024 * 1024 + 1]));
        final var refs = new StringBuilder(preamble());
        refs.append(packet(BASE + ' ' + REF + '\0' + CAPS + '\n'));
        for (int i = 1; i < 4096; i++) {
            refs.append(packet(BASE + " refs/heads/ref-" + i + '\n'));
        }
        assertDoesNotThrow(() -> GitReceiverAdvertisement.parse((refs + "0000").getBytes(US_ASCII)));
        refs.append(packet(BASE + " refs/heads/overflow\n"));
        assertThrows(IOException.class, () -> GitReceiverAdvertisement.parse((refs + "0000").getBytes(US_ASCII)));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "service",
                "preamble-flush",
                "no-refs",
                "missing-caps",
                "duplicate-ref",
                "late-caps",
                "duplicate-cap",
                "duplicate-format",
                "format",
                "missing-format",
                "missing-status",
                "empty-cap",
                "empty-value",
                "extra-nul",
                "newline",
                "non-ascii",
                "uppercase-oid",
                "zero-oid",
                "empty-repo",
                "ref-traversal",
                "ref-lock",
                "ref-dot",
                "ref-control",
                "peeled",
                "shallow",
                "bad-length",
                "delimiter",
                "response-end",
                "empty-packet",
                "extra-flush",
                "trailing",
                "sideband",
                "version-two"
            })
    void unsupportedFramingAndAmbiguousFeaturesAreRejected(final String mutation) {
        final var first = BASE + ' ' + REF + '\0' + CAPS + '\n';
        final var normal = preamble() + packet(first) + "0000";
        final var raw =
                switch (mutation) {
                    case "service" -> normal.replace("git-receive-pack", "git-upload-packX");
                    case "preamble-flush" -> packet("# service=git-receive-pack\n") + packet(first) + "0000";
                    case "no-refs" -> preamble() + "0000";
                    case "missing-caps" -> preamble() + packet(BASE + ' ' + REF + '\n') + "0000";
                    case "duplicate-ref" -> preamble() + packet(first) + packet(BASE + ' ' + REF + '\n') + "0000";
                    case "late-caps" ->
                        preamble() + packet(first) + packet(BASE + " refs/heads/other\0report-status\n") + "0000";
                    case "duplicate-cap" ->
                        preamble()
                                + packet(first.replace("report-status report-status-v2", "report-status report-status"))
                                + "0000";
                    case "duplicate-format" ->
                        preamble()
                                + packet(first.replace("object-format=sha1", "object-format=sha1 object-format=sha256"))
                                + "0000";
                    case "format" -> preamble() + packet(first.replace("sha1", "sha256")) + "0000";
                    case "missing-format" -> preamble() + packet(first.replace("object-format=sha1 ", "")) + "0000";
                    case "missing-status" -> preamble() + packet(first.replace("report-status ", "")) + "0000";
                    case "empty-cap" ->
                        preamble() + packet(first.replace("report-status ", "report-status  ")) + "0000";
                    case "empty-value" ->
                        preamble() + packet(first.replace("object-format=sha1", "object-format=")) + "0000";
                    case "extra-nul" -> preamble() + packet(first.replace("agent=", "\0agent=")) + "0000";
                    case "newline" -> preamble() + packet(first.replace("agent=", "\nagent=")) + "0000";
                    case "non-ascii" -> preamble() + packet(first.replace("agent=", "\u007fagent=")) + "0000";
                    case "uppercase-oid" -> preamble() + packet(first.replace(BASE, "A".repeat(40))) + "0000";
                    case "zero-oid" -> preamble() + packet(first.replace(BASE, "0".repeat(40))) + "0000";
                    case "empty-repo" -> preamble() + packet(first.replace(REF, "capabilities^{}")) + "0000";
                    case "ref-traversal" -> preamble() + packet(first.replace(REF, "refs/heads/a/../b")) + "0000";
                    case "ref-lock" -> preamble() + packet(first.replace(REF, "refs/heads/a.lock")) + "0000";
                    case "ref-dot" -> preamble() + packet(first.replace(REF, "refs/heads/a/.b")) + "0000";
                    case "ref-control" -> preamble() + packet(first.replace(REF, "refs/heads/a\r")) + "0000";
                    case "peeled" -> preamble() + packet(first) + packet(BASE + " refs/tags/v1^{}\n") + "0000";
                    case "shallow" -> preamble() + packet("shallow " + BASE + '\n') + "0000";
                    case "bad-length" -> preamble() + "zzzz" + packet(first) + "0000";
                    case "delimiter" -> preamble() + "0001";
                    case "response-end" -> preamble() + "0002";
                    case "empty-packet" -> preamble() + "0004" + packet(first) + "0000";
                    case "extra-flush" -> normal + "0000";
                    case "trailing" -> normal + "server-secret";
                    case "sideband" -> preamble() + packet('\1' + first) + "0000";
                    case "version-two" -> preamble() + packet("version 2\n") + "0000";
                    default -> throw new IllegalArgumentException(mutation);
                };
        final var failure =
                assertThrows(IOException.class, () -> GitReceiverAdvertisement.parse(raw.getBytes(US_ASCII)));
        assertEquals("Compatible exact Git receiver observation unavailable", failure.getMessage());
    }

    private static byte[] response(final String... refs) {
        final var body = new StringBuilder(preamble());
        for (final var ref : refs) {
            body.append(packet(ref));
        }
        return body.append("0000").toString().getBytes(US_ASCII);
    }

    private static String preamble() {
        return packet("# service=git-receive-pack\n") + "0000";
    }

    private static String packet(final String payload) {
        return String.format(Locale.ROOT, "%04x", payload.getBytes(US_ASCII).length + 4) + payload;
    }
}
