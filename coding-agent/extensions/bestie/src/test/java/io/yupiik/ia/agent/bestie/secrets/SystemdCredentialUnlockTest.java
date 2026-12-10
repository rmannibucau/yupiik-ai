/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SystemdCredentialUnlockTest {
    @Test
    void actualFileBackendReacquiresWithoutPromptAndDoesNotTrim(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root, "credentials");
        final var path = privateFile(directory, "password", "synthetic-password\n".getBytes(StandardCharsets.UTF_8));
        final var backend = new SystemdCredentialUnlock(path);
        final var policy = new VaultUnlock.Policy(false);
        final var one = backend.acquire(policy, VaultUnlock.Purpose.UNLOCK)
                .toCompletableFuture()
                .join();
        assertArrayEquals("synthetic-password\n".toCharArray(), one);
        Arrays.fill(one, '\0');
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("r--------"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        final var two = backend.acquire(policy, VaultUnlock.Purpose.PERSIST)
                .toCompletableFuture()
                .join();
        assertArrayEquals("synthetic-password\n".toCharArray(), two);
        assertNotSame(one, two);
        Arrays.fill(two, '\0');
        final var home = privateDirectory(root, "vault");
        try (final var vault = new Pkcs12Vault(home, backend, policy, () -> {})) {
            final var management = vault.management();
            management.put(
                    "S", "synthetic-value".toCharArray(), management.list().revision());
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            Files.delete(path);
            final var entry = management.list().entries().getFirst();
            vault.authorizedUse((name, revision) -> {})
                    .use(
                            entry.name(),
                            entry.revision(),
                            chars -> assertArrayEquals("synthetic-value".toCharArray(), chars));
            assertThrows(
                    Exception.class,
                    () -> management.remove("S", management.list().revision()));
            vault.lock();
            assertThrows(Exception.class, () -> management.list());
        }
    }

    @Test
    void missingEmptyOversizedMalformedAndUnsafePathsFailClosed(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root, "credentials");
        final var path = directory.resolve("password");
        final var backend = new SystemdCredentialUnlock(path);
        denied(backend);
        privateFile(directory, "password", new byte[0]);
        denied(backend);
        Files.write(path, new byte[SystemdCredentialUnlock.MAX_BYTES + 1]);
        denied(backend);
        Files.write(path, new byte[] {(byte) 0xc3, (byte) 0x28});
        denied(backend);
        Files.writeString(path, "synthetic");
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
        denied(backend);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        final var link = directory.resolve("hardlink");
        Files.createLink(link, path);
        denied(backend);
        Files.delete(link);
        Files.move(path, directory.resolve("actual"));
        Files.createSymbolicLink(path, directory.resolve("actual"));
        denied(backend);
        Files.delete(path);
        Files.move(directory.resolve("actual"), path);
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-x---"));
        denied(backend);
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Files.createSymbolicLink(root.resolve("alias"), directory);
        denied(new SystemdCredentialUnlock(root.resolve("alias/password")));
        assertThrows(IllegalArgumentException.class, () -> new SystemdCredentialUnlock(Path.of("relative")));
        assertThrows(
                IllegalArgumentException.class, () -> new SystemdCredentialUnlock(directory.resolve("../password")));
    }

    @Test
    void fileAndDirectoryReplacementsAndUnsafeFenceCannotWeakenVault(@TempDir final Path root) throws Exception {
        final var home = privateDirectory(root, "home");
        final var files = new VaultFiles(home);
        files.writeLocked(() -> files.replace("vault.p12", new byte[] {1, 2, 3}));
        Files.setPosixFilePermissions(home.resolve("vault.p12"), PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(Exception.class, () -> files.replace("vault.p12", new byte[] {4}));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(home.resolve("vault.p12")));
        Files.setPosixFilePermissions(home.resolve("vault.p12"), PosixFilePermissions.fromString("rw-------"));
        Files.delete(home.resolve("vault.lock"));
        Files.createSymbolicLink(home.resolve("vault.lock"), home.resolve("vault.p12"));
        assertThrows(Exception.class, () -> files.writeLocked(() -> fail("Unsafe fence admitted")));
        Files.move(home, root.resolve("old"));
        privateDirectory(root, "home");
        assertThrows(Exception.class, files::verify);
    }

    private static void denied(final VaultUnlock backend) {
        final CompletionStage<char[]> result =
                backend.acquire(new VaultUnlock.Policy(false), VaultUnlock.Purpose.UNLOCK);
        final var failure =
                assertThrows(Exception.class, () -> result.toCompletableFuture().join());
        assertFalse(failure.toString().contains("synthetic"));
    }

    private static Path privateDirectory(final Path root, final String name) throws Exception {
        return Files.createDirectory(
                root.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static Path privateFile(final Path root, final String name, final byte[] value) throws Exception {
        final var path = Files.createFile(
                root.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        return Files.write(path, value);
    }
}
