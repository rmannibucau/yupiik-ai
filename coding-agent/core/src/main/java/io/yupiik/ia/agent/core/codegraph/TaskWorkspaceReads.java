/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.codegraph;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.tools.ToolContext;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Descriptor-relative, read-only access for the scoped enrichment tools. No insecure provider fallback. */
public final class TaskWorkspaceReads {
    private final TaskSandboxPolicy policy;
    private final ToolContext context;

    public TaskWorkspaceReads(final TaskSandboxPolicy policy, final ToolContext context, final String tool) {
        if (!policy.workspace().equals(context.projectDir())
                || !policy.scopeId().equals(context.sessionId())
                || context.subagentId() != null
                || !policy.equals(context.sandbox().taskPolicy())
                || !context.sandbox().enabled()
                || !policy.tools().contains(tool)
                || (context.allowedTools() != null && !context.allowedTools().contains(tool))) {
            throw new SecurityException("Enrichment is bound to the admitted root task session");
        }
        this.policy = policy;
        this.context = context;
    }

    public void checkActive() {
        if (context.cancelled().getAsBoolean()
                || context.callCancelled().getAsBoolean()
                || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Task enrichment cancelled");
        }
    }

    public String read(final Path relative, final int limit) throws IOException {
        if (relative.isAbsolute()
                || relative.toString().isBlank()
                || !relative.normalize().equals(relative)
                || relative.startsWith("..")) {
            throw new IllegalArgumentException("Expected a normalized workspace-relative file");
        }
        final var file = policy.workspace().resolve(relative);
        return atDirectory(file.getParent(), dir -> read(dir, file, limit));
    }

    <T> T atDirectory(final Path directory, final DirectoryOperation<T> operation) throws IOException {
        requireRead(directory);
        try (final var root = Files.newDirectoryStream(directory.getRoot())) {
            if (!(root instanceof SecureDirectoryStream<Path> secure)) {
                throw new IOException("Secure task workspace reads are unsupported by this filesystem");
            }
            return descend(secure, directory, 0, operation);
        }
    }

    private <T> T descend(
            final SecureDirectoryStream<Path> current,
            final Path directory,
            final int index,
            final DirectoryOperation<T> operation)
            throws IOException {
        if (index == directory.getNameCount()) {
            return operation.apply(current);
        }
        try (final var next = current.newDirectoryStream(directory.getName(index), NOFOLLOW_LINKS)) {
            return descend(next, directory, index + 1, operation);
        }
    }

    void requireRead(final Path path) {
        checkActive();
        if (!path.startsWith(policy.workspace()) || !path.equals(path.normalize())) {
            throw new SecurityException("Enrichment read is outside the task workspace");
        }
        context.sandbox().requireRead(path);
    }

    String read(final SecureDirectoryStream<Path> parent, final Path file, final int limit) throws IOException {
        requireRead(file);
        final var name = file.getFileName();
        final var attributes = parent.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS)
                .readAttributes();
        if (!attributes.isRegularFile() || attributes.size() > limit) {
            throw new IOException("Expected a bounded regular workspace file");
        }
        try (final var channel = parent.newByteChannel(name, Set.of(StandardOpenOption.READ, NOFOLLOW_LINKS));
                final var stream = Channels.newInputStream(channel)) {
            final var bytes = stream.readNBytes(limit + 1);
            checkActive();
            if (bytes.length > limit) {
                throw new IOException("Workspace file exceeds byte limit");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    @FunctionalInterface
    interface DirectoryOperation<T> {
        T apply(SecureDirectoryStream<Path> directory) throws IOException;
    }
}
