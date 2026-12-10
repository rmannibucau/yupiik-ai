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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Source-only local filesystem tests: no native Git, network, proxy or publication. */
class GitUploadQuarantineTest {
    private static final String OLD = "a".repeat(40);
    private static final String NEW = "b".repeat(40);
    private static final String REF = "refs/heads/topic/one";
    private static final int LIMIT = 1024;

    @TempDir
    private Path temporary;

    private Path root;

    @BeforeEach
    void privateRoot() throws IOException {
        root = Files.createDirectory(
                temporary.toRealPath().resolve("private"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    @Test
    void stagesOnlyBoundedUnvalidatedBytesWithPrivateModesAndDurableClose() throws Exception {
        // Header-shaped bytes deliberately lack valid compressed objects/checksum. NOT validated.
        final var unvalidated = pack(32, 1);
        final var sibling = Files.writeString(root.resolve("sibling"), "not owned");
        final Path directory;
        final Path file;
        final GitUploadQuarantine quarantine;
        try (final var owned = receive(body(unvalidated), LIMIT)) {
            quarantine = owned;
            file = owned.pack();
            directory = file.getParent();
            assertEquals(root, directory.getParent());
            assertTrue(directory.getFileName().toString().startsWith("upload-"));
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
            assertEquals(PosixFilePermissions.fromString("r--------"), Files.getPosixFilePermissions(file));
            assertEquals(1, ((Number) Files.getAttribute(file, "unix:nlink")).intValue());
            assertArrayEquals(unvalidated, Files.readAllBytes(file));
            assertEquals(32, owned.packBytes());
            assertEquals(OLD, owned.command().oldObject());
            assertEquals(NEW, owned.command().newObject());
            assertEquals(REF, owned.command().ref());
            assertEquals(Set.of("report-status"), owned.command().capabilities());
            assertFalse(owned.resourcesDrained());
            try (final var entries = Files.list(directory)) {
                assertEquals(1, entries.count());
            }
        }
        assertTrue(quarantine.resourcesDrained());
        assertFalse(Files.exists(file));
        assertFalse(Files.exists(directory));
        assertEquals("not owned", Files.readString(sibling));
        assertThrows(IllegalStateException.class, quarantine::pack);
        assertEquals(32, quarantine.packBytes());
        assertEquals(NEW, quarantine.command().newObject());
        quarantine.close();
        assertTrue(quarantine.resourcesDrained());
    }

    @Test
    void ownsBytesWithoutRetainingOrWipingBorrowedInput() throws Exception {
        final var input = body(pack(80, 1));
        final var before = input.clone();
        try (final var quarantine = receive(input, LIMIT)) {
            assertArrayEquals(before, input);
            final var staged = Files.readAllBytes(quarantine.pack());
            Arrays.fill(input, (byte) 0x7f);
            assertArrayEquals(staged, Files.readAllBytes(quarantine.pack()));
        }
        assertEquals((byte) 0x7f, input[0]);
    }

    @ParameterizedTest
    @ValueSource(ints = {32, 1024, 16777216})
    void acceptsExactPackLimits(final int size) throws Exception {
        try (final var quarantine = receive(body(pack(size, 4096)), size)) {
            assertEquals(size, quarantine.packBytes());
            assertEquals(size, Files.size(quarantine.pack()));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 31, 16777217, Integer.MAX_VALUE})
    void rejectsInvalidLimitsBeforeAllocation(final int limit) throws IOException {
        assertThrows(IllegalArgumentException.class, () -> receive(body(pack(32, 1)), limit));
        emptyRoot();
    }

    @Test
    void rejectsWholeBodyCeilingBeforeParsingAndActualPackOverflow() throws IOException {
        final var overWholeBody = assertThrows(IOException.class, () -> receive(new byte[32 + 1029], 32));
        assertEquals("Upload exceeds bounded request size", overWholeBody.getMessage());
        assertThrows(IOException.class, () -> receive(body(pack(33, 1)), 32));
        assertThrows(IOException.class, () -> receive(body(new byte[31]), LIMIT));
        assertThrows(IOException.class, () -> receive(body(new byte[0]), LIMIT));
        emptyRoot();
    }

    @Test
    void rejectsWrongControllerBindingsAndMultipleCommandsBeforeDiskAllocation() throws IOException {
        final var valid = body(pack(32, 1));
        assertThrows(IOException.class, () -> GitUploadQuarantine.receive(root, valid, "refs/heads/other", OLD, LIMIT));
        assertThrows(IOException.class, () -> GitUploadQuarantine.receive(root, valid, REF, "c".repeat(40), LIMIT));
        final var packet = packet();
        assertThrows(
                IOException.class,
                () -> receive(concat(packet, packet, "0000".getBytes(US_ASCII), pack(32, 1)), LIMIT));
        assertThrows(
                IllegalArgumentException.class, () -> GitUploadQuarantine.receive(root, valid, "HEAD", OLD, LIMIT));
        emptyRoot();
    }

    @Test
    void rejectsBadMagicVersionsAndObjectCountsWithoutParsingCompressedData() throws IOException {
        for (final var version : new int[] {0, 1, 3, -1}) {
            final var pack = pack(32, 1);
            ByteBuffer.wrap(pack).putInt(4, version);
            assertThrows(IOException.class, () -> receive(body(pack), LIMIT));
        }
        for (final var count : new int[] {0, -1, 4097, Integer.MAX_VALUE}) {
            assertThrows(IOException.class, () -> receive(body(pack(32, count)), LIMIT));
        }
        final var badMagic = pack(32, 1);
        badMagic[0] = 'p';
        assertThrows(IOException.class, () -> receive(body(badMagic), LIMIT));
        emptyRoot();
    }

    @ParameterizedTest
    @ValueSource(strings = {"rwxr-xr-x", "rwx------", "rwxrwx---", "r-x------"})
    void rootMustHaveExactly0700IncludingNoSpecialBits(final String permissions) throws IOException {
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString(permissions));
        if (permissions.equals("rwx------")) {
            Files.setAttribute(root, "unix:mode", 04700);
        }
        assertThrows(IOException.class, () -> receive(body(pack(32, 1)), LIMIT));
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        emptyRoot();
    }

    @Test
    void requiresExistingCanonicalDirectoryWithoutSymlinkAncestry() throws IOException {
        final var data = body(pack(32, 1));
        for (final var invalid : new Path[] {
            root.resolve("missing"),
            root.resolve("..").resolve(root.getFileName()),
            Path.of("relative-private-root"),
            Files.writeString(temporary.resolve("ordinary-file"), "x")
        }) {
            assertThrows(IOException.class, () -> GitUploadQuarantine.receive(invalid, data, REF, OLD, LIMIT));
        }
        final var link = Files.createSymbolicLink(temporary.resolve("alias"), root);
        assertThrows(IOException.class, () -> GitUploadQuarantine.receive(link, data, REF, OLD, LIMIT));
        final var parentAlias = Files.createSymbolicLink(temporary.resolve("ancestor-alias"), temporary.toRealPath());
        assertThrows(
                IOException.class,
                () -> GitUploadQuarantine.receive(parentAlias.resolve("private"), data, REF, OLD, LIMIT));
        emptyRoot();
    }

    @Test
    void independentlyOwnedSiblingQuarantinesSurviveEachOthersClose() throws Exception {
        final var first = receive(body(pack(32, 1)), LIMIT);
        try (final var second = receive(body(pack(48, 2)), LIMIT)) {
            final var secondPath = second.pack();
            first.close();
            assertTrue(first.resourcesDrained());
            assertFalse(second.resourcesDrained());
            assertArrayEquals(pack(48, 2), Files.readAllBytes(secondPath));
        } finally {
            first.close();
        }
        emptyRoot();
    }

    @Test
    void replacedPackFailsClosedWithoutDeletingEitherIdentity() throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var file = quarantine.pack();
        final var original = Files.move(file, root.resolve("original.pack"));
        Files.writeString(file, "replacement");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
        pending(quarantine);
        assertEquals("replacement", Files.readString(file));
        assertArrayEquals(pack(32, 1), Files.readAllBytes(original));
        Files.delete(file);
        Files.move(original, file);
        // Restoring the original does not erase the sticky cleanup failure.
        pending(quarantine);
        assertTrue(Files.exists(file));
    }

    @Test
    void hardlinkedPackFailsClosedAndPreservesBothAliases() throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var file = quarantine.pack();
        final var alias = Files.createLink(root.resolve("alias.pack"), file);
        pending(quarantine);
        assertTrue(Files.isSameFile(file, alias));
    }

