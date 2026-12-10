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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class GitPackIndexExportTest {
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));
    private static final String HELLO = "ce013625030ba8dba906f756967f9e9ca394464a";
    private static final GitPackPreflight.Limits LIMITS =
            new GitPackPreflight.Limits(1024, 1, 1024, 1024, Duration.ofSeconds(5));

    @TempDir
    Path temporary;

    @Test
    void exportsNativeIndexWithDefensiveOwnershipAndBoundPackIdentity() throws Exception {
        try (final var upload = upload()) {
            final var indexed = indexer(GIT).index(upload, LIMITS);
            assertEquals(Set.of(HELLO), indexed.result().objects());
            final var bytes = indexed.indexBytes();
            assertEquals(1100, bytes.length);
            assertEquals(
                    indexed.result().packChecksum(),
                    HexFormat.of().formatHex(Arrays.copyOfRange(bytes, bytes.length - 40, bytes.length - 20)));
            assertArrayEquals(
                    MessageDigest.getInstance("SHA-1").digest(Arrays.copyOf(bytes, bytes.length - 20)),
                    Arrays.copyOfRange(bytes, bytes.length - 20, bytes.length));
            bytes[0] = 0;
            assertEquals((byte) 0xff, indexed.indexBytes()[0]);
            assertEquals(indexed.result(), indexer(GIT).inspect(upload, LIMITS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "fanout", "membership", "offset", "pack", "checksum", "trailing"})
    void exportedIndexRejectsMalformedOrSubstitutedBytesDespiteValidInventory(final String mutation) throws Exception {
        try (final var upload = upload()) {
            final var valid = indexer(GIT).index(upload, LIMITS);
            byte[] bytes = valid.indexBytes();
            final var crc = ByteBuffer.wrap(bytes).getInt(1052);
            switch (mutation) {
                case "version" -> bytes[7] = 1;
                case "fanout" -> ByteBuffer.wrap(bytes).putInt(8, 99);
                case "membership" -> bytes[1032] ^= 1;
                case "offset" -> ByteBuffer.wrap(bytes).putInt(1056, 0);
                case "pack" -> bytes[1060] ^= 1;
                case "checksum" -> bytes[bytes.length - 1] ^= 1;
                case "trailing" -> bytes = Arrays.copyOf(bytes, bytes.length + 1);
                default -> throw new IllegalStateException("Unknown test mutation");
            }
            if (!Set.of("checksum", "trailing").contains(mutation)) {
                final var hash = MessageDigest.getInstance("SHA-1").digest(Arrays.copyOf(bytes, bytes.length - 20));
                System.arraycopy(hash, 0, bytes, bytes.length - 20, hash.length);
            }
            final var octal = new StringBuilder();
            for (final var value : bytes) {
                octal.append(String.format(Locale.ROOT, "\\%03o", value & 255));
            }
            final var script = temporary.resolve("fake-git");
            Files.writeString(
                    script,
                    "#!/usr/bin/sh\ncase \"$*\" in *index-pack*) printf '%b' '" + octal
                            + "' > /work/upload.idx; echo " + valid.result().packChecksum() + ";;\n"
                            + "*) printf '12 " + HELLO + " (" + String.format(Locale.ROOT, "%08x", crc)
                            + ")\\n';; esac\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
            // The fake emits an otherwise valid native inventory and expected diagnostic checksum.
            assertEquals(valid.result(), indexer(script).inspect(upload, LIMITS));
            final var failure =
                    assertThrows(IOException.class, () -> indexer(script).index(upload, LIMITS));
            assertTrue(failure.getMessage().contains("index"), failure.getMessage());
        }
    }

    private GitPackNativeIndex indexer(final Path git) {
        return new GitPackNativeIndex(git, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit"));
    }

    private GitUploadQuarantine upload() throws Exception {
        final var pack = new ByteArrayOutputStream();
        final var header = new DataOutputStream(pack);
        header.writeInt(0x5041434b);
        header.writeInt(2);
        header.writeInt(1);
        pack.write(0x36);
        try (final var compressed = new DeflaterOutputStream(pack)) {
            compressed.write("hello\n".getBytes(StandardCharsets.US_ASCII));
        }
        pack.write(MessageDigest.getInstance("SHA-1").digest(pack.toByteArray()));
        final var payload = ("a".repeat(40) + " " + "b".repeat(40) + " refs/heads/topic\0report-status")
                .getBytes(StandardCharsets.US_ASCII);
        final var request = new ByteArrayOutputStream();
        request.write(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(StandardCharsets.US_ASCII));
        request.write(payload);
        request.write("0000".getBytes(StandardCharsets.US_ASCII));
        request.write(pack.toByteArray());
        final var root = Files.createTempDirectory(
                temporary,
                "upload-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        return GitUploadQuarantine.receive(root, request.toByteArray(), "refs/heads/topic", "a".repeat(40), 1024);
    }
}
