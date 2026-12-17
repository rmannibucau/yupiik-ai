/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.secrets;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Revision metadata is not an unlock capability or a credential cache. */
public class Pkcs12VaultRevisionsTest {
    @TempDir
    Path root;

    @Test
    void repeatedMetadataIsOwnedImmutableAndNeverAcquires() throws Exception {
        final var calls = new AtomicInteger();
        final var checks = new AtomicInteger();
        final var allowed = new AtomicBoolean(true);
        try (final var vault = new Pkcs12Vault(
                directory(),
                (policy, purpose) -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture("synthetic".toCharArray());
                },
                new VaultUnlock.Policy(true),
                () -> {
                    checks.incrementAndGet();
                    if (!allowed.get()) {
                        throw new SecurityException();
                    }
                })) {
            assertThrows(SecurityException.class, vault::revisions);
            assertEquals(0, calls.get());
            vault.unlock().toCompletableFuture().join();
            final var empty = vault.revisions();
            assertEquals(Map.of(), empty.entries());
            vault.management().put("TOKEN", "synthetic-value".toCharArray(), empty.revision());
            final var snapshot = vault.revisions();
            final int acquisitions = calls.get();
            final int authorities = checks.get();
            for (int i = 0; i < 32; i++) {
                assertEquals(snapshot, vault.revisions());
            }
            assertEquals(acquisitions, calls.get());
            assertEquals(authorities + 64, checks.get());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> snapshot.entries().clear());
            final var source = new HashMap<>(snapshot.entries());
            final var copied = new Pkcs12Vault.Revisions(snapshot.revision(), source);
            source.clear();
            assertEquals(snapshot, copied);
            vault.management().put("OTHER", "other-value".toCharArray(), snapshot.revision());
            assertEquals(1, snapshot.entries().size());
            assertTrue(empty.entries().isEmpty());
            assertNotEquals(snapshot.revision(), vault.revisions().revision());
            assertEquals(
                    snapshot.entries().get("TOKEN"), vault.revisions().entries().get("TOKEN"));
            allowed.set(false);
            assertThrows(SecurityException.class, vault::revisions);
            assertEquals(acquisitions + 1, calls.get());
        }
    }

    @Test
    void rotationsAndDeleteRecreateAlwaysChangeIncarnationAndUseStillWipes() throws Exception {
        try (final var vault = vault(directory())) {
            vault.unlock().toCompletableFuture().join();
            put(vault, "first-value");
            final var first = vault.revisions();
            put(vault, "first-value");
            final var same = vault.revisions();
            assertNotEquals(first.entries().get("TOKEN"), same.entries().get("TOKEN"));
            denied(vault, first);
            put(vault, "different-value");
            final var different = vault.revisions();
            assertNotEquals(same.entries().get("TOKEN"), different.entries().get("TOKEN"));
            denied(vault, same);
            vault.management().remove("TOKEN", different.revision());
            assertFalse(vault.revisions().entries().containsKey("TOKEN"));
            denied(vault, different);
            put(vault, "first-value");
            final var recreated = vault.revisions();
            assertNotEquals(first.entries().get("TOKEN"), recreated.entries().get("TOKEN"));
            final var delivered = new AtomicReference<char[]>();
            vault.authorizedUse((name, revision) -> {})
                    .use("TOKEN", recreated.entries().get("TOKEN"), chars -> {
                        assertEquals("first-value", new String(chars));
                        delivered.set(chars);
                    });
            assertArrayEquals(new char[delivered.get().length], delivered.get());
        }
    }

    @Test
    void finalAuthorityCanDenyAfterInitialAdmissionWithoutDeliveringValue() throws Exception {
        try (final var vault = vault(directory())) {
            vault.unlock().toCompletableFuture().join();
            put(vault, "first-value");
            final var calls = new AtomicInteger();
            assertThrows(
                    SecurityException.class,
                    () -> vault.authorizedUse((name, revision) -> {
                                if (calls.incrementAndGet() == 2) {
                                    throw new SecurityException();
                                }
                            })
                            .use("TOKEN", vault.revisions().entries().get("TOKEN"), chars -> fail("Revoked")));
            assertEquals(2, calls.get());
        }
    }

    @Test
    @Timeout(30)
    void crossJvmRotationInvalidatesWithoutReacquiringAndRequiresExplicitUnlock() throws Exception {
        final var directory = directory();
        final var calls = new AtomicInteger();
        try (final var vault = new Pkcs12Vault(
                directory,
                (policy, purpose) -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture("synthetic".toCharArray());
                },
                new VaultUnlock.Policy(false),
                () -> {})) {
            vault.unlock().toCompletableFuture().join();
            put(vault, "first-value");
            final var previous = vault.revisions();
            final int before = calls.get();
            final var output = root.resolve("rotation.log");
            final var process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-XX:ActiveProcessorCount=2",
                            "-cp",
                            System.getProperty("java.class.path"),
                            Rotation.class.getName(),
                            directory.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                assertEquals(0, process.waitFor(), () -> "Rotation failed: " + output);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly().waitFor();
                }
            }
            assertThrows(SecurityException.class, vault::revisions);
            assertFalse(vault.isUnlocked());
            assertThrows(SecurityException.class, vault::revisions);
            assertEquals(before, calls.get());
            vault.unlock().toCompletableFuture().join();
            assertNotEquals(
                    previous.entries().get("TOKEN"), vault.revisions().entries().get("TOKEN"));
            denied(vault, previous);
        }
    }

    public static final class Rotation {
        public static void main(final String[] args) throws Exception {
            try (final var vault = vault(Path.of(args[0]))) {
                vault.unlock().toCompletableFuture().join();
                put(vault, "first-value");
            }
        }
    }

    public enum Change {
        INODE,
        METADATA,
        PERMISSIONS,
        SYMLINK,
        HARDLINK,
        DIRECTORY_REMOVAL,
        DIRECTORY_REPLACEMENT,
        DIRECTORY_PERMISSIONS,
        FILE_REMOVAL
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void unsafeOrStaleStateCannotResurrectAfterRestoringPath(final Change change) throws Exception {
        final var directory = directory();
        try (final var vault = vault(directory)) {
            vault.unlock().toCompletableFuture().join();
            put(vault, "first-value");
            final var file = directory.resolve("vault.p12");
            final var saved = root.resolve("saved");
            final var timestamp = Files.getLastModifiedTime(file);
            switch (change) {
                case INODE -> {
                    Files.copy(file, saved, StandardCopyOption.COPY_ATTRIBUTES);
                    Files.move(saved, file, StandardCopyOption.REPLACE_EXISTING);
                }
                case METADATA -> Files.setLastModifiedTime(file, FileTime.fromMillis(timestamp.toMillis() - 1000));
                case PERMISSIONS -> Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
                case SYMLINK -> {
                    Files.move(file, saved);
                    Files.createSymbolicLink(file, saved);
                }
                case HARDLINK -> Files.createLink(saved, file);
                case DIRECTORY_REMOVAL -> Files.move(directory, saved);
                case DIRECTORY_REPLACEMENT -> {
                    Files.move(directory, saved);
                    Files.createDirectory(
                            directory,
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                }
                case DIRECTORY_PERMISSIONS ->
                    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-x---"));
                case FILE_REMOVAL -> Files.move(file, saved);
            }
            assertThrows(SecurityException.class, vault::revisions);
            assertFalse(vault.isUnlocked());
            switch (change) {
                case METADATA -> Files.setLastModifiedTime(file, timestamp);
                case PERMISSIONS -> Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                case SYMLINK -> {
                    Files.delete(file);
                    Files.move(saved, file);
                }
                case HARDLINK -> Files.delete(saved);
                case DIRECTORY_REMOVAL -> Files.move(saved, directory);
                case DIRECTORY_REPLACEMENT -> {
                    Files.delete(directory);
                    Files.move(saved, directory);
                }
                case DIRECTORY_PERMISSIONS ->
                    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
                case FILE_REMOVAL -> Files.move(saved, file);
                case INODE -> {}
            }
            assertThrows(SecurityException.class, vault::revisions);
            assertFalse(vault.isUnlocked());
        }
    }

    @Test
    void lockCloseAndLatePendingUnlockCannotPublishMetadata() throws Exception {
        final var input = new AtomicReference<>(new CompletableFuture<char[]>());
        final var calls = new AtomicInteger();
        final var vault = new Pkcs12Vault(
                directory(),
                (policy, purpose) -> {
                    calls.incrementAndGet();
                    return input.get();
                },
                new VaultUnlock.Policy(true),
                () -> {});
        try (vault) {
            final var old = input.get();
            final var pending = vault.unlock().toCompletableFuture();
            assertThrows(SecurityException.class, vault::revisions);
            vault.lock();
            assertTrue(pending.isCompletedExceptionally());
            input.set(new CompletableFuture<>());
            final var fresh = vault.unlock().toCompletableFuture();
            final var password = "synthetic".toCharArray();
            input.get().complete(password);
            fresh.join();
            assertTrue(vault.revisions().entries().isEmpty());
            final var late = "late".toCharArray();
            old.complete(late);
            assertArrayEquals(new char[late.length], late);
            assertTrue(vault.isUnlocked());
            vault.lock();
            assertThrows(SecurityException.class, vault::revisions);
            input.set(new CompletableFuture<>());
            final var closing = vault.unlock().toCompletableFuture();
            vault.close();
            assertTrue(closing.isCompletedExceptionally());
            final var afterClose = "late".toCharArray();
            input.get().complete(afterClose);
            assertArrayEquals(new char[afterClose.length], afterClose);
            assertThrows(SecurityException.class, vault::revisions);
            assertFalse(vault.isUnlocked());
            assertEquals(3, calls.get());
        }
    }

    @Test
    void failedWriteDropsRetainedMetadata() throws Exception {
        final var wrong = new AtomicBoolean();
        try (final var vault = new Pkcs12Vault(
                directory(),
                (policy, purpose) ->
                        CompletableFuture.completedFuture((wrong.get() ? "wrong" : "synthetic").toCharArray()),
                new VaultUnlock.Policy(false),
                () -> {})) {
            vault.unlock().toCompletableFuture().join();
            put(vault, "first-value");
            final var before = vault.revisions();
            wrong.set(true);
            assertThrows(
                    SecurityException.class,
                    () -> vault.management().put("OTHER", "value".toCharArray(), before.revision()));
            wrong.set(false);
            assertThrows(SecurityException.class, vault::revisions);
            assertFalse(vault.isUnlocked());
            vault.unlock().toCompletableFuture().join();
            assertEquals(before, vault.revisions());
        }
    }

    private Path directory() throws Exception {
        return Files.createDirectory(
                root.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static Pkcs12Vault vault(final Path directory) throws Exception {
        return new Pkcs12Vault(
                directory,
                (policy, purpose) -> CompletableFuture.completedFuture("synthetic".toCharArray()),
                new VaultUnlock.Policy(false),
                () -> {});
    }

    private static void put(final Pkcs12Vault vault, final String value) {
        vault.management().put("TOKEN", value.toCharArray(), vault.revisions().revision());
    }

    private static void denied(final Pkcs12Vault vault, final Pkcs12Vault.Revisions old) {
        assertThrows(
                SecurityException.class,
                () -> vault.authorizedUse((name, revision) -> {})
                        .use("TOKEN", old.entries().get("TOKEN"), chars -> fail("Old incarnation")));
    }
}