    @Test
    void symlinkPackIsNeverFollowedOrDeleted() throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var file = quarantine.pack();
        final var original = Files.move(file, root.resolve("original.pack"));
        Files.createSymbolicLink(file, original);
        pending(quarantine);
        assertTrue(Files.isSymbolicLink(file));
        assertArrayEquals(pack(32, 1), Files.readAllBytes(original));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownFileOrSubdirectoryPreventsAnyOwnedDeletion(final boolean subdirectory) throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var file = quarantine.pack();
        final var unknown = file.getParent().resolve("unexpected");
        if (subdirectory) {
            Files.createDirectory(unknown);
            Files.writeString(unknown.resolve("nested"), "do not sweep");
        } else {
            Files.writeString(unknown, "do not sweep");
        }
        pending(quarantine);
        assertArrayEquals(pack(32, 1), Files.readAllBytes(file));
        assertTrue(Files.exists(unknown));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacedOrSymlinkedDirectoryIsNotCleaned(final boolean symlink) throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var directory = quarantine.pack().getParent();
        final var original = Files.move(directory, root.resolve("original-directory"));
        if (symlink) {
            Files.createSymbolicLink(directory, original);
        } else {
            Files.createDirectory(
                    directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Files.writeString(directory.resolve("sentinel"), "replacement");
        }
        pending(quarantine);
        assertTrue(Files.exists(directory));
        assertArrayEquals(pack(32, 1), Files.readAllBytes(original.resolve("upload.pack")));
    }

