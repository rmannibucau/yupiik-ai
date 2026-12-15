/*
 * Copyright (c) 2026 - present, Yupiik SAS, all rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitPackPreflightTest {
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(1024 * 1024, 8, 1024 * 1024, 1024 * 1024, Duration.ofSeconds(2));

    @TempDir
    Path temporary;

    @Test
    void quarantinedBytesRemainUnvalidatedUntilSeparatePreflightAndCleanup() throws Exception {
        final var root = Files.createDirectory(
                temporary.toRealPath().resolve("uploads"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var payload = ("a".repeat(40) + " " + "b".repeat(40) + " refs/heads/topic\0report-status")
                .getBytes(StandardCharsets.US_ASCII);
        final var request = new ByteArrayOutputStream();
        request.write(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(StandardCharsets.US_ASCII));
        request.write(payload);
        request.write("0000".getBytes(StandardCharsets.US_ASCII));
        request.write(pack(2, 1, object(3, "hello\n".getBytes(StandardCharsets.US_ASCII))));
        final var quarantine = GitUploadQuarantine.receive(
                root, request.toByteArray(), "refs/heads/topic", "a".repeat(40), LIMITS.packBytes());
        final var file = quarantine.pack();
        try (quarantine) {
            final var result = GitPackPreflight.inspect(Files.readAllBytes(file), LIMITS);
            assertEquals(1, result.objects().size());
            assertEquals(
                    "ce013625030ba8dba906f756967f9e9ca394464a",
                    result.objects().getFirst().oid());
            assertEquals(6, result.expandedBytes());
            assertEquals(false, quarantine.resourcesDrained());
        }
        assertTrue(quarantine.resourcesDrained());
        assertEquals(false, Files.exists(file));
    }

    @Test
    void nativeGitIndependentlyAcceptsTheSameCompletePack() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").equals("Linux") && Files.isExecutable(GIT));
        final var pack = pack(2, 2, object(2, new byte[0]), object(3, "hello\n".getBytes(StandardCharsets.US_ASCII)));
        final var result = GitPackPreflight.inspect(pack, LIMITS);
        final var file = temporary.resolve("upload.pack");
        Files.write(file, pack);
        final var builder = new ProcessBuilder(
                        GIT.toString(),
                        "--no-replace-objects",
                        "index-pack",
                        "--strict",
                        "--index-version=2",
                        "-o",
                        temporary.resolve("upload.idx").toString(),
                        file.toString())
                .directory(temporary.toFile())
                .redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().put("HOME", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        final var process = builder.start();
        try {
            process.getOutputStream().close();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            final var output = new String(process.getInputStream().readNBytes(4096), StandardCharsets.US_ASCII);
            assertEquals(0, process.exitValue(), output);
            assertEquals(result.packChecksum(), output.strip());
            assertTrue(Files.isRegularFile(temporary.resolve("upload.idx")));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(1, TimeUnit.SECONDS));
            process.getInputStream().close();
        }
    }

    @Test
    void resourcePreflightDeliberatelyDoesNotAttestCommitSemantics() throws Exception {
        final var result = GitPackPreflight.inspect(
                pack(2, 1, object(1, "not a Git commit".getBytes(StandardCharsets.US_ASCII))), LIMITS);
        assertEquals("commit", result.objects().getFirst().type());
        // Native integrity and candidate policy validation remain separate required boundaries.
        assertEquals(1, result.objects().size());
    }

    @Test
    void checksEveryObjectAndOwnsOnlyImmutableMetadata() throws Exception {
        final var pack = pack(
                2,
                4,
                object(1, new byte[0]),
                object(2, new byte[0]),
                object(3, "hello\n".getBytes(StandardCharsets.US_ASCII)),
                object(4, new byte[0]));
        final var original = pack.clone();
        final var result = GitPackPreflight.inspect(pack, LIMITS);
        assertArrayEquals(original, pack);
        assertEquals(6, result.expandedBytes());
        assertEquals(
                List.of("commit", "tree", "blob", "tag"),
                result.objects().stream()
                        .map(GitPackPreflight.ObjectEntry::type)
                        .toList());
        assertEquals(
                "ce013625030ba8dba906f756967f9e9ca394464a",
                result.objects().get(2).oid());
        assertThrows(UnsupportedOperationException.class, () -> result.objects().clear());
        Arrays.fill(pack, (byte) 0);
        assertEquals(4, result.objects().size());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 5, 6, 7})
    void deniesReservedAndBothDeltaTypes(final int type) throws Exception {
        denied(pack(2, 1, object(type, new byte[0])));
    }

    @Test
    void validatesCountVersionChecksumAndExactEnd() throws Exception {
        final var blob = object(3, new byte[] {1, 2, 3});
        denied(pack(1, 1, blob));
        denied(pack(3, 1, blob));
        denied(pack(2, 0));
        denied(pack(2, 9));
        denied(pack(2, -1));
        denied(pack(2, 2, blob));
        denied(pack(2, 1, blob, blob));
        denied(pack(2, 2, blob, blob)); // duplicates also consume count and fail.
        denied(pack(2, 1, blob, new byte[] {0}));
        final var wrongChecksum = pack(2, 1, blob);
        wrongChecksum[wrongChecksum.length - 1] ^= 1;
        denied(wrongChecksum);
        final var wrongMagic = pack(2, 1, blob);
        wrongMagic[0] = 'X';
        denied(wrongMagic);
    }

    @Test
    void everyTruncatedPrefixFailsIncludingRechecksummedObjectPrefixes() throws Exception {
        final var blob = object(3, new byte[128]);
        final var valid = pack(2, 1, blob);
        for (int length = 0; length < valid.length; length++) {
            denied(Arrays.copyOf(valid, length));
        }
        for (int length = 0; length < blob.length; length++) {
            denied(pack(2, 1, Arrays.copyOf(blob, length)));
        }
    }

    @Test
    void enforcesDeclaredActualAndAggregateInflationRatherThanCompressedSize() throws Exception {
        assertThrows(
                IOException.class,
                () -> GitPackPreflight.inspect(
                        pack(2, 2, object(3, new byte[1]), object(3, new byte[2])),
                        new GitPackPreflight.Limits(1024, 1, 1024, 1024, Duration.ofSeconds(2))));
        final var bomb = object(3, new byte[128 * 1024]);
        assertThrows(
                IOException.class,
                () -> GitPackPreflight.inspect(
                        pack(2, 1, bomb),
                        new GitPackPreflight.Limits(1024 * 1024, 8, 1024, 1024 * 1024, Duration.ofSeconds(2))));
        final var first = object(3, new byte[128]);
        final var second = object(3, new byte[129]);
        assertThrows(
                IOException.class,
                () -> GitPackPreflight.inspect(
                        pack(2, 2, first, second),
                        new GitPackPreflight.Limits(1024, 8, 256, 256, Duration.ofSeconds(2))));
        final var underdeclared = new ByteArrayOutputStream();
        underdeclared.write(0x31); // one byte declared, 128 KiB actually compressed.
        final var encoded = object(3, new byte[128 * 1024]);
        int offset = 0;
        while ((encoded[offset++] & 128) != 0) {
            // Skip the original object header, not its compressed stream.
        }
        underdeclared.write(encoded, offset, encoded.length - offset);
        denied(pack(2, 1, underdeclared.toByteArray()));
        final var overdeclared = object(3, new byte[1]);
        overdeclared[0] = 0x32;
        denied(pack(2, 1, overdeclared));
    }

    @Test
    void malformedSizeZlibAndDictionaryFailClosed() throws Exception {
        denied(pack(2, 1, new byte[] {(byte) 0xb0, 0}));
        denied(pack(2, 1, new byte[] {(byte) 0xb0, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 1}));
        final var corrupted = object(3, new byte[64]);
        corrupted[corrupted.length - 1] ^= 1;
        denied(pack(2, 1, corrupted));
        final var compressor = new Deflater();
        try {
            compressor.setDictionary(new byte[] {1, 2, 3});
            compressor.setInput(new byte[] {1, 2, 3});
            compressor.finish();
            final var buffer = new byte[128];
            final var length = compressor.deflate(buffer);
            final var dictionary = new ByteArrayOutputStream();
            dictionary.write(0x33);
            dictionary.write(buffer, 0, length);
            denied(pack(2, 1, dictionary.toByteArray()));
        } finally {
            compressor.end();
        }
    }

    @Test
    void inputBoundsAndInterruptionAreNotResetPerObject() throws Exception {
        final var pack = pack(2, 1, object(3, new byte[256]));
        assertThrows(IOException.class, () -> GitPackPreflight.inspect(null, LIMITS));
        assertThrows(IOException.class, () -> GitPackPreflight.inspect(pack, null));
        assertThrows(
                IOException.class,
                () -> GitPackPreflight.inspect(
                        pack, new GitPackPreflight.Limits(32, 1, 1024, 1024, Duration.ofSeconds(1))));
        Thread.currentThread().interrupt();
        try {
            denied(pack);
            assertEquals(true, Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertThrows(
                IOException.class,
                () -> GitPackPreflight.inspect(
                        pack, new GitPackPreflight.Limits(1024, 1, 1024, 1024, Duration.ofNanos(1))));
    }

    @Test
    void invalidTrustedLimitsAreRejected() {
        assertThrows(
                IllegalArgumentException.class, () -> new GitPackPreflight.Limits(31, 1, 1, 1, Duration.ofSeconds(1)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new GitPackPreflight.Limits(1024, 0, 1, 1, Duration.ofSeconds(1)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new GitPackPreflight.Limits(1024, 1, 0, 1, Duration.ofSeconds(1)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new GitPackPreflight.Limits(1024, 1, 1, 0, Duration.ofSeconds(1)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new GitPackPreflight.Limits(1024, 1, 1, 1, Duration.ofSeconds(31)));
    }

    private static void denied(final byte[] input) {
        assertThrows(IOException.class, () -> GitPackPreflight.inspect(input, LIMITS));
    }

    private static byte[] object(final int type, final byte[] bytes) throws IOException {
        final var output = new ByteArrayOutputStream();
        int size = bytes.length;
        output.write((type << 4) | (size & 15) | (size > 15 ? 128 : 0));
        size >>>= 4;
        while (size != 0) {
            output.write((size & 127) | (size > 127 ? 128 : 0));
            size >>>= 7;
        }
        final var compressor = new Deflater();
        try {
            compressor.setInput(bytes);
            compressor.finish();
            final var buffer = new byte[8192];
            while (!compressor.finished()) {
                final var count = compressor.deflate(buffer);
                output.write(buffer, 0, count);
            }
        } finally {
            compressor.end();
        }
        return output.toByteArray();
    }

    private static byte[] pack(final int version, final int count, final byte[]... entries) throws Exception {
        final var output = new ByteArrayOutputStream();
        try (final var header = new DataOutputStream(output)) {
            header.writeBytes("PACK");
            header.writeInt(version);
            header.writeInt(count);
            for (final var entry : entries) {
                header.write(entry);
            }
            header.write(MessageDigest.getInstance("SHA-1").digest(output.toByteArray()));
        }
        return output.toByteArray();
    }
}
