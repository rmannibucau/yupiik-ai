/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Controller-owned scratch. Scope directories must be selected before constructing a sandbox. */
@DefaultScoped
public final class BestieScratch {
    private static final Path ORDINARY_ROOT =
            Path.of(System.getProperty("java.io.tmpdir", "/tmp")).resolve("yca-work");

    private final Path root;

    public BestieScratch(final BestieConfiguration configuration) {
        root = Path.of(Objects.requireNonNull(configuration.execution().tempRoot(), "bestie.execution.tempRoot"));
        if (!root.isAbsolute()
                || !root.equals(root.normalize())
                || root.startsWith(ORDINARY_ROOT)
                || ORDINARY_ROOT.startsWith(root)) {
            throw new IllegalArgumentException("Bestie scratch root must be absolute, normalized and separate from "
                    + ORDINARY_ROOT + ": " + root);
        }
    }

    /** Idempotent, including concurrent controller starts. Never repairs an unsafe existing directory. */
    public Path initialize() {
        try {
            final var owner = Files.getOwner(Path.of(System.getProperty("user.home")));
            createRoot(root, owner);
            return root;
        } catch (final IOException | UnsupportedOperationException error) {
            throw new IllegalStateException(
                    "Cannot provision private Bestie scratch root " + root
                            + "; require a non-symlink, current-user-owned POSIX directory with mode 0700",
                    error);
        }
    }

    /** Creates a fresh attempt/child directory, never a workdir-derived shared directory. */
    public Path createScope() {
        initialize();
        try {
            return Files.createTempDirectory(
                    root, "scope-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (final IOException | UnsupportedOperationException error) {
            throw new IllegalStateException("Cannot create private Bestie scratch scope under " + root, error);
        }
    }

    /** Expands ${tempdir} only after allocating the private scope; never grants the shared root. */
    public SessionSandbox createSandbox(
            final SandboxConfiguration configuration,
            final Path workdir,
            final Path projectDir,
            final PermissionService permissions) {
        return new SessionSandbox(
                configuration,
                permissions,
                new TaskSandboxPolicy(
                        UUID.randomUUID().toString(),
                        permissions.mode(),
                        workdir,
                        projectDir,
                        createScope(),
                        Set.of(),
                        List.of(),
                        List.of(),
                        false));
    }

    private void createRoot(final Path directory, final UserPrincipal owner) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            final var parent = directory.getParent();
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                createRoot(parent, owner);
            }
            validateCanonical(parent);
            try {
                Files.createDirectory(
                        directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (final FileAlreadyExistsException alreadyCreated) {
                // Another controller can win creation; validate its result exactly as an existing root.
            }
        }
        validateCanonical(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS).equals(owner)
                || !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)
                        .equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("Unsafe Bestie scratch directory: " + directory);
        }
    }

    private void validateCanonical(final Path directory) throws IOException {
        if (!directory.toRealPath().equals(directory)) {
            throw new IOException("Bestie scratch paths must not contain symlinks: " + directory);
        }
    }
}