    @Test
    void replacedRootCannotRedirectCleanup() throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var directoryName = quarantine.pack().getParent().getFileName();
        final var original = Files.move(root, temporary.resolve("original-root"));
        Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var sentinel = Files.writeString(root.resolve("sentinel"), "unowned");
        pending(quarantine);
        assertEquals("unowned", Files.readString(sentinel));
        assertTrue(Files.exists(original.resolve(directoryName).resolve("upload.pack")));
    }

    @Test
    void externalDeletionIsNotEvidenceOfOwnedDurableCleanup() throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var file = quarantine.pack();
        Files.delete(file);
        pending(quarantine);
        assertTrue(Files.isDirectory(file.getParent()));
    }

    @Test
    void makingSealedPackWritableLeavesCleanupPending() throws Exception {
        final var quarantine = receive(body(pack(32, 1)), LIMIT);
        final var file = quarantine.pack();
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        pending(quarantine);
        assertArrayEquals(pack(32, 1), Files.readAllBytes(file));
    }

    private void pending(final GitUploadQuarantine quarantine) {
        final var failure = assertThrows(IOException.class, quarantine::close);
        assertFalse(quarantine.resourcesDrained());
        assertSame(failure, assertThrows(IOException.class, quarantine::close));
        assertFalse(quarantine.resourcesDrained());
        assertThrows(IllegalStateException.class, quarantine::pack);
    }

    private GitUploadQuarantine receive(final byte[] body, final int limit) throws IOException {
        return GitUploadQuarantine.receive(root, body, REF, OLD, limit);
    }

    private void emptyRoot() throws IOException {
        try (final var entries = Files.list(root)) {
            assertEquals(0, entries.count());
        }
    }

    private byte[] pack(final int size, final int count) {
        final var bytes = new byte[size];
        ByteBuffer.wrap(bytes).putInt(0x5041434b).putInt(2).putInt(count);
        return bytes;
    }

    private byte[] body(final byte[] pack) {
        return concat(packet(), "0000".getBytes(US_ASCII), pack);
    }

    private byte[] packet() {
        final var payload = (OLD + ' ' + NEW + ' ' + REF + '\0' + "report-status").getBytes(US_ASCII);
        return concat(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII), payload);
    }

    private byte[] concat(final byte[]... parts) {
        final var result =
                new byte[Arrays.stream(parts).mapToInt(part -> part.length).sum()];
        int offset = 0;
        for (final var part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }
}
