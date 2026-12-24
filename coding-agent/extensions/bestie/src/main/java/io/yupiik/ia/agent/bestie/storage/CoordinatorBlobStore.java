/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static io.yupiik.ia.agent.bestie.storage.CoordinatorBlobCodec.MAX_BYTES;
import static io.yupiik.ia.agent.bestie.storage.CoordinatorBlobCodec.digest;
import static io.yupiik.ia.agent.bestie.storage.CoordinatorBlobCodec.verify;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Physical representations for Bestie's logical content-addressed blobs. The journal must call
 * {@link #pack}, {@link #sweep} and {@link #finishPurge} under its existing writer lock
 * (both the JVM and file lock).
 * This store does not acquire a second lock. Readers needing a stable view across purge/sweep
 * must likewise use the journal's coherent read view.
 */
public final class CoordinatorBlobStore {
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern JOURNAL_PENDING = Pattern.compile("pending-[0-9]+\\.blob");
    private static final Pattern PACK_PENDING = Pattern.compile("pending-[0-9]+\\.pack");
    private static final String PARTS_DIRECTORY = "coordinator-parts";
    private static final String PRIVATE_DIRECTORY = "rwx------";
    private static final String PRIVATE_FILE = "rw-------";
    private static final int ESTIMATE_MAX_DIGESTS = 32;
    private static final int ESTIMATE_MAX_BYTES = 2 * MAX_BYTES;

    private final Path directory;
    private final Path blobs;
    private final Path parts;
    private final Consumer<Path> syncDirectory;

    public CoordinatorBlobStore(final Path journalDirectory, final Consumer<Path> syncDirectory) {
        if (!journalDirectory.isAbsolute() || !journalDirectory.normalize().equals(journalDirectory)) {
            throw new IllegalArgumentException("State directory must be absolute and normalized");
        }
        this.directory = journalDirectory;
        this.blobs = directory.resolve("blobs");
        this.parts = directory.resolve(PARTS_DIRECTORY);
        this.syncDirectory = Objects.requireNonNull(syncDirectory);
    }

    /** Reads and verifies the logical bytes of an existing raw or packed blob. */
    public byte[] read(final String digest) throws IOException {
        return readRepresentation(digest).bytes();
    }

    Loaded readRepresentation(final String digest) throws IOException {
        final var access = blobAccess(digest);
        return load(access, digest, (hash, size) -> readPart(access, hash, size));
    }

    /** Returns the verified physical representation of an existing blob; missing is an error. */
    public boolean packed(final String digest) throws IOException {
        return readRepresentation(digest).packed();
    }

    /** Proves the physical file is literal without reading any codec state. */
    boolean literal(final String hash) throws IOException {
        return digest(readFile(blobAccess(hash), blobs.resolve(hash), MAX_BYTES))
                .equals(hash);
    }

    /** Converts an already installed snapshot only if the replacement plus new parts saves bytes. */
    public void pack(final String digest, final byte[] raw) throws IOException {
        if (raw.length > MAX_BYTES) {
            throw new IOException("Coordinator blob exceeds its bounded size");
        }
        final var access = blobAccess(digest);
        final var current = load(access, digest, (hash, size) -> readPart(access, hash, size));
        if (!Arrays.equals(raw, current.bytes())) {
            throw new IOException("Coordinator blob replacement does not match installed content");
        }
        if (current.packed()) {
            sync(blobs); // Retry can encounter a replacement whose final-name sync failed.
            return;
        }
        packLiteral(access, digest, current.bytes());
    }

    /** Compaction already owns the writer fence and needs only one verified read per candidate. */
    void compact(final String digest) throws IOException {
        final var access = blobAccess(digest);
        final var current = load(access, digest, (hash, size) -> readPart(access, hash, size));
        if (!current.packed()) {
            packLiteral(access, digest, current.bytes());
        }
    }

    private void packLiteral(final Access access, final String digest, final byte[] raw) throws IOException {
        final var plan = planPack(access, raw);
        if (plan == null) {
            return;
        }

        createParts(access);
        for (final var part : plan.newParts().entrySet()) {
            // No other publisher may run concurrently. A final part is never rewritten.
            publish(part.getValue(), parts.resolve(part.getKey()));
        }
        // Retry needs these syncs too: a previous attempt may have left unacknowledged final names.
        sync(parts);
        sync(directory);
        publish(plan.replacement(), blobs.resolve(digest));
        sync(blobs);
        sync(parts); // Persist the disappearance of the staging name after the cross-directory move.
    }

    /** Lower bound on packing savings for a bounded sample, with no writes or repair. */
    public long reclaimableBytes(final List<String> digests) throws IOException {
        if (digests.isEmpty()) {
            return 0;
        }
        final var access = access();
        access.directory(blobs);
        final var seen = new HashSet<String>();
        long savings = 0;
        var examined = 0;
        var remaining = ESTIMATE_MAX_BYTES;
        for (final var hash : digests) {
            if (examined++ == ESTIMATE_MAX_DIGESTS || remaining == 0) {
                break;
            }
            if (!isDigest(hash) || !seen.add(hash)) {
                continue;
            }
            try {
                final var path = blobs.resolve(hash);
                final var size = access.file(path);
                if (size > Math.min(remaining, MAX_BYTES)) {
                    continue;
                }
                remaining -= (int) size;
                // Under a coherent read view the size is stable; otherwise never read above the budget.
                final var raw = readFile(path, size, (int) size);
                if (!digest(raw).equals(hash)) {
                    continue; // Packed, unknown or corrupt. No need to reconstruct it for this estimate.
                }
                final var plan = planPack(access, raw);
                if (plan != null) {
                    partsExist(access); // Even a standalone pack needs a safe staging directory.
                    // Charge every missing part to each sampled blob that would create it.
                    savings += plan.minimumSavings();
                }
            } catch (final IOException unavailable) {
                // Missing or corrupt samples (including corrupt parts) are not evidence of savings.
            }
        }
        return savings;
    }

    private PackPlan planPack(final Access access, final byte[] source) throws IOException {
        final var ranges = CoordinatorSpecRanges.scan(source);
        if (ranges == null) {
            return null;
        }
        final var references = new ArrayList<CoordinatorBlobCodec.Reference>(ranges.size());
        final var newParts = new LinkedHashMap<String, byte[]>();
        final var seen = new HashSet<String>();
        final var haveParts = !ranges.isEmpty() && partsExist(access);
        var budget = source.length - 1;
        for (final var range : ranges) {
            final var spec = Arrays.copyOfRange(source, range.offset(), range.offset() + range.length());
            final var hash = digest(spec);
            references.add(new CoordinatorBlobCodec.Reference(range.offset(), range.length(), hash));
            if (seen.add(hash)) {
                if (haveParts && !missingPart(access, hash, spec)) {
                    continue;
                }
                final var deflated = CoordinatorBlobCodec.compress(spec, spec.length - 1);
                final var stored = deflated == null ? spec : deflated;
                newParts.put(hash, stored);
                budget -= stored.length;
            }
        }
        final var replacement = CoordinatorBlobCodec.encode(source, references, budget);
        if (replacement != null) {
            return new PackPlan(replacement, newParts, budget + 1 - replacement.length);
        }
        if (references.isEmpty()) {
            return null;
        }
        final var standalone = CoordinatorBlobCodec.encode(source, List.of(), source.length - 1);
        // Other packs can make a reference-based plan viable where it was not before. Such a
        // plan is preferred to standalone compression, but may initially save as little as a byte.
        return standalone == null
                ? null
                : new PackPlan(standalone, Map.of(), newParts.isEmpty() ? source.length - standalone.length : 1);
    }

    /**
     * Removes at most max private files, returning bytes removed. Every final blob (including
     * dormant preparations) is authoritative for part liveness until it has physically gone.
     * If deletion is possible, an unreadable, corrupt or unrecognized final blob aborts it.
     */
    public long sweep(final int max) throws IOException {
        if (max < 0) {
            throw new IllegalArgumentException("Negative coordinator sweep limit");
        }
        if (max == 0) {
            return 0;
        }
        return unlinkParts(prepareCleanup(false, Set.of()), max);
    }

    /** Detached hint only: unverified references can veto work, never authorize an unlink. */
    boolean possibleOrphanParts() throws IOException {
        final var access = access();
        final var candidates = partNames(access, partsExist(access));
        scanReferences(access, candidates, false, false, Set.of());
        return !candidates.isEmpty();
    }

    /** Under the writer fence, prove liveness again and yield only between unlinks. */
    boolean sweepRoutineParts(final int max, final boolean progressed, final BooleanSupplier shouldYield)
            throws IOException {
        final var access = access();
        access.directory(blobs);
        final var candidates = partNames(access, partsExist(access));
        if (candidates.isEmpty()) {
            return false;
        }
        scanReferences(access, candidates, true, false, Set.of());
        if (candidates.isEmpty()) {
            return false;
        }
        if (progressed && shouldYield.getAsBoolean()) {
            return true;
        }
        return unlinkParts(new PurgeCleanup(access, candidates, true), max, progressed, shouldYield)
                .pending();
    }

    /** Drains all unreferenced parts and persists the unlinks before the journal records purge completion. */
    public void finishPurge() throws IOException {
        finishPurge(preparePurge(Set.of()));
    }

    // The writer fence must span this proof, removal of all selected names and finishPurge.
    PurgeCleanup preparePurge(final Set<String> selected) throws IOException {
        return prepareCleanup(true, selected);
    }

    void finishPurge(final PurgeCleanup cleanup) throws IOException {
        unlinkParts(cleanup, Integer.MAX_VALUE);
    }

    record PurgeCleanup(Access access, Set<String> candidates, boolean haveParts) {}

    private PurgeCleanup prepareCleanup(final boolean finishingPurge, final Set<String> selected) throws IOException {
        final var access = access();
        access.directory(blobs);
        final var haveParts = partsExist(access);
        if (!haveParts && !finishingPurge) {
            return null;
        }
        final var candidates = partNames(access, haveParts);
        if (!finishingPurge) {
            // Unverified references can veto deletion, never authorize it.
            final var possibleOrphans = new HashSet<>(candidates);
            scanReferences(access, possibleOrphans, false, false, Set.of());
            if (possibleOrphans.isEmpty()) {
                return null;
            }
        }
        // A purge verifies dependencies even when no part files were found.
        scanReferences(access, candidates, true, finishingPurge && candidates.isEmpty(), selected);
        return new PurgeCleanup(access, candidates, haveParts);
    }

    private Set<String> partNames(final Access access, final boolean haveParts) throws IOException {
        final var candidates = new HashSet<String>();
        if (haveParts) {
            try (final var files = Files.newDirectoryStream(parts)) {
                for (final var path : files) {
                    final var name = path.getFileName().toString();
                    if (!isDigest(name) && !PACK_PENDING.matcher(name).matches()) {
                        throw new IOException("Unknown coordinator part file");
                    }
                    access.file(path);
                    candidates.add(name);
                }
            } catch (final DirectoryIteratorException failure) {
                throw failure.getCause();
            }
        }
        return candidates;
    }

    private long unlinkParts(final PurgeCleanup cleanup, final int max) throws IOException {
        return unlinkParts(cleanup, max, false, () -> false).bytes();
    }

    private record PartSweep(long bytes, boolean pending) {}

    private PartSweep unlinkParts(
            final PurgeCleanup cleanup, final int max, final boolean progressed, final BooleanSupplier shouldYield)
            throws IOException {
        if (cleanup == null) {
            return new PartSweep(0, false);
        }
        // A purge may have removed a reference but failed to sync the directory. Make the
        // current live set durable before unlinking any part a pre-crash blob might reference.
        sync(blobs);
        long bytes = 0;
        int removed = 0;
        final var candidates = cleanup.candidates().iterator();
        while (candidates.hasNext() && removed < max && (!(progressed || removed > 0) || !shouldYield.getAsBoolean())) {
            final var path = parts.resolve(candidates.next());
            final var size = cleanup.access().file(path);
            Files.delete(path);
            bytes += size;
            removed++;
        }
        if (cleanup.haveParts()) {
            sync(parts); // Also retry a prior failed sync after the last candidate was unlinked.
        }
        return new PartSweep(bytes, candidates.hasNext());
    }

    private void scanReferences(
            final Access access,
            final Set<String> candidates,
            final boolean verifyBlobs,
            final boolean allowUnknownNames,
            final Set<String> selected)
            throws IOException {
        if (!verifyBlobs && candidates.isEmpty()) {
            return;
        }
        try (final var files = Files.newDirectoryStream(blobs)) {
            for (final var path : files) {
                final var name = path.getFileName().toString();
                if (selected.contains(name)) {
                    continue;
                }
                if (JOURNAL_PENDING.matcher(name).matches()) {
                    access.file(path); // Journal staging files contain only literal bytes.
                } else if (isDigest(name)) {
                    if (verifyBlobs) {
                        load(access, name, (hash, size) -> {
                            candidates.remove(hash);
                            return readPart(access, hash, size);
                        });
                    } else {
                        for (final var reference :
                                CoordinatorBlobCodec.possibleReferences(name, readFile(access, path, MAX_BYTES))) {
                            candidates.remove(reference.digest());
                        }
                        if (candidates.isEmpty()) {
                            return; // No deletion is possible; no reconstruction is needed.
                        }
                    }
                } else if (!allowUnknownNames) {
                    throw new IOException("Unknown file in journal blob directory");
                }
            }
        } catch (final DirectoryIteratorException failure) {
            throw failure.getCause();
        }
    }

    /** Physical file bytes outside blobs, including interrupted preparations, for capacity accounting. */
    public long extraBytes() throws IOException {
        final var access = access();
        if (!partsExist(access)) {
            return 0;
        }
        long total = 0;
        try (final var files = Files.newDirectoryStream(parts)) {
            for (final var path : files) {
                total = Math.addExact(total, access.file(path));
            }
        }
        return total;
    }

    private Access blobAccess(final String digest) throws IOException {
        if (!isDigest(digest)) {
            throw new IOException("Invalid coordinator blob digest");
        }
        final var access = access();
        access.directory(blobs);
        return access;
    }

    private Access access() throws IOException {
        final var home = Path.of(System.getProperty("user.home"));
        final var unix = directory.getFileSystem().supportedFileAttributeViews().contains("unix")
                && home.getFileSystem().supportedFileAttributeViews().contains("unix");
        final var owner = unix ? Files.getAttribute(home, "unix:uid") : Files.getOwner(home);
        final var access = new Access(unix, owner);
        access.directory(directory);
        return access;
    }

    private boolean partsExist(final Access access) throws IOException {
        try {
            access.directory(parts);
            return true;
        } catch (final NoSuchFileException absent) {
            return false;
        }
    }

    private void createParts(final Access access) throws IOException {
        if (!partsExist(access)) {
            try {
                Files.createDirectory(
                        parts,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(PRIVATE_DIRECTORY)));
            } catch (final FileAlreadyExistsException concurrentCreation) {
                // Validate the existing directory; never repair its permissions.
            }
            access.directory(parts);
        }
    }

    private Loaded load(final Access access, final String hash, final CoordinatorBlobCodec.PartReader reader)
            throws IOException {
        final var stored = readFile(access, blobs.resolve(hash), MAX_BYTES);
        // The journal accepts arbitrary literal bytes, even ones beginning with our magic.
        if (digest(stored).equals(hash)) {
            return new Loaded(stored, false);
        }
        final var decoded = CoordinatorBlobCodec.decode(stored, reader);
        verify(hash, decoded);
        return new Loaded(decoded, true);
    }

    private boolean missingPart(final Access access, final String hash, final byte[] expected) throws IOException {
        final var path = parts.resolve(hash);
        final long size;
        try {
            size = access.file(path);
        } catch (final NoSuchFileException absent) {
            return true;
        }
        final var stored = readFile(path, size, expected.length);
        if (!Arrays.equals(expected, CoordinatorBlobCodec.decodePart(hash, expected.length, stored))) {
            throw new IOException("Coordinator part does not match its immutable content");
        }
        return false;
    }

    private byte[] readPart(final Access access, final String digest, final int size) throws IOException {
        // The parts directory needs its own checks, not just checks of the resolved leaf.
        access.directory(parts);
        return CoordinatorBlobCodec.decodePart(digest, size, readFile(access, parts.resolve(digest), size));
    }

    private static byte[] readFile(final Access access, final Path path, final int maximum) throws IOException {
        return readFile(path, access.file(path), maximum);
    }

    private static byte[] readFile(final Path path, final long observed, final int maximum) throws IOException {
        if (observed > maximum) {
            throw new IOException("Coordinator file exceeds its bounded size");
        }
        try (final var input = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            // A reader may see the new inode after stat during atomic packing. Use the actual size.
            final var size = input.size();
            if (size > maximum) {
                throw new IOException("Coordinator file exceeds its bounded size");
            }
            final var bytes = ByteBuffer.allocate((int) size);
            while (bytes.hasRemaining()) {
                if (input.read(bytes) < 0) {
                    throw new IOException("Truncated coordinator file");
                }
            }
            if (input.size() != size) {
                throw new IOException("Coordinator file changed while reading");
            }
            return bytes.array();
        }
    }

    private void publish(final byte[] content, final Path destination) throws IOException {
        final var temporary = Files.createTempFile(
                parts,
                "pending-",
                ".pack",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(PRIVATE_FILE)));
        try {
            try (final var output = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS)) {
                final var bytes = ByteBuffer.wrap(content);
                while (bytes.hasRemaining()) {
                    output.write(bytes);
                }
                output.force(true);
            }
            // No non-atomic fallback: the existing logical blob must remain readable on failure.
            Files.move(temporary, destination, ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void sync(final Path path) throws IOException {
        try {
            syncDirectory.accept(path);
        } catch (final UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private static boolean isDigest(final String name) {
        return name != null && DIGEST.matcher(name).matches();
    }

    record Loaded(byte[] bytes, boolean packed) {}

    private record PackPlan(byte[] replacement, Map<String, byte[]> newParts, int minimumSavings) {}

    /** Same owner/type/mode policy as BestieJournal; numeric ownership where available. */
    private record Access(boolean unix, Object owner) {
        void directory(final Path path) throws IOException {
            check(path, true);
            if (!path.toRealPath().equals(path)) {
                throw new IOException("Unsafe private state directory");
            }
        }

        long file(final Path path) throws IOException {
            return check(path, false);
        }

        private long check(final Path path, final boolean directory) throws IOException {
            if (unix) {
                final var attributes = Files.readAttributes(path, "unix:uid,mode,size", NOFOLLOW_LINKS);
                final var mode = (int) attributes.get("mode");
                if ((mode & 0170777) != (directory ? 0040700 : 0100600) || !owner.equals(attributes.get("uid"))) {
                    throw new IOException("Unsafe private coordinator state");
                }
                return (long) attributes.get("size");
            }
            final var attributes = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
            if (!(directory ? attributes.isDirectory() : attributes.isRegularFile())
                    || !owner.equals(attributes.owner())
                    || !attributes
                            .permissions()
                            .equals(PosixFilePermissions.fromString(directory ? PRIVATE_DIRECTORY : PRIVATE_FILE))) {
                throw new IOException("Unsafe private coordinator state");
            }
            return attributes.size();
        }
    }
}
