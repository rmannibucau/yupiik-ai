/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import com.sun.security.auth.module.UnixSystem;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** Linux/POSIX only. The account and its private directory are trusted, never task-writable. */
public final class VaultFiles {
    private static final long UID = new UnixSystem().getUid();
    private static final ReentrantLock[] WRITERS = new ReentrantLock[64];

    static {
        Arrays.setAll(WRITERS, ignored -> new ReentrantLock());
    }

    private final Path directory;
    private final Object identity;

    public VaultFiles(final Path directory) throws IOException {
        this.directory = absolute(directory);
        checkDirectory(this.directory);
        identity = key(this.directory);
    }

    public void verify() throws IOException {
        checkDirectory(directory);
        if (!identity.equals(key(directory))) {
            throw new IOException("Private directory identity changed");
        }
    }

    /** Password files must already be supplied by trusted systemd setup, never created here. */
    public static byte[] credential(final Path path, final int limit) throws IOException {
        absolute(path);
        checkDirectory(path.getParent(), true);
        return readPrivate(path, limit, true);
    }

    public byte[] read(final String name, final int limit) throws IOException {
        verify();
        return readPrivate(resolve(name), limit, false);
    }

    public boolean exists(final String name) throws IOException {
        verify();
        return Files.exists(resolve(name), LinkOption.NOFOLLOW_LINKS);
    }

    public Object vaultIdentity() throws IOException {
        verify();
        final var path = resolve("vault.p12");
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        checkFile(path, false);
        return Files.readAttributes(path, "unix:ino,dev,ctime,size,lastModifiedTime", LinkOption.NOFOLLOW_LINKS);
    }

    /** Must run under writeLocked before a mutation; crash remnants are encrypted, never backups. */
    public void cleanPending() throws IOException {
        verify();
        try (final var paths = Files.newDirectoryStream(directory, ".vault-*.pending")) {
            int count = 0;
            for (final var path : paths) {
                if (++count > 32) {
                    throw new IOException("Vault cleanup pending: too many remnants");
                }
                checkFile(path, false);
                Files.delete(path);
            }
        }
        // Even if a previous delete lost its fsync acknowledgement, sync before acknowledging removal.
        sync();
    }

    public void replace(final String name, final byte[] data) throws IOException {
        verify();
        final var target = resolve(name);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            checkFile(target, false);
        }
        final var temporary = Files.createTempFile(
                directory,
                ".vault-",
                ".pending",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (final var channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                final var buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            verify();
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            sync();
        } finally {
            if (Files.deleteIfExists(temporary)) {
                sync();
            }
        }
    }

    /** Stable lock file must never be removed. Lock ordering: vault instance, JVM stripe, OS lock. */
    public void writeLocked(final IOAction action) throws Exception {
        final var local = WRITERS[Math.floorMod(directory.hashCode(), WRITERS.length)];
        local.lock();
        try {
            verify();
            final var path = resolve("vault.lock");
            try {
                Files.createFile(
                        path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } catch (final FileAlreadyExistsException existing) {
                // Validate below; never truncate or replace the fence.
            }
            sync();
            checkFile(path, false);
            final var before = key(path);
            try (final var channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    final var lock = channel.lock()) {
                verify();
                checkFile(path, false);
                if (!before.equals(key(path)) || !lock.isValid()) {
                    throw new IOException("Vault fence changed");
                }
                action.run();
                if (!before.equals(key(path)) || !lock.isValid()) {
                    throw new IOException("Vault fence changed");
                }
            }
        } finally {
            local.unlock();
        }
    }

    @FunctionalInterface
    public interface IOAction {
        void run() throws Exception;
    }

    private Path resolve(final String name) {
        if (!name.equals("vault.p12") && !name.equals("vault.lock")) {
            throw new IllegalArgumentException("Invalid vault artifact");
        }
        return directory.resolve(name);
    }

    private void sync() throws IOException {
        try (final var channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static byte[] readPrivate(final Path path, final int limit, final boolean credential) throws IOException {
        if (limit < 1 || limit > 16 * 1024 * 1024) {
            throw new IOException("Invalid private file limit");
        }
        checkFile(path, credential);
        final var before = fileIdentity(path);
        final var buffer = ByteBuffer.allocate(limit + 1);
        try {
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                    // Read at most limit + 1 even if a file grows.
                }
                checkFile(path, credential);
                if (!before.equals(fileIdentity(path)) || buffer.position() > limit) {
                    throw new IOException("Private file changed or exceeded limit");
                }
                return Arrays.copyOf(buffer.array(), buffer.position());
            }
        } finally {
            Arrays.fill(buffer.array(), (byte) 0);
        }
    }

    private static Path absolute(final Path path) {
        Objects.requireNonNull(path);
        if (!path.isAbsolute() || !path.equals(path.normalize())) {
            throw new IllegalArgumentException("Expected absolute normalized private path");
        }
        return path;
    }

    private static Object fileIdentity(final Path path) throws IOException {
        return Files.readAttributes(path, "unix:ino,dev,ctime,size,lastModifiedTime", LinkOption.NOFOLLOW_LINKS);
    }

    private static Object key(final Path path) throws IOException {
        return Objects.requireNonNull(Files.readAttributes(path, "unix:ino,dev", LinkOption.NOFOLLOW_LINKS));
    }

    private static void checkDirectory(final Path path) throws IOException {
        checkDirectory(path, false);
    }

    private static void checkDirectory(final Path path, final boolean credential) throws IOException {
        absolute(path);
        for (var current = path; current != null; current = current.getParent()) {
            final var attrs = Files.readAttributes(current, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS);
            final var uid = ((Number) attrs.get("uid")).longValue();
            final var mode = ((Number) attrs.get("mode")).intValue();
            if ((mode & 0170000) != 0040000 || (uid != UID && uid != 0)) {
                throw new IOException("Unsafe private path owner or type");
            }
            if (current.equals(path)) {
                if (uid != UID || ((mode & 07777) != 0700 && !(credential && (mode & 07777) == 0500))) {
                    throw new IOException("Private directory must be owner-only");
                }
            } else if ((mode & 0022) != 0 && !(uid == 0 && (mode & 01000) != 0)) {
                throw new IOException("Writable private path ancestor");
            }
        }
    }

    private static void checkFile(final Path path, final boolean credential) throws IOException {
        final var attrs = Files.readAttributes(path, "unix:uid,mode,nlink", LinkOption.NOFOLLOW_LINKS);
        final var mode = ((Number) attrs.get("mode")).intValue();
        final var permissions = mode & 07777;
        if (((Number) attrs.get("uid")).longValue() != UID
                || ((Number) attrs.get("nlink")).longValue() != 1
                || (mode & 0170000) != 0100000
                || (permissions != 0600 && !(credential && permissions == 0400))) {
            throw new IOException("Unsafe private file");
        }
    }
}
