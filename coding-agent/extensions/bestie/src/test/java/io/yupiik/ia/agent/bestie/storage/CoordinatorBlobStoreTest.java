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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorBlobStoreTest {
    private static final String PRIVATE = "rw-------";
    private static final String PRIVATE_DIRECTORY = "rwx------";
    private static final int LIMIT = 8 * 1024 * 1024;

    @TempDir
    Path temp;

    private Path journal;
    private Path blobs;
    private Path parts;
    private CoordinatorBlobStore store;

    @BeforeEach
    void initialize() throws IOException {
        journal = privateDirectory(temp.toRealPath().resolve("journal"));
        blobs = privateDirectory(journal.resolve("blobs"));
        parts = journal.resolve("coordinator-parts");
        store = new CoordinatorBlobStore(journal, CoordinatorBlobStoreTest::sync);
    }

    @Test
    void exactV2RoundTripAndDeduplicatedGrowth() throws Exception {
        final var immutable = spec(123);
        final var first = snapshot(1, immutable);
        final var firstHash = install(first);
        assertFalse(store.packed(firstHash));
        assertArrayEquals(first, store.read(firstHash));
        store.pack(firstHash, first);
        assertTrue(store.packed(firstHash));
        final var sharedBytes = store.extraBytes();
        assertTrue(sharedBytes > 0);
        assertTrue(sharedBytes + Files.size(blobs.resolve(firstHash)) < first.length);
        assertEquals(hash(immutable.getBytes(UTF_8)), onlyPart().getFileName().toString());

        // The size of the full snapshot is dominated by a low-compressibility task. Each
        // subsequent revision shares its task, pins and spec; only the small envelope grows.
        for (int version = 2; version <= 24; version++) {
            final var raw = snapshot(version, immutable);
            final var hash = install(raw);
            store.pack(hash, raw);
            assertTrue(Files.size(blobs.resolve(hash)) < 512);
            assertEquals(sharedBytes, store.extraBytes());
            assertArrayEquals(raw, new CoordinatorBlobStore(journal, CoordinatorBlobStoreTest::sync).read(hash));
        }
        assertArrayEquals(first, store.read(firstHash));
    }

    @Test
    void legacyAndLiteralPackedBytesAreReadByHashFirst() throws Exception {
        final var small = "{\"runs\":{}}".getBytes(UTF_8);
        final var smallHash = install(small);
        store.pack(smallHash, small);
        assertFalse(store.packed(smallHash));
        assertFalse(Files.exists(parts));

        final var old = (" {\"runs\":{\"id\":{\"spec\":" + spec(5) + "}}}\n").getBytes(UTF_8);
        final var oldHash = install(old);
        store.pack(oldHash, old);
        assertTrue(store.packed(oldHash));
        assertArrayEquals(old, store.read(oldHash));
        final var literal = Files.readAllBytes(blobs.resolve(oldHash));
        final var literalHash = install(literal);
        assertFalse(store.packed(literalHash));
        assertArrayEquals(literal, store.read(literalHash));
        // A literal copy of the physical format must not keep the private part alive.
        Files.delete(blobs.resolve(oldHash));
        assertTrue(store.sweep(1) > 0);
        assertArrayEquals(literal, store.read(literalHash));
    }

    @Test
    void sharedAndRepeatedSpecsSurviveUntilLastReferenceIsGone() throws Exception {
        final var spec = spec(75);
        final var repeated =
                ("{\"runs\":{\"id\":{\"spec\":" + spec + "},\"other\":{\"spec\":" + spec + "}}}").getBytes(UTF_8);
        final var first = install(repeated);
        store.pack(first, repeated);
        final var second = snapshot(2, spec);
        final var secondHash = install(second);
        store.pack(secondHash, second);
        final var auxiliary = store.extraBytes();
        assertEquals(Files.size(onlyPart()), auxiliary);
        assertArrayEquals(repeated, store.read(first));

        Files.delete(blobs.resolve(first));
        assertEquals(0, store.sweep(16));
        assertArrayEquals(second, store.read(secondHash));
        Files.delete(blobs.resolve(secondHash));
        assertEquals(auxiliary, store.sweep(16));
        assertEquals(0, store.extraBytes());
    }

    @Test
    void interruptedPreparationRetainsRawAndLeavesReclaimableFiles() throws Exception {
        final var raw = snapshot(1, spec(12));
        final var hash = install(raw);
        final var interrupted = new CoordinatorBlobStore(journal, path -> {
            if (path.equals(parts)) {
                throw new UncheckedIOException(new IOException("injected pre-publication sync failure"));
            }
            sync(path);
        });
        assertThrows(IOException.class, () -> interrupted.pack(hash, raw));
        assertFalse(store.packed(hash));
        assertArrayEquals(raw, store.read(hash));
        assertTrue(store.extraBytes() > 0);
        final var staging = Files.createTempFile(
                parts,
                "pending-",
                ".pack",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(PRIVATE)));
        Files.write(staging, new byte[31]);
        final var reclaimed = store.extraBytes();
        final var first = store.sweep(1);
        assertTrue(first > 0 && first < reclaimed);
        assertEquals(reclaimed - first, store.sweep(1));
        assertArrayEquals(raw, store.read(hash));
    }

    @Test
    void interruptedFinalSyncCanBeRetriedWithoutLosingContent() throws Exception {
        final var raw = snapshot(1, spec(12));
        final var hash = install(raw);
        final var fail = new AtomicBoolean(true);
        final var interrupted = new CoordinatorBlobStore(journal, path -> {
            if (path.equals(blobs) && fail.getAndSet(false)) {
                throw new UncheckedIOException(new IOException("injected final-name sync failure"));
            }
            sync(path);
        });
        assertThrows(IOException.class, () -> interrupted.pack(hash, raw));
        assertArrayEquals(raw, store.read(hash));
        interrupted.pack(hash, raw);
        assertTrue(store.packed(hash));
        assertEquals(0, store.sweep(10));
    }

    @Test
    void sweepSyncsBlobDeletionBeforeUnlinkingParts() throws Exception {
        final var raw = snapshot(1, spec(12));
        final var hash = install(raw);
        store.pack(hash, raw);
        final var auxiliary = store.extraBytes();
        Files.delete(blobs.resolve(hash));
        final var interrupted = new CoordinatorBlobStore(journal, path -> {
            if (path.equals(blobs)) {
                throw new UncheckedIOException(new IOException("injected purge directory sync failure"));
            }
            sync(path);
        });
        assertThrows(IOException.class, () -> interrupted.sweep(16));
        assertEquals(auxiliary, store.extraBytes());
        assertEquals(auxiliary, store.sweep(16));
    }

    @Test
    void finishPurgeDrainsBeyondRoutineBatchAndPreservesLiveParts() throws Exception {
        final var raw = snapshot(1, spec(12));
        final var hash = install(raw);
        store.pack(hash, raw);
        final var live = onlyPart();
        for (int i = 0; i < 300; i++) {
            writePrivate(parts.resolve("%064x".formatted(i)), new byte[] {1});
        }
        writePrivate(parts.resolve("pending-1.pack"), new byte[0]);

        store.finishPurge();

        assertEquals(live, onlyPart());
        assertArrayEquals(raw, store.read(hash));
    }

    @Test
    void finishPurgeRetriesFinalDirectorySyncAfterLastUnlink() throws Exception {
        privateDirectory(parts);
        final var orphan = parts.resolve("pending-1.pack");
        writePrivate(orphan, new byte[0]);
        final var synced = new ArrayList<Path>();
        final var interrupted = new CoordinatorBlobStore(journal, path -> {
            synced.add(path);
            if (path.equals(parts)) {
                throw new UncheckedIOException(new IOException("injected final sync failure"));
            }
            sync(path);
        });
        assertThrows(IOException.class, interrupted::finishPurge);
        assertFalse(Files.exists(orphan));

        final var reopened = new CoordinatorBlobStore(journal, path -> {
            synced.add(path);
            sync(path);
        });
        reopened.finishPurge();
        assertEquals(List.of(blobs, parts, blobs, parts), synced);
    }

    @Test
    void finishPurgeFailsClosedEvenWhenEveryPartAppearsReferencedOrIsMissing() throws Exception {
        final var raw = snapshot(1, spec(12));
        final var hash = install(raw);
        store.pack(hash, raw);
        final var part = onlyPart();
        final var unknown = blobs.resolve("unknown");
        writePrivate(unknown, new byte[0]);
        assertThrows(IOException.class, store::finishPurge);
        assertEquals(part, onlyPart());
        Files.delete(unknown);

        Files.write(part, new byte[0]);
        assertEquals(0, store.sweep(256)); // A routine no-op need not decode a part it cannot delete.
        assertThrows(IOException.class, store::finishPurge);
        assertEquals(part, onlyPart());
        Files.delete(part);
        assertThrows(IOException.class, store::finishPurge);
        Files.delete(parts);
        writePrivate(unknown, new byte[0]);
        assertThrows(IOException.class, store::finishPurge);
        assertTrue(Files.exists(unknown));
    }

    @Test
    void reclaimableEstimateIsReadOnlyAndDoesNotDoubleCountOrTrustCorruption() throws Exception {
        final var shared = spec(12);
        final var first = snapshot(1, shared);
        final var second = snapshot(2, shared);
        final var firstHash = install(first);
        final var secondHash = install(second);
        final var corrupt = install(snapshot(3, shared));
        Files.write(blobs.resolve(corrupt), second);
        final var readOnly = new CoordinatorBlobStore(journal, path -> {
            throw new AssertionError("Estimate must not sync or publish: " + path);
        });
        final var firstSavings = readOnly.reclaimableBytes(List.of(firstHash));
        assertTrue(firstSavings > 0);
        assertFalse(Files.exists(parts));
        assertArrayEquals(first, Files.readAllBytes(blobs.resolve(firstHash)));
        assertEquals(firstSavings, readOnly.reclaimableBytes(List.of("0".repeat(64), corrupt, firstHash, firstHash)));
        final var before = readOnly.reclaimableBytes(List.of(firstHash, secondHash));
        store.pack(firstHash, first);

        final var after = readOnly.reclaimableBytes(List.of(firstHash, secondHash));
        assertTrue(after > 0);
        final var part = onlyPart();
        final var contents = Files.readAllBytes(part);
        Files.write(part, new byte[0]);
        assertEquals(0, readOnly.reclaimableBytes(List.of(firstHash, secondHash)));
        assertEquals(0, Files.size(part));
        Files.write(part, contents);
        store.pack(secondHash, second);
        assertEquals(second.length - Files.size(blobs.resolve(secondHash)), after);
        final var saved = first.length
                + second.length
                - store.extraBytes()
                - Files.size(blobs.resolve(firstHash))
                - Files.size(blobs.resolve(secondHash));
        assertTrue(before > 0 && before <= saved);
        assertEquals(0, readOnly.reclaimableBytes(List.of(firstHash, secondHash)));
    }

    @Test
    void reclaimableEstimateBoundsTheSample() throws Exception {
        final var hash = install(snapshot(1, spec(12)));
        assertTrue(store.reclaimableBytes(List.of(hash)) > 0);
        final var sample = new ArrayList<>(Collections.nCopies(32, "0".repeat(64)));
        sample.add(hash);
        assertEquals(0, store.reclaimableBytes(sample));
        assertFalse(Files.exists(parts));
    }

    @Test
    void corruptAndUnknownReferencesHoldSweepWithoutPartialDeletion() throws Exception {
        final var raw = snapshot(1, spec(12));
        final var hash = install(raw);
        store.pack(hash, raw);
        final var part = onlyPart();
        final var stored = Files.readAllBytes(part);
        final var orphan = parts.resolve("0".repeat(64));
        writePrivate(orphan, new byte[16]);
        final var auxiliary = store.extraBytes();
        Files.write(part, new byte[stored.length]);
        assertThrows(IOException.class, () -> store.read(hash));
        assertThrows(IOException.class, () -> store.sweep(16));
        assertEquals(auxiliary, store.extraBytes());
        Files.write(part, stored);
        final var packed = Files.readAllBytes(blobs.resolve(hash));
        final var unknown = packed.clone();
        unknown[7]++;
        Files.write(blobs.resolve(hash), unknown);
        assertThrows(IOException.class, () -> store.sweep(16));
        assertEquals(auxiliary, store.extraBytes());
        Files.write(blobs.resolve(hash), packed);
        assertEquals(16, store.sweep(16));
        assertArrayEquals(raw, store.read(hash));
    }

    @Test
    void enforcesPhysicalAndExpandedBounds() throws Exception {
        final var prefix = "{\"runs\":{},\"note\":\"";
        final var suffix = "\"}";
        final var raw = (prefix + "x".repeat(LIMIT - prefix.length() - suffix.length()) + suffix).getBytes(UTF_8);
        final var hash = install(raw);
        store.pack(hash, raw);
        assertTrue(store.packed(hash));
        assertArrayEquals(raw, store.read(hash));
        final var physical = Files.readAllBytes(blobs.resolve(hash));
        for (final var falseSize : new int[] {LIMIT + 1, LIMIT - 1}) {
            final var invalid = physical.clone();
            ByteBuffer.wrap(invalid).putInt(Long.BYTES, falseSize);
            Files.write(blobs.resolve(hash), invalid);
            assertThrows(IOException.class, () -> store.read(hash));
        }
        Files.write(blobs.resolve(hash), Arrays.copyOf(physical, physical.length + 1));
        assertThrows(IOException.class, () -> store.read(hash));
        final var oversizedHash = install(new byte[LIMIT + 1]);
        assertThrows(IOException.class, () -> store.read(oversizedHash));
        assertThrows(IOException.class, () -> store.pack(oversizedHash, new byte[LIMIT + 1]));
    }

    @Test
    void requiresAnExistingVerifiedPrivateBlobAndPrivateParts() throws Exception {
        final var raw = snapshot(1, spec(12));
        final var hash = hash(raw);
        assertThrows(NoSuchFileException.class, () -> store.pack(hash, raw));
        assertThrows(IOException.class, () -> store.read("../unexpected"));
        final var path = blobs.resolve(install(raw));
        assertThrows(IOException.class, () -> store.pack(hash, snapshot(2, spec(12))));
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, () -> store.read(hash));
        assertThrows(IOException.class, () -> store.pack(hash, raw));
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(PRIVATE));
        store.pack(hash, raw);
        final var part = onlyPart();
        final var moved = Files.move(part, temp.resolve("private-target"));
        Files.createSymbolicLink(part, moved);
        assertThrows(IOException.class, () -> store.read(hash));
        assertThrows(IOException.class, () -> store.sweep(10));
        assertTrue(Files.isSymbolicLink(part));
    }

    private String install(final byte[] raw) throws Exception {
        final var hash = hash(raw);
        writePrivate(blobs.resolve(hash), raw);
        return hash;
    }

    private Path onlyPart() throws IOException {
        try (final var files = Files.list(parts)) {
            final var all = files.toList();
            assertEquals(1, all.size());
            return all.getFirst();
        }
    }

    private static Path privateDirectory(final Path directory) throws IOException {
        return Files.createDirectory(
                directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(PRIVATE_DIRECTORY)));
    }

    private static void writePrivate(final Path path, final byte[] bytes) throws IOException {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(PRIVATE)));
        Files.write(path, bytes);
    }

    private static void sync(final Path path) {
        try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static String hash(final byte[] raw) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
    }

    private static String spec(final int seed) {
        final var random = new byte[48_000];
        new Random(seed).nextBytes(random);
        return "{ \"task\":{\"nested\":[{\"str\":\"} \\\" { \\\\ ]\",\"n\":-12.5e+4}],\"payload\":\""
                + Base64.getEncoder().encodeToString(random) + "\"},\"pins\":{\"tool\":\"v1\"}}";
    }

    private static byte[] snapshot(final int generation, final String spec) {
        return ("\r\n{\"contentVersion\":2, \"r\\u0075ns\":{\"id\":{\"s\\u0070ec\": " + spec
                        + ", \"generation\":" + generation
                        + "}},\"other\":[{\"spec\":\"pretend } \\\"spec\\\":"
                        + " {\"}],\"contents\":{},\"note\":\"caf\u00e9\"}\n")
                .getBytes(UTF_8);
    }
}
