/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt.LockAcquisitionFailure;
import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt.LockReason;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.zip.CRC32C;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Single commit authority for Bestie state. Journal frames contain only opaque identities and hashes;
 * purgeable content is in separately deletable immutable blobs. All operations are model-free.
 * Directory synchronization must be supported by the selected local filesystem. This implementation
 * does not claim power-loss qualification merely because the underlying calls succeed.
 */
public final class BestieJournal {
    public static final String TERMINAL_ARCHIVE_KIND = "coordinator-terminal-receipt";
    private static final Logger LOGGER = Logger.getLogger(BestieJournal.class.getName());
    private static final int MAGIC = 0x42535431;
    private static final int CHECKPOINT_MAGIC = 0x42534331;
    private static final int MAX_FRAME = 65536;
    private static final int MAX_BLOB = 8 * 1024 * 1024;
    private static final long MAX_JOURNAL = 64L * 1024 * 1024;
    private static final long MAX_STORAGE = 1024L * 1024 * 1024;
    private static final int MAX_STORAGE_BATCH = 256;
    private static final int ROUTINE_STORAGE_BATCH = 128;
    private static final long ROUTINE_STORAGE_NANOS = Duration.ofMillis(50).toNanos();
    private static final long ADMISSION_RESERVE = 128L * 1024 * 1024;
    // Keep room for a checkpoint and one maximum preparation cleanup, even after ordinary writes.
    private static final long CLEANUP_RESERVE = MAX_JOURNAL + (MAX_STORAGE_BATCH + 2L) * MAX_FRAME;
    private static final long COMPACTION_THRESHOLD = MAX_STORAGE * 3 / 4;
    private static final int PROACTIVE_COMPACTION_BATCH = 8;
    private static final int USAGE_SAMPLE_SIZE = 4;
    private static final String COMPACTION_CURSOR = "compaction.cursor";
    private static final String COMPACTION_PENDING = "compaction.pending";
    private static final int MAX_INSPECTION_ENTRIES = 10000;
    private final LocalState localState;

    private final Path directory;
    private final DirectorySync directorySync;
    private final CoordinatorBlobStore blobStore;
    private final BooleanSupplier executionPending;
    // Accessed only under the journal writer lock. Never persisted or reused after an external
    // change.
    private ValidatedPrefix validatedPrefix;
    private ReadStamp durableRead;
    private ExclusionStamp appliedExclusions;

    /** Create once per directory in this JVM. Concurrent users must share this root or derive views from it. */
    public BestieJournal(final Path directory) {
        this(directory, path -> {
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        });
    }

    /** Allows an OS-specific durable namespace implementation; failures always stop the operation. */
    public BestieJournal(final Path directory, final DirectorySync directorySync) {
        this(directory, directorySync, null, new LocalState());
    }

    /** Reopen with independent read caches while retaining local exclusion and acquisition policy. */
    public BestieJournal newView() {
        return new BestieJournal(directory, directorySync, executionPending, localState);
    }

    /** Same files and writer exclusion, independent read caches and non-queueing acquisitions. */
    public BestieJournal forMaintenance(final BooleanSupplier executionPending) {
        return new BestieJournal(directory, directorySync, Objects.requireNonNull(executionPending), localState);
    }

    public StorageLocks newLockBudget() {
        return new StorageLocks(executionPending);
    }

