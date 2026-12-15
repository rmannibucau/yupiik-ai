/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;

/** Validates OS evidence of the running artifact, never an executable name from PATH or configuration. */
public final class NativeWorkerLauncherResolver {
    private NativeWorkerLauncherResolver() {}

    /**
     * Both inputs must be trusted current-process evidence. The controller supplies ProcessHandle's command and
     * Linux's kernel-owned /proc/self/exe link, not owner/task configuration. Missing evidence is unsupported.
     * Resolution is deliberately performed at each explicit launch, not at image build time or safe inspection.
     */
    public static Path resolve(final Optional<String> currentCommand, final Path executableIdentity) {
        try {
            if (currentCommand.isEmpty() || currentCommand.orElseThrow().isBlank()) {
                throw new IOException("Missing current executable command");
            }
            final var command = Path.of(currentCommand.orElseThrow());
            if (!command.isAbsolute() || !Files.isSymbolicLink(executableIdentity)) {
                throw new IOException("Missing absolute command or kernel executable link");
            }
            final var executable = command.toRealPath();
            final var commandAttributes = Files.readAttributes(executable, BasicFileAttributes.class);
            final var runningAttributes = Files.readAttributes(executableIdentity, BasicFileAttributes.class);
            if (!commandAttributes.isRegularFile()
                    || !Files.isExecutable(executable)
                    || commandAttributes.fileKey() == null
                    || !commandAttributes.fileKey().equals(runningAttributes.fileKey())
                    || !Files.isSameFile(executable, executableIdentity)) {
                throw new IOException("Current executable identity mismatch");
            }
            return executable;
        } catch (final IOException | RuntimeException failure) {
            // Do not disclose OS paths or accept an unverified JVM/host fallback.
            throw new IllegalStateException(
                    "unsupported-capability: native worker launch requires a verified current executable");
        }
    }
}
