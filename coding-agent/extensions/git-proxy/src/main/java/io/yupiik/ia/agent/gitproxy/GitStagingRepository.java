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

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import com.sun.security.auth.module.UnixSystem;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Owned local-only, minimal format-zero bare repository assembled from two independently strict,
 * non-delta, self-contained packs. This is neither candidate-policy evidence nor publication
 * authority. No native process writes into the host repository; no refs are updated.
 *
 * <p>The caller supplies the authority/provenance of trustedBase, not its pathname. Both quarantines,
 * the private root and all ancestors must remain open and immutable in the caller's namespace
 * throughout creation. The resulting namespace must likewise remain immutable while borrowed.
 * Identity checks do not confine a hostile same-UID host or cure concurrent namespace races.
 * Cleanup refusal is sticky debt: no retry, recursive sweep, or deletion of borrowed inputs.
 */
public final class GitStagingRepository implements AutoCloseable {
    private static final Pattern SHA1 = Pattern.compile("[0-9a-f]{40}");
    private static final int INDEX_BYTES = 262144;
    private static final byte[] CONFIG = ("[core]\n\trepositoryformatversion = 0\n"
                    + "\tfilemode = true\n\tbare = true\n")
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEAD = "ref: refs/heads/staging\n".getBytes(StandardCharsets.US_ASCII);
    private final Path root;
    private final long uid;
    private final String base;
    private final String candidate;
    private final Set<String> uploadedObjects;
    private final ReentrantLock lock = new ReentrantLock();
    // Parents precede children. Every allocated entry is recorded even if pinning fails.
    private final List<Owned> entries = new ArrayList<>();
    private Identity rootIdentity;
    private FileChannel rootHandle;
    private Path directory;
    private boolean open;
    private boolean closed;
    private boolean drained;
    private IOException cleanupFailure;

    private GitStagingRepository(
            final Path root,
            final long uid,
            final Identity rootIdentity,
            final String base,
            final String candidate,
            final Set<String> uploadedObjects) {
        this.root = root;
        this.uid = uid;
        this.rootIdentity = rootIdentity;
        this.base = base;
        this.candidate = candidate;
        this.uploadedObjects = Set.copyOf(uploadedObjects);
    }

