/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.attribute.PosixFilePermission.GROUP_WRITE;
import static java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/** Filesystem policy for {@code <bestie-home>/tasks/<task-id>}, not the separate per-attempt scratch scopes. */
public final class BestieTaskDirectories {
    private static final Set<PosixFilePermission> PRIVATE = Set.copyOf(PosixFilePermissions.fromString("rwx------"));

    private BestieTaskDirectories() {}

    /** Read-only; a missing root is reported as {@link java.nio.file.NoSuchFileException}. */
    public static Path validateTaskRoot(final Path root) throws IOException {
        final var attributes = ownedDirectory(root);
        if (attributes.permissions().contains(OTHERS_WRITE)
                || (attributes.permissions().contains(GROUP_WRITE)
                        && !ownedDirectory(root.getParent()).permissions().equals(PRIVATE))) {
            // Legacy group-writable task containers are only safe behind a private Bestie home.
            throw new IOException("Unsafe Bestie task root");
        }
        return root;
    }

    /** Read-only; an existing task scratch directory must be canonical, owner-owned and mode 0700. */
    public static Path validateScratch(final Path scratch) throws IOException {
        if (!ownedDirectory(scratch).permissions().equals(PRIVATE)) {
            throw new IOException("Bestie task scratch must have mode 0700");
        }
        return scratch;
    }

    static Path provisionTaskRoot(final Path root) throws IOException {
        createPrivateDirectory(root);
        return validateTaskRoot(root);
    }

    static Path provisionScratch(final Path scratch) throws IOException {
        createPrivateDirectory(scratch);
        return validateScratch(scratch);
    }

    private static PosixFileAttributes ownedDirectory(final Path directory) throws IOException {
        if (!directory.isAbsolute() || !directory.equals(directory.normalize()) || directory.getParent() == null) {
            throw new IOException("Invalid Bestie task directory path");
        }
        final var attributes = Files.readAttributes(directory, PosixFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isDirectory()
                || !directory.toRealPath().equals(directory)
                || !attributes.owner().equals(Files.getOwner(Path.of(System.getProperty("user.home"))))) {
            throw new IOException("Bestie task directories must be canonical and owned by the current user");
        }
        return attributes;
    }

    private static void createPrivateDirectory(final Path directory) throws IOException {
        final var parent = directory.getParent();
        if (!directory.isAbsolute()
                || !directory.equals(directory.normalize())
                || parent == null
                || !parent.toRealPath().equals(parent)) {
            throw new IOException("Bestie task directory parent must be canonical and provisioned");
        }
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PRIVATE));
        } catch (final FileAlreadyExistsException ignored) {
            // Validate existing entries (including concurrent creation); never repair them.
        }
    }
}
