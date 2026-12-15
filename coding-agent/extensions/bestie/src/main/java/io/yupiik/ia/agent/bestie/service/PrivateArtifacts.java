/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/** Private controller projections only; never use with a task-writable root. POSIX qualification required. */
public final class PrivateArtifacts {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private final Path root;

    public PrivateArtifacts(final Path root) {
        this.root = Objects.requireNonNull(root);
        if (!root.isAbsolute() || !root.equals(root.normalize())) {
            throw new IllegalArgumentException("Private artifact root must be absolute and normalized");
        }
    }

    public static String identifier(final String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new JournalException("invalid-definition", "Invalid artifact identifier");
        }
        return id;
    }

    /** Deterministic bounded opaque receipt key; does not expose a path, title or diagnostic detail. */
    public static String transactionKey(final String namespace, final String id) {
        identifier(namespace);
        identifier(id);
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest((namespace + ":" + id).getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    public void replace(final Path relative, final byte[] bytes) {
        try {
            final var target = resolve(relative);
            directory(target.getParent());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                regular(target);
                if (bytes.length <= 8 * 1024 * 1024
                        && Files.size(target) == bytes.length
                        && Arrays.equals(bytes, read(relative, bytes.length))) {
                    // A previous atomic replacement may have lost its acknowledgment before
                    // directory synchronization. Equal bytes alone are not a durability receipt.
                    try (final var channel =
                            FileChannel.open(target, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        channel.force(true);
                    }
                    sync(target.getParent());
                    return;
                }
            }
            final var temporary = Files.createTempFile(
                    target.getParent(),
                    "pending-",
                    ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                try (final var channel =
                        FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    final var buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) {
                        channel.write(buffer);
                    }
                    channel.force(true);
                }
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                sync(target.getParent());
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (final IOException error) {
            throw new JournalException("observability-failed", "Private artifact projection could not be persisted");
        }
    }

    public void delete(final Path relative) {
        try {
            final var target = resolve(relative);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            directory(target.getParent());
            regular(target);
            Files.delete(target);
            sync(target.getParent());
        } catch (final IOException error) {
            throw new JournalException("observability-failed", "Private artifact deletion is pending");
        }
    }

    /**
     * Serializes projection writers across processes. Caller must serialize same-JVM access and
     * handle reentrancy. The stable lock inode must never be replaced or deleted during cleanup.
     * Acquire before reading authority, never while holding a journal lock.
     */
    public void withWriterFence(final Path relative, final Runnable writer) {
        try {
            final var path = resolve(relative);
            directory(path.getParent());
            try {
                Files.createFile(
                        path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                sync(path.getParent());
            } catch (final FileAlreadyExistsException raced) {
                // A different process may have provisioned the stable fence inode.
            }
            regular(path);
            final var identity = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .fileKey();
            if (identity == null) {
                throw new IOException("Projection writer inode identity unavailable");
            }
            try (final var channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    final var fence = channel.lock()) {
                verifyFence(path, identity);
                writer.run();
                if (!fence.isValid()) {
                    throw new IOException("Projection writer fence lost");
                }
                verifyFence(path, identity);
            }
        } catch (final IOException error) {
            throw new JournalException("observability-failed", "Report projection writer fence is unavailable");
        }
    }

    private void verifyFence(final Path path, final Object identity) throws IOException {
        directory(path.getParent());
        regular(path);
        if (!identity.equals(Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                .fileKey())) {
            throw new IOException("Projection writer inode changed");
        }
    }
    /** Only controller-writable artifacts; not a safe snapshot API for a worker-writable directory. */
    public byte[] read(final Path relative, final int maxBytes) {
        if (maxBytes < 0 || maxBytes > 8 * 1024 * 1024) {
            throw new JournalException("invalid-definition", "Invalid artifact snapshot byte ceiling");
        }
        try {
            final var path = resolve(relative);
            directory(path.getParent());
            regular(path);
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                if (channel.size() > maxBytes) {
                    throw new IOException("Oversized artifact");
                }
                final var bytes = ByteBuffer.allocate(maxBytes + 1);
                while (bytes.hasRemaining() && channel.read(bytes) != -1) {
                    // Bounded snapshot of a controller-owned file; never an unbounded readAllBytes.
                }
                if (bytes.position() > maxBytes) {
                    throw new IOException("Oversized artifact");
                }
                return Arrays.copyOf(bytes.array(), bytes.position());
            }
        } catch (final IOException error) {
            throw new JournalException("not-ready", "Private artifact snapshot is unavailable");
        }
    }

    private Path resolve(final Path relative) throws IOException {
        if (relative.isAbsolute() || !relative.equals(relative.normalize()) || relative.startsWith("..")) {
            throw new JournalException("invalid-definition", "Invalid private artifact path");
        }
        directory(root);
        return root.resolve(relative);
    }

    private void directory(final Path path) throws IOException {
        if (path == null) {
            throw new IOException("Missing parent");
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            directory(path.getParent());
            try {
                Files.createDirectory(
                        path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (final FileAlreadyExistsException raced) {
                // Validate the directory provisioned by a concurrent private writer below.
            }
            sync(path.getParent());
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) {
            throw new IOException("Unsafe directory");
        }
        for (var parent = path.getParent(); parent != null; parent = parent.getParent()) {
            if (Files.isSymbolicLink(parent)) {
                throw new IOException("Unsafe ancestor");
            }
        }
        if (path.startsWith(root)) {
            if (!path.equals(root)) {
                directory(path.getParent());
            }
            final var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            if (permissions.stream()
                            .anyMatch(p ->
                                    p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))
                    || !Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)
                            .equals(path.getFileSystem()
                                    .getUserPrincipalLookupService()
                                    .lookupPrincipalByName(System.getProperty("user.name")))) {
                throw new IOException("Unsafe ownership or permissions");
            }
        }
    }

    private void regular(final Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(file)
                || ((Number) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() != 1
                || !Files.getOwner(file, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(root))
                || Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).stream()
                        .anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))) {
            throw new IOException("Unsafe file");
        }
    }

    private void sync(final Path directory) throws IOException {
        try (final var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
