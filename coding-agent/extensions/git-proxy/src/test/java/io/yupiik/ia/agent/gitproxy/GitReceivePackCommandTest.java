/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitReceivePackCommandTest {
    private static final String OLD = "a".repeat(40);
    private static final String NEW = "b".repeat(40);
    private static final String REF = "refs/heads/topic/one";
    private static final String CAPABILITIES = "report-status object-format=sha1";

    @ParameterizedTest
    @ValueSource(
            strings = {
                "report-status",
                "report-status object-format=sha1",
                "object-format=sha1 report-status",
                " report-status",
                " report-status object-format=sha1",
                " object-format=sha1 report-status"
            })
    void readsOnlyCommandAndFlushWithoutClaimingPackValidity(final String capabilities) throws Exception {
        final var prelude = prelude(payload(OLD, NEW, REF, capabilities));
        // Intentionally NOT a valid pack: parsing a command must never certify the remaining bytes.
        final var unvalidatedPack = new byte[] {'P', 'A', 'C', 'K', 0, (byte) 0xff, 1, 2};
        final var stream = new ByteArrayInputStream(concat(prelude, unvalidatedPack));
        final var command = GitReceivePackCommand.read(stream, REF, OLD);
        assertEquals(OLD, command.oldObject());
        assertEquals(NEW, command.newObject());
        assertEquals(REF, command.ref());
        assertEquals(prelude.length, command.packOffset());
        assertEquals(
                capabilities.contains("object-format=sha1")
                        ? Set.of("report-status", "object-format=sha1")
                        : Set.of("report-status"),
                command.capabilities());
        assertArrayEquals(unvalidatedPack, stream.readAllBytes());
        assertThrows(
                UnsupportedOperationException.class,
                () -> command.capabilities().clear());
    }

    @Test
    void actualNativeCommandFormatPreservesExactPackBoundary() throws Exception {
        // Native Git: refs/heads/topic NUL SP report-status object-format=sha1 (no LF).
        final var ref = "refs/heads/topic";
        final var prelude = prelude(payload(OLD, NEW, ref, " report-status object-format=sha1"));
        final var unvalidatedPack = bytes("PACK\0\0\0\2");
        final var stream = new ByteArrayInputStream(concat(prelude, unvalidatedPack));
        final var command = GitReceivePackCommand.read(stream, ref, OLD);
        assertEquals(OLD, command.oldObject());
        assertEquals(NEW, command.newObject());
        assertEquals(ref, command.ref());
        assertEquals(Set.of("report-status", "object-format=sha1"), command.capabilities());
        assertEquals(prelude.length, command.packOffset());
        assertArrayEquals(unvalidatedPack, stream.readAllBytes());
    }

    @Test
    void fragmentedBorrowedInputHasNoReadAheadAndIsNotClosed() throws Exception {
        final var data = prelude(payload(OLD, NEW, REF, " report-status") + '\n');
        final var closed = new boolean[1];
        try (final var stream = new InputStream() {
            private int offset;

            @Override
            public int read() {
                throw new AssertionError("Use bounded exact reads");
            }

            @Override
            public int read(final byte[] target, final int start, final int length) {
                assertFalse(closed[0]);
                assertTrue(offset < data.length, "Must not inspect pack bytes");
                final var count = Math.min(Math.min(length, 3), data.length - offset);
                System.arraycopy(data, offset, target, start, count);
                offset += count;
                return count;
            }

            @Override
            public void close() {
                closed[0] = true;
            }
        }) {
            assertEquals(
                    data.length, GitReceivePackCommand.read(stream, REF, OLD).packOffset());
            assertFalse(closed[0]);
        }
        assertTrue(closed[0]);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "000", "0000", "0001", "0002", "0003", "0004", "zzzz", "-001", "ffff", "0401"})
    void invalidPacketLengthsFailBeforeReadingUnboundedPayload(final String header) {
        assertThrows(IOException.class, () -> read(bytes(header)));
    }

    @Test
    void allTruncatedPreludePrefixesFail() {
        final var valid = prelude(payload(OLD, NEW, REF, CAPABILITIES));
        for (int length = 0; length < valid.length; length++) {
            final var prefix = Arrays.copyOf(valid, length);
            assertThrows(IOException.class, () -> read(prefix), "Truncated at " + length);
        }
    }

    @Test
    void uppercaseHexPacketLengthIsValidWithoutAllowingUppercaseObjectIds() throws Exception {
        final var valid = prelude(payload(OLD, NEW, REF, CAPABILITIES) + '\n');
        for (int i = 0; i < 4; i++) {
            valid[i] = (byte) Character.toUpperCase((char) valid[i]);
        }
        assertTrue(new String(valid, 0, 4, US_ASCII).chars().anyMatch(value -> value >= 'A' && value <= 'F'));
        assertEquals(NEW, read(valid).newObject());
        assertThrows(
                IOException.class, () -> read(prelude(payload(OLD, NEW.toUpperCase(Locale.ROOT), REF, CAPABILITIES))));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "  ",
                "report-status ",
                "  report-status",
                "   report-status object-format=sha1",
                " report-status ",
                " report-status  object-format=sha1",
                " report-status object-format=sha1 ",
                " report-status report-status",
                " report-status object-format=sha1 object-format=sha1",
                " object-format=sha1",
                " report-status object-format=sha256",
                " report-status unknown",
                "\treport-status",
                " \treport-status",
                " report-status\tobject-format=sha1",
                "report-status  object-format=sha1",
                "report-status report-status",
                "object-format=sha1",
                "report-status object-format=sha256",
                "report-status-v2",
                "report-status side-band-64k",
                "report-status quiet",
                "report-status atomic",
                "report-status push-options",
                "report-status agent=git/2.50",
                "report-status ofs-delta",
                "report-status delete-refs",
                "report-status thin-pack"
            })
    void unimplementedCapabilitiesAreNotNegotiated(final String capabilities) {
        assertThrows(IOException.class, () -> read(prelude(payload(OLD, NEW, REF, capabilities))));
    }

    @ParameterizedTest
    @ValueSource(strings = {CAPABILITIES, " " + CAPABILITIES})
    void oldObjectAndRefAreExactControllerBindings(final String capabilities) {
        assertThrows(IOException.class, () -> read(prelude(payload("c".repeat(40), NEW, REF, capabilities))));
        for (final var ref : Set.of(
                "refs/heads/other",
                "refs/heads/Topic/one",
                "refs/tags/topic/one",
                "HEAD",
                "refs/heads/topic/one/",
                "refs/heads/topic//one",
                "refs/heads/topic/one%00",
                "refs/heads/topic/../one")) {
            assertThrows(IOException.class, () -> read(prelude(payload(OLD, NEW, ref, capabilities))));
        }
    }

    @Test
    void creationDeletionNoopsAndMalformedObjectNamesFail() {
        assertThrows(IOException.class, () -> read(prelude(payload("0".repeat(40), NEW, REF, CAPABILITIES))));
        for (final var candidate : Set.of(
                "0".repeat(40), OLD, "b".repeat(39), "b".repeat(41), "b".repeat(64), "g".repeat(40), "-".repeat(40))) {
            assertThrows(IOException.class, () -> read(prelude(payload(OLD, candidate, REF, CAPABILITIES))));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {CAPABILITIES, " " + CAPABILITIES})
    void secondCommandsAndControlPacketsAreDenied(final String capabilities) {
        final var packet = packet(payload(OLD, NEW, REF, capabilities));
        for (final var following : Set.of("0001", "0002", "0004", "ffff")) {
            assertThrows(IOException.class, () -> read(concat(packet, bytes(following))));
        }
        assertThrows(IOException.class, () -> read(concat(packet, packet, bytes("0000"))));
        assertThrows(IOException.class, () -> read(prelude("push-cert\0report-status")));
    }

    @ParameterizedTest
    @ValueSource(strings = {CAPABILITIES, " " + CAPABILITIES})
    void nonAsciiExtraNulAndEmbeddedControlsAreDenied(final String capabilities) {
        final var payload = payload(OLD, NEW, REF, capabilities);
        for (final var malformed : Set.of(
                payload + '\0',
                payload + '\n' + '\n',
                payload + '\r',
                payload + '\t',
                payload + '\u00ff',
                payload.replace("\0", "\n"),
                payload.replace("\0", ""),
                payload.replace("report-status", "report\0status"),
                payload.replace("report-status", "report\nstatus"))) {
            assertThrows(IOException.class, () -> read(prelude(malformed)));
        }
    }

    @Test
    void noProgressAndTransportFailureDoNotLoopOrFallBack() {
        final var reads = new int[1];
        final var failure = new IOException("transport unavailable");
        final var stream = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("No unbounded reads");
            }

            @Override
            public int read(final byte[] data, final int start, final int length) throws IOException {
                reads[0]++;
                if (reads[0] == 1) {
                    return 0;
                }
                throw failure;
            }
        };
        assertThrows(IOException.class, () -> GitReceivePackCommand.read(stream, REF, OLD));
        assertEquals(1, reads[0]);
        assertEquals(failure, assertThrows(IOException.class, () -> GitReceivePackCommand.read(stream, REF, OLD)));
    }

    @Test
    void invalidControllerBindingsAreRejectedBeforeConsumingInput() {
        final var stream = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("Invalid admission must not read the request");
            }
        };
        for (final var ref : Set.of("HEAD", "refs/tags/x", "refs/heads/x//y", "refs/heads/x/", "refs/heads/x.lock")) {
            assertThrows(IllegalArgumentException.class, () -> GitReceivePackCommand.read(stream, ref, OLD));
        }
        assertThrows(IllegalArgumentException.class, () -> GitReceivePackCommand.read(stream, REF, "0".repeat(40)));
        assertThrows(IllegalArgumentException.class, () -> GitReceivePackCommand.read(stream, REF, "a".repeat(64)));
    }

    @Test
    void metadataDefensivelyOwnsCapabilitiesAndDoesNotCertifyAnyPack() {
        final var capabilities = new HashSet<>(Set.of("report-status"));
        final var command = new GitReceivePackCommand.Command(OLD, NEW, REF, capabilities, 128);
        capabilities.clear();
        assertEquals(Set.of("report-status"), command.capabilities());
        assertThrows(
                IllegalArgumentException.class,
                () -> new GitReceivePackCommand.Command(OLD, NEW, REF, Set.of("atomic"), 128));
    }

    private GitReceivePackCommand.Command read(final byte[] bytes) throws IOException {
        return GitReceivePackCommand.read(new ByteArrayInputStream(bytes), REF, OLD);
    }

    private String payload(
            final String oldObject, final String newObject, final String ref, final String capabilities) {
        return oldObject + ' ' + newObject + ' ' + ref + '\0' + capabilities;
    }

    private byte[] prelude(final String payload) {
        return concat(packet(payload), bytes("0000"));
    }

    private byte[] packet(final String payload) {
        final var bytes = payload.getBytes(ISO_8859_1);
        return concat(String.format(Locale.ROOT, "%04x", bytes.length + 4).getBytes(US_ASCII), bytes);
    }

    private byte[] bytes(final String text) {
        return text.getBytes(ISO_8859_1);
    }

    private byte[] concat(final byte[]... parts) {
        int size = 0;
        for (final var part : parts) {
            size += part.length;
        }
        final var combined = new byte[size];
        int offset = 0;
        for (final var part : parts) {
            System.arraycopy(part, 0, combined, offset, part.length);
            offset += part.length;
        }
        return combined;
    }
}
