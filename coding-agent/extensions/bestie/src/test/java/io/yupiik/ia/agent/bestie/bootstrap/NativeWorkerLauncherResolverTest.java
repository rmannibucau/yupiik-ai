/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NativeWorkerLauncherResolverTest {
    @TempDir
    private Path root;

    @Test
    void resolvesTheActualKernelExecutableWithoutLaunchingIt() throws Exception {
        final var resolved = NativeWorkerLauncherResolver.resolve(
                ProcessHandle.current().info().command(), Path.of("/proc/self/exe"));
        assertTrue(resolved.isAbsolute());
        assertEquals(resolved, resolved.toRealPath());
        assertTrue(Files.isSameFile(resolved, Path.of("/proc/self/exe")));
    }

    @Test
    void resolvesAnAliasToTheSameArtifactAndDoesNotCacheReplacedArtifacts() throws Exception {
        final var executable = executable("bestie with spaces");
        final var identity = Files.createSymbolicLink(root.resolve("self-exe"), executable);
        final var alias = Files.createSymbolicLink(root.resolve("alias"), executable);
        assertEquals(executable, NativeWorkerLauncherResolver.resolve(Optional.of(alias.toString()), identity));

        // Model an upgrade while the controller is still executing the old inode.
        final var running = root.resolve("running");
        Files.move(executable, running);
        Files.delete(identity);
        Files.createSymbolicLink(identity, running);
        executable("bestie with spaces");
        unsupported(Optional.of(alias.toString()), identity);
    }

    @Test
    void missingBlankRelativeAndMalformedCommandsCannotBecomePathSearches() throws Exception {
        final var identity = Files.createSymbolicLink(root.resolve("self-exe"), executable("bestie"));
        unsupported(Optional.empty(), identity);
        unsupported(Optional.of(" "), identity);
        unsupported(Optional.of("bestie"), identity);
        unsupported(Optional.of("bad\u0000path"), identity);
        unsupported(Optional.of(root.resolve("missing").toString()), identity);
    }

    @Test
    void missingDanglingAndNonLinkEvidenceCannotAuthorizeAnExecutable() throws Exception {
        final var executable = executable("bestie");
        final var command = Optional.of(executable.toString());
        unsupported(command, root.resolve("absent"));
        unsupported(command, Files.createSymbolicLink(root.resolve("dangling"), root.resolve("missing")));
        unsupported(command, executable);
        assertFalse(Files.exists(root.resolve("missing")));
    }

    @Test
    void aDifferentExecutableEvenWithIdenticalBytesIsNotTheRunningArtifact() throws Exception {
        final var executable = executable("bestie");
        final var other = executable("other-bestie");
        final var identity = Files.createSymbolicLink(root.resolve("self-exe"), other);
        unsupported(Optional.of(executable.toString()), identity);
    }

    @Test
    void deletedNonExecutableAndDirectoryArtifactsFailClosed() throws Exception {
        final var executable = executable("bestie");
        final var identity = Files.createSymbolicLink(root.resolve("self-exe"), executable);
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rw-------"));
        unsupported(Optional.of(executable.toString()), identity);
        Files.delete(executable);
        unsupported(Optional.of(executable.toString()), identity);
        Files.createDirectory(executable);
        unsupported(Optional.of(executable.toString()), identity);
    }

    private Path executable(final String name) throws Exception {
        final var executable = Files.writeString(root.resolve(name), "fixture executable, never invoked");
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        return executable;
    }

    private void unsupported(final Optional<String> command, final Path identity) {
        final var failure = assertThrows(
                IllegalStateException.class, () -> NativeWorkerLauncherResolver.resolve(command, identity));
        assertEquals(
                "unsupported-capability: native worker launch requires a verified current executable",
                failure.getMessage());
        assertFalse(failure.getMessage().contains(root.toString()));
    }
}
