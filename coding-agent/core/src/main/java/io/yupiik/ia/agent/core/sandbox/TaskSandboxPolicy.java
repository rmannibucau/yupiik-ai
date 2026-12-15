/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Immutable task ceiling. Null restriction fields inherit; empty collections grant nothing.
 * Filesystem layers are conjunctive, never a string-prefix approximation of glob intersection.
 * Scratch is controller-provisioned, scope-local authority, still subject to every hard denial.
 */
public record TaskSandboxPolicy(
        String scopeId,
        AgentMode mode,
        Path taskDirectory,
        Path workspace,
        Path scratch,
        Set<String> tools,
        List<SandboxFilesystemConfiguration> filesystem,
        List<String> allowedDomains,
        boolean repositoryControl,
        List<SandboxCredentialGrant> credentials,
        SandboxCredentialResolver credentialResolver,
        TaskGitCapability git,
        Path privateTaskHome) {
    public TaskSandboxPolicy(
            final String scopeId,
            final AgentMode mode,
            final Path taskDirectory,
            final Path workspace,
            final Path scratch,
            final Set<String> tools,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> allowedDomains,
            final boolean repositoryControl,
            final List<SandboxCredentialGrant> credentials,
            final SandboxCredentialResolver credentialResolver,
            final TaskGitCapability git) {
        this(
                scopeId,
                mode,
                taskDirectory,
                workspace,
                scratch,
                tools,
                filesystem,
                allowedDomains,
                repositoryControl,
                credentials,
                credentialResolver,
                git,
                null);
    }

    public TaskSandboxPolicy(
            final String scopeId,
            final AgentMode mode,
            final Path taskDirectory,
            final Path workspace,
            final Path scratch,
            final Set<String> tools,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> allowedDomains,
            final boolean repositoryControl) {
        this(
                scopeId,
                mode,
                taskDirectory,
                workspace,
                scratch,
                tools,
                filesystem,
                allowedDomains,
                repositoryControl,
                List.of(),
                SandboxCredentialResolver.DENY,
                null);
    }

    public TaskSandboxPolicy {
        if (git != null && (!git.session().equals(scopeId) || !tools.contains("bash") || mode == AgentMode.PLAN)) {
            throw new SecurityException("Private Git capability requires its exact BUILD root session");
        }
        credentials = List.copyOf(credentials);
        Objects.requireNonNull(credentialResolver, "credentialResolver");
        if (credentials.stream().anyMatch(grant -> grant.exactArgv() != null)
                && credentials.stream()
                                .map(grant -> grant.exactArgv())
                                .distinct()
                                .count()
                        != 1) {
            throw new IllegalArgumentException("All credentials in an exact command scope must share the same argv");
        }
        if (credentials.size() > 32
                || credentials.stream()
                                .map(grant -> grant.reference())
                                .distinct()
                                .count()
                        != credentials.size()
                || credentials.stream()
                                .map(grant -> grant.environment())
                                .distinct()
                                .count()
                        != credentials.size()
                || (!credentials.isEmpty() && !tools.contains("bash"))) {
            throw new IllegalArgumentException("Credential grants require distinct bounded command bindings");
        }
        Objects.requireNonNull(scopeId, "scopeId");
        Objects.requireNonNull(mode, "mode");
        if (privateTaskHome != null
                && (!privateTaskHome.equals(SandboxPaths.canonical(privateTaskHome))
                        || !taskDirectory.startsWith(privateTaskHome)
                        || privateTaskHome.startsWith(workspace))) {
            throw new IllegalArgumentException("Invalid private home for composed task filesystem");
        }
        if (scopeId.isBlank()) {
            throw new IllegalArgumentException("Empty task scope identity");
        }
        for (final var path : List.of(taskDirectory, workspace, scratch)) {
            if (!path.isAbsolute()
                    || !path.equals(path.normalize())
                    || !SandboxPaths.canonical(path).equals(path)) {
                throw new IllegalArgumentException("Task anchors must be absolute, normalized and canonical: " + path);
            }
            try {
                if (!Files.isDirectory(workspace, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isDirectory(taskDirectory, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isDirectory(scratch, LinkOption.NOFOLLOW_LINKS)
                        || !Files.getOwner(scratch).equals(Files.getOwner(Path.of(System.getProperty("user.home"))))
                        || !Files.getPosixFilePermissions(scratch)
                                .equals(PosixFilePermissions.fromString("rwx------"))) {
                    throw new IllegalArgumentException(
                            "Task workspace/directory and private mode-0700 scratch must be provisioned before policy expansion");
                }
            } catch (final IOException | UnsupportedOperationException error) {
                throw new IllegalArgumentException(
                        "Cannot validate provisioned private task scratch: " + scratch, error);
            }
            for (final var anchor : List.of(workspace, taskDirectory)) {
                if (anchor.startsWith(scratch.getParent())
                        || scratch.getParent().startsWith(anchor)) {
                    throw new IllegalArgumentException(
                            "Task anchors must not expose the scratch parent or sibling scopes: " + anchor);
                }
            }
        }
        tools = Set.copyOf(tools);
        filesystem = filesystem.stream()
                .map(fs -> new SandboxFilesystemConfiguration(
                        freeze(fs.allowRead()), freeze(fs.allowWrite()), freeze(fs.denyRead()), freeze(fs.denyWrite())))
                .toList();
        allowedDomains = List.copyOf(allowedDomains);
        new SandboxDestinations(allowedDomains);
    }

    public List<String> credentialCommand() {
        return credentials.isEmpty() ? null : credentials.getFirst().exactArgv();
    }

    private static List<String> freeze(final List<String> rules) {
        return rules == null ? null : List.copyOf(rules);
    }
}
