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
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Private local disk ownership of an already byte-bounded upload, NOT a receive-pack route.
 * Every staged pack remains UNVALIDATED until separate native indexing and integrity checks.
 * Even a plausible header proves neither object validity, self-containment, exact pack consumption,
 * ancestry nor permission to publish. This class never invokes Git, changes refs or contacts a remote.
 *
 * <p>The caller MUST keep the root, all ancestors and the allocated directory immutable against
 * workers throughout this lifetime. Path identity checks are defense in depth, not race-free
 * confinement against a principal able to mutate those namespaces (or the same-UID host).
 * No whole-worker confinement or publication authority is provided.
 *
 * <p>Cleanup failures are sticky: close throws, resourcesDrained stays false, and no subsequent
 * close attempts deletion of a possibly replaced namespace. The caller must retain/report that
 * cleanup debt. There is no background retry or global registry.
 */
public final class GitUploadQuarantine implements AutoCloseable {
    private static final int MAX_PACK_BYTES = 16 * 1024 * 1024;
    private static final String PACK = "upload.pack";
    private final Path root;
    private final Identity rootIdentity;
    private final long uid;
    private final GitReceivePackCommand.Command command;
    private final int packBytes;
    private final ReentrantLock lock = new ReentrantLock();
    private Path directory;
    private Identity directoryIdentity;
    private Identity packIdentity;
    private int packPermissions = 0600;
    // Open descriptors also prevent inode recycling while identities are live.
    private FileChannel rootHandle;
    private FileChannel directoryHandle;
    private FileChannel packHandle;
    private boolean closed;
    private boolean drained;
    private IOException cleanupFailure;

    private GitUploadQuarantine(
            final Path root,
            final Identity rootIdentity,
            final long uid,
            final GitReceivePackCommand.Command command,
            final int packBytes) {
        this.root = root;
        this.rootIdentity = rootIdentity;
        this.uid = uid;
        this.command = command;
        this.packBytes = packBytes;
    }

    /**
     * Owns a clone, never wipes or retains the caller's array. The caller must not mutate it during
     * this call. maxPackBytes is 32..16MiB; the pre-clone whole-body ceiling is maxPackBytes+1028.
     * The root must already exist, be absolute and canonical, POSIX 0700, current-UID owned, with
     * no symlink component. Unsupported filesystem identity/durability operations fail closed.
     */
    public static GitUploadQuarantine receive(
            final Path trustedPrivateRoot,
            final byte[] requestBody,
            final String expectedRef,
            final String expectedOld,
            final int maxPackBytes)
            throws IOException {
        Objects.requireNonNull(requestBody, "requestBody");
        if (maxPackBytes < 32 || maxPackBytes > MAX_PACK_BYTES) {
            throw new IllegalArgumentException("Pack limit must be 32..16777216 bytes");
        }
        if (requestBody.length > maxPackBytes + 1028) {
            throw new IOException("Upload exceeds bounded request size");
        }
        final var owned = requestBody.clone();
        try {
            final var command = GitReceivePackCommand.read(new ByteArrayInputStream(owned), expectedRef, expectedOld);
            final var size = owned.length - command.packOffset();
            if (size < 32 || size > maxPackBytes) {
                throw new IOException("Upload exceeds pack bounds or lacks header/trailer space");
            }
            final var header = ByteBuffer.wrap(owned, command.packOffset(), 12);
            if (header.getInt() != 0x5041434b || header.getInt() != 2) {
                throw new IOException("Unsupported UNVALIDATED PACK header");
            }
            final var count = header.getInt();
            if (count < 1 || count > 4096) {
                throw new IOException("Unsupported UNVALIDATED PACK object count");
            }
            final var root = Objects.requireNonNull(trustedPrivateRoot, "trustedPrivateRoot");
            canonical(root);
            final var uid = new UnixSystem().getUid();
            final var identity = Identity.read(root);
            identity.requireDirectory(uid);
            final var quarantine = new GitUploadQuarantine(root, identity, uid, command, size);
            try {
                quarantine.allocate(owned);
                return quarantine;
            } catch (final IOException | RuntimeException | Error failure) {
                try {
                    quarantine.close();
                } catch (final IOException | RuntimeException | Error cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } finally {
            Arrays.fill(owned, (byte) 0);
        }
    }

    /** Parsed command metadata only; not pack validation evidence. Available after close. */
    public GitReceivePackCommand.Command command() {
        return command;
    }

    /** Borrowed read-only path to UNVALIDATED bytes, valid only before close; do not mutate it. */
    public Path pack() {
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Quarantine is closed");
            }
            return directory.resolve(PACK);
        } finally {
            lock.unlock();
        }
    }

    /** Number of staged UNVALIDATED pack bytes, not the command prelude. Available after close. */
    public int packBytes() {
        return packBytes;
    }

