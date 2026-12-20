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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.CRC32C;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class BestieJournalPrefixValidationTest {
    private static final String PARENT = hash("parent");
    private static final String CHILD = hash("child");
    private static final String UNKNOWN = hash("unknown");

    @TempDir
    Path temporary;

    @ParameterizedTest(name = "{0}, checkpoint prefix={1}")
    @MethodSource("invalidPrefixes")
    void rejectsInvalidPrefixesWithoutLookingAhead(final InvalidPrefix scenario, final int checkpointSize)
            throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.snapshot();
        final var file = directory.resolve("journal.bin");
        final var bytes = journalBytes(scenario.entries(), checkpointSize, 1);
        Files.write(file, bytes);
        assertCode("reconciliation-required", journal::snapshot);
        assertCode("reconciliation-required", () -> new BestieJournal(directory).snapshot());
        assertArrayEquals(
                bytes, Files.readAllBytes(file), "Invalid committed prefixes cannot be repaired or truncated");
    }

    private static Stream<Arguments> invalidPrefixes() {
        final var put = receipt("put", BestieJournal.Operation.PUT, "parent", PARENT);
        final var child = receipt("child", BestieJournal.Operation.PUT, "child", CHILD);
        final var intent = receipt("purge", BestieJournal.Operation.PURGE_INTENT, "content", PARENT);
        final var complete = receipt("purge", BestieJournal.Operation.PURGE_COMPLETE, "content");
        final var dependency = receipt("lineage", BestieJournal.Operation.DEPENDENCIES, CHILD, PARENT);
        return Stream.of(
                        new InvalidPrefix("duplicate PUT", List.of(put, put)),
                        new InvalidPrefix("duplicate completion", List.of(intent, complete, complete)),
                        new InvalidPrefix("completion without intent", List.of(complete)),
                        new InvalidPrefix("completion before future intent", List.of(complete, intent)),
                        new InvalidPrefix(
                                "completion after PUT",
                                List.of(put, receipt("put", BestieJournal.Operation.PURGE_COMPLETE, "content"))),
                        new InvalidPrefix("duplicate intent", List.of(intent, intent)),
                        new InvalidPrefix(
                                "PUT after completed transaction",
                                List.of(
                                        intent,
                                        complete,
                                        receipt("purge", BestieJournal.Operation.PUT, "parent", PARENT))),
                        new InvalidPrefix("dependency before parent", List.of(dependency, put, child)),
                        new InvalidPrefix(
                                "dependency unknown parent",
                                List.of(put, receipt("lineage", BestieJournal.Operation.DEPENDENCIES, CHILD, UNKNOWN))),
                        new InvalidPrefix(
                                "dependency cannot authorize itself",
                                List.of(receipt("lineage", BestieJournal.Operation.DEPENDENCIES, CHILD, CHILD), child)),
                        new InvalidPrefix("dependency after parent purge", List.of(put, intent, dependency)),
                        new InvalidPrefix(
                                "future completion cannot undo exclusion", List.of(put, intent, dependency, complete)),
                        new InvalidPrefix(
                                "completed purge still excludes parent", List.of(put, intent, complete, dependency)),
                        new InvalidPrefix(
                                "dependency after child purge",
                                List.of(
                                        put,
                                        receipt("purge", BestieJournal.Operation.PURGE_INTENT, "content", CHILD),
                                        dependency)),
                        new InvalidPrefix("duplicate dependency", List.of(put, dependency, dependency)),
                        new InvalidPrefix("empty PUT", List.of(receipt("put", BestieJournal.Operation.PUT, "parent"))),
                        new InvalidPrefix(
                                "empty intent",
                                List.of(receipt("purge", BestieJournal.Operation.PURGE_INTENT, "content"))),
                        new InvalidPrefix(
                                "nonempty completion",
                                List.of(
                                        intent,
                                        receipt("purge", BestieJournal.Operation.PURGE_COMPLETE, "content", PARENT))),
                        new InvalidPrefix(
                                "empty dependencies",
                                List.of(receipt("lineage", BestieJournal.Operation.DEPENDENCIES, CHILD))))
                .flatMap(scenario -> IntStream.rangeClosed(0, scenario.entries().size())
                        .mapToObj(size -> Arguments.of(scenario, size)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5})
    void validLineageAndCompletionHaveIdenticalCheckpointAndFrameSemantics(final int checkpointSize) throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.snapshot();
        final var entries = numbered(List.of(
                receipt("put", BestieJournal.Operation.PUT, "parent", PARENT),
                receipt("lineage", BestieJournal.Operation.DEPENDENCIES, CHILD, PARENT),
                receipt("child", BestieJournal.Operation.PUT, "child", CHILD),
                receipt("purge", BestieJournal.Operation.PURGE_INTENT, "content", PARENT, CHILD),
                receipt("purge", BestieJournal.Operation.PURGE_COMPLETE, "content")));
        Files.write(directory.resolve("journal.bin"), journalBytes(entries, checkpointSize, 7));
        // Exclusions must precede even missing-blob validation, and be reapplied to restored bytes.
        final var expected = new BestieJournal.Snapshot(5, entries, Set.of(PARENT, CHILD));
        assertEquals(expected, journal.snapshot());
        writeBlob(directory, PARENT, "parent");
        writeBlob(directory, CHILD, "child");
        assertEquals(expected, journal.snapshot());
        assertFalse(Files.exists(directory.resolve("blobs").resolve(PARENT)));
        assertFalse(Files.exists(directory.resolve("blobs").resolve(CHILD)));
        assertEquals(expected, journal.checkpoint());
        assertEquals(expected, new BestieJournal(directory).snapshot());
        assertCode("stale-revision", () -> journal.commit("next", 4, "memory", "next", new byte[] {1}));
        assertCode("revoked", () -> journal.commit("put", 0, "memory", "parent", "parent".getBytes(UTF_8)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void recoveryCompletionsJoinTheSamePrefixAndRemainUnique(final int checkpointSize) throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.snapshot();
        final var intents = List.of(
                receipt("first", BestieJournal.Operation.PURGE_INTENT, "content", PARENT),
                receipt("second", BestieJournal.Operation.PURGE_INTENT, "content", UNKNOWN));
        final var file = directory.resolve("journal.bin");
        Files.write(file, journalBytes(intents, checkpointSize, 1));
        writeBlob(directory, PARENT, "parent");
        final var pending = journal.inspect(BestieJournal.Inspection::snapshot);
        assertEquals(2, pending.revision());
        assertEquals(Set.of(PARENT, UNKNOWN), pending.exclusions());
        assertEquals(2, journal.inspect(BestieJournal.Inspection::snapshot).revision());
        assertTrue(Files.exists(directory.resolve("blobs").resolve(PARENT)), "Inspection must not unlink exclusions");
        final var expectedEntries = numbered(List.of(
                intents.getFirst(),
                intents.getLast(),
                receipt("first", BestieJournal.Operation.PURGE_COMPLETE, "content"),
                receipt("second", BestieJournal.Operation.PURGE_COMPLETE, "content")));
        final var expected = new BestieJournal.Snapshot(4, expectedEntries, Set.of(PARENT, UNKNOWN));
        assertEquals(expected, journal.snapshot());
        assertFalse(
                Files.exists(directory.resolve("blobs").resolve(PARENT)), "Writer must still repair cached intents");
        assertEquals(expected, journal.snapshot(), "Recovery must not append another completion");
        assertEquals(expected, journal.checkpoint());
        assertEquals(expected, journal.snapshot());
        Files.write(
                file,
                frame(encode(new BestieJournal.Entry(
                        5, "second", BestieJournal.Operation.PURGE_COMPLETE, "memory", "content", List.of()))),
                StandardOpenOption.APPEND);
        assertCode("reconciliation-required", journal::snapshot);
    }

    @Test
    void inspectionReusesOnlyAnExactValidatedStampAndNeverRepairsTails() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("unix"));
        final var writer = new BestieJournal(directory);
        writer.commit("put", 0, "memory", "parent", "parent".getBytes(UTF_8));
        writer.checkpoint();
        final var file = directory.resolve("journal.bin");
        final var good = Files.readAllBytes(file);
        final var observer = new BestieJournal(directory);
        final var original = observer.inspect(BestieJournal.Inspection::snapshot);
        assertSame(original, observer.inspect(BestieJournal.Inspection::snapshot));

        writer.commit("child", 1, "memory", "child", "child".getBytes(UTF_8));
        final var latest = observer.inspect(BestieJournal.Inspection::snapshot);
        assertEquals(2, latest.revision());
        assertSame(latest, observer.inspect(BestieJournal.Inspection::snapshot));
        final var length = Files.size(file);
        Files.write(file, new byte[] {0x42, 0x53}, StandardOpenOption.APPEND);
        assertCode("not-ready", () -> observer.inspect(BestieJournal.Inspection::snapshot));
        assertEquals(length + 2, Files.size(file));
        assertEquals(latest, writer.snapshot());

        Files.write(file, good);
        Files.setLastModifiedTime(file, FileTime.from(Instant.EPOCH));
        assertEquals(original, observer.inspect(BestieJournal.Inspection::snapshot));
        final var replacement = directory.resolve("replacement");
        final var corrupt = good.clone();
        corrupt[corrupt.length - 1] ^= 1;
        Files.createFile(
                replacement, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(replacement, corrupt);
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(file));
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING);
        assertCode("reconciliation-required", () -> observer.inspect(BestieJournal.Inspection::snapshot));
        assertArrayEquals(corrupt, Files.readAllBytes(file));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10000, 10001})
    void inspectionEntryCeilingAppliesColdAndAfterWriterRecovery(final int checkpointSize) throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.snapshot();
        final var entries = IntStream.range(0, 10001)
                .mapToObj(i -> receipt("put-" + i, BestieJournal.Operation.PUT, "parent", PARENT))
                .toList();
        final var file = directory.resolve("journal.bin");
        Files.write(file, journalBytes(entries.subList(0, 10000), Math.min(checkpointSize, 10000), 1));
        assertEquals(10000, journal.inspect(BestieJournal.Inspection::snapshot).revision());
        Files.write(file, journalBytes(entries, checkpointSize, 1));
        assertCode("capacity-exhausted", () -> journal.inspect(BestieJournal.Inspection::snapshot));
        assertEquals(10001, journal.snapshot().revision());
        assertCode("capacity-exhausted", () -> journal.inspect(BestieJournal.Inspection::snapshot));
    }

    @Test
    void warmAppendsAcrossHistoryBoundariesKeepEarlierSnapshotsImmutable() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.snapshot();
        writeBlob(directory, PARENT, "parent");
        final var entries = IntStream.range(0, 1023)
                .mapToObj(i -> receipt("put-" + i, BestieJournal.Operation.PUT, "parent", PARENT))
                .toList();
        Files.write(directory.resolve("journal.bin"), journalBytes(entries, 1000, 1));
        final var before = journal.snapshot();
        final var last = journal.commit("put-last", 1023, "memory", "parent", "parent".getBytes(UTF_8));
        final var boundary = journal.snapshot();
        final var child =
                journal.commitDependent("child", 1024, "child", "child", "child".getBytes(UTF_8), Set.of(PARENT));
        final var after = journal.snapshot();

        assertEquals(numbered(entries), before.entries());
        assertEquals(before.entries(), boundary.entries().subList(0, 1023));
        assertEquals(last, boundary.entries().getLast());
        assertEquals(boundary.entries(), after.entries().subList(0, 1024));
        assertEquals(
                BestieJournal.Operation.DEPENDENCIES, after.entries().get(1024).operation());
        assertEquals(child, after.entries().getLast());
        assertEquals(before.entries().getFirst(), before.entries().reversed().getLast());
        assertThrows(UnsupportedOperationException.class, () -> before.entries().add(last));
        assertEquals(
                child, journal.commitDependent("child", 0, "child", "child", "child".getBytes(UTF_8), Set.of(PARENT)));
        assertEquals(after, new BestieJournal(directory).snapshot());
    }

    @Test
    void freshCallsRevalidateSelectedBlobsAndRebuildAfterARejectedPrefix() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.commit("put", 0, "selected", "parent", "parent".getBytes(UTF_8));
        journal.commitDependent("child", 1, "other", "child", "child".getBytes(UTF_8), Set.of(PARENT));
        final var expected = journal.checkpoint();
        assertEquals(expected, journal.snapshot());
        final var file = directory.resolve("journal.bin");
        final var good = Files.readAllBytes(file);
        Files.write(
                file,
                frame(encode(new BestieJournal.Entry(
                        4, "put", BestieJournal.Operation.PUT, "selected", "parent", List.of(PARENT)))),
                StandardOpenOption.APPEND);
        assertCode("reconciliation-required", journal::snapshot);
        Files.write(file, good);
        assertEquals(expected, journal.snapshot(), "A failed recovery cannot poison the next prefix");
        final var blob = directory.resolve("blobs").resolve(CHILD);
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-r-----"));
        assertCode("not-ready", () -> journal.readEntries("other"));
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
        Files.writeString(blob, "wrong");
        assertCode("reconciliation-required", () -> journal.readEntries("other"));
        Files.writeString(blob, "child");
        assertEquals(expected, journal.snapshot());
    }

    @Test
    void crcSequenceGenerationUnknownOperationAndTornCheckpointRemainFailClosed() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.snapshot();
        final var file = directory.resolve("journal.bin");
        final var put = receipt("put", BestieJournal.Operation.PUT, "parent", PARENT);
        final var valid = journalBytes(List.of(put), 1, 1);
        for (final var bad : List.of(
                Arrays.copyOf(valid, valid.length - 1),
                journalBytes(List.of(put), 1, 0),
                journalBytes(List.of(put), 1, -1),
                frame(encode(put, "UNKNOWN")),
                checkpointFrame(encode(put, "UNKNOWN")),
                checkpointFrame(encode(new BestieJournal.Entry(
                        2, "put", BestieJournal.Operation.PUT, "memory", "parent", List.of(PARENT)))),
                frame(encode(new BestieJournal.Entry(
                        2, "put", BestieJournal.Operation.PUT, "memory", "parent", List.of(PARENT)))))) {
            Files.write(file, bad);
            assertCode("reconciliation-required", journal::snapshot);
            assertArrayEquals(bad, Files.readAllBytes(file));
        }
        final var badCrc = valid.clone();
        badCrc[badCrc.length - 1] ^= 1;
        Files.write(file, badCrc);
        assertCode("reconciliation-required", journal::snapshot);
        // An incomplete ordinary append is repairable, unlike a published torn checkpoint.
        final var intent = receipt("purge", BestieJournal.Operation.PURGE_INTENT, "content", UNKNOWN);
        Files.write(file, journalBytes(List.of(intent), 1, 1));
        final var end = Files.size(file);
        Files.write(file, new byte[] {0x42, 0x53}, StandardOpenOption.APPEND);
        assertEquals(2, journal.snapshot().revision());
        assertTrue(Files.size(file) > end, "Recovery truncates the tail then appends a completion");
        assertEquals(2, journal.snapshot().revision());
    }

    @Test
    void warmedReaderReopensCrossJvmCheckpointReplacementAndFencesOldRevision() throws Exception {
        final var directory = temporary.toRealPath().resolve("journal");
        final var journal = new BestieJournal(directory);
        journal.commit("put", 0, "memory", "parent", "parent".getBytes(UTF_8));
        assertEquals(1, journal.snapshot().revision());
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        ReplacementClient.class.getName(),
                        directory.toString())
                .redirectErrorStream(true)
                .start();
        try {
            final var output = new String(process.getInputStream().readAllBytes(), UTF_8);
            assertEquals(0, process.waitFor(), output);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor();
            }
        }
        final var replaced = journal.snapshot();
        assertEquals(5, replaced.revision());
        assertEquals(Set.of(PARENT), replaced.exclusions());
        assertEquals(
                List.of("put", "purge", "purge", "child", "appended"),
                replaced.entries().stream()
                        .map(BestieJournal.Entry::transactionId)
                        .toList());
        assertFalse(Files.exists(directory.resolve("blobs").resolve(PARENT)));
        assertCode("stale-revision", () -> journal.commit("stale", 1, "memory", "stale", new byte[] {2}));
        assertCode("revoked", () -> journal.commit("put", 0, "memory", "parent", "parent".getBytes(UTF_8)));
        assertArrayEquals("child".getBytes(UTF_8), journal.readBlob(CHILD));
        assertEquals(
                6, journal.commit("new", 5, "memory", "new", new byte[] {3}).sequence());
        assertEquals(journal.snapshot(), new BestieJournal(directory).snapshot());
    }

    /** Independent process replacing journal.bin under the stable writer lock. */
    public static class ReplacementClient {
        public static void main(final String[] args) {
            final var journal = new BestieJournal(Path.of(args[0]));
            journal.checkpoint();
            journal.purge("purge", 1, Set.of(PARENT));
            journal.commit("child", 3, "memory", "child", "child".getBytes(UTF_8));
            journal.checkpoint();
            journal.commit("appended", 4, "memory", "appended", "appended".getBytes(UTF_8));
        }
    }

    private static void assertCode(final String code, final Executable action) {
        assertEquals(
                code, assertThrows(BestieJournal.JournalException.class, action).code());
    }

    private static BestieJournal.Entry receipt(
            final String tx, final BestieJournal.Operation operation, final String entity, final String... digests) {
        return new BestieJournal.Entry(
                1,
                tx,
                operation,
                operation == BestieJournal.Operation.PURGE_COMPLETE ? "purge" : "memory",
                entity,
                List.of(digests));
    }

    private static List<BestieJournal.Entry> numbered(final List<BestieJournal.Entry> entries) {
        final var result = new ArrayList<BestieJournal.Entry>();
        for (final var entry : entries) {
            result.add(new BestieJournal.Entry(
                    result.size() + 1L,
                    entry.transactionId(),
                    entry.operation(),
                    entry.kind(),
                    entry.entityId(),
                    entry.digests()));
        }
        return List.copyOf(result);
    }

    private static byte[] journalBytes(
            final List<BestieJournal.Entry> entries, final int checkpointSize, final long generation)
            throws IOException {
        final var ordered = numbered(entries);
        final var bytes = new ByteArrayOutputStream();
        if (checkpointSize > 0) {
            final var body = new ByteArrayOutputStream();
            try (final var output = new DataOutputStream(body)) {
                output.writeLong(generation);
                output.writeLong(checkpointSize);
                try (final var gzip = new DataOutputStream(new GZIPOutputStream(output))) {
                    for (final var entry : ordered.subList(0, checkpointSize)) {
                        final var encoded = encode(entry);
                        gzip.writeInt(encoded.length);
                        gzip.write(encoded);
                    }
                }
            }
            bytes.write(envelope(0x42534331, body.toByteArray()));
        }
        for (final var entry : ordered.subList(checkpointSize, ordered.size())) {
            bytes.write(frame(encode(entry)));
        }
        return bytes.toByteArray();
    }

    private static byte[] encode(final BestieJournal.Entry entry) throws IOException {
        return encode(entry, entry.operation().name());
    }

    private static byte[] encode(final BestieJournal.Entry entry, final String operation) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(bytes)) {
            output.writeLong(entry.sequence());
            output.writeLong(entry.sequence() - 1);
            output.writeUTF(entry.transactionId());
            output.writeUTF(operation);
            output.writeUTF(entry.kind());
            output.writeUTF(entry.entityId());
            output.writeInt(entry.digests().size());
            for (final var digest : entry.digests()) {
                output.writeUTF(digest);
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] frame(final byte[] payload) {
        return envelope(0x42535431, payload);
    }

    private static byte[] checkpointFrame(final byte[] encoded) throws IOException {
        final var body = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(body)) {
            output.writeLong(1);
            output.writeLong(1);
            try (final var gzip = new DataOutputStream(new GZIPOutputStream(output))) {
                gzip.writeInt(encoded.length);
                gzip.write(encoded);
            }
        }
        return envelope(0x42534331, body.toByteArray());
    }

    private static byte[] envelope(final int magic, final byte[] payload) {
        final var crc = new CRC32C();
        crc.update(payload);
        return ByteBuffer.allocate(payload.length + 12)
                .putInt(magic)
                .putInt(payload.length)
                .put(payload)
                .putInt((int) crc.getValue())
                .array();
    }

    private static void writeBlob(final Path directory, final String digest, final String content) throws IOException {
        final var blob = directory.resolve("blobs").resolve(digest);
        Files.writeString(blob, content);
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
    }

    private static String hash(final String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record InvalidPrefix(String name, List<BestieJournal.Entry> entries) {
        @Override
        public String toString() {
            return name;
        }
    }
}
