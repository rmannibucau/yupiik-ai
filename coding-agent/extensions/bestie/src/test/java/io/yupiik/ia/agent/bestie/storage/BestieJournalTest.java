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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt.LockAcquisitionFailure;
import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt.LockReason;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("Large journal replay and durability barriers contend with unrelated filesystem tests")
class BestieJournalTest {
    @TempDir
    Path temporary;

    @Test
    void checkpointRetainsReceiptsExclusionsAndAppendOrderAcrossRepeatedGenerations() throws Exception {
        final var directory = temporary.toRealPath().resolve("checkpoint");
        final var journal = new BestieJournal(directory);
        final var forgotten = "forget me".getBytes(UTF_8);
        final var first = journal.commit("one", 0, "memory", "one", forgotten);
        journal.commit("two", 1, "memory", "two", "keep me".getBytes(UTF_8));
        journal.purge("forget-one", 2, Set.of(first.digests().getFirst()));
        final var before = journal.snapshot();
        assertEquals(before, journal.checkpoint());
        assertEquals(before, new BestieJournal(directory).snapshot());
        assertEquals(before, journal.checkpoint());
        final var appended = journal.commit("three", before.revision(), "memory", "three", "new".getBytes(UTF_8));
        assertEquals(before.revision() + 1, appended.sequence());
        assertEquals(appended, journal.commit("three", 0, "memory", "three", "new".getBytes(UTF_8)));
        assertEquals(
                "revoked",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.commit("one", 0, "memory", "one", forgotten))
                        .code());
        assertFalse(Files.exists(directory.resolve("checkpoint.pending")));
        journal.checkpoint();
        assertEquals(appended, new BestieJournal(directory).snapshot().entries().getLast());
        assertArrayEquals(
                "new".getBytes(UTF_8), journal.readBlob(appended.digests().getFirst()));
    }

    @Test
    void warmJournalReplaysAnExternallyReplacedGeneration() throws Exception {
        final var directory = temporary.toRealPath().resolve("replaced-generation");
        final var journal = new BestieJournal(directory);
        journal.commit("one", 0, "memory", "one", new byte[] {1});
        final var before = journal.snapshot();
        assertEquals(before, new BestieJournal(directory).checkpoint());
        assertEquals(before, journal.snapshot());

        final var active = directory.resolve("journal.bin");
        final var replacement = directory.resolve("replacement.bin");
        final var corrupt = Files.readAllBytes(active);
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(replacement, corrupt);
        Files.setPosixFilePermissions(replacement, PosixFilePermissions.fromString("rw-------"));
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(active));
        Files.move(replacement, active, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);

        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, journal::snapshot)
                        .code());
        assertArrayEquals(corrupt, Files.readAllBytes(active));
    }

    @Test
    void truncatedCommittedCheckpointIsNotTreatedAsAnIncompleteAppend() throws Exception {
        final var directory = temporary.toRealPath().resolve("truncated-checkpoint");
        final var journal = new BestieJournal(directory);
        journal.commit("one", 0, "memory", "one", "content".getBytes(UTF_8));
        journal.checkpoint();
        final var file = directory.resolve("journal.bin");
        final var bytes = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(bytes, bytes.length - 1));
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> new BestieJournal(directory).snapshot())
                        .code());
        assertEquals(bytes.length - 1, Files.size(file), "Corrupt committed generations must not be truncated away");
    }

    @Test
    void failedCheckpointNamespaceAcknowledgmentRecoversWithoutSelectingAnOlderGeneration() throws Exception {
        final var directory = temporary.toRealPath().resolve("failed-checkpoint-sync");
        final var journal = new BestieJournal(directory);
        journal.commit("one", 0, "memory", "one", "content".getBytes(UTF_8));
        final var before = journal.snapshot();
        final var fail = new AtomicBoolean();
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory)
                    && fail.get()
                    && ByteBuffer.wrap(Files.readAllBytes(directory.resolve("journal.bin")))
                                    .getInt()
                            == 0x42534331) {
                throw new IOException("Checkpoint namespace durability unavailable");
            }
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        assertEquals(before, failing.snapshot());
        fail.set(true);
        assertThrows(BestieJournal.JournalException.class, failing::checkpoint);
        assertEquals(before, new BestieJournal(directory).snapshot());
        assertEquals(before, journal.checkpoint());
    }

    @Test
    void durableCommitIsIdempotentAndCannotExposeUncommittedOrPurgedBytes() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var content = "private preference: do not retain this in the journal".getBytes(UTF_8);
        final var committed = journal.commit("request1", 0, "memory", "preference1", content);
        content[0] = '!';
        final var original = "private preference: do not retain this in the journal".getBytes(UTF_8);
        final var hash = committed.digests().getFirst();
        assertArrayEquals(original, journal.readBlob(hash));
        assertEquals(committed, journal.commit("request1", 0, "memory", "preference1", original));
        assertEquals(1, journal.snapshot().revision());
        assertFalse(new String(Files.readAllBytes(state.resolve("journal.bin")), UTF_8).contains("private preference"));
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.commit("request1", 1, "memory", "preference1", content))
                        .code());
        assertEquals(
                "stale-revision",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.commit("request2", 0, "memory", "preference2", original))
                        .code());
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, () -> journal.readBlob("0".repeat(64)))
                        .code());
        final var restarted = new BestieJournal(state);
        assertEquals(committed, restarted.snapshot().entries().getFirst());
        final var purged = restarted.purge("forget1", 1, Set.of(hash));
        assertEquals(3, purged.sequence());
        assertFalse(Files.exists(state.resolve("blobs").resolve(hash)));
        assertTrue(restarted.snapshot().exclusions().contains(hash));
        assertEquals(purged, restarted.purge("forget1", 1, Set.of(hash)));
        assertEquals(
                "revoked",
                assertThrows(BestieJournal.JournalException.class, () -> restarted.readBlob(hash))
                        .code());
        assertEquals(
                "revoked",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> restarted.commit("request1", 0, "memory", "preference1", original))
                        .code());
        assertEquals(
                "revoked",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> restarted.commit("request3", 3, "memory", "preference3", original))
                        .code());
    }

    @Test
    void checkpointPreservesRevisionReceiptsExclusionsAndSubsequentAppends() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var secret = "purgeable content must not enter a checkpoint".getBytes(UTF_8);
        final var put = journal.commit("one", 0, "memory", "m1", secret);
        final var hash = put.digests().getFirst();
        final var done = journal.purge("forget", 1, Set.of(hash));
        final var live = journal.commit("two", 3, "run", "r1", new byte[] {3, 2, 1});
        final var before = journal.snapshot();

        assertEquals(before, journal.checkpoint());
        assertEquals(before, new BestieJournal(state).snapshot());
        assertEquals(before, journal.checkpoint());
        assertEquals(
                2,
                ByteBuffer.wrap(Files.readAllBytes(state.resolve("journal.bin")))
                        .getLong(8));
        assertFalse(new String(Files.readAllBytes(state.resolve("journal.bin")), UTF_8).contains("purgeable content"));
        assertEquals(done, journal.purge("forget", 1, Set.of(hash)));
        assertEquals(live, journal.commit("two", 3, "run", "r1", new byte[] {3, 2, 1}));
        assertEquals(
                "revoked",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.commit("one", 0, "memory", "m1", secret))
                        .code());
        assertEquals(
                "revoked",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.commit("replay", 4, "memory", "m2", secret))
                        .code());
        final var blob = state.resolve("blobs").resolve(hash);
        Files.write(blob, secret);
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
        assertEquals(before, new BestieJournal(state).snapshot());
        assertFalse(Files.exists(blob));
        assertArrayEquals(new byte[] {3, 2, 1}, journal.readBlob(live.digests().getFirst()));

        assertEquals(5, journal.commit("three", 4, "run", "r2", new byte[] {4}).sequence());
        final var validSize = Files.size(state.resolve("journal.bin"));
        Files.write(state.resolve("journal.bin"), new byte[] {0x42, 0x53}, StandardOpenOption.APPEND);
        assertEquals(5, journal.snapshot().revision());
        assertEquals(validSize, Files.size(state.resolve("journal.bin")));
        assertEquals(journal.snapshot(), new BestieJournal(state).snapshot());
        assertEquals(put, before.entries().getFirst());
    }

    @Test
    void unpublishedCheckpointIsNeverAnAuthorityAndPublishedCorruptionCannotRollBack() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        journal.commit("one", 0, "run", "r1", new byte[] {1});
        final var before = journal.snapshot();
        final var old = Files.readAllBytes(state.resolve("journal.bin"));
        final var pending = state.resolve("checkpoint.pending");
        Files.write(pending, new byte[] {0x42, 0x53, 0x43, 0x31});
        Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("rw-------"));
        assertEquals(before, new BestieJournal(state).snapshot());
        assertFalse(Files.exists(pending));
        assertArrayEquals(old, Files.readAllBytes(state.resolve("journal.bin")));
        journal.checkpoint();
        final var checkpoint = Files.readAllBytes(state.resolve("journal.bin"));
        // An old staged generation is not a backup to fall back to.
        Files.write(pending, old);
        Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("rw-------"));
        checkpoint[checkpoint.length - 1] ^= 1;
        Files.write(state.resolve("journal.bin"), checkpoint);
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> new BestieJournal(state).snapshot())
                        .code());
        // A truncated published checkpoint is not an uncommitted append tail either.
        Files.write(state.resolve("journal.bin"), Arrays.copyOf(checkpoint, 10));
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> new BestieJournal(state).snapshot())
                        .code());
    }

    @Test
    void checkpointPublicationDurabilityFailureRequiresRecoveryBeforeRetry() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        journal.commit("one", 0, "run", "r1", new byte[] {1});
        final var before = journal.snapshot();
        final var fail = new AtomicBoolean(true);
        final var failing = new BestieJournal(state, path -> {
            if (path.equals(state)
                    && fail.get()
                    && ByteBuffer.wrap(Files.readAllBytes(state.resolve("journal.bin")))
                                    .getInt()
                            == 0x42534331) {
                throw new IOException("Injected checkpoint publication namespace failure");
            }
            sync(path);
        });
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, failing::checkpoint)
                        .code());
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, failing::snapshot)
                        .code());
        fail.set(false);
        assertEquals(before, failing.snapshot());
        assertEquals(before, failing.checkpoint());
        assertEquals(2, failing.commit("two", 1, "run", "r2", new byte[] {2}).sequence());
    }

    @Test
    void checkpointCannotBypassPendingPurgeDurability() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var hash = journal.commit("one", 0, "memory", "m1", new byte[] {1})
                .digests()
                .getFirst();
        final var fail = new AtomicBoolean(true);
        final var failing = new BestieJournal(state, path -> {
            if (path.equals(state.resolve("blobs")) && fail.get()) {
                throw new IOException("Injected purge deletion namespace failure");
            }
            sync(path);
        });
        assertThrows(BestieJournal.JournalException.class, () -> failing.purge("forget", 1, Set.of(hash)));
        assertThrows(BestieJournal.JournalException.class, failing::checkpoint);
        fail.set(false);
        assertEquals(3, failing.checkpoint().revision());
        assertEquals(Set.of(hash), new BestieJournal(state).snapshot().exclusions());
        assertEquals(
                BestieJournal.Operation.PURGE_COMPLETE,
                new BestieJournal(state).snapshot().entries().getLast().operation());
    }

    @Test
    void terminalReclamationProtectsAnchorsAliasesAndNewerRevisions() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("terminal-retention"));
        final var kind = BestieJournal.TERMINAL_ARCHIVE_KIND;
        final var old = journal.commit("old", 0, kind, "owner", new byte[] {11});
        final var anchor = journal.commit("anchor", old.sequence(), kind, "owner", new byte[] {22});
        assertEquals(
                "invalid-definition",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.reclaimTerminalPreparations(anchor.sequence(), Set.of(anchor)))
                        .code());
        final var alias = journal.commit("alias", anchor.sequence(), "protected", "other", new byte[] {11});
        assertEquals(
                "stale-revision",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> journal.reclaimTerminalPreparations(anchor.sequence(), Set.of(old)))
                        .code());
        final var held = journal.reclaimTerminalPreparations(alias.sequence(), Set.of(old));
        assertEquals(Set.of(old.digests().getFirst()), held.blocked());
        assertEquals(Set.of(), held.deleted());
        assertArrayEquals(new byte[] {11}, journal.readBlob(old.digests().getFirst()));
        assertArrayEquals(new byte[] {22}, journal.readBlob(anchor.digests().getFirst()));
    }

    @Test
    @Timeout(180) // Replays a >56 MiB generation; keep a finite bound without depending on concurrent disk load.
    void fullGenerationRollsAutomaticallyBeforeAdmittingAnotherWrite() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var kind = "coordinator-terminal-receipt";
        final var archive = new byte[] {42};
        final var receipt = journal.commit("terminal", 0, kind, "retired", archive);
        final var hashes = new ArrayList<String>();
        for (int i = 0; i < 256; i++) {
            hashes.add("%064x".formatted(i));
        }
        final var encodedHashes = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(encodedHashes)) {
            for (final var hash : hashes) {
                output.writeUTF(hash);
            }
        }
        final var purgeDigests = encodedHashes.toByteArray();
        // A valid large legacy generation, assembled without thousands of fsyncs. Every PUT is
        // excluded by a completed purge; no missing live blob is concealed by the checkpoint.
        long revision = receipt.sequence();
        try (final var output = FileChannel.open(state.resolve("journal.bin"), StandardOpenOption.WRITE)) {
            output.position(output.size());
            for (int i = 0; i < hashes.size(); i++) {
                writeFrame(
                        output,
                        new BestieJournal.Entry(
                                ++revision,
                                "put" + i,
                                BestieJournal.Operation.PUT,
                                "memory",
                                "m" + i,
                                List.of(hashes.get(i))),
                        null);
            }
            for (int i = 0; i < 3500; i++) {
                writeFrame(
                        output,
                        new BestieJournal.Entry(
                                ++revision,
                                "purge" + i,
                                BestieJournal.Operation.PURGE_INTENT,
                                "purge",
                                "content",
                                hashes),
                        purgeDigests);
                writeFrame(
                        output,
                        new BestieJournal.Entry(
                                ++revision,
                                "purge" + i,
                                BestieJournal.Operation.PURGE_COMPLETE,
                                "purge",
                                "content",
                                List.of()),
                        null);
            }
            output.force(true);
        }
        final var size = Files.size(state.resolve("journal.bin"));
        assertTrue(size > 56L * 1024 * 1024);
        assertArrayEquals(archive, journal.readSelected(Set.of(kind), (snapshot, read) -> {
            assertEquals(receipt, snapshot.entries().getFirst());
            return read.apply(receipt.digests().getFirst());
        }));
        assertEquals(size, Files.size(state.resolve("journal.bin")), "Receipt lookup does not roll the journal");
        final var next = journal.commit("next", revision, "run", "r1", new byte[] {1});
        assertEquals(revision + 1, next.sequence());
        assertTrue(Files.size(state.resolve("journal.bin")) < 1024 * 1024);
        assertEquals(
                1,
                ByteBuffer.wrap(Files.readAllBytes(state.resolve("journal.bin")))
                        .getLong(8));
        final var restarted = new BestieJournal(state).snapshot();
        assertEquals(revision + 1, restarted.revision());
        assertEquals(Set.copyOf(hashes), restarted.exclusions());
        assertEquals(next, restarted.entries().getLast());
        assertArrayEquals(archive, new BestieJournal(state).readEntries(kind).get(receipt));
        assertArrayEquals(new byte[] {1}, journal.readBlob(next.digests().getFirst()));
    }

    @Test
    void incompleteTailIsNotACommitButChecksumCorruptionCannotRollBack() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        journal.commit("one", 0, "run", "run1", "specification".getBytes(UTF_8));
        final var size = Files.size(state.resolve("journal.bin"));
        Files.write(state.resolve("journal.bin"), new byte[] {0x42, 0x53}, StandardOpenOption.APPEND);
        assertEquals(1, new BestieJournal(state).snapshot().revision());
        assertEquals(size, Files.size(state.resolve("journal.bin")));
        try (final var channel = FileChannel.open(state.resolve("journal.bin"), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[] {0}), size - 1);
            channel.force(true);
        }
        assertEquals(
                "reconciliation-required",
                assertThrows(BestieJournal.JournalException.class, () -> new BestieJournal(state).snapshot())
                        .code());
    }

    @Test
    void concurrentIndependentViewsReturnOneCommittedReceipt() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        try (final var executor = Executors.newFixedThreadPool(8)) {
            final var operations = new ArrayList<Callable<BestieJournal.Entry>>();
            for (int i = 0; i < 32; i++) {
                operations.add(() -> journal.newView().commit("same", 0, "run", "run1", new byte[] {1, 2, 3}));
            }
            for (final var result : executor.invokeAll(operations)) {
                assertEquals(1, result.get().sequence());
            }
        }
        final var snapshot = new BestieJournal(state).snapshot();
        assertEquals(1, snapshot.entries().size());
        assertThrows(
                UnsupportedOperationException.class, () -> snapshot.entries().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> snapshot.entries().getFirst().digests().clear());
    }

    @Test
    void pendingPurgeRecoversBeforeValidatingMissingBlobReferences() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var hash = journal.commit("one", 0, "memory", "m1", "forget me".getBytes(UTF_8))
                .digests()
                .getFirst();
        final var failAfterDeletion = new AtomicBoolean(true);
        final var failing = new BestieJournal(state, path -> {
            if (path.equals(state.resolve("blobs")) && !Files.exists(path.resolve(hash)) && failAfterDeletion.get()) {
                throw new IOException("Injected deletion namespace synchronization failure");
            }
            sync(path);
        });
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, () -> failing.purge("purge", 1, Set.of(hash)))
                        .code());
        assertFalse(Files.exists(state.resolve("blobs").resolve(hash)));
        failAfterDeletion.set(false);
        final var recovered = new BestieJournal(state).snapshot();
        assertEquals(3, recovered.revision());
        assertEquals(
                BestieJournal.Operation.PURGE_COMPLETE,
                recovered.entries().getLast().operation());
        assertEquals(
                "revoked",
                assertThrows(BestieJournal.JournalException.class, () -> new BestieJournal(state).readBlob(hash))
                        .code());
    }

    @Test
    void completedPurgeRemovesRestoredContentBeforeExposingState() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var content = "previously forgotten content".getBytes(UTF_8);
        final var hash =
                journal.commit("one", 0, "memory", "m1", content).digests().getFirst();
        journal.purge("forget", 1, Set.of(hash));
        final var blob = state.resolve("blobs").resolve(hash);
        Files.write(blob, content);
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));

        final var recovered = new BestieJournal(state).snapshot();
        assertEquals(3, recovered.revision(), "Recovery must not manufacture another purge transaction");
        assertTrue(recovered.exclusions().contains(hash));
        assertFalse(Files.exists(blob));
        assertEquals(
                "revoked",
                assertThrows(BestieJournal.JournalException.class, () -> journal.readBlob(hash))
                        .code());
    }

    @Test
    void restoredPurgeDeletionMustBeDurableBeforeRecoverySucceeds() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var content = "private content".getBytes(UTF_8);
        final var hash =
                journal.commit("one", 0, "memory", "m1", content).digests().getFirst();
        journal.purge("forget", 1, Set.of(hash));
        final var blob = state.resolve("blobs").resolve(hash);
        Files.write(blob, content);
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
        final var failure = new AtomicBoolean(true);
        final var recovering = new BestieJournal(state, path -> {
            if (path.equals(state.resolve("blobs")) && failure.get()) {
                throw new IOException("Injected restored deletion synchronization failure");
            }
            sync(path);
        });

        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, recovering::snapshot)
                        .code());
        assertFalse(Files.exists(blob));
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, recovering::snapshot)
                        .code());
        failure.set(false);
        assertEquals(3, recovering.snapshot().revision());
    }

    @Test
    void failedBlobNamespaceDurabilityCannotCommitAndRetrySynchronizesExistingName() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var attemptedSync = new AtomicBoolean();
        final var failing = new BestieJournal(state, path -> {
            if (path.equals(state.resolve("blobs"))) {
                attemptedSync.set(true);
                throw new IOException("Injected rename namespace synchronization failure");
            }
            sync(path);
        });
        assertEquals(
                "not-ready",
                assertThrows(
                                BestieJournal.JournalException.class,
                                () -> failing.commit("one", 0, "memory", "m1", "value".getBytes(UTF_8)))
                        .code());
        assertTrue(attemptedSync.get());
        assertEquals(0, new BestieJournal(state).snapshot().revision());
        final var calls = new ArrayList<Path>();
        final var retry = new BestieJournal(state, path -> {
            calls.add(path);
            sync(path);
        });
        retry.commit("one", 0, "memory", "m1", "value".getBytes(UTF_8));
        assertTrue(calls.contains(state.resolve("blobs")));
        assertEquals(1, retry.snapshot().revision());
    }

    @Test
    void unsafePathsAndMissingCommittedDataFailClosedWithoutRepair() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        final var hash = journal.commit("one", 0, "run", "r1", "data".getBytes(UTF_8))
                .digests()
                .getFirst();
        Files.delete(state.resolve("blobs").resolve(hash));
        assertEquals(1, journal.snapshot().revision());
        assertThrows(BestieJournal.JournalException.class, () -> journal.readBlob(hash));
        assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
        final var other = temporary.resolve("unsafe");
        Files.createDirectory(other);
        Files.setPosixFilePermissions(other, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertEquals(
                "not-ready",
                assertThrows(BestieJournal.JournalException.class, () -> new BestieJournal(other).snapshot())
                        .code());
        assertEquals(PosixFilePermissions.fromString("rwxr-xr-x"), Files.getPosixFilePermissions(other));
        final var link = temporary.resolve("link");
        Files.createSymbolicLink(link, state);
        assertThrows(BestieJournal.JournalException.class, () -> new BestieJournal(link).snapshot());
        assertThrows(IllegalArgumentException.class, () -> new BestieJournal(Path.of("relative")));
        assertThrows(
                BestieJournal.JournalException.class,
                () -> new BestieJournal(temporary.resolve("fresh")).commit("../escape", 0, "run", "r1", new byte[0]));
    }

    @Test
    void snapshotsOwnNestedCollections() {
        final var digests = new ArrayList<>(List.of("a".repeat(64)));
        final var entry = new BestieJournal.Entry(1, "tx", BestieJournal.Operation.PUT, "run", "r1", digests);
        digests.clear();
        assertEquals(1, entry.digests().size());
    }

    @Test
    void interruptedWriterLockAcquisitionIsDistinguishedFromPostLockIo() throws IOException {
        final var state = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(state);
        assertEquals(0, journal.snapshot().revision());

        Thread.currentThread().interrupt();
        try {
            final var failure = assertThrows(BestieJournal.JournalException.class, journal::snapshot);
            assertEquals("not-ready", failure.code());
            assertEquals(
                    LockReason.INTERRUPTED,
                    assertInstanceOf(LockAcquisitionFailure.class, failure).lockReason());
            assertNull(failure.getCause(), "The provider exception must not be logged with the lock failure");
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(0, journal.snapshot().revision(), "The failed acquisition must not keep the lock");

        final var failedSync = new BestieJournal(state, ignored -> {
            // Deliberately use known lock text for an unrelated error to guard the classification boundary.
            throw new IOException("Resource deadlock avoided");
        });
        final var failure = assertThrows(BestieJournal.JournalException.class, failedSync::snapshot);
        assertEquals("not-ready", failure.code());
        assertFalse(failure instanceof LockAcquisitionFailure);
    }

    @Test
    void separateJvmsShareTheSameIdempotentCommitAuthority() throws Exception {
        final var state = temporary.toRealPath().resolve("state");
        final var command = List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                ProcessClient.class.getName(),
                state.toString());
        final var first = new ProcessBuilder(command).redirectErrorStream(true).start();
        final var second = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertTrue(first.waitFor(30, TimeUnit.SECONDS), "First JVM did not finish");
            assertTrue(second.waitFor(30, TimeUnit.SECONDS), "Second JVM did not finish");
            assertEquals(0, first.exitValue(), new String(first.getInputStream().readAllBytes(), UTF_8));
            assertEquals(
                    0, second.exitValue(), new String(second.getInputStream().readAllBytes(), UTF_8));
            assertEquals(1, new BestieJournal(state).snapshot().revision());
        } finally {
            first.destroyForcibly();
            second.destroyForcibly();
            first.waitFor();
            second.waitFor();
        }
    }

    /** Independent JVM fixture, not an application launcher. */
    public static class ProcessClient {
        public static void main(final String[] args) {
            final var journal = new BestieJournal(Path.of(args[0]));
            for (int i = 0; i < 16; i++) {
                journal.commit("same", 0, "run", "run1", new byte[] {1, 2, 3});
                journal.checkpoint();
            }
        }
    }

    private void sync(final Path directory) throws IOException {
        try (final var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private void writeFrame(final FileChannel channel, final BestieJournal.Entry entry, final byte[] encodedDigests)
            throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(bytes)) {
            output.writeLong(entry.sequence());
            output.writeLong(entry.sequence() - 1);
            output.writeUTF(entry.transactionId());
            output.writeUTF(entry.operation().name());
            output.writeUTF(entry.kind());
            output.writeUTF(entry.entityId());
            output.writeInt(entry.digests().size());
            if (encodedDigests != null) {
                output.write(encodedDigests);
            } else {
                for (final var hash : entry.digests()) {
                    output.writeUTF(hash);
                }
            }
        }
        final var encoded = bytes.toByteArray();
        final var crc = new CRC32C();
        crc.update(encoded);
        final var frame = ByteBuffer.allocate(encoded.length + 12);
        frame.putInt(0x42535431)
                .putInt(encoded.length)
                .put(encoded)
                .putInt((int) crc.getValue())
                .flip();
        while (frame.hasRemaining()) {
            channel.write(frame);
        }
    }
}
