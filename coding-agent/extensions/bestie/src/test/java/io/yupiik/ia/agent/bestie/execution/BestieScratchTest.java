/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxHelperConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxMacOsConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxNetworkConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixConfiguration;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieScratchTest {
    @TempDir
    Path directory;

    @BeforeEach
    void posix() throws Exception {
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        directory = directory.toRealPath();
    }

    @Test
    void provisionsAndReusesPrivateRootWithoutChangingItsContents() throws Exception {
        final var root = directory.resolve("custom/attempts");
        final var scratch = scratch(root);
        assertFalse(Files.exists(root));
        assertEquals(root, scratch.initialize());
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(root));
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(root.getParent()));
        final var marker = Files.writeString(root.resolve("retained"), "keep");
        assertEquals(root, scratch(root).initialize());
        assertEquals("keep", Files.readString(marker));
    }

    @Test
    void concurrentControllersCreateUniquePrivateScopes() throws Exception {
        final var root = directory.resolve("new-parent/scratch");
        final var scopes = new HashSet<Path>();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var results = new ArrayList<Future<Path>>();
            for (int i = 0; i < 32; i++) {
                results.add(executor.submit(() -> scratch(root).createScope()));
            }
            for (final var result : results) {
                final var scope = result.get();
                assertTrue(scopes.add(scope));
                assertEquals(root, scope.getParent());
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(scope));
            }
        }
        assertEquals(32, scopes.size());
    }

    @Test
    void refusesUnsafeModesWithoutRepairingThem() throws Exception {
        final var root = Files.createDirectory(directory.resolve("unsafe"));
        for (final var mode : List.of("rwxr-xr-x", "rwx------", "r-x------", "rwx--x---", "rwx----w-")) {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString(mode));
            if ("rwx------".equals(mode)) {
                assertEquals(root, scratch(root).initialize());
            } else {
                assertThrows(IllegalStateException.class, () -> scratch(root).initialize());
            }
            assertEquals(PosixFilePermissions.fromString(mode), Files.getPosixFilePermissions(root));
        }
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
    }

    @Test
    void refusesFilesSymlinksAndSymlinkAncestors() throws Exception {
        final var file = Files.writeString(directory.resolve("file"), "unchanged");
        assertThrows(IllegalStateException.class, () -> scratch(file).initialize());
        assertThrows(
                IllegalStateException.class,
                () -> scratch(file.resolve("child")).initialize());
        final var target = Files.createDirectory(directory.resolve("target"));
        final var link = Files.createSymbolicLink(directory.resolve("link"), target);
        assertThrows(IllegalStateException.class, () -> scratch(link).initialize());
        assertThrows(
                IllegalStateException.class,
                () -> scratch(link.resolve("child")).initialize());
        assertFalse(Files.exists(target.resolve("child")));
        final var broken = Files.createSymbolicLink(directory.resolve("broken"), directory.resolve("absent"));
        assertThrows(IllegalStateException.class, () -> scratch(broken).initialize());
        assertEquals("unchanged", Files.readString(file));
    }

    @Test
    void refusesNonNormalizedPaths() {
        for (final var path : List.of(Path.of("relative"), directory.resolve("nested/../scratch"))) {
            assertThrows(IllegalArgumentException.class, () -> scratch(path), path.toString());
        }
    }

    @Test
    void refusesSharedRoots() throws Exception {
        final var output = directory.resolve("shared-roots.log");
        final var child = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-Djava.io.tmpdir=" + directory,
                        "-cp",
                        System.getProperty("java.class.path"),
                        SharedRootsCheck.class.getName(),
                        directory.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS), "Shared root check did not exit");
            assertEquals(0, child.exitValue(), Files.readString(output));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void scopesAreSelectedBeforeSandboxExpansionAndDoNotGrantSiblings() throws Exception {
        final var scratch = scratch(directory.resolve("scratch"));
        final var sibling = scratch.createScope();
        final var workdir = Files.createDirectory(directory.resolve("project"));
        final var permissions = new PermissionService(workdir) {};
        final var configuration = new SandboxConfiguration(
                true,
                new SandboxHelperConfiguration("unused-helper"),
                new SandboxFilesystemConfiguration(List.of("${tempdir}"), List.of("${tempdir}"), List.of(), List.of()),
                new SandboxNetworkConfiguration(List.of()),
                List.of(),
                new SandboxMacOsConfiguration(false),
                new SandboxEnvironmentConfiguration(List.of(), Map.of()),
                new SandboxUnixConfiguration(List.of()));
        try (final var sandbox = scratch.createSandbox(configuration, workdir, workdir, permissions)) {
            final var scope = sandbox.tempDir();
            assertTrue(Files.isDirectory(scope));
            assertFalse(scope.equals(sibling));
            sandbox.requireRead(scope.resolve("future-file"));
            sandbox.requireWrite(scope.resolve("future-file"));
            assertThrows(SecurityException.class, () -> sandbox.requireRead(sibling));
            assertThrows(SecurityException.class, () -> sandbox.requireWrite(sibling));
            assertThrows(SecurityException.class, () -> sandbox.requireRead(scope.getParent()));
            assertThrows(SecurityException.class, () -> sandbox.requireWrite(scope.getParent()));
            assertTrue(SessionSandbox.tempDirFor(workdir).startsWith(Path.of("/tmp/yca-work")));
        }
    }

    private static BestieScratch scratch(final Path root) {
        return new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(root.toString())));
    }

    private static final class SharedRootsCheck {
        public static void main(final String[] args) {
            final var temp = Path.of(args[0]);
            final var shared = temp.resolve("yca-work");
            for (final var path : List.of(shared, shared.resolve("task"), temp, temp.getRoot())) {
                assertThrows(IllegalArgumentException.class, () -> scratch(path), path.toString());
            }
        }
    }
}