    /** True only after owned deletion, namespace force and successful handle closure. */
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
            try {
                checkRoot();
                if (directory != null) {
                    if (directoryIdentity == null) {
                        throw new IOException("Unpinned allocated directory; cleanup pending");
                    }
                    checkDirectory();
                    // Preflight the entire owned namespace before deleting anything. Never sweep.
                    try (final var entries = Files.newDirectoryStream(directory)) {
                        for (final var entry : entries) {
                            if (packIdentity == null
                                    || !entry.getFileName().toString().equals(PACK)) {
                                throw new IOException("Unexpected quarantine entry; cleanup pending");
                            }
                        }
                    }
                    if (packIdentity != null) {
                        checkPack();
                        Files.delete(directory.resolve(PACK));
                    }
                    // An externally missing file/dir is not accepted as our successful deletion.
                    try (final var handle = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
                        handle.force(true);
                    }
                    checkDirectory();
                    Files.delete(directory);
                    // Durably commit the directory's removal in its parent before claiming drainage.
                    try (final var handle = FileChannel.open(root, READ, NOFOLLOW_LINKS)) {
                        checkRoot();
                        handle.force(true);
                    }
                }
            } catch (final IOException failure) {
                cleanupFailure = failure;
            } catch (final RuntimeException failure) {
                cleanupFailure = new IOException("Quarantine cleanup pending", failure);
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

    private void allocate(final byte[] owned) throws IOException {
        rootHandle = FileChannel.open(root, READ, NOFOLLOW_LINKS);
        checkRoot();
        directory = Files.createTempDirectory(
                root, "upload-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        directoryIdentity = Identity.read(directory);
        directoryIdentity.requireDirectory(uid);
        directoryHandle = FileChannel.open(directory, READ, NOFOLLOW_LINKS);
        checkDirectory();
        final var file = directory.resolve(PACK);
        try (final var output = FileChannel.open(
                file,
                Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
            packIdentity = Identity.read(file);
            packIdentity.requireFile(uid, 0600);
            final var buffer = ByteBuffer.wrap(owned, command.packOffset(), packBytes);
            while (buffer.hasRemaining()) {
                if (output.write(buffer) <= 0) {
                    throw new IOException("No progress staging pack");
                }
            }
            output.force(true);
            checkPack();
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
            packPermissions = 0400;
            output.force(true);
            packHandle = FileChannel.open(file, READ, NOFOLLOW_LINKS);
            checkPack();
            Identity.read(file).requireFile(uid, 0400);
            if (packHandle.size() != packBytes) {
                throw new IOException("Staged pack size changed");
            }
        }
        directoryHandle.force(true);
        rootHandle.force(true);
    }

    private void checkRoot() throws IOException {
        canonical(root);
        final var current = Identity.read(root);
        rootIdentity.requireSame(current);
        current.requireDirectory(uid);
    }

    private void checkDirectory() throws IOException {
        checkRoot();
        final var current = Identity.read(directory);
        directoryIdentity.requireSame(current);
        current.requireDirectory(uid);
    }

    private void checkPack() throws IOException {
        checkDirectory();
        final var current = Identity.read(directory.resolve(PACK));
        packIdentity.requireSame(current);
        // Failed allocation may still own a 0600 file; a sealed pack must remain exactly 0400.
        current.requireFile(uid, packPermissions);
    }

    private void closeHandles() {
        for (final var handle : new FileChannel[] {packHandle, directoryHandle, rootHandle}) {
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

    private static void canonical(final Path root) throws IOException {
        if (!root.isAbsolute() || !root.equals(root.normalize()) || !root.equals(root.toRealPath())) {
            throw new IOException("A canonical absolute private root is required");
        }
        Path current = root.getRoot();
        for (final var component : root) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Symlink ancestry is forbidden");
            }
        }
    }

    private record Identity(long device, long inode, long uid, int mode, int links) {
        private static Identity read(final Path path) throws IOException {
            try {
                final var attrs = Files.readAttributes(path, "unix:dev,ino,uid,mode,nlink", NOFOLLOW_LINKS);
                return new Identity(
                        ((Number) attrs.get("dev")).longValue(),
                        ((Number) attrs.get("ino")).longValue(),
                        ((Number) attrs.get("uid")).longValue(),
                        ((Number) attrs.get("mode")).intValue(),
                        ((Number) attrs.get("nlink")).intValue());
            } catch (final UnsupportedOperationException | IllegalArgumentException failure) {
                throw new IOException("POSIX inode identity is required", failure);
            }
        }

        private void requireSame(final Identity current) throws IOException {
            if (device != current.device || inode != current.inode) {
                throw new IOException("Quarantine identity changed; cleanup pending");
            }
        }

        private void requireDirectory(final long owner) throws IOException {
            if (uid != owner || (mode & 0177777) != 0040700) {
                throw new IOException("Current-user-owned POSIX 0700 directory required");
            }
        }

        private void requireFile(final long owner, final int permissions) throws IOException {
            if (uid != owner || links != 1 || (mode & 0177777) != (0100000 | permissions)) {
                throw new IOException("Private unaliased regular pack file required");
            }
        }
    }
}