    /**
     * Uses only results obtained by calling the supplied native indexer here; caller-created
     * Result/IndexedPack instances are never accepted. One deadline covers both calls and writes.
     * Each pack uses limits; total file bytes are at most 2*packBytes + 2*262144 + config/HEAD.
     */
    public static GitStagingRepository create(
            final Path trustedPrivateRoot,
            final GitUploadQuarantine trustedBase,
            final GitUploadQuarantine upload,
            final String baseOid,
            final GitPackNativeIndex indexer,
            final GitPackPreflight.Limits limits)
            throws IOException {
        Objects.requireNonNull(trustedBase, "trustedBase");
        Objects.requireNonNull(upload, "upload");
        Objects.requireNonNull(indexer, "indexer");
        Objects.requireNonNull(limits, "limits");
        final var deadline = System.nanoTime() + limits.timeout().toNanos();
        final var root = Objects.requireNonNull(trustedPrivateRoot, "trustedPrivateRoot");
        canonical(root);
        final var uid = new UnixSystem().getUid();
        final var rootIdentity = Identity.read(root);
        rootIdentity.require(uid, true, 0700);
        if (baseOid == null
                || !SHA1.matcher(baseOid).matches()
                || !upload.command().oldObject().equals(baseOid)) {
            throw new IOException("Upload does not name the exact admitted base");
        }
        // Force both borrowed inputs to be live before any native work.
        trustedBase.pack();
        upload.pack();
        final var baseIndex = indexer.index(trustedBase, remainingLimits(limits, deadline));
        final var uploadIndex = indexer.index(upload, remainingLimits(limits, deadline));
        final var candidate = upload.command().newObject();
        if (!baseIndex.result().objects().contains(baseOid)
                || !uploadIndex.result().objects().contains(candidate)) {
            throw new IOException("Base or candidate is absent from its actual native inventory");
        }
        final var baseIdx = baseIndex.indexBytes();
        final var uploadIdx = uploadIndex.indexBytes();
        if (baseIdx.length == 0
                || baseIdx.length > INDEX_BYTES
                || uploadIdx.length == 0
                || uploadIdx.length > INDEX_BYTES) {
            throw new IOException("Native index exceeds staging bounds");
        }
        final var staging = new GitStagingRepository(
                root,
                uid,
                rootIdentity,
                baseOid,
                candidate,
                uploadIndex.result().objects());
        try {
            staging.allocate();
            staging.mkdir(staging.directory.resolve("objects"));
            staging.mkdir(staging.directory.resolve("objects/pack"));
            staging.mkdir(staging.directory.resolve("refs"));
            staging.write(staging.directory.resolve("config"), CONFIG, deadline);
            staging.write(staging.directory.resolve("HEAD"), HEAD, deadline);
            staging.copy(trustedBase, baseIndex.result().packChecksum(), baseIdx, limits, deadline);
            staging.copy(upload, uploadIndex.result().packChecksum(), uploadIdx, limits, deadline);
            staging.seal(deadline);
            staging.open = true;
            return staging;
        } catch (final IOException | RuntimeException | Error failure) {
            try {
                staging.close();
            } catch (final IOException | RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Borrowed immutable path, available only while successfully open and identity checked. */
    public Path directory() throws IOException {
        lock.lock();
        try {
            if (!open || closed) {
                throw new IllegalStateException("Staging repository is not open");
            }
            try {
                preflight();
            } catch (final IOException failure) {
                // A failed borrow check is already cleanup debt, even if later repaired externally.
                open = false;
                closed = true;
                cleanupFailure = failure;
                closeHandles();
                throw cleanupFailure;
            } catch (final RuntimeException failure) {
                open = false;
                closed = true;
                cleanupFailure = new IOException("Staging borrow check failed; cleanup pending", failure);
                closeHandles();
                throw cleanupFailure;
            }
            return directory;
        } finally {
            lock.unlock();
        }
    }

    /** Input identity, not an authorization claim; available after close. */
    public String base() {
        return base;
    }

    /** Input identity, not a candidate-policy claim; available after close. */
    public String candidate() {
        return candidate;
    }

    /** Immutable native upload inventory, not candidate reachability evidence. */
    public Set<String> uploadedObjects() {
        return uploadedObjects;
    }

    public boolean resourcesDrained() {
        lock.lock();
        try {
            return drained;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        lock.lock();
        try {
            if (cleanupFailure != null) {
                throw cleanupFailure;
            }
            if (closed) {
                return;
            }
            closed = true;
            open = false;
            try {
                // No chmod or deletion until the complete exact owned tree has passed.
                preflight();
                for (final var entry : entries) {
                    if (entry.directory) {
                        entry.check(uid);
                        Files.setPosixFilePermissions(entry.path, permissions(0700));
                        entry.mode = 0700;
                        entry.handle.force(true);
                        entry.check(uid);
                    }
                }
                for (int i = entries.size() - 1; i >= 0; i--) {
                    final var entry = entries.get(i);
                    entry.check(uid);
                    if (entry.directory) {
                        entry.handle.force(true);
                    }
                    Files.delete(entry.path);
                    refreshParent(entry.path);
                }
                checkRoot();
                if (rootHandle != null) {
                    rootHandle.force(true);
                }
            } catch (final IOException failure) {
                cleanupFailure = failure;
            } catch (final RuntimeException failure) {
                cleanupFailure = new IOException("Staging cleanup pending", failure);
            } finally {
                closeHandles();
            }
            if (cleanupFailure != null) {
                throw cleanupFailure;
            }
            drained = true;
        } finally {
            lock.unlock();
        }
    }

    private void allocate() throws IOException {
        rootHandle = FileChannel.open(root, READ, NOFOLLOW_LINKS);
        checkRoot();
        directory = Files.createTempDirectory(root, "staging-", attribute(0700));
        final var entry = new Owned(directory, true);
        entries.add(entry);
        entry.identity = Identity.read(directory);
        entry.handle = FileChannel.open(directory, READ, NOFOLLOW_LINKS);
        refreshParent(directory);
        entry.check(uid);
        rootHandle.force(true);
    }

    private void mkdir(final Path path) throws IOException {
        preflight();
        Files.createDirectory(path, attribute(0700));
        final var entry = new Owned(path, true);
        entries.add(entry);
        entry.identity = Identity.read(path);
        entry.handle = FileChannel.open(path, READ, NOFOLLOW_LINKS);
        refreshParent(path);
        entry.check(uid);
    }

    private void write(final Path path, final byte[] bytes, final long deadline) throws IOException {
        remaining(deadline);
        preflight();
        final var handle = FileChannel.open(path, Set.of(CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS), attribute(0600));
        final var entry = new Owned(path, false);
        entry.handle = handle;
        entries.add(entry);
        entry.identity = Identity.read(path);
        refreshParent(path);
        entry.check(uid);
        final var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            remaining(deadline);
            // Track each completed write so partial allocation can be conservatively reclaimed.
            if (handle.write(buffer) <= 0) {
                throw new IOException("No progress writing staging file");
            }
            entry.identity = Identity.read(path);
        }
        handle.force(true);
        entry.contentHash = hash(bytes);
        entry.check(uid);
        Files.setPosixFilePermissions(path, permissions(0400));
        entry.mode = 0400;
        handle.force(true);
        entry.check(uid);
        remaining(deadline);
    }

    private void copy(
            final GitUploadQuarantine input,
            final String checksum,
            final byte[] idx,
            final GitPackPreflight.Limits limits,
            final long deadline)
            throws IOException {
        final var bytes = readPack(input, checksum, limits.packBytes(), deadline);
        try {
            final var prefix = directory.resolve("objects/pack/pack-" + checksum);
            final var pack = Path.of(prefix + ".pack");
            final var index = Path.of(prefix + ".idx");
            // Equal packs can occur in two independent quarantines; never overwrite a created file.
            if (entries.stream().anyMatch(entry -> entry.path.equals(pack))) {
                preflight();
                if (!Arrays.equals(bytes, Files.readAllBytes(pack)) || !Arrays.equals(idx, Files.readAllBytes(index))) {
                    throw new IOException("Conflicting native pack identity");
                }
            } else {
                write(pack, bytes, deadline);
                write(index, idx, deadline);
            }
            try (final var stream = Files.newInputStream(pack, NOFOLLOW_LINKS)) {
                if (!Arrays.equals(bytes, stream.readNBytes(limits.packBytes() + 1))) {
                    throw new IOException("Staged pack differs from indexed bytes");
                }
            }
            final var after = readPack(input, checksum, limits.packBytes(), deadline);
            try {
                if (!Arrays.equals(bytes, after)) {
                    throw new IOException("Input changed during staging copy");
                }
            } finally {
                Arrays.fill(after, (byte) 0);
            }
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static byte[] readPack(
            final GitUploadQuarantine input, final String checksum, final int maximum, final long deadline)
            throws IOException {
        remaining(deadline);
        if (checksum == null || !SHA1.matcher(checksum).matches() || input.packBytes() > maximum) {
            throw new IOException("Invalid indexed pack identity or size");
        }
        final byte[] bytes;
        try (final var stream = Files.newInputStream(input.pack(), NOFOLLOW_LINKS)) {
            bytes = stream.readNBytes(maximum + 1);
        }
        if (bytes.length != input.packBytes() || bytes.length < 32 || bytes.length > maximum) {
            throw new IOException("Indexed input size changed");
        }
        try {
            final var digest = MessageDigest.getInstance("SHA-1");
            digest.update(bytes, 0, bytes.length - 20);
            final var expected = HexFormat.of().parseHex(checksum);
            if (!MessageDigest.isEqual(expected, digest.digest())
                    || !MessageDigest.isEqual(expected, Arrays.copyOfRange(bytes, bytes.length - 20, bytes.length))) {
                throw new IOException("Indexed input checksum changed");
            }
        } catch (final NoSuchAlgorithmException failure) {
            throw new IOException("SHA-1 unavailable", failure);
        }
        remaining(deadline);
        return bytes;
    }

    private void seal(final long deadline) throws IOException {
        preflight();
        for (int i = entries.size() - 1; i >= 0; i--) {
            remaining(deadline);
            final var entry = entries.get(i);
            if (entry.directory) {
                entry.check(uid);
                Files.setPosixFilePermissions(entry.path, permissions(0500));
                entry.mode = 0500;
                entry.handle.force(true);
                entry.check(uid);
            }
        }
        rootHandle.force(true);
        preflight();
        remaining(deadline);
    }

    private void preflight() throws IOException {
        checkRoot();
        for (final var entry : entries) {
            entry.check(uid);
            if (entry.directory) {
                try (final var children = Files.newDirectoryStream(entry.path)) {
                    for (final var child : children) {
                        if (entries.stream().noneMatch(owned -> owned.path.equals(child))) {
                            throw new IOException("Unknown staging entry; cleanup pending");
                        }
                    }
                }
            }
        }
    }

    private void checkRoot() throws IOException {
        canonical(root);
        final var current = Identity.read(root);
        rootIdentity.requireSame(current);
        current.require(uid, true, 0700);
    }

    // Called only immediately after our own successful child creation/deletion.
    private void refreshParent(final Path child) throws IOException {
        final var parent = child.getParent();
        if (parent.equals(root)) {
            final var current = Identity.read(root);
            rootIdentity.requireInode(current);
            current.require(uid, true, 0700);
            rootIdentity = current;
        } else {
            for (final var entry : entries) {
                if (entry.path.equals(parent)) {
                    final var current = Identity.read(parent);
                    entry.identity.requireInode(current);
                    current.require(uid, true, entry.mode);
                    entry.identity = current;
                    entry.handle.force(true);
                    return;
                }
            }
            throw new IOException("Unowned staging parent");
        }
    }

    private void closeHandles() {
        for (int i = entries.size() - 1; i >= -1; i--) {
            final var handle = i < 0 ? rootHandle : entries.get(i).handle;
            if (handle != null) {
                try {
                    handle.close();
                } catch (final IOException failure) {
                    if (cleanupFailure == null) {
                        cleanupFailure = failure;
                    } else {
                        cleanupFailure.addSuppressed(failure);
                    }
                }
            }
        }
    }

    private static GitPackPreflight.Limits remainingLimits(final GitPackPreflight.Limits limits, final long deadline)
            throws IOException {
        return new GitPackPreflight.Limits(
                limits.packBytes(),
                limits.objects(),
                limits.objectBytes(),
                limits.expandedBytes(),
                Duration.ofNanos(remaining(deadline)));
    }

    private static long remaining(final long deadline) throws IOException {
        final var remaining = deadline - System.nanoTime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new IOException("Staging deadline exceeded or interrupted");
        }
        return remaining;
    }

    private static byte[] hash(final byte[] bytes) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (final NoSuchAlgorithmException failure) {
            throw new IOException("SHA-256 unavailable", failure);
        }
    }

    private static Set<PosixFilePermission> permissions(final int mode) {
        return PosixFilePermissions.fromString(
                switch (mode) {
                    case 0700 -> "rwx------";
                    case 0500 -> "r-x------";
                    case 0600 -> "rw-------";
                    case 0400 -> "r--------";
                    default -> throw new IllegalArgumentException("Unsupported owned mode");
                });
    }

    private static FileAttribute<Set<PosixFilePermission>> attribute(final int mode) {
        return PosixFilePermissions.asFileAttribute(permissions(mode));
    }

    private static void canonical(final Path path) throws IOException {
        if (!path.isAbsolute() || !path.equals(path.normalize()) || !path.equals(path.toRealPath())) {
            throw new IOException("Canonical absolute private root required");
        }
        Path current = path.getRoot();
        for (final var component : path) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Symlink ancestry is forbidden");
            }
        }
    }

    private static final class Owned {
        private final Path path;
        private final boolean directory;
        private int mode;
        private Identity identity;
        private FileChannel handle;
        private byte[] contentHash;

        private Owned(final Path path, final boolean directory) {
            this.path = path;
            this.directory = directory;
            this.mode = directory ? 0700 : 0600;
        }

        private void check(final long uid) throws IOException {
            if (identity == null || handle == null || !handle.isOpen()) {
                throw new IOException("Unpinned staging allocation; cleanup pending");
            }
            final var current = Identity.read(path);
            identity.requireSame(current);
            current.require(uid, directory, mode);
            if (!directory && handle.size() != current.size) {
                throw new IOException("Staging descriptor size changed");
            }
            if (contentHash != null) {
                try (final var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                    final var bytes = input.readNBytes(Math.toIntExact(identity.size) + 1);
                    if (bytes.length != identity.size || !MessageDigest.isEqual(contentHash, hash(bytes))) {
                        throw new IOException("Staging contents changed; cleanup pending");
                    }
                }
            }
        }
    }

    private record Identity(long device, long inode, long uid, int mode, long links, long size) {
        private static Identity read(final Path path) throws IOException {
            try {
                final var attrs = Files.readAttributes(path, "unix:dev,ino,uid,mode,nlink,size", NOFOLLOW_LINKS);
                return new Identity(
                        ((Number) attrs.get("dev")).longValue(),
                        ((Number) attrs.get("ino")).longValue(),
                        ((Number) attrs.get("uid")).longValue(),
                        ((Number) attrs.get("mode")).intValue(),
                        ((Number) attrs.get("nlink")).longValue(),
                        ((Number) attrs.get("size")).longValue());
            } catch (final UnsupportedOperationException | IllegalArgumentException failure) {
                throw new IOException("POSIX inode identity is required", failure);
            }
        }

        private void requireInode(final Identity current) throws IOException {
            if (device != current.device || inode != current.inode || uid != current.uid) {
                throw new IOException("Staging inode identity changed; cleanup pending");
            }
        }

        private void requireSame(final Identity current) throws IOException {
            requireInode(current);
            // Permissions have an explicit owned transition during seal/cleanup.
            if (links != current.links || size != current.size) {
                throw new IOException("Staging link count or size changed; cleanup pending");
            }
        }

        private void require(final long owner, final boolean directory, final int permissions) throws IOException {
            if (uid != owner
                    || (mode & 0177777) != ((directory ? 0040000 : 0100000) | permissions)
                    || (!directory && links != 1)) {
                throw new IOException("Private current-UID unaliased staging entry required");
            }
        }
    }
}