    private BestieJournal(
            final Path directory,
            final DirectorySync directorySync,
            final BooleanSupplier executionPending,
            final LocalState localState) {
        this.localState = localState;
        this.executionPending = executionPending;
        if (!directory.isAbsolute() || !directory.normalize().equals(directory)) {
            throw new IllegalArgumentException("State directory must be absolute and normalized");
        }
        this.directory = directory;
        this.directorySync = Objects.requireNonNull(directorySync);
        this.blobStore = new CoordinatorBlobStore(directory, path -> {
            try {
                this.directorySync.sync(path);
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
    }

    /** A transaction ID is an idempotency key, not authorization supplied by a model. */
    public Entry commit(
            final String transactionId,
            final long expectedRevision,
            final String kind,
            final String entityId,
            final byte[] content) {
        return commitDependent(transactionId, expectedRevision, kind, entityId, content, Set.of());
    }

    /**
     * Publishes through the normal PUT authority, with durable content lineage BEFORE publication.
     * Parents must already be committed. A purge of any parent fences and deletes this content too.
     * A lost acknowledgment may leave a lineage receipt without a PUT; retry the same arguments.
     * Opaque receipts must never contain user text; callers must separate safety/accounting receipts
     * from purgeable content, and must not make those receipts depend on the content they protect.
     * Controlled backups are leaf copies, not publication inputs; depend on their original sources.
     */
    public Entry commitDependent(
            final String transactionId,
            final long expectedRevision,
            final String kind,
            final String entityId,
            final byte[] content,
            final Set<String> parents) {
        return commitContent(transactionId, expectedRevision, kind, entityId, content, parents, false);
    }

    private Entry commitContent(
            final String transactionId,
            final long expectedRevision,
            final String kind,
            final String entityId,
            final byte[] content,
            final Set<String> parents,
            final boolean controlledBackup) {
        requireId(transactionId);
        requireId(kind);
        requireId(entityId);
        if (kind.equals("storage-backup") && !controlledBackup) {
            throw new JournalException("invalid-definition", "Use createBackup for controlled backup publication");
        }
        final var dependencies = Set.copyOf(parents).stream().sorted().toList();
        if (dependencies.size() > 255) {
            throw new JournalException("capacity-exhausted", "Dependency manifest exceeds its bound");
        }
        dependencies.forEach(BestieJournal::requireDigest);
        if (content.length > MAX_BLOB) {
            throw new JournalException("capacity-exhausted", "Blob exceeds its bounded size");
        }
        final var ownedContent = content.clone();
        final var digest = digest(ownedContent);
        final var dependencyId = digest(("dependencies:" + transactionId).getBytes(UTF_8));
        final var bindingDigest = digest((kind + ":" + entityId).getBytes(UTF_8));
        return locked(channel -> {
            final var recovered = recover(channel);
            final var lineage = recovered.firstTransaction(dependencyId);
            if (lineage != null
                    && (lineage.operation() != Operation.DEPENDENCIES
                            || !lineage.kind().equals(bindingDigest)
                            || !lineage.entityId().equals(digest)
                            || !lineage.digests().equals(dependencies))) {
                throw new JournalException("invalid-definition", "Dependency identity was reused");
            }
            final var existing = recovered.firstTransaction(transactionId);
            if (existing != null) {
                if (existing.operation() != Operation.PUT
                        || !existing.kind().equals(kind)
                        || !existing.entityId().equals(entityId)
                        || !existing.digests().equals(List.of(digest))
                        || (lineage == null) != dependencies.isEmpty()) {
                    throw new JournalException(
                            "invalid-definition", "Transaction identity was reused with different data");
                }
                if (recovered.exclusions().contains(digest)) {
                    throw new JournalException("revoked", "The committed content was purged");
                }
                checkedBlob(digest);
                for (final var parent : dependencies) {
                    if (recovered.exclusions().contains(parent)) {
                        throw new JournalException("revoked", "A dependency was purged");
                    }
                    checkedBlob(parent);
                }
                return existing;
            }
            if (lineage == null) {
                requireRevision(recovered, expectedRevision);
            } else if (recovered.revision() != expectedRevision
                    && (lineage.sequence() != expectedRevision + 1 || recovered.revision() != lineage.sequence())) {
                throw new JournalException("stale-revision", "Reload state before completing pending publication");
            }
            if (recovered.exclusions().contains(digest)) {
                throw new JournalException("revoked", "Purged content cannot be restored by transaction replay");
            }
            final var known = recovered.prefix().committedDigests;
            if (!known.containsAll(dependencies)) {
                throw new JournalException("invalid-definition", "Dependencies must be committed content");
            }
            if (dependencies.stream().anyMatch(recovered.exclusions()::contains)) {
                throw new JournalException("revoked", "A dependency was purged");
            }
            if (dependencies.stream().anyMatch(recovered.prefix().backupDigests::contains)) {
                throw new JournalException("invalid-definition", "Controlled backups cannot be publication inputs");
            }
            for (final var parent : dependencies) {
                checkedBlob(parent);
            }
            // Admission and publication share the writer lock. A preflight snapshot alone cannot
            // enforce this bound when a competing publisher commits before this writer gets it.
            if (controlledBackup
                    && recovered.prefix().puts("storage-backup").stream()
                                    .filter(entry -> !recovered
                                            .exclusions()
                                            .contains(entry.digests().getFirst()))
                                    .count()
                            >= 20) {
                throw new JournalException("capacity-exhausted", "Controlled backup count exhausted; run safe cleanup");
            }
            ensureJournalCapacity(channel, ownedContent.length + 2L * MAX_FRAME);
            final var additional = 2L * MAX_FRAME
                    + (Files.exists(blobPath(digest), LinkOption.NOFOLLOW_LINKS) ? 0 : ownedContent.length);
            ensureWriteStorageCapacity(channel, recovered, additional, CLEANUP_RESERVE);
            long revision = recovered.revision();
            if (!dependencies.isEmpty() && lineage == null) {
                append(
                        channel,
                        new Entry(
                                ++revision, dependencyId, Operation.DEPENDENCIES, bindingDigest, digest, dependencies));
            }
            installBlob(digest, ownedContent);
            if (isCoordinatorSnapshot(kind, entityId) || TERMINAL_ARCHIVE_KIND.equals(kind)) {
                blobStore.pack(digest, ownedContent);
            }
            final var entry = new Entry(revision + 1, transactionId, Operation.PUT, kind, entityId, List.of(digest));
            append(channel, entry);
            return entry;
        });
    }

    /**
     * Trusted codec-only historical migration. This is not publication of coordinator authority.
     * The normal PUT protects a safety-only archive, keyed by the ORIGINAL source digest, before
     * the normal purge intent excludes the source and controlled leaf backups. Original PUT receipts
     * are never rewritten. A crash before intent leaves the source intact; a crash after it is
     * completed by ordinary recovery. Callers must rederive holds at expectedRevision on every call.
     * Unknown aliases/dependents and the latest coordinator authority are deliberately held.
     */
    public CleanupResult migrateHistoricalCoordinator(
            final long expectedRevision,
            final Entry source,
            final byte[] safety,
            final Map<String, byte[]> survivingContent,
            final int maxBlobs) {
        return migrateHistoricalCoordinator(expectedRevision, source, null, safety, survivingContent, maxBlobs);
    }

    /** Trusted coordinator codec only: substitute a non-authoritative safety projection for one
     * superseded v2 blob and exclude its controlled backups, never the selected successor. */
    public CleanupResult reclaimRetiredCoordinatorSnapshot(
            final long expectedRevision, final Entry source, final Entry successor, final byte[] safety) {
        if (safety.length == 0) {
            throw new JournalException("invalid-definition", "Missing coordinator safety projection");
        }
        return migrateHistoricalCoordinator(
                expectedRevision, source, Objects.requireNonNull(successor), safety, Map.of(), 32);
    }

    private CleanupResult migrateHistoricalCoordinator(
            final long expectedRevision,
            final Entry source,
            final Entry successor,
            final byte[] safety,
            final Map<String, byte[]> survivingContent,
            final int maxBlobs) {
        if (safety.length > MAX_BLOB || maxBlobs < 1 || maxBlobs > 256 || survivingContent.size() > 128) {
            throw new JournalException("invalid-definition", "Invalid historical migration bound");
        }
        final var bytes = safety.clone();
        final var transfers = new TreeMap<String, byte[]>();
        survivingContent.forEach((owner, content) -> {
            requireId(owner);
            if (content.length > MAX_BLOB) {
                throw new JournalException("invalid-definition", "Historical transfer is too large");
            }
            transfers.put(owner, content.clone());
        });
        final var replacementDigest = digest(bytes);
        return locked(channel -> {
            final var state = recover(channel);
            requireRevision(state, expectedRevision);
            if (!state.entries().contains(source)
                    || source.operation() != Operation.PUT
                    || !source.kind().equals("coordinator")
                    || !source.entityId().equals("runtime")) {
                throw new JournalException("invalid-definition", "Unknown migration source");
            }
            final var hash = source.digests().getFirst();
            final var latest = state.prefix().puts("coordinator").getLast();
            if (successor != null) {
                if (!latest.equals(successor)
                        || !isCoordinatorSnapshot(latest.kind(), latest.entityId())
                        || latest.sequence() <= source.sequence()
                        || state.exclusions().contains(latest.digests().getFirst())) {
                    throw new JournalException("invalid-definition", "No live coordinator successor for cleanup");
                }
                checkedBlob(latest.digests().getFirst());
            }
            if (state.exclusions().contains(hash)) {
                return new CleanupResult(state.revision(), Set.of(), Set.of(), 0);
            }
            final Set<String> closure;
            try {
                closure = dependentClosure(state.snapshot(), Set.of(hash));
            } catch (final JournalException oversized) {
                if (successor == null || !"capacity-exhausted".equals(oversized.code())) {
                    throw oversized;
                }
                return new CleanupResult(state.revision(), Set.of(), Set.of(hash), 0);
            }
            final var unsafe = latest.digests().contains(hash)
                    || closure.size() > maxBlobs
                    || closure.contains(replacementDigest)
                    || !state.prefix().committedDigests.containsAll(closure)
                    || state.entries().stream()
                            .anyMatch(entry -> entry.operation() == Operation.PUT
                                    && closure.contains(entry.digests().getFirst())
                                    && !(entry.digests().getFirst().equals(hash)
                                            ? entry.kind().equals("coordinator")
                                                    && entry.entityId().equals("runtime")
                                            : entry.kind().equals("storage-backup")));
            if (unsafe) {
                return new CleanupResult(state.revision(), Set.of(), Set.of(hash), 0);
            }
            final var archiveId = digest(
                    ((successor == null ? "coordinator-retention-safety:" : "coordinator-v2-retention-safety:") + hash)
                            .getBytes(UTF_8));
            final var previous = state.firstTransaction(archiveId);
            if (previous != null
                    && (previous.operation() != Operation.PUT
                            || !previous.kind().equals("coordinator-retention-safety")
                            || !previous.entityId().equals(hash)
                            || !previous.digests().equals(List.of(replacementDigest)))) {
                throw new JournalException("invalid-definition", "Historical safety identity changed");
            }
            if (state.exclusions().contains(replacementDigest)) {
                throw new JournalException("revoked", "Historical safety archive was excluded");
            }
            if (successor != null) {
                // Verify the originals and durable prepared replacement before initiating any purge.
                for (final var selected : closure) {
                    checkedBlob(selected);
                }
                if (previous != null) {
                    checkedBlob(replacementDigest);
                }
            }
            long required = bytes.length + 3L * MAX_FRAME;
            for (final var content : transfers.values()) {
                required += content.length + 2L * MAX_FRAME;
                if (closure.contains(digest(content)) || state.exclusions().contains(digest(content))) {
                    return new CleanupResult(state.revision(), Set.of(), Set.of(hash), 0);
                }
            }
            ensureCapacity(channel, required);
            long revision = state.revision();
            for (final var transfer : transfers.entrySet()) {
                final var contentDigest = digest(transfer.getValue());
                // Copy lineage is independent of the disposable parent. A dependency edge to
                // that parent would delete the survivor in the very purge which transfers it.
                // The receipt contains only identities; the copy remains owner-addressable.
                final var copyId =
                        digest(("coordinator-retention-copy:" + hash + ":" + transfer.getKey()).getBytes(UTF_8));
                final var lineageId = digest(("coordinator-retention-lineage:" + copyId).getBytes(UTF_8));
                final var lineage = (hash + "\n" + digest(transfer.getKey().getBytes(UTF_8)) + "\n" + contentDigest)
                        .getBytes(UTF_8);
                final var copy = state.firstTransaction(copyId);
                if (copy != null
                        && (!copy.kind().equals("coordinator-retention-content")
                                || !copy.entityId().equals(transfer.getKey())
                                || !copy.digests().equals(List.of(contentDigest)))) {
                    throw new JournalException("invalid-definition", "Historical transfer identity changed");
                }
                if (copy == null) {
                    installBlob(contentDigest, transfer.getValue());
                    append(
                            channel,
                            new Entry(
                                    ++revision,
                                    copyId,
                                    Operation.PUT,
                                    "coordinator-retention-content",
                                    transfer.getKey(),
                                    List.of(contentDigest)));
                }
                final var lineageDigest = digest(lineage);
                if (state.firstTransaction(lineageId) == null) {
                    installBlob(lineageDigest, lineage);
                    append(
                            channel,
                            new Entry(
                                    ++revision,
                                    lineageId,
                                    Operation.PUT,
                                    "coordinator-retention-lineage",
                                    hash,
                                    List.of(lineageDigest)));
                }
            }
            if (previous == null) {
                installBlob(replacementDigest, bytes);
                append(
                        channel,
                        new Entry(
                                ++revision,
                                archiveId,
                                Operation.PUT,
                                "coordinator-retention-safety",
                                hash,
                                List.of(replacementDigest)));
            }
            long deletedBytes = 0;
            for (final var selected : closure) {
                deletedBytes +=
                        successor == null ? checkedBlob(selected).length : requirePrivateFile(blobPath(selected));
            }
            final var done = purgeSelected(
                    channel,
                    revision,
                    UUID.randomUUID().toString(),
                    closure.stream().sorted().toList(),
                    successor == null ? "legacy-retention" : "coordinator-v2-retention",
                    hash);
            return new CleanupResult(done.sequence(), closure, Set.of(), deletedBytes);
        });
    }

    /**
     * Reclaims hash-verified final-name preparations, under the same lock as blob installation.
     * A disposable preparation PUT precedes purge intent so prefix validation and interrupted
     * cleanup retain an explicit owner. Unknown names and protected aliases/dependents are holds.
     */
    public CleanupResult purgePreparations(final long expectedRevision, final int maximum) {
        requirePreparationBound(maximum);
        return locked(channel -> {
            final var state = recover(channel);
            requireRevision(state, expectedRevision);
            return purgePreparations(channel, state, maximum);
        });
    }

    private void requirePreparationBound(final int maximum) {
        if (maximum < 1 || maximum > MAX_STORAGE_BATCH) {
            throw new JournalException("invalid-definition", "Invalid preparation cleanup bound");
        }
    }

    private CleanupResult purgePreparations(final FileChannel channel, final Recovered state, final int maximum)
            throws IOException {
        final var known = state.prefix().committedDigests;
        final var preparations = new HashSet<String>();
        for (final var entry : state.prefix().puts("storage-preparation")) {
            preparations.add(entry.digests().getFirst());
        }
        final var selected = new HashSet<String>();
        final var blocked = new HashSet<String>();
        try (final var files = Files.list(directory.resolve("blobs"))) {
            final var candidates = files.map(path -> path.getFileName().toString())
                    .filter(hash -> !known.contains(hash) || preparations.contains(hash))
                    .sorted()
                    .iterator();
            while (candidates.hasNext()) {
                final var hash = candidates.next();
                selectPreparation(state, maximum, selected, blocked, hash);
            }
        }
        if (selected.isEmpty()) {
            blobStore.sweep(maximum);
            return new CleanupResult(state.revision(), Set.of(), blocked, 0);
        }
        return purgeSelectedPreparations(channel, state.revision(), known, selected, blocked);
    }

    private void selectPreparation(
            final Recovered state,
            final int maximum,
            final Set<String> selected,
            final Set<String> blocked,
            final String hash) {
        if (!isDigest(hash)) {
            blocked.add(digest(hash.getBytes(UTF_8)));
            return;
        }
        if (selected.size() == maximum && !selected.contains(hash)) {
            blocked.add(hash);
            return;
        }
        final var closure = dependentClosure(state.snapshot(), Set.of(hash));
        if (state.entries().stream()
                        .anyMatch(entry -> entry.operation() == Operation.PUT
                                && !entry.kind().equals("storage-preparation")
                                && (entry.digests().contains(hash)
                                        || !entry.kind().equals("storage-backup")
                                                && closure.contains(
                                                        entry.digests().getFirst())))
                || selected.size()
                                + closure.stream()
                                        .filter(value -> !selected.contains(value))
                                        .count()
                        > maximum) {
            blocked.add(hash);
            return;
        }
        closure.forEach(value -> {
            try {
                checkedBlob(value);
            } catch (final IOException error) {
                throw new JournalException("reconciliation-required", "Preparation identity is held");
            }
        });
        selected.addAll(closure);
    }

    private CleanupResult purgeSelectedPreparations(
            final FileChannel channel,
            final long initialRevision,
            final Set<String> known,
            final Set<String> selected,
            final Set<String> blocked)
            throws IOException {
        ensureCapacity(channel, (selected.size() + 2L) * MAX_FRAME);
        long revision = initialRevision;
        long bytes = 0;
        for (final var hash : selected.stream().sorted().toList()) {
            bytes += requirePrivateFile(blobPath(hash));
            if (!known.contains(hash)) {
                try (final var file = FileChannel.open(
                        directory.resolve("blobs").resolve(hash),
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)) {
                    file.force(true);
                }
                directorySync.sync(directory.resolve("blobs"));
                append(
                        channel,
                        new Entry(
                                ++revision,
                                UUID.randomUUID().toString(),
                                Operation.PUT,
                                "storage-preparation",
                                hash,
                                List.of(hash)));
            }
        }
        final var done = purgeSelected(
                channel,
                revision,
                UUID.randomUUID().toString(),
                selected.stream().sorted().toList(),
                "preparation-retention",
                digest(String.join(":", selected.stream().sorted().toList()).getBytes(UTF_8)));
        return new CleanupResult(done.sequence(), selected, blocked, bytes);
    }

    public void provision(final StorageLocks admission) {
        locked(channel -> recover(channel).snapshot(), false, true, admission.nested());
    }

    public Snapshot snapshot() {
        return readLocked(channel -> recover(channel).snapshot());
    }

    /** Explicit full scrub, including dormant blobs; ordinary operations verify content on use. */
    public Snapshot verifyIntegrity() {
        return readLocked(channel -> recover(channel, true).snapshot());
    }

    /** Wake hint over two fully validated observations, never a substitute for recovery or authority. */
    public static boolean onlyAppendedKinds(final Snapshot before, final Snapshot after, final Set<String> kinds) {
        final var size = before.entries().size();
        final var entries = after.entries();
        if (entries.size() <= size
                || !after.exclusions().equals(before.exclusions())
                || !entries.subList(0, size).equals(before.entries())) {
            return false;
        }
        for (int i = size; i < entries.size(); i++) {
            final var first = entries.get(i);
            final var put =
                    first.operation() == Operation.DEPENDENCIES && i + 1 < entries.size() ? entries.get(++i) : first;
            if (put.operation() != Operation.PUT || !kinds.contains(put.kind())) {
                return false;
            }
            if (first != put
                    && (!first.transactionId().equals(digest(("dependencies:" + put.transactionId()).getBytes(UTF_8)))
                            || !first.kind().equals(digest((put.kind() + ":" + put.entityId()).getBytes(UTF_8)))
                            || !first.entityId().equals(put.digests().getFirst()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Detached coherent metadata and selected live content, under the ordinary writer fence.
     * Only selected live content is read and hashed (unless completing interrupted restore).
     * This is an operation-local observation, not authority for a later operation or callback.
     */
    public ReadView readView(final Set<String> kinds) {
        return readView(kinds, Set.of());
    }

    /** For singleton streams, select the last committed record, never an older fallback. */
    public ReadView readView(final Set<String> kinds, final Set<String> latestKinds) {
        final var selected = Set.copyOf(kinds);
        final var latest = Set.copyOf(latestKinds);
        return readLocked(channel -> {
            final var state = recover(channel);
            final var entries = new ArrayList<Entry>();
            for (final var kind : latest) {
                final var puts = state.prefix().puts(kind);
                if (!puts.isEmpty()) {
                    entries.add(puts.getLast());
                }
            }
            for (final var kind : selected) {
                if (!latest.contains(kind)) {
                    entries.addAll(state.prefix().puts(kind));
                }
            }
            entries.sort(Comparator.comparingLong(Entry::sequence));
            final var validatedContent = new HashMap<String, byte[]>();
            final var content = new LinkedHashMap<Entry, byte[]>();
            for (final var entry : entries) {
                if (!state.exclusions().contains(entry.digests().getFirst())) {
                    final var hash = entry.digests().getFirst();
                    var bytes = validatedContent.get(hash);
                    if (bytes == null) {
                        bytes = checkedBlob(hash);
                        validatedContent.put(hash, bytes);
                    }
                    content.put(entry, bytes);
                }
            }
            return new ReadView(state.snapshot(), content);
        });
    }

    /** Decode references chosen by an envelope under one ordinary recovery fence. The reader
     * returns null for unselected hashes and cannot be used after the callback or on another thread.
     */
    public <T> T readSelected(final Set<String> kinds, final BiFunction<Snapshot, Function<String, byte[]>, T> decode) {
        final var selected = Set.copyOf(kinds);
        return readLocked(channel -> {
            final var state = recover(channel);
            final var allowed = new HashSet<String>();
            for (final var kind : selected) {
                for (final var entry : state.prefix().puts(kind)) {
                    allowed.add(entry.digests().getFirst());
                }
            }
            final var owner = Thread.currentThread();
            try {
                return decode.apply(state.snapshot(), hash -> {
                    if (Thread.currentThread() != owner
                            || !allowed.contains(hash)
                            || state.exclusions().contains(hash)) {
                        return null;
                    }
                    try {
                        return checkedBlob(hash);
                    } catch (final IOException failure) {
                        throw new JournalException("not-ready", "Selected content unavailable", failure);
                    }
                });
            } finally {
                allowed.clear();
            }
        });
    }

    /** Immutable owned bytes; neither construction nor access shares mutable arrays. */
    public static final class ReadView {
        private final Snapshot snapshot;
        private final Map<Entry, byte[]> content;

        private ReadView(final Snapshot snapshot, final Map<Entry, byte[]> content) {
            this.snapshot = snapshot;
            final var owned = new LinkedHashMap<Entry, byte[]>();
            content.forEach((entry, bytes) -> owned.put(entry, bytes.clone()));
            this.content = Collections.unmodifiableMap(owned);
        }

        public Snapshot snapshot() {
            return snapshot;
        }

        public Map<Entry, byte[]> content() {
            final var copy = new LinkedHashMap<Entry, byte[]>();
            content.forEach((entry, bytes) -> copy.put(entry, bytes.clone()));
            return Collections.unmodifiableMap(copy);
        }
    }

    /**
     * Non-repairing observation of an existing installation. Never creates files, rolls over,
     * truncates an interrupted append, completes a purge or unlinks excluded/restored bytes.
     * An incomplete append is unavailable until the writer recovers it. Content reads share the
     * writer fence and a 32 MiB aggregate budget; observations are not deletion authority.
     */
    public <T> T inspect(final Function<Inspection, T> observation) {
        final var local = localState.writer;
        final var locks = acquireLocal(local);
        try {
            if (!directory.toRealPath().equals(directory)
                    || !directory.resolve("blobs").toRealPath().equals(directory.resolve("blobs"))) {
                throw new JournalException("not-ready", "Aliased observation root");
            }
            final var lockPath = directory.resolve("writer.lock");
            requirePrivateFile(lockPath);
            try (final var lockChannel =
                            FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    final var ignored = acquireWriterLock(locks, lockChannel, false)) {
                final var path = directory.resolve("journal.bin");
                requirePrivateFile(path);
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    final var state = recover(channel, false, false);
                    final var inspection = new Inspection(state);
                    try {
                        return observation.apply(inspection);
                    } finally {
                        inspection.state = null;
                    }
                }
            }
        } catch (final IOException failure) {
            throw new JournalException("not-ready", "Storage observation unavailable", failure);
        } finally {
            local.unlock();
            locks.released("journal");
        }
    }

    /** Scoped read capability, valid only on the inspecting thread during the callback. */
    public final class Inspection {
        private final Thread owner = Thread.currentThread();
        private final Map<String, byte[]> content = new HashMap<>();
        private Recovered state;
        private long bytes;

        private Inspection(final Recovered state) {
            this.state = state;
        }

        public Snapshot snapshot() {
            checkOpen();
            return state.snapshot();
        }

        public byte[] readBlob(final String hash) {
            return observedBlob(hash).clone();
        }

        private byte[] observedBlob(final String hash) {
            requireLiveBlob(hash);
            try {
                var value = content.get(hash);
                if (value == null) {
                    if (content.size() >= 1000) {
                        throw observationByteCeiling();
                    }
                    value = checkedBlob(hash);
                    rememberBlob(hash, value);
                }
                return value;
            } catch (final IOException failure) {
                throw new JournalException("not-ready", "Blob observation unavailable", failure);
            }
        }

        private void rememberBlob(final String hash, final byte[] value) {
            // Bound logical bytes, not the physical representation on disk.
            if (content.size() >= 1000 || bytes + value.length > 32L * 1024 * 1024) {
                throw observationByteCeiling();
            }
            bytes += value.length;
            content.put(hash, value);
        }

        private JournalException observationByteCeiling() {
            return new JournalException("capacity-exhausted", "Observation content ceiling reached");
        }

        private void requireLiveBlob(final String hash) {
            checkOpen();
            requireDigest(hash);
            if (state.exclusions().contains(hash)
                    || !state.prefix().committedDigests.contains(hash)) {
                throw new JournalException("revoked", "No live observation reference");
            }
        }

        /** Size of the logical content returned by {@link #readBlob(String)}. */
        public long blobSize(final String hash) {
            physicalBlobSize(hash);
            final var cached = content.get(hash);
            if (cached != null) {
                return cached.length;
            }
            try {
                final var loaded = blobStore.readRepresentation(hash);
                if (loaded.packed()) {
                    rememberBlob(hash, loaded.bytes());
                }
                return loaded.bytes().length;
            } catch (final IOException failure) {
                throw new JournalException("not-ready", "Blob size unavailable", failure);
            }
        }

        private long physicalBlobSize(final String hash) {
            requireLiveBlob(hash);
            try {
                return requirePrivateFile(blobPath(hash));
            } catch (final IOException failure) {
                throw new JournalException("not-ready", "Blob size unavailable", failure);
            }
        }

        private void checkOpen() {
            if (Thread.currentThread() != owner || state == null) {
                throw new IllegalStateException("Observation scope is closed or used by another thread");
            }
        }
    }

    /** Read live records in journal order under one recovery and lock, without retaining a cache. */
    public Map<Entry, byte[]> readEntries(final String kind) {
        return readLocked(channel -> {
            final var state = recover(channel);
            final var validatedContent = new HashMap<String, byte[]>();
            final var content = new LinkedHashMap<Entry, byte[]>();
            for (final var entry : state.prefix().puts(kind)) {
                final var hash = entry.digests().getFirst();
                if (!state.exclusions().contains(hash)) {
                    final var validated = validatedContent.get(hash);
                    if (validated == null) {
                        final var bytes = checkedBlob(hash);
                        validatedContent.put(hash, bytes);
                        content.put(entry, bytes);
                    } else {
                        content.put(entry, validated.clone());
                    }
                }
            }
            return Collections.unmodifiableMap(content);
        });
    }

    /**
     * Visits each distinct live blob of a kind in first-receipt order at the selected revision.
     * The bytes are verified before delivery. Only the current payload is held by the scan;
     * visitors must not retain payloads or reenter the journal while the writer lock is held.
     */
    public void visitDistinctEntries(
            final String kind, final long expectedRevision, final BiConsumer<Entry, byte[]> visitor) {
        readLocked(channel -> {
            final var state = recover(channel);
            requireRevision(state, expectedRevision);
            final var visited = new HashSet<String>();
            for (final var entry : state.prefix().puts(kind)) {
                final var hash = entry.digests().getFirst();
                if (!state.exclusions().contains(hash) && visited.add(hash)) {
                    visitor.accept(entry, checkedBlob(hash));
                }
            }
            return null;
        });
    }

    /**
     * Closes the current generation with a lossless checkpoint, without advancing the revision.
     * All opaque safety receipts and exclusions are retained; no content blob is copied.
     * A failed acknowledgment must be retried through recovery, not by restoring an older journal.
     */
    public Snapshot checkpoint() {
        return locked(channel -> {
            final var snapshot = recover(channel, true).snapshot();
            rollover(channel, snapshot);
            return snapshot;
        });
    }

    public byte[] readBlob(final String digest) {
        requireDigest(digest);
        return readLocked(channel -> {
            final var state = recover(channel);
            if (state.exclusions().contains(digest)) {
                throw new JournalException("revoked", "Content has been purged");
            }
            if (!state.prefix().committedDigests.contains(digest)) {
                throw new JournalException("not-ready", "Blob has no committed reference");
            }
            return checkedBlob(digest);
        });
    }

    /**
     * Examines at most {@code maximum} PUT receipts (1..256) per coordinator history kind, in rotating journal
     * order, and limits codec garbage removal to the same batch size. The codec may scan all
     * references to prove its garbage is unreachable. Returns physical blob and part bytes reclaimed; zero
     * does not mean the scan is complete. Compaction never publishes a journal receipt.
     */
    public long compactCoordinatorHistory(final int maximum) {
        requirePreparationBound(maximum);
        return locked(
                channel -> {
                    final var state = recover(channel);
                    final var extraBefore = blobStore.extraBytes();
                    final var reclaimed = packCoordinatorBatch(state, maximum);
                    blobStore.sweep(maximum);
                    return Math.max(0, reclaimed + extraBefore - blobStore.extraBytes());
                },
                false);
    }

    private long packCoordinatorBatch(final Recovered state, final int maximum) throws IOException {
        final var history = state.prefix().puts("coordinator");
        final var archives = state.prefix().puts(TERMINAL_ARCHIVE_KIND);
        if (history.isEmpty() && archives.isEmpty()) {
            return 0;
        }
        var cursor = readCompactionCursor();
        final var seen = new HashSet<String>();
        long reclaimed = 0;
        for (final var records : List.of(history, archives)) {
            for (int i = 0; i < Math.min(maximum, records.size()); i++) {
                final var record = records.get((int) (((long) cursor + i) % records.size()));
                final var hash = record.digests().getFirst();
                if ((isCoordinatorSnapshot(record.kind(), record.entityId())
                                || TERMINAL_ARCHIVE_KIND.equals(record.kind()))
                        && !state.exclusions().contains(hash)
                        && seen.add(hash)) {
                    final var path = blobPath(hash);
                    final var before = requirePrivateFile(path);
                    blobStore.compact(hash);
                    reclaimed += before - requirePrivateFile(path);
                }
            }
        }
        // Also retries acknowledgement if an earlier replacement was visible but not synced.
        directorySync.sync(directory.resolve("blobs"));
        writeCompactionCursor((int) (((long) cursor + maximum) % Integer.MAX_VALUE));
        return reclaimed;
    }

    private int readCompactionCursor() throws IOException {
        final var path = directory.resolve(COMPACTION_CURSOR);
        try {
            if (requirePrivateFile(path) == Integer.BYTES) {
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    final var value = ByteBuffer.allocate(Integer.BYTES);
                    if (readFully(channel, value)) {
                        return Math.max(0, value.getInt(0));
                    }
                }
            }
        } catch (final NoSuchFileException absent) {
            // A missing hint starts the next pass at the beginning.
        }
        return 0;
    }

    private void writeCompactionCursor(final int cursor) throws IOException {
        final var pending = directory.resolve(COMPACTION_PENDING);
        if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) {
            requirePrivateFile(pending);
            Files.delete(pending);
        }
        Files.createFile(pending, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (final var output = FileChannel.open(pending, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            writeFully(output, ByteBuffer.allocate(Integer.BYTES).putInt(cursor).flip());
            output.force(true);
        }
        Files.move(pending, directory.resolve(COMPACTION_CURSOR), StandardCopyOption.ATOMIC_MOVE);
        directorySync.sync(directory);
    }

    private static boolean isCoordinatorSnapshot(final String kind, final String entityId) {
        return "coordinator".equals(kind) && "runtime".equals(entityId);
    }

    /** Preflight for new work; not a reservation. Already admitted work can use more headroom. */
    public void requireAdmissionCapacity() {
        locked(
                channel -> {
                    final var state = recover(channel);
                    ensureWriteStorageCapacity(channel, state, MAX_BLOB + 2L * MAX_FRAME, ADMISSION_RESERVE);
                    return null;
                },
                false);
    }

    /** Physical file bytes and a conservative estimate from at most four recent coordinator blobs.
     * Does not initialize or recover storage. */
    public StorageUsage storageUsage() {
        final var local = localState.writer;
        final var locks = acquireLocal(local);
        try {
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return new StorageUsage(0, MAX_STORAGE, ADMISSION_RESERVE, 0);
            }
            requirePrivateDirectory(directory);
            final var lockPath = directory.resolve("writer.lock");
            final var path = directory.resolve("journal.bin");
            if (Files.notExists(lockPath, LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                return new StorageUsage(storageBytes(0), MAX_STORAGE, ADMISSION_RESERVE, 0);
            }
            requirePrivateFile(lockPath);
            try (final var lockChannel =
                            FileChannel.open(lockPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                    final var _ = acquireWriterLock(locks, lockChannel, true)) {
                if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                    return new StorageUsage(storageBytes(0), MAX_STORAGE, ADMISSION_RESERVE, 0);
                }
                requirePrivateFile(path);
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    final var used = storageBytes(channel);
                    final var state = recover(channel, false, false, false, Integer.MAX_VALUE);
                    return new StorageUsage(used, MAX_STORAGE, ADMISSION_RESERVE, reclaimableBytes(state));
                }
            }
        } catch (final IOException failure) {
            throw new JournalException("not-ready", "Storage usage unavailable", failure);
        } finally {
            local.unlock();
            locks.released("journal");
        }
    }

    private long reclaimableBytes(final Recovered state) throws IOException {
        final var candidates = new LinkedHashSet<String>();
        for (final var entry : state.prefix().puts("coordinator").reversed()) {
            final var hash = entry.digests().getFirst();
            if (isCoordinatorSnapshot(entry.kind(), entry.entityId())
                    && !state.exclusions().contains(hash)
                    && !Files.notExists(blobPath(hash), LinkOption.NOFOLLOW_LINKS)) {
                candidates.add(hash);
                if (candidates.size() == USAGE_SAMPLE_SIZE) {
                    break;
                }
            }
        }
        return blobStore.reclaimableBytes(List.copyOf(candidates));
    }

    public record StorageUsage(long usedBytes, long limitBytes, long reservedBytes, long reclaimableBytes) {}

    /**
     * Opaque preview for owner confirmation, work fencing/cancellation and projection invalidation.
     * Not itself a fence: use the returned revision in purge(), and re-preview on stale-revision.
     * Dispatch/publication must check the journal's current exclusions, not a cached preview.
     * Only journal-controlled blobs are deleted here; imported files and external exports are not.
     */
    public PurgePlan previewPurge(final long expectedRevision, final Set<String> selectedDigests) {
        final var selected = Set.copyOf(selectedDigests);
        if (selected.isEmpty() || selected.size() > 256) {
            throw new JournalException("invalid-definition", "Purge needs between 1 and 256 selected blobs");
        }
        selected.forEach(BestieJournal::requireDigest);
        return locked(channel -> {
            final var state = recover(channel);
            requireRevision(state, expectedRevision);
            if (!state.prefix().committedDigests.containsAll(selected)) {
                throw new JournalException("invalid-definition", "Purge selection contains uncommitted content");
            }
            final var closure = dependentClosure(state.snapshot(), selected);
            return new PurgePlan(
                    state.revision(),
                    closure,
                    state.entries().stream()
                            .filter(entry -> entry.operation() == Operation.PUT
                                    && closure.contains(entry.digests().getFirst()))
                            .toList());
        });
    }

    public record PurgePlan(long revision, Set<String> digests, List<Entry> affectedReferences) {
        public PurgePlan {
            digests = Set.copyOf(digests);
            affectedReferences = List.copyOf(affectedReferences);
        }
    }

    /**
     * Commits exclusions before deletion, then acknowledges completion only after namespace durability.
     * A retry resumes the same intent; a pending purge is also completed before any recovery read.
     */
    public Entry purge(final String transactionId, final long expectedRevision, final Set<String> selectedDigests) {
        requireId(transactionId);
        if (selectedDigests == null) {
            throw new JournalException("invalid-definition", "Purge selection is required");
        }
        final var ownedSelection = Set.copyOf(selectedDigests);
        if (ownedSelection.isEmpty() || ownedSelection.size() > 256) {
            throw new JournalException("invalid-definition", "Purge needs between 1 and 256 selected blobs");
        }
        ownedSelection.forEach(BestieJournal::requireDigest);
        final var requestDigest =
                digest(ownedSelection.stream().sorted().toList().toString().getBytes(UTF_8));
        return locked(channel -> {
            final var state = recover(channel);
            final var existing = state.firstTransaction(transactionId);
            if (existing != null) {
                if (existing.operation() != Operation.PURGE_INTENT
                        || !existing.kind().equals("purge")
                        || (!existing.entityId().equals(requestDigest)
                                && !(existing.entityId().equals("content")
                                        && existing.digests()
                                                .equals(ownedSelection.stream()
                                                        .sorted()
                                                        .toList())))) {
                    throw new JournalException("invalid-definition", "Purge identity was reused");
                }
                return requirePurgeComplete(state, existing);
            }
            requireRevision(state, expectedRevision);
            if (!state.prefix().committedDigests.containsAll(ownedSelection)) {
                throw new JournalException("invalid-definition", "Purge selection contains uncommitted content");
            }
            final var selected = dependentClosure(state.snapshot(), ownedSelection).stream()
                    .sorted()
                    .toList();
            return purgeSelected(channel, state.revision(), transactionId, selected, "purge", requestDigest);
        });
    }

    /**
     * Routine cleanup using trusted, revision-bound owner metadata, not model-supplied eligibility.
     * Supply one target per live PUT transaction (including historical versions). Missing targets,
     * shared-byte protected aliases, active knowledge, imports and safety receipts block deletion.
     * At most maxBlobs (1..256) are excluded atomically; no content age is refreshed by this call.
     * Call again with a new transaction/revision for another batch. All safety receipts remain.
     * Reuse the original timestamp/manifest on retry. No-op batches do not append a receipt.
     */
    public CleanupResult retain(
            final String transactionId,
            final long expectedRevision,
            final RetentionRules rules,
            final Instant now,
            final List<RetentionTarget> targets,
            final int maxBlobs) {
        return retain(transactionId, expectedRevision, rules, now, targets, maxBlobs, RetentionMode.ROUTINE);
    }

    /** Like retain, but only manifest run-content entries are roots. Owner deletion waives age, not holds. */
    public CleanupResult retainRunContent(
            final String transactionId,
            final long expectedRevision,
            final RetentionRules rules,
            final Instant now,
            final List<RetentionTarget> targets,
            final int maxBlobs,
            final boolean deletion) {
        return retain(
                transactionId,
                expectedRevision,
                rules,
                now,
                targets,
                maxBlobs,
                deletion ? RetentionMode.TASK_DELETION : RetentionMode.TASK_EXPIRY);
    }

    private CleanupResult retain(
            final String transactionId,
            final long expectedRevision,
            final RetentionRules rules,
            final Instant now,
            final List<RetentionTarget> targets,
            final int maxBlobs,
            final RetentionMode mode) {
        requireId(transactionId);
        Objects.requireNonNull(rules);
        Objects.requireNonNull(now);
        if (targets.size() > 10000 || maxBlobs < 1 || maxBlobs > 256) {
            throw new JournalException("invalid-definition", "Retention batch exceeds its bound");
        }
        final var manifest = new HashMap<String, RetentionTarget>();
        for (final var target : List.copyOf(targets)) {
            requireId(target.transactionId());
            Objects.requireNonNull(target.category());
            Objects.requireNonNull(target.createdAt());
            if (target.admittedExpiresAt() != null
                    && !target.admittedExpiresAt().isAfter(target.createdAt())) {
                throw new JournalException("invalid-definition", "Invalid admitted retention expiry");
            }
            if (manifest.putIfAbsent(target.transactionId(), target) != null) {
                throw new JournalException("invalid-definition", "Duplicate retention target");
            }
        }
        final var baseDigest = retentionRequestDigest(rules, now, maxBlobs, manifest);
        final var requestDigest =
                mode == RetentionMode.ROUTINE ? baseDigest : digest((baseDigest + ":" + mode.name()).getBytes(UTF_8));
        return locked(channel -> {
            final var state = recover(channel);
            final var previous = state.firstTransaction(transactionId);
            if (previous != null) {
                if (previous.operation() != Operation.PURGE_INTENT
                        || !previous.kind().equals("retention")
                        || !previous.entityId().equals(requestDigest)) {
                    throw new JournalException("invalid-definition", "Retention transaction identity was reused");
                }
                requirePurgeComplete(state, previous);
                return new CleanupResult(state.revision(), Set.copyOf(previous.digests()), Set.of(), 0);
            }
            requireRevision(state, expectedRevision);
            return retain(channel, state, transactionId, rules, now, manifest, maxBlobs, requestDigest, mode);
        });
    }

    /**
     * Reclaims only superseded terminal archive preparations qualified by the retention owner at
     * this revision. The newest PUT for an owner is never a preparation target, even if excluded.
     * Use the ordinary journal purge protocol; all original PUT receipts and exclusions survive.
     */
    public CleanupResult reclaimTerminalPreparations(final long expectedRevision, final Set<Entry> qualified) {
        final var candidates = Set.copyOf(qualified);
        if (candidates.size() > 32) {
            throw new JournalException("invalid-definition", "Terminal archive batch exceeds its bound");
        }
        return locked(channel -> {
            final var state = recover(channel);
            requireRevision(state, expectedRevision);
            final var latest = new HashMap<String, Entry>();
            state.prefix().puts(TERMINAL_ARCHIVE_KIND).forEach(entry -> latest.put(entry.entityId(), entry));
            final var eligible = new HashSet<String>();
            for (final var candidate : candidates) {
                final var anchor = latest.get(candidate.entityId());
                if (!candidate.equals(state.firstTransaction(candidate.transactionId()))
                        || candidate.operation() != Operation.PUT
                        || !TERMINAL_ARCHIVE_KIND.equals(candidate.kind())
                        || anchor == null
                        || anchor.sequence() <= candidate.sequence()
                        || state.exclusions().contains(anchor.digests().getFirst())) {
                    throw new JournalException("invalid-definition", "Terminal archive has no successor");
                }
                final var hash = candidate.digests().getFirst();
                if (!state.exclusions().contains(hash)) {
                    eligible.add(hash);
                }
            }
            final var protectedDigests = new HashSet<String>();
            state.entries().stream()
                    .filter(entry -> entry.operation() == Operation.PUT
                            && !candidates.contains(entry)
                            && !entry.kind().equals("storage-backup"))
                    .forEach(entry -> protectedDigests.add(entry.digests().getFirst()));
            final var selected = new HashSet<String>();
            final var blocked = new HashSet<String>();
            for (final var hash : eligible.stream().sorted().toList()) {
                final Set<String> closure;
                try {
                    closure = dependentClosure(state.snapshot(), Set.of(hash));
                } catch (final JournalException oversized) {
                    if (!"capacity-exhausted".equals(oversized.code())) {
                        throw oversized;
                    }
                    blocked.add(hash);
                    continue;
                }
                final var merged = new HashSet<>(selected);
                merged.addAll(closure);
                if (merged.size() > 32 || closure.stream().anyMatch(protectedDigests::contains)) {
                    blocked.add(hash);
                } else {
                    selected.addAll(closure);
                }
            }
            if (selected.isEmpty()) {
                return new CleanupResult(state.revision(), Set.of(), blocked, 0);
            }
            long deletedBytes = 0;
            for (final var hash : selected) {
                deletedBytes += requirePrivateFile(blobPath(hash));
            }
            final var done = purgeSelected(
                    channel,
                    state.revision(),
                    UUID.randomUUID().toString(),
                    selected.stream().sorted().toList(),
                    "terminal-retention",
                    "preparations");
            return new CleanupResult(done.sequence(), selected, blocked, deletedBytes);
        });
    }

    /** Trusted retention owner only. Publish the non-replay successor before excluding its source. */
    public CleanupResult expireTerminalReplay(final long expectedRevision, final Entry source, final byte[] tombstone) {
        final var bytes = tombstone.clone();
        if (bytes.length == 0 || bytes.length > MAX_BLOB) {
            throw new JournalException("invalid-definition", "Invalid terminal tombstone size");
        }
        final var replacement = digest(bytes);
        return locked(channel -> {
            final var state = recover(channel);
            requireRevision(state, expectedRevision);
            final var history = state.entries().reversed().stream()
                    .filter(entry -> entry.operation() == Operation.PUT
                            && TERMINAL_ARCHIVE_KIND.equals(entry.kind())
                            && entry.entityId().equals(source.entityId()))
                    .limit(2)
                    .toList();
            final var publish = !history.isEmpty() && source.equals(history.getFirst());
            if (!publish
                    && (history.size() != 2
                            || !source.equals(history.getLast())
                            || !history.getFirst().digests().equals(List.of(replacement)))) {
                throw new JournalException("invalid-definition", "Terminal replay source is not current");
            }
            final var hash = source.digests().getFirst();
            if (hash.equals(replacement)
                    || state.exclusions().contains(hash)
                    || state.exclusions().contains(replacement)) {
                throw new JournalException("revoked", "Terminal replay source or successor is unavailable");
            }
            final Set<String> closure;
            try {
                closure = dependentClosure(state.snapshot(), Set.of(hash));
            } catch (final JournalException oversized) {
                if (!"capacity-exhausted".equals(oversized.code())) {
                    throw oversized;
                }
                return new CleanupResult(state.revision(), Set.of(), Set.of(hash), 0);
            }
            final var unsafe = closure.size() > 32
                    || closure.contains(replacement)
                    || !state.prefix().committedDigests.containsAll(closure)
                    || state.entries().stream()
                            .anyMatch(entry -> entry.operation() == Operation.PUT
                                    && closure.contains(entry.digests().getFirst())
                                    && !entry.kind().equals("storage-backup")
                                    && !(hash.equals(entry.digests().getFirst())
                                            && TERMINAL_ARCHIVE_KIND.equals(entry.kind())
                                            && source.entityId().equals(entry.entityId())));
            if (unsafe) {
                return new CleanupResult(state.revision(), Set.of(), Set.of(hash), 0);
            }
            long deletedBytes = 0;
            for (final var selected : closure) {
                deletedBytes += requirePrivateFile(blobPath(selected));
            }
            long revision = state.revision();
            if (publish) {
                ensureJournalCapacity(channel, bytes.length + 3L * MAX_FRAME);
                ensureWriteStorageCapacity(channel, state, bytes.length + 3L * MAX_FRAME, CLEANUP_RESERVE);
                installBlob(replacement, bytes);
                append(
                        channel,
                        new Entry(
                                ++revision,
                                UUID.randomUUID().toString(),
                                Operation.PUT,
                                TERMINAL_ARCHIVE_KIND,
                                source.entityId(),
                                List.of(replacement)));
            } else {
                checkedBlob(replacement);
            }
            final var done = purgeSelected(
                    channel,
                    revision,
                    UUID.randomUUID().toString(),
                    closure.stream().sorted().toList(),
                    "terminal-retention",
                    "replay-expiry");
            return new CleanupResult(done.sequence(), closure, Set.of(), deletedBytes);
        });
    }

    /**
     * Controller housekeeping for journal-owned backups and orphan preparations only.
     * Ordinary PUTs remain protected. Returns the preparation cleanup result.
     */
    public CleanupResult maintainStorage(final RetentionRules rules, final Instant now, final int maximum) {
        return sweepStorage(rules, now, maximum).preparations();
    }

    public record StorageSweep(CleanupResult preparations, Instant nextBackupExpiry, boolean pending) {}

    public StorageSweep sweepStorage(final RetentionRules rules, final Instant now, final int maximum) {
        Objects.requireNonNull(rules);
        Objects.requireNonNull(now);
        requirePreparationBound(maximum);
        return sweepStorage(snapshot(), rules, now, maximum);
    }

    /** Reuses an existing immutable observation. Only a positive plan needs a writer fence. */
    public StorageSweep sweepStorage(
            final Snapshot observed, final RetentionRules rules, final Instant now, final int maximum) {
        Objects.requireNonNull(rules);
        Objects.requireNonNull(now);
        requirePreparationBound(maximum);
        final var limit = Math.min(maximum, ROUTINE_STORAGE_BATCH);
        final StoragePlan plan;
        try {
            plan = planStorage(observed, rules, now, limit);
        } catch (final IOException | UncheckedIOException unavailable) {
            throw new JournalException("not-ready", "Storage discovery unavailable", unavailable);
        }
        if (plan.items().isEmpty() && !plan.possibleOrphanParts()) {
            return new StorageSweep(
                    new CleanupResult(observed.revision(), Set.of(), plan.blocked(), 0),
                    plan.nextBackupExpiry(),
                    false);
        }
        final var requestDigest = retentionRequestDigest(rules, now, maximum, Map.of());
        return locked(channel -> applyStorage(channel, observed, plan, rules, now, limit, requestDigest));
    }

    private record StorageItem(String root, Set<String> digests, boolean backup) {
        private StorageItem {
            digests = Set.copyOf(digests);
        }
    }

    private record StoragePlan(
            List<StorageItem> items, Set<String> blocked, Instant nextBackupExpiry, boolean possibleOrphanParts) {
        private StoragePlan {
            items = List.copyOf(items);
            blocked = Set.copyOf(blocked);
        }
    }

    private StoragePlan planStorage(
            final Snapshot observed, final RetentionRules rules, final Instant now, final int limit)
            throws IOException {
        final var known = new HashSet<String>();
        final var preparations = new HashSet<String>();
        final var backups = new HashSet<String>();
        final var ordinary = new HashSet<String>();
        final var nonPreparation = new HashSet<String>();
        final var protectedContent = new HashSet<String>();
        final var dependents = new HashMap<String, Set<String>>();
        for (final var entry : observed.entries()) {
            if (entry.operation() == Operation.DEPENDENCIES
                    && !observed.exclusions().contains(entry.entityId())) {
                for (final var parent : entry.digests()) {
                    dependents
                            .computeIfAbsent(parent, ignored -> new HashSet<>())
                            .add(entry.entityId());
                }
            } else if (entry.operation() == Operation.PUT) {
                final var hash = entry.digests().getFirst();
                known.add(hash);
                if ("storage-preparation".equals(entry.kind())) {
                    preparations.add(hash);
                } else {
                    nonPreparation.add(hash);
                    if (!"storage-backup".equals(entry.kind())) {
                        protectedContent.add(hash);
                    }
                }
                if (!observed.exclusions().contains(hash)) {
                    if ("storage-backup".equals(entry.kind())) {
                        backups.add(hash);
                    } else {
                        ordinary.add(hash);
                    }
                }
            }
        }
        final var items = new ArrayList<StorageItem>();
        final var blocked = new HashSet<String>();
        var next = Instant.MAX;
        for (final var hash : backups.stream().sorted().toList()) {
            final var expiry = backupExpiry(decodeBackup(checkedBlob(hash)), rules, now);
            if (now.isBefore(expiry)) {
                if (expiry.isBefore(next)) {
                    next = expiry;
                }
            } else if (!ordinary.contains(hash)) {
                final var closure = storageClosure(hash, dependents, limit);
                if (!closure.isEmpty() && backups.containsAll(closure) && Collections.disjoint(closure, ordinary)) {
                    items.add(new StorageItem(hash, closure, true));
                } else {
                    blocked.add(hash);
                }
            }
        }
        requirePrivateDirectory(directory.resolve("blobs"));
        try (final var files = Files.list(directory.resolve("blobs"))) {
            final var names = files.map(path -> path.getFileName().toString())
                    .filter(hash -> !known.contains(hash) || preparations.contains(hash))
                    .sorted()
                    .iterator();
            while (names.hasNext()) {
                final var hash = names.next();
                if (!isDigest(hash)) {
                    blocked.add(digest(hash.getBytes(UTF_8)));
                } else if (nonPreparation.contains(hash)
                        || observed.exclusions().contains(hash)) {
                    blocked.add(hash);
                } else {
                    final var closure = storageClosure(hash, dependents, limit);
                    if (closure.isEmpty() || !Collections.disjoint(closure, protectedContent)) {
                        blocked.add(hash);
                    } else {
                        items.add(new StorageItem(hash, closure, false));
                    }
                }
            }
        }
        try {
            return new StoragePlan(items, blocked, next, blobStore.possibleOrphanParts());
        } catch (final IOException held) {
            logPartSweepHold();
            return new StoragePlan(items, blocked, next, false);
        }
    }

    private Set<String> storageClosure(final String root, final Map<String, Set<String>> dependents, final int limit) {
        final var pending = new ArrayDeque<String>();
        final var selected = new HashSet<String>();
        pending.add(root);
        selected.add(root);
        while (!pending.isEmpty()) {
            for (final var child : dependents.getOrDefault(pending.remove(), Set.of())) {
                if (selected.add(child)) {
                    if (selected.size() > limit) {
                        return Set.of();
                    }
                    pending.add(child);
                }
            }
        }
        return selected;
    }

    private StorageSweep applyStorage(
            final FileChannel channel,
            final Snapshot observed,
            final StoragePlan plan,
            final RetentionRules rules,
            final Instant now,
            final int limit,
            final String requestDigest)
            throws IOException {
        final var started = System.nanoTime();
        final var state = recover(channel);
        // Full equality also rejects divergence at the same revision; checkpointing alone is fine.
        // We may subsequently remove our own exclusions from a closure, but no writer can add
        // aliases or dependencies between the comparison and its application.
        if (!state.snapshot().equals(observed)) {
            return new StorageSweep(new CleanupResult(state.revision(), Set.of(), Set.of(), 0), Instant.MAX, true);
        }
        final var removed = new HashSet<String>();
        final var preparations = new HashSet<String>();
        var revision = state.revision();
        long preparationBytes = 0;
        var pending = false;
        final var known = state.prefix().committedDigests;
        for (final var item : plan.items()) {
            if (removed.contains(item.root())) {
                continue;
            }
            final var selected = new HashSet<>(item.digests());
            selected.removeAll(removed);
            if (selected.size() + removed.size() > limit || yieldStorage(started, !removed.isEmpty())) {
                pending = true;
                break;
            }
            if (item.backup()) {
                if (now.isBefore(backupExpiry(decodeBackup(checkedBlob(item.root())), rules, now))) {
                    pending = true;
                    continue;
                }
                for (final var hash : selected) {
                    requirePrivateFile(blobPath(hash));
                }
                revision = purgeSelected(
                                channel,
                                revision,
                                UUID.randomUUID().toString(),
                                selected.stream().sorted().toList(),
                                "retention",
                                requestDigest)
                        .sequence();
            } else {
                // A failed/untracked publication does not advance the revision. Recheck the
                // actual names and their content identities before publishing any disposal PUT.
                try {
                    for (final var hash : selected) {
                        checkedBlob(hash);
                    }
                } catch (final NoSuchFileException disappeared) {
                    pending = true;
                    continue;
                } catch (final IOException held) {
                    throw new JournalException("reconciliation-required", "Preparation identity is held", held);
                }
                final var result = purgeSelectedPreparations(channel, revision, known, selected, Set.of());
                revision = result.revision();
                preparations.addAll(result.deleted());
                preparationBytes += result.deletedBytes();
            }
            removed.addAll(selected);
        }
        if (plan.possibleOrphanParts()) {
            if (removed.size() == limit || yieldStorage(started, !removed.isEmpty())) {
                pending = true;
            } else {
                try {
                    pending |= blobStore.sweepRoutineParts(
                            limit - removed.size(), !removed.isEmpty(), () -> yieldStorage(started, true));
                } catch (final IOException held) {
                    // Retry damaged references on the regular part scan, not the faster batch cadence.
                    logPartSweepHold();
                }
            }
        }
        return new StorageSweep(
                new CleanupResult(revision, preparations, plan.blocked(), preparationBytes),
                plan.nextBackupExpiry(),
                pending);
    }

    private boolean yieldStorage(final long started, final boolean progressed) {
        return progressed
                && (System.nanoTime() - started >= ROUTINE_STORAGE_NANOS
                        || (executionPending != null && executionPending.getAsBoolean()));
    }

    private void logPartSweepHold() {
        // Optional physical cleanup is independent of journal-backed preparation holds.
        LOGGER.warning("COORDINATOR_PART_SWEEP_HELD: physical cleanup deferred");
    }

    private Instant backupExpiry(final BackupPayload backup, final RetentionRules rules, final Instant now) {
        if (!now.isBefore(backup.expiresAt())) {
            return backup.expiresAt();
        }
        final var decision =
                rules.evaluate(RetentionRules.Category.ROUTINE_HISTORY, backup.createdAt(), null, now, false, false);
        final var ceiling = Instant.parse(decision.expiresAt());
        return ceiling.isBefore(backup.expiresAt()) ? ceiling : backup.expiresAt();
    }

    private String retentionRequestDigest(
            final RetentionRules rules,
            final Instant now,
            final int maxBlobs,
            final Map<String, RetentionTarget> manifest) {
        return digest((rules.effectiveAge(null) + ":" + now + ":" + maxBlobs + ":"
                        + manifest.values().stream()
                                .sorted(Comparator.comparing(RetentionTarget::transactionId))
                                .toList())
                .getBytes(UTF_8));
    }

    private enum RetentionMode {
        ROUTINE,
        TASK_EXPIRY,
        TASK_DELETION
    }

    private CleanupResult retain(
            final FileChannel channel,
            final Recovered state,
            final String transactionId,
            final RetentionRules rules,
            final Instant now,
            final Map<String, RetentionTarget> manifest,
            final int maxBlobs,
            final String requestDigest,
            final RetentionMode mode)
            throws IOException {
        for (final var targetId : manifest.keySet()) {
            final var entry = state.firstTransaction(targetId);
            if (entry == null || entry.operation() != Operation.PUT) {
                throw new JournalException("invalid-definition", "Retention target has no committed content");
            }
        }
        final var eligible = new HashSet<String>();
        final var protectedBytes = new HashSet<String>();
        final var controlledCopies = new HashSet<String>();
        for (final var entry : state.entries()) {
            if (entry.operation() != Operation.PUT
                    || state.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
            final var hash = entry.digests().getFirst();
            final var target = manifest.get(entry.transactionId());
            // Terminal archives require the separate, successor-checked owner protocol.
            boolean expired = target != null
                    && switch (mode) {
                        case ROUTINE ->
                            !TERMINAL_ARCHIVE_KIND.equals(entry.kind()) && retentionEligible(rules, now, target);
                        case TASK_EXPIRY -> runContentTarget(entry, target) && retentionEligible(rules, now, target);
                        case TASK_DELETION ->
                            runContentTarget(entry, target) && !target.pinned() && !target.unresolvedSafety();
                    };
            if (entry.kind().equals("storage-backup")) {
                controlledCopies.add(hash);
                final var backup = decodeBackup(checkedBlob(hash));
                expired = mode == RetentionMode.ROUTINE && !now.isBefore(backupExpiry(backup, rules, now));
            }
            if (expired) {
                eligible.add(hash);
            } else if (!entry.kind().equals("storage-backup")) {
                protectedBytes.add(hash);
            }
        }
        eligible.removeAll(protectedBytes);
        final var selected = new HashSet<String>();
        final var blocked = new HashSet<String>();
        for (final var hash : eligible.stream().sorted().toList()) {
            final Set<String> closure;
            try {
                closure = dependentClosure(state.snapshot(), Set.of(hash));
            } catch (final JournalException oversized) {
                if (!oversized.code().equals("capacity-exhausted")) {
                    throw oversized;
                }
                blocked.add(hash);
                continue;
            }
            // No implicit evidence hold for report bytes: owners must not create dependencies
            // from protected content to reports. Independent safety receipts stay independent.
            if (closure.stream().anyMatch(item -> !eligible.contains(item) && !controlledCopies.contains(item))
                    || closure.stream().anyMatch(protectedBytes::contains)) {
                blocked.add(hash);
                continue;
            }
            final var merged = new HashSet<>(selected);
            merged.addAll(closure);
            if (merged.size() > maxBlobs) {
                blocked.add(hash);
            } else {
                selected.addAll(closure);
            }
        }
        if (selected.isEmpty()) {
            return new CleanupResult(state.revision(), Set.of(), blocked, 0);
        }
        long deletedBytes = 0;
        for (final var hash : selected) {
            deletedBytes += requirePrivateFile(directory.resolve("blobs").resolve(hash));
        }
        final var done = purgeSelected(
                channel,
                state.revision(),
                transactionId,
                selected.stream().sorted().toList(),
                "retention",
                requestDigest);
        return new CleanupResult(done.sequence(), selected, blocked, deletedBytes);
    }

    /**
     * Bounded, journal-owned content backup, never a copy of the journal or a rollback authority.
     * At most 20 live backups, 128 source blobs and 8 MiB encoded bytes. Reports and nested backups
     * are excluded in version 1. All sources become dependencies so purge deletes controlled copies.
     * Explicitly clean expired backups with retain() when the bound prevents admission.
     */
    public Entry createBackup(
            final String transactionId,
            final long expectedRevision,
            final String backupId,
            final Set<String> selectedDigests,
            final Instant now,
            final RetentionRules rules,
            final Duration shorterAge) {
        final var selected = Set.copyOf(selectedDigests);
        if (selected.isEmpty() || selected.size() > 128) {
            throw new JournalException("invalid-definition", "Backup requires 1..128 source blobs");
        }
        selected.forEach(BestieJournal::requireDigest);
        final var state = snapshot();
        for (final var entry : state.entries()) {
            if (entry.operation() == Operation.PUT
                    && selected.contains(entry.digests().getFirst())
                    && (entry.kind().equals("report") || entry.kind().equals("storage-backup"))) {
                throw new JournalException("invalid-definition", "Reports and nested backups are excluded");
            }
        }
        final Instant expires;
        try {
            expires = now.plus(rules.effectiveAge(shorterAge));
        } catch (final DateTimeException | ArithmeticException invalidTime) {
            throw new JournalException("invalid-definition", "Backup expiry is outside supported bounds", invalidTime);
        }
        try {
            final var bytes = new ByteArrayOutputStream();
            try (final var output = new DataOutputStream(bytes)) {
                output.writeInt(0x42534231);
                output.writeUTF(now.toString());
                output.writeUTF(expires.toString());
                output.writeInt(selected.size());
                for (final var hash : selected.stream().sorted().toList()) {
                    final var content = readBlob(hash);
                    if (bytes.size() + content.length + 72L > MAX_BLOB) {
                        throw new JournalException("capacity-exhausted", "Controlled backup byte bound exhausted");
                    }
                    output.writeUTF(hash);
                    output.writeInt(content.length);
                    output.write(content);
                }
            }
            return commitContent(
                    transactionId, expectedRevision, "storage-backup", backupId, bytes.toByteArray(), selected, true);
        } catch (final IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Explicit repair of missing committed blobs, including verified manifests with missing parts.
     * Never replaces journal generations, rolls back revisions, rewrites shared parts or imports
     * old receipts. Current exclusions are durably applied BEFORE opening backup content. Requires
     * intact latest journal and backup; lost authority is reconciliation-required, not auto-rollback.
     * A retry repairs the same hashes without replaying any effects or resetting accounting.
     * Observed expiry durably excludes the backup before rejection, so rollback cannot revive it.
     */
    public Snapshot restoreBackup(
            final long expectedRevision, final String backupDigest, final Instant now, final RetentionRules rules) {
        requireDigest(backupDigest);
        return locked(
                channel -> {
                    final var state = recover(channel, false, true, true);
                    requireRevision(state, expectedRevision);
                    if (state.exclusions().contains(backupDigest)) {
                        throw new JournalException("revoked", "Controlled backup was purged");
                    }
                    if (!state.prefix().backupDigests.contains(backupDigest)) {
                        throw new JournalException("invalid-definition", "Backup has no current committed authority");
                    }
                    final var backup = decodeBackup(checkedBlob(backupDigest));
                    if (now.isBefore(backup.createdAt())) {
                        throw new JournalException("reconciliation-required", "Backup clock is earlier than creation");
                    }
                    if (!now.isBefore(backup.expiresAt())
                            || rules.evaluate(
                                            RetentionRules.Category.ROUTINE_HISTORY,
                                            backup.createdAt(),
                                            null,
                                            now,
                                            false,
                                            false)
                                    .eligible()) {
                        final var expired = dependentClosure(state.snapshot(), Set.of(backupDigest));
                        if (expired.size() != 1) {
                            // Old callers might have used a backup as a publication input. Do not turn
                            // routine backup expiry into privacy deletion of their live content.
                            throw new JournalException(
                                    "reconciliation-required", "Expired backup has non-backup dependents");
                        }
                        purgeSelected(
                                channel,
                                state.revision(),
                                digest(("backup-expiry:" + backupDigest).getBytes(UTF_8)),
                                expired.stream().sorted().toList(),
                                "purge",
                                "content");
                        throw new JournalException("revoked", "Controlled backup has expired");
                    }
                    final var known = state.prefix().committedDigests;
                    if (!known.containsAll(backup.contents().keySet())
                            || backup.contents().keySet().stream().anyMatch(state.exclusions()::contains)) {
                        throw new JournalException("revoked", "Backup references missing or excluded authority");
                    }
                    long additional = 0;
                    final var replaceManifests = new HashSet<String>();
                    for (final var item : backup.contents().entrySet()) {
                        final var hash = item.getKey();
                        if (Files.notExists(blobPath(hash), LinkOption.NOFOLLOW_LINKS)) {
                            additional += item.getValue().length;
                        } else {
                            final var storedSize = requirePrivateFile(blobPath(hash));
                            try {
                                if (!MessageDigest.isEqual(item.getValue(), blobStore.read(hash))) {
                                    throw corrupt();
                                }
                            } catch (final NoSuchFileException missingPart) {
                                verifyManifestForRestore(hash, storedSize, item.getValue());
                                replaceManifests.add(hash);
                                // Both files will exist while the replacement is staged.
                                additional += item.getValue().length;
                            } catch (final IOException invalid) {
                                throw corrupt();
                            }
                        }
                    }
                    ensureCapacity(channel, additional);
                    // This non-content marker is only a recovery locator, never rollback authority.
                    // A failed restore must not let an ordinary snapshot acknowledge unsynced repairs.
                    createPrivateFile(directory.resolve("restore.pending"));
                    for (final var item : backup.contents().entrySet()) {
                        if (replaceManifests.contains(item.getKey())) {
                            publishLiteral(item.getKey(), item.getValue());
                        } else {
                            installBlob(item.getKey(), item.getValue());
                        }
                    }
                    return recover(channel, true).snapshot();
                },
                false);
    }

    private void verifyManifestForRestore(final String hash, final long storedSize, final byte[] literal) {
        // The backup already proved the logical digest. Prove the existing, safely owned file
        // really describes those same bytes, rather than overwriting arbitrary corrupt content.
        if (storedSize >= literal.length) {
            throw corrupt();
        }
        try (final var channel = FileChannel.open(blobPath(hash), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            final var stored = ByteBuffer.allocate((int) storedSize);
            if (!readFully(channel, stored) || channel.size() != storedSize) {
                throw corrupt();
            }
            final var references = new HashMap<String, CoordinatorBlobCodec.Reference>();
            for (final var reference : CoordinatorBlobCodec.possibleReferences(hash, stored.array())) {
                references.putIfAbsent(reference.digest(), reference);
            }
            if (references.isEmpty()) {
                throw corrupt();
            }
            final var restored = CoordinatorBlobCodec.decode(stored.array(), (part, length) -> {
                final var reference = references.get(part);
                if (reference == null || reference.length() != length || reference.offset() > literal.length - length) {
                    throw corrupt();
                }
                final var bytes = Arrays.copyOfRange(literal, reference.offset(), reference.offset() + length);
                if (!digest(bytes).equals(part)) {
                    throw corrupt();
                }
                return bytes;
            });
            if (!MessageDigest.isEqual(literal, restored)) {
                throw corrupt();
            }
        } catch (final IOException invalid) {
            throw corrupt();
        }
    }

    private BackupPayload decodeBackup(final byte[] bytes) {
        try (final var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != 0x42534231) {
                throw corrupt();
            }
            final var created = Instant.parse(input.readUTF());
            final var expires = Instant.parse(input.readUTF());
            final var count = input.readInt();
            if (!expires.isAfter(created) || count < 1 || count > 128) {
                throw corrupt();
            }
            final var contents = new HashMap<String, byte[]>();
            for (int i = 0; i < count; i++) {
                final var hash = input.readUTF();
                requireDigest(hash);
                final var length = input.readInt();
                if (length < 0 || length > MAX_BLOB || length > input.available()) {
                    throw corrupt();
                }
                final var content = input.readNBytes(length);
                if (!digest(content).equals(hash) || contents.putIfAbsent(hash, content) != null) {
                    throw corrupt();
                }
            }
            if (input.read() != -1) {
                throw corrupt();
            }
            return new BackupPayload(created, expires, Map.copyOf(contents));
        } catch (final IOException | DateTimeException invalidBackup) {
            throw new JournalException("reconciliation-required", "Controlled backup is corrupt", invalidBackup);
        }
    }

    private record BackupPayload(Instant createdAt, Instant expiresAt, Map<String, byte[]> contents) {}

    /**
     * Times come from the owning committed record, never file mtime or last access. resourceAge is
     * the admitted override, clamped to any subsequently lowered ceiling. admittedExpiresAt is the
     * original expiry where the owning format stores one; an increased ceiling cannot extend it.
     * A null target (omitted from the manifest) conservatively protects every corresponding PUT.
     */
    public record RetentionTarget(
            String transactionId,
            RetentionRules.Category category,
            Instant createdAt,
            Duration resourceAge,
            Instant admittedExpiresAt,
            boolean pinned,
            boolean unresolvedSafety) {}

    /** Same alias/dependency and controlled leaf-copy rules as retain(), without selecting a batch or writing. */
    public RetentionAccounting.Plan planRetention(
            final Inspection inspection,
            final RetentionRules rules,
            final Instant now,
            final List<RetentionAccounting.Claim> claims) {
        final var state = inspection.snapshot();
        if (claims.size() > 10000) {
            throw new JournalException("capacity-exhausted", "Observation claim ceiling reached");
        }
        final var manifest = new HashMap<String, RetentionAccounting.Claim>();
        for (final var claim : claims) {
            if (manifest.putIfAbsent(claim.transactionId(), claim) != null) {
                throw new JournalException("invalid-definition", "Duplicate observation claim");
            }
        }
        final var decisions = new HashMap<String, RetentionAccounting.Claim>();
        final var copies = new HashSet<String>();
        final var protectedAliases = new HashSet<String>();
        final var debt = new HashSet<String>();
        for (final var entry : state.entries()) {
            if (entry.operation() != Operation.PUT
                    || state.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
            final var hash = entry.digests().getFirst();
            var claim = manifest.getOrDefault(
                    entry.transactionId(),
                    new RetentionAccounting.Claim(
                            entry.transactionId(),
                            RetentionAccounting.Disposition.UNKNOWN,
                            false,
                            null,
                            "opaque-owner"));
            if (entry.kind().equals("storage-backup")) {
                try {
                    final var backup = decodeBackup(inspection.readBlob(hash));
                    final var expiry =
                            backup.createdAt().plus(rules.effectiveAge(null)).isBefore(backup.expiresAt())
                                    ? backup.createdAt().plus(rules.effectiveAge(null))
                                    : backup.expiresAt();
                    final var expired = !now.isBefore(expiry);
                    copies.add(hash);
                    claim = new RetentionAccounting.Claim(
                            entry.transactionId(),
                            expired
                                    ? RetentionAccounting.Disposition.RECLAIMABLE
                                    : RetentionAccounting.Disposition.PROTECTED,
                            expired,
                            expiry.toString(),
                            expired ? "backup-expired" : "backup-retained");
                } catch (final RuntimeException held) {
                    claim = new RetentionAccounting.Claim(
                            entry.transactionId(),
                            RetentionAccounting.Disposition.UNKNOWN,
                            false,
                            null,
                            "backup-reconciliation-held");
                }
            }
            if (claim.expired()) {
                debt.add(hash);
            }
            if (!entry.kind().equals("storage-backup")
                    && claim.disposition() != RetentionAccounting.Disposition.RECLAIMABLE) {
                protectedAliases.add(hash);
            }
            final var previous = decisions.get(hash);
            // Any protected/opaque alias overrides a disposable receipt for the same physical blob.
            if (previous == null) {
                decisions.put(hash, claim);
            } else if (previous.disposition() != claim.disposition()) {
                final var disposition = previous.disposition() == RetentionAccounting.Disposition.UNKNOWN
                                || claim.disposition() == RetentionAccounting.Disposition.UNKNOWN
                        ? RetentionAccounting.Disposition.UNKNOWN
                        : RetentionAccounting.Disposition.PROTECTED;
                decisions.put(
                        hash,
                        new RetentionAccounting.Claim(
                                entry.transactionId(),
                                disposition,
                                previous.expired() || claim.expired(),
                                null,
                                "alias-held"));
            }
        }
        final var eligible = decisions.entrySet().stream()
                .filter(e -> e.getValue().disposition() == RetentionAccounting.Disposition.RECLAIMABLE)
                .map(Map.Entry::getKey)
                .collect(toSet());
        final var reclaimable = new HashSet<String>();
        final var blocked = new HashSet<String>();
        for (final var hash : eligible) {
            try {
                final var closure = dependentClosure(state, Set.of(hash));
                if (closure.stream().anyMatch(d -> !eligible.contains(d) && !copies.contains(d))
                        || closure.stream().anyMatch(protectedAliases::contains)) {
                    blocked.add(hash);
                } else {
                    reclaimable.addAll(closure);
                }
            } catch (final JournalException held) {
                blocked.add(hash);
            }
        }
        reclaimable.removeAll(blocked);
        long free = 0;
        long protectedSize = 0;
        long unknown = 0;
        long pending = 0;
        final var reasons = new HashMap<String, Long>();
        for (final var item : decisions.entrySet()) {
            final var size = inspection.physicalBlobSize(item.getKey());
            final var decision = item.getValue();
            final var reason = blocked.contains(item.getKey()) ? "dependency-held" : decision.reason();
            reasons.merge(reason, size, Math::addExact);
            if (reclaimable.contains(item.getKey())) {
                free = Math.addExact(free, size);
            } else if (decision.disposition() == RetentionAccounting.Disposition.UNKNOWN) {
                unknown = Math.addExact(unknown, size);
            } else {
                protectedSize = Math.addExact(protectedSize, size);
            }
            if (debt.contains(item.getKey()) || reclaimable.contains(item.getKey())) {
                pending = Math.addExact(pending, size);
            }
        }
        final var complete = state.entries().stream()
                .filter(e -> e.operation() == Operation.PURGE_COMPLETE)
                .map(Entry::transactionId)
                .collect(toSet());
        final var pendingIntents = state.entries().stream()
                .filter(e -> e.operation() == Operation.PURGE_INTENT && !complete.contains(e.transactionId()))
                .count();
        final var pendingBlobs = new HashSet<>(debt);
        pendingBlobs.addAll(reclaimable);
        return new RetentionAccounting.Plan(
                state.revision(), free, protectedSize, unknown, pending, pendingBlobs.size(), pendingIntents, reasons);
    }

    private boolean runContentTarget(final Entry entry, final RetentionTarget target) {
        return target.category() == RetentionRules.Category.ROUTINE_HISTORY
                && ("run-content".equals(entry.kind()) || "coordinator-retention-content".equals(entry.kind()));
    }

    private boolean retentionEligible(final RetentionRules rules, final Instant now, final RetentionTarget target) {
        final var ceiling = rules.effectiveAge(null);
        final var age = target.resourceAge() != null && target.resourceAge().compareTo(ceiling) < 0
                ? target.resourceAge()
                : ceiling;
        final var decision = rules.evaluate(
                target.category(), target.createdAt(), age, now, target.pinned(), target.unresolvedSafety());
        return decision.eligible()
                || (target.admittedExpiresAt() != null
                        && !now.isBefore(target.admittedExpiresAt())
                        && decision.reason().equals("retained"));
    }

    public record CleanupResult(long revision, Set<String> deleted, Set<String> blocked, long deletedBytes) {
        public CleanupResult {
            deleted = Set.copyOf(deleted);
            blocked = Set.copyOf(blocked);
        }
    }

    private Entry purgeSelected(
            final FileChannel channel,
            final long revision,
            final String transactionId,
            final List<String> selected,
            final String kind,
            final String entityId)
            throws IOException {
        ensureCapacity(channel, 2L * MAX_FRAME);
        final var literal = literalBlobs(selected, false);
        final var cleanup = literal ? null : blobStore.preparePurge(Set.copyOf(selected));
        final var intent = new Entry(
                revision + 1,
                transactionId,
                Operation.PURGE_INTENT,
                literal ? kind + Entry.LITERAL_PURGE_SUFFIX : kind,
                entityId,
                selected);
        append(channel, intent);
        deleteBlobs(selected);
        if (cleanup != null) {
            blobStore.finishPurge(cleanup);
        }
        final var done = purgeCompletion(intent.sequence() + 1, transactionId);
        append(channel, done);
        return done;
    }

    private boolean literalBlobs(final List<String> selected, final boolean allowMissing) {
        for (final var hash : selected) {
            try {
                if (!blobStore.literal(hash)) {
                    return false;
                }
            } catch (final NoSuchFileException absent) {
                if (!allowMissing) {
                    return false;
                }
            } catch (final IOException unknown) {
                return false;
            }
        }
        return true;
    }

    private static Entry purgeCompletion(final long sequence, final String transactionId) {
        return new Entry(sequence, transactionId, Operation.PURGE_COMPLETE, "purge", "content", List.of());
    }

    private Entry requirePurgeComplete(final Recovered state, final Entry intent) {
        final var done = state.prefix().completedPurges.get(intent.transactionId());
        if (done == null
                || intent.digests().stream()
                        .anyMatch(hash -> !Files.notExists(blobPath(hash), LinkOption.NOFOLLOW_LINKS))) {
            throw new JournalException("not-ready", "Physical purge is held; retry after reconciliation");
        }
        return done;
    }

    // A legacy or packed intent must still prove part liveness, even if its names are gone.
    // If that proof is held, preserve the exclusion without acknowledging physical completion.
    private boolean replayPurge(final List<String> selected, final boolean literal) throws IOException {
        final CoordinatorBlobStore.PurgeCleanup cleanup;
        try {
            cleanup = literal ? null : blobStore.preparePurge(Set.copyOf(selected));
        } catch (final IOException held) {
            return false;
        }
        deleteBlobs(selected);
        if (cleanup != null) {
            blobStore.finishPurge(cleanup);
        }
        return true;
    }

    private boolean reapplyCompletedExclusions(final FileChannel channel, final PrefixValidation prefix)
            throws IOException {
        if (prefix.exclusions.isEmpty()) {
            return true;
        }
        final var journal = journalStamp(channel);
        final var blobs = fileStamp(directory.resolve("blobs"));
        final var stamp = journal == null || blobs == null ? null : new ExclusionStamp(journal, blobs);
        if (stamp != null && stamp.equals(appliedExclusions)) {
            return true;
        }
        appliedExclusions = null;
        final var pending = prefix.pendingPurges.stream()
                .flatMap(tx -> prefix.firstTransactions.get(tx).digests().stream())
                .collect(toSet());
        final var restored = prefix.exclusions.stream()
                .filter(hash -> !pending.contains(hash) && !Files.notExists(blobPath(hash), LinkOption.NOFOLLOW_LINKS))
                .toList();
        // Retry a failed blob namespace sync even if the previous replay unlinked the last name.
        final var applied = replayPurge(restored, literalBlobs(restored, false));
        if (applied && restored.isEmpty()) {
            appliedExclusions = stamp;
        }
        return applied;
    }

    private Set<String> dependentClosure(final Snapshot state, final Set<String> roots) {
        final var closure = new HashSet<>(roots);
        boolean changed;
        do {
            changed = false;
            for (final var entry : state.entries()) {
                if (entry.operation() == Operation.DEPENDENCIES
                        && !state.exclusions().contains(entry.entityId())
                        && entry.digests().stream().anyMatch(closure::contains)) {
                    changed |= closure.add(entry.entityId());
                }
            }
            if (closure.size() > 256) {
                throw new JournalException("capacity-exhausted", "Dependent purge exceeds its atomic batch bound");
            }
        } while (changed);
        return Set.copyOf(closure);
    }

    private Recovered recover(final FileChannel channel) throws IOException {
        return recover(channel, false);
    }

    private Recovered recover(final FileChannel channel, final boolean validateBlobs) throws IOException {
        return recover(channel, validateBlobs, true);
    }

    private Recovered recover(final FileChannel channel, final boolean validateBlobs, final boolean repair)
            throws IOException {
        return recover(channel, validateBlobs, repair, false);
    }

    private Recovered recover(
            final FileChannel channel,
            final boolean validateBlobs,
            final boolean repair,
            final boolean restoringExplicitly)
            throws IOException {
        return recover(
                channel,
                validateBlobs,
                repair,
                restoringExplicitly,
                repair ? Integer.MAX_VALUE : MAX_INSPECTION_ENTRIES);
    }

    private Recovered recover(
            final FileChannel channel,
            final boolean validateBlobs,
            final boolean repair,
            final boolean restoringExplicitly,
            final int maximumEntries)
            throws IOException {
        if (channel.size() > MAX_JOURNAL) {
            throw new JournalException("reconciliation-required", "Journal exceeds its bounded recovery envelope");
        }
        final var restoring = directory.resolve("restore.pending");
        final boolean finishRestore =
                repair && !restoringExplicitly && Files.exists(restoring, LinkOption.NOFOLLOW_LINKS);
        final var before = journalStamp(channel);
        if (!validateBlobs
                && !finishRestore
                && before != null
                && validatedPrefix != null
                && before.equals(validatedPrefix.stamp())
                && (!repair || validatedPrefix.state().prefix().pendingPurges.isEmpty())) {
            final var state = validatedPrefix.state();
            if (state.revision() > maximumEntries) {
                throw inspectionEntryCeiling();
            }
            if (repair) {
                reapplyCompletedExclusions(channel, state.prefix());
            }
            return state;
        }
        validatedPrefix = null;
        channel.position(0);
        final var entries = new ArrayList<Entry>();
        final var prefix = new PrefixValidation();
        readCheckpoint(channel, entries, prefix, maximumEntries);
        long validEnd = channel.position();
        while (channel.position() < channel.size()) {
            if (entries.size() >= maximumEntries) {
                throw inspectionEntryCeiling();
            }
            final var header = ByteBuffer.allocate(8);
            if (!readFully(channel, header)) {
                if (!repair) {
                    throw new JournalException("not-ready", "Interrupted append requires writer recovery");
                }
                channel.truncate(validEnd);
                channel.force(true);
                break;
            }
            header.flip();
            if (header.getInt() != MAGIC) {
                throw corrupt();
            }
            final var length = header.getInt();
            if (length < 1 || length > MAX_FRAME) {
                throw corrupt();
            }
            final var body = ByteBuffer.allocate(length + Integer.BYTES);
            if (!readFully(channel, body)) {
                if (!repair) {
                    throw new JournalException("not-ready", "Interrupted append requires writer recovery");
                }
                channel.truncate(validEnd);
                channel.force(true);
                break;
            }
            body.flip();
            final var bytes = new byte[length];
            body.get(bytes);
            final var crc = new CRC32C();
            crc.update(bytes);
            if ((int) crc.getValue() != body.getInt()) {
                throw corrupt();
            }
            final var entry = decode(bytes);
            if (entry.sequence() != entries.size() + 1L) {
                throw corrupt();
            }
            prefix.validateAndAdd(entry);
            entries.add(entry);
            validEnd = channel.position();
        }
        final var exclusions = prefix.exclusions;
        // Apply exclusions BEFORE validating references: deliberately deleted bytes are not corruption.
        // Reapply completed exclusions too: restoring a blob from an older controlled backup must
        // not leave purged bytes on disk merely because its completion receipt already exists.
        if (repair) {
            var held = false;
            for (final var transactionId : List.copyOf(prefix.pendingPurges)) {
                final var intent = prefix.firstTransactions.get(transactionId);
                final var selected = intent.digests();
                // Do not unlink a replacement of a different representation under a literal
                // intent: after an interrupted unlink, replay could mistake its debt for raw-only.
                if ((intent.literalPurge() && !literalBlobs(selected, true))
                        || !replayPurge(selected, intent.literalPurge())) {
                    held = true;
                    continue;
                }
                final var done = purgeCompletion(entries.size() + 1L, transactionId);
                prefix.validateAndAdd(done);
                append(channel, done);
                entries.add(done);
            }
            if ((!reapplyCompletedExclusions(channel, prefix) || held) && (validateBlobs || finishRestore)) {
                throw new JournalException("not-ready", "Physical purge is held; retry after reconciliation");
            }
        }
        if (validateBlobs || finishRestore) {
            validateContent(entries, exclusions);
        }
        if (finishRestore) {
            requirePrivateFile(restoring);
            directorySync.sync(directory.resolve("blobs"));
            Files.delete(restoring);
            directorySync.sync(directory);
        }
        final var state = new Recovered(EntryHistory.from(entries), exclusions, prefix);
        // Cache only an unmodified file. Repairs are rare and the next open will revalidate.
        if (before != null && before.equals(journalStamp(channel))) {
            validatedPrefix = new ValidatedPrefix(before, state);
        }
        return state;
    }

    private static JournalException inspectionEntryCeiling() {
        return new JournalException("capacity-exhausted", "Observation entry ceiling reached");
    }

    private void validateContent(final List<Entry> entries, final Set<String> exclusions) throws IOException {
        // Aliased PUT receipts share one immutable blob. Only hash it once per operation.
        final var validatedBlobs = new HashSet<String>();
        for (final var entry : entries) {
            if (entry.operation() == Operation.PUT
                    && !exclusions.contains(entry.digests().getFirst())
                    && validatedBlobs.add(entry.digests().getFirst())) {
                checkedBlob(entry.digests().getFirst());
            }
        }
    }

    private JournalStamp journalStamp(final FileChannel channel) throws IOException {
        final var stamp = fileStamp(directory.resolve("journal.bin"));
        return stamp != null && stamp.size() == channel.size() ? stamp : null;
    }

    private static JournalStamp fileStamp(final Path path) throws IOException {
        if (path == null || !path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            return null;
        }
        final Map<String, Object> attributes;
        try {
            attributes =
                    Files.readAttributes(path, "unix:dev,ino,ctime,lastModifiedTime,size", LinkOption.NOFOLLOW_LINKS);
        } catch (final UnsupportedOperationException | IllegalArgumentException unsupportedStamp) {
            // These attributes are an optimization, not a requirement for using a POSIX store.
            return null;
        }
        final var device = attributes.get("dev");
        final var inode = attributes.get("ino");
        final var changed = attributes.get("ctime");
        final var modified = attributes.get("lastModifiedTime");
        return device != null
                        && inode != null
                        && changed != null
                        && modified != null
                        && attributes.get("size") instanceof Long size
                ? new JournalStamp(device, inode, changed, modified, size)
                : null;
    }

    private record JournalStamp(Object device, Object inode, Object changed, Object modified, long size) {}

    private record ExclusionStamp(JournalStamp journal, JournalStamp blobs) {}

    private record ReadStamp(JournalStamp parent, JournalStamp directory, JournalStamp lock, JournalStamp journal) {}

    private record ValidatedPrefix(JournalStamp stamp, Recovered state) {}

    // The indexes are writer-fenced and advance in place. Only the immutable snapshot escapes the
    // fence.
    private record Recovered(EntryHistory history, Snapshot snapshot, PrefixValidation prefix) {
        private Recovered(final EntryHistory history, final Set<String> exclusions, final PrefixValidation prefix) {
            this(history, new Snapshot(history.size(), history, exclusions), prefix);
        }

        private long revision() {
            return snapshot.revision();
        }

        private List<Entry> entries() {
            return snapshot.entries();
        }

        private Set<String> exclusions() {
            return snapshot.exclusions();
        }

        private Entry firstTransaction(final String id) {
            final var entry = prefix.firstTransactions.get(id);
            return entry != null && entry.sequence() <= revision() ? entry : null;
        }
    }

    /** Append-only vector: a warm append replaces only the rightmost path, preserving older lists. */
    private static final class EntryHistory extends AbstractList<Entry> implements RandomAccess {
        private static final int BITS = 5;
        private static final int WIDTH = 1 << BITS;
        private static final int MASK = WIDTH - 1;

        private final Object[] root;
        private final int shift;
        private final int size;

        private EntryHistory(final Object[] root, final int shift, final int size) {
            this.root = root;
            this.shift = shift;
            this.size = size;
        }

        private static EntryHistory from(final List<Entry> entries) {
            final int size = entries.size();
            int shift = 0;
            while (((long) size) > (1L << (shift + BITS))) {
                shift += BITS;
            }
            return new EntryHistory(build(entries, 0, size, shift), shift, size);
        }

        private static Object[] build(final List<Entry> entries, final int start, final int end, final int shift) {
            if (shift == 0) {
                return entries.subList(start, end).toArray();
            }
            final int step = 1 << shift;
            final var node = new Object[((end - start - 1) >>> shift) + 1];
            for (int i = 0; i < node.length; i++) {
                final int offset = start + i * step;
                node[i] = build(entries, offset, offset + Math.min(step, end - offset), shift - BITS);
            }
            return node;
        }

        private EntryHistory append(final Entry entry) {
            if (size == (1L << (shift + BITS))) {
                return new EntryHistory(new Object[] {root, insert(null, shift, size, entry)}, shift + BITS, size + 1);
            }
            return new EntryHistory(insert(root, shift, size, entry), shift, size + 1);
        }

        private static Object[] insert(final Object[] node, final int shift, final int index, final Entry entry) {
            final int slot = (index >>> shift) & MASK;
            final var copy = node == null ? new Object[slot + 1] : Arrays.copyOf(node, Math.max(node.length, slot + 1));
            copy[slot] = shift == 0 ? entry : insert((Object[]) copy[slot], shift - BITS, index, entry);
            return copy;
        }

        @Override
        public Entry get(final int index) {
            Objects.checkIndex(index, size);
            var node = root;
            for (int level = shift; level > 0; level -= BITS) {
                node = (Object[]) node[(index >>> level) & MASK];
            }
            return (Entry) node[index & MASK];
        }

        @Override
        public int size() {
            return size;
        }
    }

    private void readCheckpoint(
            final FileChannel channel, final List<Entry> entries, final PrefixValidation prefix, final int maxEntries)
            throws IOException {
        final var marker = ByteBuffer.allocate(Integer.BYTES);
        if (!readFully(channel, marker)) {
            if (channel.size() != 0) {
                throw corrupt();
            }
            channel.position(0);
            return;
        }
        marker.flip();
        if (marker.getInt() != CHECKPOINT_MAGIC) {
            channel.position(0);
            return;
        }
        // Unlike an incomplete append, a published checkpoint must be complete. Never truncate it
        // or select an older generation: doing so could resurrect a revoked identity or effect.
        final var lengthBuffer = ByteBuffer.allocate(Integer.BYTES);
        if (!readFully(channel, lengthBuffer)) {
            throw corrupt();
        }
        lengthBuffer.flip();
        final var length = lengthBuffer.getInt();
        if (length < 16 || length > MAX_JOURNAL - 12) {
            throw corrupt();
        }
        final var body = ByteBuffer.allocate(length + Integer.BYTES);
        if (!readFully(channel, body)) {
            throw corrupt();
        }
        body.flip();
        final var bytes = new byte[length];
        body.get(bytes);
        final var crc = new CRC32C();
        crc.update(bytes);
        if ((int) crc.getValue() != body.getInt()) {
            throw corrupt();
        }
        try (final var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final var generation = input.readLong();
            final var revision = input.readLong();
            if (generation < 1 || revision < 0 || revision > MAX_JOURNAL / 16) {
                throw corrupt();
            }
            if (revision > maxEntries) {
                throw new JournalException("capacity-exhausted", "Observation checkpoint entry ceiling reached");
            }
            try (final var inflated = new DataInputStream(new GZIPInputStream(input))) {
                long total = 0;
                for (long i = 0; i < revision; i++) {
                    final var size = inflated.readInt();
                    total += Integer.BYTES + (long) size;
                    if (size < 1 || size > MAX_FRAME || total > MAX_JOURNAL) {
                        throw corrupt();
                    }
                    final var encoded = inflated.readNBytes(size);
                    if (encoded.length != size) {
                        throw corrupt();
                    }
                    final var entry = decode(encoded);
                    if (entry.sequence() != i + 1) {
                        throw corrupt();
                    }
                    prefix.validateAndAdd(entry);
                    entries.add(entry);
                }
                if (inflated.read() != -1) {
                    throw corrupt();
                }
            }
        } catch (final IOException invalidCheckpoint) {
            throw new JournalException("reconciliation-required", "Committed checkpoint is corrupt", invalidCheckpoint);
        }
    }

    private void rollover(final FileChannel channel, final Snapshot snapshot) throws IOException {
        final var marker = ByteBuffer.allocate(16);
        channel.position(0);
        readFully(channel, marker);
        marker.flip();
        final long generation;
        if (marker.remaining() >= 16 && marker.getInt() == CHECKPOINT_MAGIC) {
            marker.getInt();
            generation = marker.getLong();
        } else {
            generation = 0;
        }
        if (generation == Long.MAX_VALUE) {
            throw new JournalException("capacity-exhausted", "Journal generation space exhausted");
        }
        final var bytes = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(bytes)) {
            output.writeLong(generation + 1);
            output.writeLong(snapshot.revision());
            try (final var compressed = new DataOutputStream(new GZIPOutputStream(output))) {
                long total = 0;
                for (final var entry : snapshot.entries()) {
                    final var encoded = encode(entry);
                    total += Integer.BYTES + (long) encoded.length;
                    if (total > MAX_JOURNAL) {
                        throw new JournalException(
                                "capacity-exhausted", "Safety receipt checkpoint envelope exhausted");
                    }
                    compressed.writeInt(encoded.length);
                    compressed.write(encoded);
                }
            }
        }
        if (bytes.size() + 12L > MAX_JOURNAL - MAX_BLOB - 2L * MAX_FRAME) {
            throw new JournalException("capacity-exhausted", "Checkpoint leaves no bounded admission reserve");
        }
        ensureStorageCapacity(channel, bytes.size() + 12L);
        final var crc = new CRC32C();
        final var payload = bytes.toByteArray();
        crc.update(payload);
        final var frame = ByteBuffer.allocate(payload.length + 12);
        frame.putInt(CHECKPOINT_MAGIC)
                .putInt(payload.length)
                .put(payload)
                .putInt((int) crc.getValue())
                .flip();
        final var pending = directory.resolve("checkpoint.pending");
        createPrivateFile(pending);
        try (final var output = FileChannel.open(
                pending, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            writeFully(output, frame);
            output.force(true);
        }
        Files.move(
                pending,
                directory.resolve("journal.bin"),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        directorySync.sync(directory);
    }

    /** Built from validated receipts only, never from future receipts or blob contents. */
    private static final class PrefixValidation {
        private final Map<String, Entry> firstTransactions = new HashMap<>();
        private final Map<String, Entry> completedPurges = new HashMap<>();
        private final Set<String> pendingPurges = new LinkedHashSet<>();
        private final Set<String> committedDigests = new HashSet<>();
        private final Set<String> backupDigests = new HashSet<>();
        private final Map<String, List<Entry>> putsByKind = new HashMap<>();
        private final Set<String> exclusions = new LinkedHashSet<>();

        private List<Entry> puts(final String kind) {
            return putsByKind.getOrDefault(kind, List.of());
        }

        private void validateAndAdd(final Entry entry) {
            final var previous = firstTransactions.get(entry.transactionId());
            switch (entry.operation()) {
                case PUT -> {
                    if (previous != null || entry.digests().size() != 1) {
                        throw corrupt();
                    }
                }
                case PURGE_INTENT -> {
                    if (previous != null || entry.digests().isEmpty()) {
                        throw corrupt();
                    }
                }
                case DEPENDENCIES -> {
                    requireDigest(entry.entityId());
                    if (previous != null
                            || entry.digests().isEmpty()
                            || entry.digests().size() > 255
                            || !committedDigests.containsAll(entry.digests())
                            || exclusions.contains(entry.entityId())
                            || entry.digests().stream().anyMatch(exclusions::contains)) {
                        throw corrupt();
                    }
                }
                case PURGE_COMPLETE -> {
                    if (!pendingPurges.contains(entry.transactionId())
                            || !entry.digests().isEmpty()) {
                        throw corrupt();
                    }
                }
            }
            // Do not let an entry authorize itself or change the first use of a transaction ID.
            firstTransactions.putIfAbsent(entry.transactionId(), entry);
            switch (entry.operation()) {
                case PUT -> {
                    final var hash = entry.digests().getFirst();
                    committedDigests.add(hash);
                    if (entry.kind().equals("storage-backup")) {
                        backupDigests.add(hash);
                    }
                    putsByKind
                            .computeIfAbsent(entry.kind(), ignored -> new ArrayList<>())
                            .add(entry);
                }
                case PURGE_INTENT -> {
                    exclusions.addAll(entry.digests());
                    pendingPurges.add(entry.transactionId());
                }
                case PURGE_COMPLETE -> {
                    pendingPurges.remove(entry.transactionId());
                    completedPurges.put(entry.transactionId(), entry);
                }
                case DEPENDENCIES -> {}
            }
        }
    }

    private void requireRevision(final Recovered snapshot, final long expected) {
        if (snapshot.revision() != expected) {
            throw new JournalException("stale-revision", "State changed; reload before writing");
        }
    }

    private void ensureCapacity(final FileChannel channel, final long additional) throws IOException {
        ensureJournalCapacity(channel, additional);
        ensureStorageCapacity(channel, additional);
    }

    private void ensureJournalCapacity(final FileChannel channel, final long additional) throws IOException {
        if (channel.size() + additional > MAX_JOURNAL) {
            throw new JournalException(
                    "capacity-exhausted", "Journal requires a qualified checkpoint before more admissions");
        }
    }

    private void ensureStorageCapacity(final FileChannel channel, final long additional) throws IOException {
        requireStorageSpace(storageBytes(channel), additional, 0);
    }

    private void ensureWriteStorageCapacity(
            final FileChannel channel, final Recovered state, final long additional, final long reserve)
            throws IOException {
        var used = storageBytes(channel);
        if (used >= COMPACTION_THRESHOLD - additional) {
            packCoordinatorBatch(state, PROACTIVE_COMPACTION_BATCH);
            used = storageBytes(channel);
        }
        requireStorageSpace(used, additional, reserve);
    }

    private void requireStorageSpace(final long used, final long additional, final long reserve) {
        if (used > MAX_STORAGE - reserve - additional) {
            throw new JournalException("capacity-exhausted", "State storage capacity exhausted; run safe cleanup");
        }
    }

    private long storageBytes(final FileChannel channel) throws IOException {
        return storageBytes(channel.size());
    }

    private long storageBytes(final long journalBytes) throws IOException {
        long size = journalBytes;
        for (final var name : List.of(
                "writer.lock", "restore.pending", "checkpoint.pending", COMPACTION_CURSOR, COMPACTION_PENDING)) {
            final var path = directory.resolve(name);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                size = Math.addExact(size, requirePrivateFile(path));
            }
        }
        final var blobs = directory.resolve("blobs");
        if (!Files.notExists(blobs, LinkOption.NOFOLLOW_LINKS)) {
            requirePrivateDirectory(blobs);
            try (final var files = Files.list(blobs)) {
                final var paths = files.iterator();
                while (paths.hasNext()) {
                    size = Math.addExact(size, requirePrivateFile(paths.next()));
                }
            }
        }
        return Math.addExact(size, blobStore.extraBytes());
    }

    private Path blobPath(final String digest) {
        return directory.resolve("blobs").resolve(digest);
    }

    private void installBlob(final String digest, final byte[] content) throws IOException {
        final var blobs = directory.resolve("blobs");
        final var target = blobs.resolve(digest);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!MessageDigest.isEqual(content, checkedBlob(digest))) {
                throw corrupt();
            }
            // An earlier installation might have failed while synchronizing the final name.
            directorySync.sync(blobs);
            return;
        }
        publishLiteral(digest, content);
    }

    private void publishLiteral(final String digest, final byte[] content) throws IOException {
        final var blobs = directory.resolve("blobs");
        final var target = blobs.resolve(digest);
        final var temporary = Files.createTempFile(
                blobs,
                "pending-",
                ".blob",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (final var output = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                writeFully(output, ByteBuffer.wrap(content));
                output.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            directorySync.sync(blobs);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private byte[] checkedBlob(final String digest) throws IOException {
        // Preserve the distinction between an unavailable/unsafe name and invalid blob bytes.
        requirePrivateFile(blobPath(digest));
        final byte[] content;
        try {
            content = blobStore.read(digest);
        } catch (final IOException failure) {
            throw corrupt();
        }
        if (content.length > MAX_BLOB) {
            throw corrupt();
        }
        return content;
    }

    private void deleteBlobs(final List<String> digests) throws IOException {
        for (final var digest : digests) {
            final var path = blobPath(digest);
            try {
                requirePrivateFile(path);
                Files.delete(path);
            } catch (final NoSuchFileException absent) {
                // A missing name is safe; an inaccessible or unsafe name is not.
            }
        }
        directorySync.sync(directory.resolve("blobs"));
    }

    private void append(final FileChannel channel, final Entry entry) throws IOException {
        final var bytes = encode(entry);
        final var crc = new CRC32C();
        crc.update(bytes);
        final var frame = ByteBuffer.allocate(12 + bytes.length);
        frame.putInt(MAGIC)
                .putInt(bytes.length)
                .put(bytes)
                .putInt((int) crc.getValue())
                .flip();
        final var cached = validatedPrefix;
        validatedPrefix = null; // No usable marker after a failed append or force.
        final var before = cached == null ? null : journalStamp(channel);
        final boolean extend = cached != null
                && cached.stamp().equals(before)
                && entry.sequence() == cached.state().revision() + 1;
        if (extend) {
            cached.state().prefix().validateAndAdd(entry);
        }
        channel.position(channel.size());
        writeFully(channel, frame);
        channel.force(true);
        if (extend && entry.operation() != Operation.PURGE_INTENT) {
            final var after = journalStamp(channel);
            if (after != null
                    && before.device().equals(after.device())
                    && before.inode().equals(after.inode())
                    && after.size() == before.size() + frame.capacity()) {
                final var state = cached.state();
                validatedPrefix = new ValidatedPrefix(
                        after, new Recovered(state.history().append(entry), state.exclusions(), state.prefix()));
            }
        }
    }

    private byte[] encode(final Entry entry) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(bytes)) {
            output.writeLong(entry.sequence());
            output.writeLong(entry.sequence() - 1);
            output.writeUTF(entry.transactionId());
            output.writeUTF(entry.operation().name());
            output.writeUTF(entry.kind); // Includes the physical purge mode, when present.
            output.writeUTF(entry.entityId());
            output.writeInt(entry.digests().size());
            for (final var digest : entry.digests()) {
                output.writeUTF(digest);
            }
        }
        if (bytes.size() > MAX_FRAME) {
            throw new JournalException("capacity-exhausted", "Journal frame exceeds its bound");
        }
        return bytes.toByteArray();
    }

    private Entry decode(final byte[] bytes) throws IOException {
        try (final var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final var sequence = input.readLong();
            if (input.readLong() != sequence - 1) {
                throw corrupt();
            }
            final var tx = input.readUTF();
            final var operation = Operation.valueOf(input.readUTF());
            final var kind = input.readUTF();
            final var entity = input.readUTF();
            requireId(tx);
            requireId(kind);
            requireId(entity);
            final var count = input.readInt();
            if (count < 0 || count > 256) {
                throw corrupt();
            }
            final var digests = new ArrayList<String>();
            for (int i = 0; i < count; i++) {
                final var digest = input.readUTF();
                requireDigest(digest);
                digests.add(digest);
            }
            if (input.read() != -1) {
                throw corrupt();
            }
            return new Entry(sequence, tx, operation, kind, entity, digests);
        } catch (final IllegalArgumentException exception) {
            throw corrupt();
        }
    }

    private <T> T locked(final Work<T> work) {
        return locked(work, true);
    }

    private <T> T locked(final Work<T> work, final boolean allowRollover) {
        return locked(work, allowRollover, false);
    }

    private <T> T readLocked(final Work<T> work) {
        return locked(work, false, true);
    }

    private <T> T locked(final Work<T> work, final boolean allowRollover, final boolean reading) {
        return locked(work, allowRollover, reading, newLockBudget());
    }

    private <T> T locked(
            final Work<T> work, final boolean allowRollover, final boolean reading, final StorageLocks budget) {
        final var local = localState.writer;
        final var locks = acquireLocal(local, budget);
        try {
            final var blobs = directory.resolve("blobs");
            if (reading && Files.exists(blobs, LinkOption.NOFOLLOW_LINKS)) {
                requirePrivateDirectory(directory);
                requirePrivateDirectory(blobs);
            } else {
                createPrivateDirectory(directory);
                createPrivateDirectory(blobs);
            }
            final var lockPath = directory.resolve("writer.lock");
            if (reading && Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
                requirePrivateFile(lockPath);
            } else {
                createPrivateFile(lockPath);
            }
            try (final var lockChannel =
                            FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    final var _ = acquireWriterLock(locks, lockChannel, false)) {
                final var journal = directory.resolve("journal.bin");
                if (reading && Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) {
                    requirePrivateFile(journal);
                } else {
                    createPrivateFile(journal);
                }
                // The lock inode never rotates. Resolve/reopen the journal only while holding it,
                // so neither this process nor another writer can append to an obsolete generation.
                final var pending = directory.resolve("checkpoint.pending");
                if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) {
                    durableRead = null;
                    requirePrivateFile(pending);
                    Files.delete(pending);
                    directorySync.sync(directory);
                }
                boolean rolled = false;
                while (true) {
                    try (final var channel = FileChannel.open(
                            journal, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        if (reading) {
                            establishReadDurability(lockPath, lockChannel, channel);
                        }
                        if (allowRollover && !rolled && channel.size() > MAX_JOURNAL - MAX_BLOB - 2L * MAX_FRAME) {
                            rollover(channel, recover(channel).snapshot());
                            rolled = true;
                            continue;
                        }
                        return work.run(channel);
                    }
                }
            }
        } catch (final AtomicMoveNotSupportedException | UnsupportedOperationException exception) {
            throw new JournalException("unsupported-capability", "Durable private state is unsupported", exception);
        } catch (final IOException | UncheckedIOException exception) {
            throw new JournalException(
                    "not-ready", "Durable state operation failed; recovery is required before retry", exception);
        } finally {
            local.unlock();
            locks.released("journal");
        }
    }

    private StorageLocks acquireLocal(final ReentrantLock local) {
        return acquireLocal(local, newLockBudget());
    }

    private StorageLocks acquireLocal(final ReentrantLock local, final StorageLocks locks) {
        try {
            locks.acquire(local);
            return locks;
        } catch (final FileLockInterruptionException interrupted) {
            throw new WriterLockException(LockReason.INTERRUPTED);
        }
    }

    private FileLock acquireWriterLock(final StorageLocks locks, final FileChannel channel, final boolean shared) {
        try {
            return locks.acquire(channel, shared);
        } catch (final FileLockInterruptionException | ClosedByInterruptException failure) {
            throw new WriterLockException(LockReason.INTERRUPTED);
        } catch (final ClosedChannelException failure) {
            throw new WriterLockException(LockReason.CHANNEL_CLOSED);
        } catch (final OverlappingFileLockException failure) {
            throw new WriterLockException(LockReason.JVM_OVERLAP);
        } catch (final UnsupportedOperationException failure) {
            throw new WriterLockException(LockReason.UNSUPPORTED);
        } catch (final AccessDeniedException failure) {
            throw new WriterLockException(LockReason.OS_PERMISSION_DENIED);
        } catch (final IOException failure) {
            // POSIX OpenJDK exposes errno from lock() only as localized IOException text.
            // Recognize exact known strings; unknown providers/locales keep a generic reason.
            throw new WriterLockException(
                    switch (failure.getMessage()) {
                        case "Resource deadlock avoided", "Deadlock situation detected/avoided" ->
                            LockReason.OS_DEADLOCK;
                        case "No locks available" -> LockReason.OS_LOCKS_UNAVAILABLE;
                        case "Permission denied", "Operation not permitted" -> LockReason.OS_PERMISSION_DENIED;
                        case "Operation not supported", "Function not implemented", "Not supported" ->
                            LockReason.UNSUPPORTED;
                        case null, default -> LockReason.IO_ERROR;
                    });
        }
    }

    private void establishReadDurability(final Path lockPath, final FileChannel lockChannel, final FileChannel channel)
            throws IOException {
        final var parent = fileStamp(directory.getParent());
        final var state = fileStamp(directory);
        final var lock = fileStamp(lockPath);
        final var journal = journalStamp(channel);
        final var stamp = parent == null || state == null || lock == null || journal == null
                ? null
                : new ReadStamp(parent, state, lock, journal);
        if (stamp != null && stamp.equals(durableRead)) {
            return;
        }
        durableRead = null;
        // A new/changed generation may be visible after a failed force in another process.
        // Acknowledge it under the writer fence before using it as ordinary recovered authority.
        lockChannel.force(true);
        channel.force(true);
        if (directory.getParent() != null) {
            directorySync.sync(directory.getParent());
        }
        directorySync.sync(directory);
        durableRead = stamp;
    }

    private void createPrivateDirectory(final Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            final var parent = path.getParent();
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                createPrivateDirectory(parent);
            }
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                    || !parent.toRealPath().equals(parent)) {
                throw new JournalException("not-ready", "State parent path must not contain symbolic links");
            }
            try {
                Files.createDirectory(
                        path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (final FileAlreadyExistsException concurrentCreator) {
                // Validate the winning creation below; never repair its permissions.
            }
        }
        requirePrivateDirectory(path);
        // Even a previously observed inode can have been renamed away and back. Its current name
        // still needs durability; neither existence nor an instance-local inode receipt proves it.
        if (path.getParent() != null) {
            directorySync.sync(path.getParent());
        }
    }

    private void requirePrivateDirectory(final Path path) throws IOException {
        final var home = Path.of(System.getProperty("user.home"));
        if (path.getFileSystem().supportedFileAttributeViews().contains("unix")
                && home.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            // One fresh stat supplies type, permissions and numeric ownership without name lookup.
            final var attributes = Files.readAttributes(path, "unix:uid,mode,size", LinkOption.NOFOLLOW_LINKS);
            final var mode = (int) attributes.get("mode");
            if ((mode & 0170000) != 0040000
                    || !path.toRealPath().equals(path)
                    || !attributes.get("uid").equals(Files.getAttribute(home, "unix:uid"))
                    || (mode & 0777) != 0700) {
                throw new JournalException("not-ready", "Unsafe private state directory");
            }
        } else {
            final var attributes = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory()
                    || !path.toRealPath().equals(path)
                    || !attributes.owner().equals(Files.getOwner(home))
                    || !attributes.permissions().equals(PosixFilePermissions.fromString("rwx------"))) {
                throw new JournalException("not-ready", "Unsafe private state directory");
            }
        }
    }

    private void createPrivateFile(final Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createFile(
                        path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } catch (final FileAlreadyExistsException concurrentCreator) {
                // The cross-process winner must still pass every ownership/type check.
            }
        }
        requirePrivateFile(path);
        try (final var channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
        directorySync.sync(path.getParent());
    }

    private long requirePrivateFile(final Path path) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("unix")
                && directory.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            // Keep the returned size in the same stat snapshot as the security checks.
            final var attributes = Files.readAttributes(path, "unix:uid,mode,size", LinkOption.NOFOLLOW_LINKS);
            final var mode = (int) attributes.get("mode");
            if ((mode & 0170000) != 0100000
                    || !attributes.get("uid").equals(Files.getAttribute(directory, "unix:uid"))
                    || (mode & 0777) != 0600) {
                throw new JournalException("not-ready", "Missing or unsafe committed state file");
            }
            return (long) attributes.get("size");
        }
        final var attributes = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()
                || !attributes.owner().equals(Files.getOwner(directory))
                || !attributes.permissions().equals(PosixFilePermissions.fromString("rw-------"))) {
            throw new JournalException("not-ready", "Missing or unsafe committed state file");
        }
        return attributes.size();
    }

    private static String digest(final byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void requireId(final String id) {
        if (id == null || id.isEmpty() || id.length() > 64) {
            throw new JournalException("invalid-definition", "Invalid opaque identifier");
        }
        // Journal replay validates every identifier; keep the exact ASCII grammar without matchers.
        for (var i = 0; i < id.length(); i++) {
            final var character = id.charAt(i);
            if (!((character >= 'A' && character <= 'Z')
                    || (character >= 'a' && character <= 'z')
                    || (character >= '0' && character <= '9')
                    || (i > 0 && (character == '_' || character == '-')))) {
                throw new JournalException("invalid-definition", "Invalid opaque identifier");
            }
        }
    }

    private static void requireDigest(final String digest) {
        if (!isDigest(digest)) {
            throw new JournalException("invalid-definition", "Invalid content digest");
        }
    }

    private static boolean isDigest(final String digest) {
        if (digest == null || digest.length() != 64) {
            return false;
        }
        for (var i = 0; i < digest.length(); i++) {
            final var character = digest.charAt(i);
            if (!((character >= 'a' && character <= 'f') || (character >= '0' && character <= '9'))) {
                return false;
            }
        }
        return true;
    }

    private static JournalException corrupt() {
        return new JournalException(
                "reconciliation-required", "Committed state is corrupt; automatic rollback is forbidden");
    }

    private static boolean readFully(final FileChannel channel, final ByteBuffer target) throws IOException {
        while (target.hasRemaining()) {
            if (channel.read(target) == -1) {
                return false;
            }
        }
        return true;
    }

    private static void writeFully(final FileChannel channel, final ByteBuffer source) throws IOException {
        while (source.hasRemaining()) {
            channel.write(source);
        }
    }

    public ServiceAdmissionGate.LocalState admissionState() {
        return localState.admission;
    }

    public ReentrantLock reportLock() {
        return localState.reports;
    }

    public ReentrantLock configurationLock() {
        return localState.configuration;
    }

    // One application journal per home. All views share exclusion, never caches or acquisition budgets.
    private static final class LocalState {
        private final ReentrantLock writer = new ReentrantLock();
        private final ReentrantLock reports = new ReentrantLock();
        private final ReentrantLock configuration = new ReentrantLock();
        private final ServiceAdmissionGate.LocalState admission = new ServiceAdmissionGate.LocalState();
    }

    public enum Operation {
        PUT,
        PURGE_INTENT,
        PURGE_COMPLETE,
        DEPENDENCIES
    }

    @JsonModel
    public record Entry(
            long sequence,
            String transactionId,
            Operation operation,
            String kind,
            String entityId,
            List<String> digests) {
        private static final String LITERAL_PURGE_SUFFIX = "-literal";

        public Entry {
            digests = List.copyOf(digests);
        }

        private boolean literalPurge() {
            return operation == Operation.PURGE_INTENT && kind.endsWith(LITERAL_PURGE_SUFFIX);
        }

        // Keep the logical journal kind unchanged for callers; only the durable intent stores mode.
        @Override
        public String kind() {
            return literalPurge() ? kind.substring(0, kind.length() - LITERAL_PURGE_SUFFIX.length()) : kind;
        }
    }

    @JsonModel
    public record Snapshot(long revision, List<Entry> entries, Set<String> exclusions) {
        public Snapshot {
            entries = entries instanceof EntryHistory ? Collections.unmodifiableList(entries) : List.copyOf(entries);
            exclusions = Set.copyOf(exclusions);
        }
    }

    public static class JournalException extends IllegalStateException {
        private final String code;

        public JournalException(final String code, final String message) {
            super(message);
            this.code = code;
        }

        public JournalException(final String code, final String message, final Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private static final class WriterLockException extends JournalException implements LockAcquisitionFailure {
        private final LockReason reason;

        private WriterLockException(final LockReason reason) {
            // The provider exception may contain a private path or arbitrary text, even in logs.
            super(
                    reason == LockReason.UNSUPPORTED ? "unsupported-capability" : "not-ready",
                    "Journal writer lock acquisition failed");
            this.reason = reason;
        }

        @Override
        public LockReason lockReason() {
            return reason;
        }
    }

    @FunctionalInterface
    public interface DirectorySync {
        void sync(Path directory) throws IOException;
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(FileChannel channel) throws IOException;
    }
}
