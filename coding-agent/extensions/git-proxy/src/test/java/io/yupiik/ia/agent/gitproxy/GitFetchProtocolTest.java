/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

class GitFetchProtocolTest {
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(65536, 16, 65536, 65536, Duration.ofSeconds(2));

    @Test
    void exactClassicRequestAndCommitAcquisitionAreDefensivelyOwned() throws Exception {
        final var content = ("tree " + "a".repeat(40) + "\n\nmessage\n").getBytes(US_ASCII);
        final var oid = oid(content);
        assertEquals("0032want " + oid + "\n00000009done\n", new String(GitFetchProtocol.request(oid), US_ASCII));
        final var response = response(content, 1);
        final var result = GitFetchProtocol.response(oid, response, LIMITS);
        assertArrayEquals(content, result.commit());
        Arrays.fill(response, (byte) 0);
        final var copy = result.commit();
        copy[0] = 0;
        assertArrayEquals(content, result.commit());
        final var pack = result.pack();
        pack[0] = 0;
        assertEquals('P', result.pack()[0]);
    }

    @Test
    void malformedNegotiationPackAndUnrequestedIdentitiesFailClosed() throws Exception {
        final var content = ("tree " + "a".repeat(40) + "\n\nx\n").getBytes(US_ASCII);
        final var oid = oid(content);
        final var valid = response(content, 1);
        assertThrows(IOException.class, () -> GitFetchProtocol.response("b".repeat(40), valid, LIMITS));
        assertThrows(
                IOException.class,
                () -> GitFetchProtocol.response(oid, Arrays.copyOf(valid, valid.length - 1), LIMITS));
        assertThrows(
                IOException.class,
                () -> GitFetchProtocol.response(oid, Arrays.copyOf(valid, valid.length + 1), LIMITS));
        final var malformed = valid.clone();
        malformed[4] = 'A';
        assertThrows(IOException.class, () -> GitFetchProtocol.response(oid, malformed, LIMITS));
        assertThrows(IOException.class, () -> GitFetchProtocol.response(oid, response(content, 3), LIMITS));
        assertThrows(IllegalArgumentException.class, () -> GitFetchProtocol.request("0".repeat(40)));
        assertThrows(IllegalArgumentException.class, () -> GitFetchProtocol.request("A".repeat(40)));
    }

    @Test
    void cancellationDuringPostPreflightInflationCannotReturnEvidence() throws Exception {
        final var content = ("tree " + "a".repeat(40) + "\n\nx\n").getBytes(US_ASCII);
        final var checks = new AtomicInteger();
        assertThrows(
                IOException.class,
                () -> GitFetchProtocol.response(
                        oid(content), response(content, 1), LIMITS, () -> checks.incrementAndGet() >= 3));
        assertEquals(3, checks.get(), "Cancellation reached extraction after full preflight");
    }

    private static String oid(final byte[] content) throws Exception {
        final var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("commit " + content.length + '\0').getBytes(US_ASCII));
        return HexFormat.of().formatHex(digest.digest(content));
    }

    private static byte[] response(final byte[] content, final int type) throws Exception {
        final var pack = new ByteArrayOutputStream();
        pack.writeBytes(new byte[] {'P', 'A', 'C', 'K', 0, 0, 0, 2, 0, 0, 0, 1});
        int remaining = content.length >>> 4;
        pack.write((type << 4) | (content.length & 15) | (remaining == 0 ? 0 : 128));
        while (remaining != 0) {
            final int bits = remaining & 127;
            remaining >>>= 7;
            pack.write(bits | (remaining == 0 ? 0 : 128));
        }
        try (final var deflater = new DeflaterOutputStream(pack)) {
            deflater.write(content);
        }
        final var body = pack.toByteArray();
        final var response = new ByteArrayOutputStream();
        response.writeBytes("0008NAK\n".getBytes(US_ASCII));
        response.writeBytes(body);
        response.writeBytes(MessageDigest.getInstance("SHA-1").digest(body));
        return response.toByteArray();
    }
}
