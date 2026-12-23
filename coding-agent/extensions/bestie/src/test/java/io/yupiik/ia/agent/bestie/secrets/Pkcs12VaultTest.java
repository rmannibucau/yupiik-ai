/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Pkcs12VaultTest {
    @Test
    void providerRoundTripsArbitraryUtf8ExactNamesAndMaskedMetadata(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root);
        final var buffers = new ArrayList<char[]>();
        final var calls = new AtomicInteger();
        final VaultUnlock unlock = (policy, purpose) -> {
            assertFalse(policy.interactive());
            calls.incrementAndGet();
            final var buffer = "synthetic-test-password".toCharArray();
            buffers.add(buffer);
            return CompletableFuture.completedFuture(buffer);
        };
        // Includes empty, NUL, arbitrary non-AES lengths, supplementary characters and max UTF-8 size.
        final var samples = List.of(
                "",
                "x",
                "12345678",
                "123456789",
                "ab\u0000c\n\u00e9\ud83d\ude00xyz",
                "\ud83d\ude00\ud83d\ude01abcdef\ud83d\ude02\ud83d\ude03",
                "z".repeat(Pkcs12Vault.MAX_SECRET_BYTES));
        final var revisions = new ArrayList<String>();
        try (final var vault = new Pkcs12Vault(directory, unlock, new VaultUnlock.Policy(false), () -> {})) {
            assertEquals(0, calls.get(), "No startup credential read");
            final var management = vault.management();
            for (int i = 0; i < samples.size(); i++) {
                final var input = samples.get(i).toCharArray();
                management.put(
                        i == 0 ? "case" : i == 1 ? "CASE" : "S" + i,
                        input,
                        management.list().revision());
                assertWiped(input);
            }
            final var catalog = management.list();
            assertEquals(samples.size(), catalog.entries().size());
            assertEquals("********", catalog.entries().get(2).preview());
            assertEquals("12****89", catalog.entries().get(3).preview());
            assertEquals(
                    "\ud83d\ude00\ud83d\ude01****\ud83d\ude02\ud83d\ude03",
                    catalog.entries().get(5).preview());
            catalog.entries().forEach(entry -> revisions.add(entry.revision()));
            final int beforeUse = calls.get();
            final var use = vault.authorizedUse((name, revision) -> {});
            for (int i = 0; i < samples.size(); i++) {
                final int index = i;
                final var entry = catalog.entries().get(i);
                final var delivered = new AtomicReference<char[]>();
                use.use(entry.name(), entry.revision(), chars -> {
                    assertEquals(samples.get(index), new String(chars));
                    delivered.set(chars);
                });
                assertWiped(delivered.get());
            }
            assertEquals(beforeUse, calls.get(), "Unlocked uses must not reacquire passwords");
            assertEquals(1 + samples.size(), calls.get(), "One unlock plus one reacquisition per save");
            buffers.forEach(Pkcs12VaultTest::assertWiped);
        }
        final var disk = Files.readAllBytes(directory.resolve("vault.p12"));
        assertFalse(new String(disk, StandardCharsets.ISO_8859_1).contains("123456789"));
        assertFalse(new String(disk, StandardCharsets.ISO_8859_1).contains("synthetic-test-password"));
        final var provider = KeyStore.getInstance("PKCS12", "SUN");
        assertThrows(Exception.class, () -> provider.load(new ByteArrayInputStream(disk), "wrong".toCharArray()));
        provider.load(new ByteArrayInputStream(disk), "synthetic-test-password".toCharArray());
        assertEquals(1, provider.size());
        assertEquals(
                "HmacSHA256",
                provider.getKey("bestie-catalog-v1", "synthetic-test-password".toCharArray())
                        .getAlgorithm());
        try (final var reopened = new Pkcs12Vault(directory, unlock, new VaultUnlock.Policy(false), () -> {})) {
            final var entries = reopened.management().list().entries();
            assertEquals(
                    revisions, entries.stream().map(Pkcs12Vault.Entry::revision).toList());
            for (int i = 0; i < samples.size(); i++) {
                final int index = i;
                reopened.authorizedUse((name, revision) -> {})
                        .use(
                                entries.get(i).name(),
                                entries.get(i).revision(),
                                chars -> assertEquals(samples.get(index), new String(chars)));
            }
        }
        assertEquals(
                PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(directory.resolve("vault.p12")));
        assertEquals(
                PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(directory.resolve("vault.lock")));
        try (final var paths = Files.list(directory)) {
            assertEquals(
                    List.of("vault.lock", "vault.p12"),
                    paths.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void deletionReplacementAndStaleInstancesFenceOldGrants(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root);
        try (final var first = vault(directory);
                final var second = vault(directory)) {
            final var management = first.management();
            management.put(
                    "TOKEN", "first-value".toCharArray(), management.list().revision());
            final var original = management.list().entries().getFirst();
            final var staleCatalog = second.management().list();
            management.put(
                    "TOKEN", "replacement".toCharArray(), management.list().revision());
            assertThrows(
                    SecurityException.class,
                    () -> second.authorizedUse((name, revision) -> {})
                            .use(original.name(), original.revision(), chars -> fail("Stale use")));
            assertThrows(
                    SecurityException.class,
                    () -> second.management().put("OTHER", "v".toCharArray(), staleCatalog.revision()));
            assertThrows(
                    SecurityException.class,
                    () -> first.authorizedUse((name, revision) -> {})
                            .use(original.name(), original.revision(), chars -> fail("Old incarnation")));
            management.remove("TOKEN", management.list().revision());
            assertTrue(management.list().entries().isEmpty());
            management.put(
                    "TOKEN", "first-value".toCharArray(), management.list().revision());
            assertNotEquals(
                    original.revision(), management.list().entries().getFirst().revision());
            first.lock();
            final var current = first.management().list();
            assertEquals(1, current.entries().size());
            assertEquals("TOKEN", current.entries().getFirst().name());
            assertThrows(
                    SecurityException.class,
                    () -> first.authorizedUse((name, revision) -> {
                                throw new SecurityException();
                            })
                            .use("TOKEN", current.entries().getFirst().revision(), chars -> fail("Denied")));
        }
    }

    @Test
    void concurrentUnlockCoalescingCancellationAndCloseFenceLateCallbacks(@TempDir final Path root) throws Exception {
        final var next = new AtomicReference<CompletableFuture<char[]>>(new CompletableFuture<>());
        final var calls = new AtomicInteger();
        final var vault = new Pkcs12Vault(
                privateDirectory(root),
                VaultUnlock.interactive(purpose -> {
                    calls.incrementAndGet();
                    return next.get();
                }),
                new VaultUnlock.Policy(true),
                () -> {});
        try (vault) {
            final var one = vault.unlock().toCompletableFuture();
            final var two = vault.unlock().toCompletableFuture();
            assertEquals(1, calls.get());
            one.cancel(false); // Cancelling one waiter must not cancel another's shared unlock.
            final var password = "synthetic".toCharArray();
            next.get().complete(password);
            two.join();
            assertWiped(password);
            vault.management().list();
            assertEquals(1, calls.get());
            vault.lock();
            next.set(new CompletableFuture<>());
            final var cancelled = vault.unlock().toCompletableFuture();
            final var alsoCancelled = vault.unlock().toCompletableFuture();
            next.get().complete(null);
            assertTrue(cancelled.isCompletedExceptionally());
            assertTrue(alsoCancelled.isCompletedExceptionally());
            next.set(new CompletableFuture<>());
            final var pending = vault.unlock().toCompletableFuture();
            vault.close();
            assertTrue(pending.isCompletedExceptionally());
            final var late = "late-password".toCharArray();
            next.get().complete(late);
            assertWiped(late);
            assertThrows(Exception.class, () -> vault.management().list());
        }
    }

    @Test
    void immutablePolicyDeniesInteractiveFallbackAndAuthorityIsRechecked(@TempDir final Path root) throws Exception {
        final var prompts = new AtomicInteger();
        try (final var vault = new Pkcs12Vault(
                privateDirectory(root),
                VaultUnlock.interactive(purpose -> {
                    prompts.incrementAndGet();
                    return CompletableFuture.completedFuture("never".toCharArray());
                }),
                new VaultUnlock.Policy(false),
                () -> {})) {
            assertThrows(Exception.class, () -> vault.management().list());
            assertEquals(0, prompts.get());
        }
        final var allowed = new AtomicBoolean(true);
        final var future = new CompletableFuture<char[]>();
        final var requested = new CompletableFuture<Void>();
        try (final var vault = new Pkcs12Vault(
                        root.resolve("private"),
                        (policy, purpose) -> {
                            requested.complete(null);
                            return future;
                        },
                        new VaultUnlock.Policy(false),
                        () -> {
                            if (!allowed.get()) {
                                throw new SecurityException();
                            }
                        });
                final var executor = Executors.newSingleThreadExecutor()) {
            // Revoke owner authority while the shared on-demand unlock is pending.
            final var operation = executor.submit(() -> vault.management().list());
            try {
                requested.get(15, TimeUnit.SECONDS);
                // Explicit unlock is coalesced with the list's already pending request.
                final var unlock = vault.unlock();
                allowed.set(false);
                future.complete("synthetic".toCharArray());
                unlock.toCompletableFuture().get(15, TimeUnit.SECONDS);
                assertThrows(ExecutionException.class, () -> operation.get(15, TimeUnit.SECONDS));
            } finally {
                future.cancel(false);
            }
        }
    }

    @Test
    void invalidInputsWrongSavePasswordAndConsumerFailuresAreValueFree(@TempDir final Path root) throws Exception {
        final var purposePassword = new AtomicReference<>("synthetic");
        try (final var vault = new Pkcs12Vault(
                privateDirectory(root),
                (policy, purpose) ->
                        CompletableFuture.completedFuture(purposePassword.get().toCharArray()),
                new VaultUnlock.Policy(false),
                () -> {})) {
            final var management = vault.management();
            management.put("S", "original".toCharArray(), management.list().revision());
            final var catalog = management.list();
            for (final var value : List.of(new char[] {'\ud800'}, new char[Pkcs12Vault.MAX_SECRET_BYTES + 1])) {
                assertThrows(SecurityException.class, () -> management.put("S", value, catalog.revision()));
                assertWiped(value);
            }
            final var badName = "input-value".toCharArray();
            assertThrows(SecurityException.class, () -> management.put("../invalid", badName, catalog.revision()));
            assertWiped(badName);
            final var consumerBuffer = new AtomicReference<char[]>();
            final var failure = assertThrows(
                    SecurityException.class,
                    () -> vault.authorizedUse((name, revision) -> {})
                            .use("S", catalog.entries().getFirst().revision(), chars -> {
                                consumerBuffer.set(chars);
                                throw new IllegalArgumentException("original");
                            }));
            assertWiped(consumerBuffer.get());
            assertNull(failure.getCause());
            assertFalse(failure.toString().contains("original"));
            purposePassword.set("wrong-password");
            assertThrows(
                    SecurityException.class,
                    () -> management.put("S", "replacement".toCharArray(), catalog.revision()));
            purposePassword.set("synthetic");
            assertEquals(catalog, management.list());
        }
    }

    @Test
    void entryCeilingAllowsReplacementButRejectsGrowthAndMalformedCatalogs(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root);
        writeSyntheticCatalog(directory, Pkcs12Vault.MAX_ENTRIES);
        try (final var vault = vault(directory)) {
            final var management = vault.management();
            final var catalog = management.list();
            assertEquals(Pkcs12Vault.MAX_ENTRIES, catalog.entries().size());
            assertThrows(SecurityException.class, () -> management.put("EXTRA", "v".toCharArray(), catalog.revision()));
            assertEquals(catalog, management.list());
            management.put("S0", "replacement".toCharArray(), catalog.revision());
            assertEquals(Pkcs12Vault.MAX_ENTRIES, management.list().entries().size());
        }
        writeSyntheticCatalog(directory, Pkcs12Vault.MAX_ENTRIES + 1);
        try (final var vault = vault(directory)) {
            assertThrows(Exception.class, () -> vault.management().list());
        }
    }

    @Test
    void emptyCredentialsAndTamperedPersistenceNeverUnlock(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root);
        try (final var empty = new Pkcs12Vault(
                directory,
                (policy, purpose) -> CompletableFuture.completedFuture(new char[0]),
                new VaultUnlock.Policy(false),
                () -> {})) {
            assertThrows(Exception.class, () -> empty.management().list());
            assertFalse(Files.exists(directory.resolve("vault.p12")));
        }
        try (final var vault = vault(directory)) {
            vault.management()
                    .put(
                            "S",
                            "synthetic-secret".toCharArray(),
                            vault.management().list().revision());
        }
        final var path = directory.resolve("vault.p12");
        final var bytes = Files.readAllBytes(path);
        bytes[bytes.length - 1] ^= 1;
        Files.write(path, bytes);
        try (final var vault = vault(directory)) {
            assertThrows(Exception.class, () -> vault.management().list());
        }
    }

    @Test
    void lockFencesASaveWaitingForHiddenInputAndWipesLatePassword(@TempDir final Path root) throws Exception {
        final var saveRequested = new CompletableFuture<Void>();
        final var savePassword = new CompletableFuture<char[]>();
        final VaultUnlock backend = (policy, purpose) -> {
            if (purpose == VaultUnlock.Purpose.UNLOCK) {
                return CompletableFuture.completedFuture("synthetic".toCharArray());
            }
            saveRequested.complete(null);
            return savePassword;
        };
        final var directory = privateDirectory(root);
        try (final var vault = new Pkcs12Vault(directory, backend, new VaultUnlock.Policy(true), () -> {});
                final var executor = Executors.newSingleThreadExecutor()) {
            final var revision = vault.management().list().revision();
            final var input = "synthetic-value".toCharArray();
            final var operation = executor.submit(() -> vault.management().put("S", input, revision));
            try {
                saveRequested.get(15, TimeUnit.SECONDS);
                vault.lock();
                final var late = "synthetic".toCharArray();
                savePassword.complete(late);
                assertThrows(ExecutionException.class, () -> operation.get(15, TimeUnit.SECONDS));
                assertWiped(late);
                assertWiped(input);
                assertFalse(Files.exists(directory.resolve("vault.p12")));
            } finally {
                savePassword.cancel(false);
            }
        }
    }

    @Test
    void deletionCleansEncryptedCrashRemnantsAndFailsClosedOnUnsafeRemnants(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root);
        try (final var vault = vault(directory)) {
            final var management = vault.management();
            management.put(
                    "S", "synthetic-secret".toCharArray(), management.list().revision());
            final var remnant = directory.resolve(".vault-crash.pending");
            Files.copy(directory.resolve("vault.p12"), remnant);
            management.remove("S", management.list().revision());
            assertFalse(Files.exists(remnant));
            assertTrue(management.list().entries().isEmpty());
            management.put(
                    "S", "synthetic-secret".toCharArray(), management.list().revision());
            Files.createSymbolicLink(remnant, directory.resolve("vault.p12"));
            assertThrows(
                    SecurityException.class,
                    () -> management.remove("S", management.list().revision()));
            assertEquals(
                    1, management.list().entries().size(), "No successful deletion acknowledgment on failed cleanup");
            Files.delete(remnant);
            management.remove("S", management.list().revision());
            assertTrue(management.list().entries().isEmpty());
        }
    }

    @Test
    void twoProcessesCannotCommitTheSameExpectedRevision(@TempDir final Path root) throws Exception {
        final var directory = privateDirectory(root);
        final var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        final var testClasses = Path.of(Pkcs12VaultTest.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toString();
        final var mainClasses = Path.of(Pkcs12Vault.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toString();
        final var classes = testClasses + File.pathSeparator + mainClasses;
        // These writers create the vault with provider defaults; do not forward Surefire's fixture settings.
        final var first = new ProcessBuilder(
                        java,
                        "-XX:TieredStopAtLevel=1",
                        "-XX:ActiveProcessorCount=2",
                        "-cp",
                        classes,
                        WriterProcess.class.getName(),
                        directory.toString(),
                        "ONE")
                .redirectErrorStream(true)
                .start();
        final var second = new ProcessBuilder(
                        java,
                        "-XX:TieredStopAtLevel=1",
                        "-XX:ActiveProcessorCount=2",
                        "-cp",
                        classes,
                        WriterProcess.class.getName(),
                        directory.toString(),
                        "TWO")
                .redirectErrorStream(true)
                .start();
        try (final var firstOutput = first.inputReader();
                final var secondOutput = second.inputReader()) {
            assertEquals("READY", firstOutput.readLine());
            assertEquals("READY", secondOutput.readLine());
            first.getOutputStream().write('\n');
            first.getOutputStream().flush();
            second.getOutputStream().write('\n');
            second.getOutputStream().flush();
            final var results = new ArrayList<>(List.of(firstOutput.readLine(), secondOutput.readLine()));
            results.sort(String::compareTo);
            assertEquals(List.of("COMMITTED", "STALE"), results);
            assertEquals(0, first.waitFor());
            assertEquals(0, second.waitFor());
            try (final var reopened = vault(directory)) {
                assertEquals(1, reopened.management().list().entries().size());
            }
        } finally {
            first.destroyForcibly();
            second.destroyForcibly();
            first.getOutputStream().close();
            second.getOutputStream().close();
        }
    }

    /** Synthetic child process fixture; no JUnit classes or external providers needed by the child. */
    public static final class WriterProcess {
        public static void main(final String[] args) throws Exception {
            try (final var vault = vault(Path.of(args[0]))) {
                final var revision = vault.management().list().revision();
                System.out.println("READY");
                System.out.flush();
                if (System.in.read() == -1) {
                    throw new IllegalStateException("Missing fixture release");
                }
                try {
                    vault.management().put(args[1], "synthetic".toCharArray(), revision);
                    System.out.println("COMMITTED");
                } catch (final SecurityException stale) {
                    System.out.println("STALE");
                }
            }
        }
    }

    @Test
    void observationNeverUnlocksAndFencesChangedFilesAndClosedState(@TempDir final Path root) throws Exception {
        final var calls = new AtomicInteger();
        final var directory = privateDirectory(root);
        final var vault = new Pkcs12Vault(
                directory,
                (policy, purpose) -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture("synthetic".toCharArray());
                },
                new VaultUnlock.Policy(false),
                () -> {});
        try (vault) {
            assertFalse(vault.isUnlocked());
            assertEquals(0, calls.get());
            assertFalse(Files.exists(directory.resolve("vault.lock")), "Observation creates no artifacts");
            vault.unlock().toCompletableFuture().join();
            assertTrue(vault.isUnlocked());
            assertEquals(1, calls.get());
            try (final var writer = vault(directory)) {
                writer.management()
                        .put(
                                "S",
                                "synthetic-value".toCharArray(),
                                writer.management().list().revision());
            }
            assertFalse(vault.isUnlocked(), "An absent vault becoming present invalidates retained state");
            assertEquals(1, calls.get());
            vault.unlock().toCompletableFuture().join();
            assertEquals(2, calls.get());
            assertTrue(vault.isUnlocked());
            final var path = directory.resolve("vault.p12");
            Files.setLastModifiedTime(path, FileTime.fromMillis(123456789L));
            assertFalse(vault.isUnlocked(), "Same inode with changed metadata is stale");
            assertEquals(2, calls.get());
            vault.unlock().toCompletableFuture().join();
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
            assertFalse(vault.isUnlocked(), "Unsafe files fail closed without a prompt");
            assertEquals(3, calls.get());
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            assertFalse(vault.isUnlocked(), "Restoring permissions must not resurrect retained state");
            vault.unlock().toCompletableFuture().join();
            assertTrue(vault.isUnlocked());
        }
        assertFalse(vault.isUnlocked());
        assertThrows(Exception.class, () -> vault.unlock().toCompletableFuture().join());
        assertEquals(4, calls.get());
    }

    @Test
    void staleExplicitUnlockReacquiresAndObservationRejectsDirectoryReplacement(@TempDir final Path root)
            throws Exception {
        final var directory = privateDirectory(root);
        try (final var observer = vault(directory);
                final var writer = vault(directory)) {
            observer.unlock().toCompletableFuture().join();
            writer.management()
                    .put(
                            "S",
                            "synthetic-value".toCharArray(),
                            writer.management().list().revision());
            observer.unlock().toCompletableFuture().join();
            assertTrue(observer.isUnlocked());
            assertEquals(1, observer.management().list().entries().size());
            Files.move(directory, root.resolve("previous"));
            privateDirectory(root);
            assertFalse(observer.isUnlocked());
        }
    }

    @Test
    void lateCancelledGenerationCannotClearOrCompleteANewUnlock(@TempDir final Path root) throws Exception {
        final var next = new AtomicReference<CompletableFuture<char[]>>(new CompletableFuture<>());
        final var calls = new AtomicInteger();
        try (final var vault = new Pkcs12Vault(
                privateDirectory(root),
                (policy, purpose) -> {
                    calls.incrementAndGet();
                    return next.get();
                },
                new VaultUnlock.Policy(true),
                () -> {})) {
            final var previousInput = next.get();
            final var previous = vault.unlock().toCompletableFuture();
            assertFalse(vault.isUnlocked());
            vault.lock();
            assertTrue(previous.isCompletedExceptionally());
            next.set(new CompletableFuture<>());
            final var current = vault.unlock().toCompletableFuture();
            final var latePassword = "late".toCharArray();
            previousInput.complete(latePassword);
            assertWiped(latePassword);
            assertFalse(current.isDone());
            assertFalse(vault.isUnlocked());
            final var currentPassword = "synthetic".toCharArray();
            next.get().complete(currentPassword);
            current.join();
            assertWiped(currentPassword);
            assertTrue(vault.isUnlocked());
            assertEquals(2, calls.get());
        }
    }

    @Test
    void concurrentSavesWithOneRevisionCommitExactlyOnce(@TempDir final Path root) throws Exception {
        final var passwords = List.of(new CompletableFuture<char[]>(), new CompletableFuture<char[]>());
        final var requests = new AtomicInteger();
        final var ready = new CompletableFuture<Void>();
        final VaultUnlock backend = (policy, purpose) -> {
            if (purpose == VaultUnlock.Purpose.UNLOCK) {
                return CompletableFuture.completedFuture("synthetic".toCharArray());
            }
            final var index = requests.getAndIncrement();
            if (index == passwords.size() - 1) {
                ready.complete(null);
            }
            return passwords.get(index);
        };
        try (final var vault =
                        new Pkcs12Vault(privateDirectory(root), backend, new VaultUnlock.Policy(true), () -> {});
                final var executor = Executors.newFixedThreadPool(2)) {
            final var revision = vault.management().list().revision();
            final var one = "first-value".toCharArray();
            final var two = "second-value".toCharArray();
            final var first = executor.submit(() -> save(vault, "ONE", one, revision));
            final var second = executor.submit(() -> save(vault, "TWO", two, revision));
            try {
                ready.get(15, TimeUnit.SECONDS);
                final var submitted = new ArrayList<char[]>();
                passwords.forEach(input -> {
                    final var password = "synthetic".toCharArray();
                    submitted.add(password);
                    input.complete(password);
                });
                assertNotEquals(
                        first.get(15, TimeUnit.SECONDS),
                        second.get(15, TimeUnit.SECONDS),
                        "Only one save can use the expected revision");
                assertWiped(one);
                assertWiped(two);
                submitted.forEach(Pkcs12VaultTest::assertWiped);
                final var catalog = vault.management().list();
                assertNotEquals(revision, catalog.revision());
                assertEquals(1, catalog.entries().size());
            } finally {
                passwords.forEach(input -> input.cancel(false));
            }
        }
    }

    @Test
    void exactNameGrammarAcceptsBoundariesAndRejectsOtherNamesWithoutPrompt(@TempDir final Path root) throws Exception {
        final var calls = new AtomicInteger();
        try (final var vault = new Pkcs12Vault(
                privateDirectory(root),
                (policy, purpose) -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture("synthetic".toCharArray());
                },
                new VaultUnlock.Policy(false),
                () -> {})) {
            for (final var name : List.of("", "0NAME", "a-b", "a.b", "a b", "\u00e9", "A".repeat(129))) {
                final var input = "synthetic-value".toCharArray();
                assertThrows(SecurityException.class, () -> vault.management().put(name, input, "absent"));
                assertWiped(input);
            }
            assertEquals(0, calls.get());
            for (final var name : List.of("_", "A", "a0_", "A".repeat(128))) {
                vault.management()
                        .put(
                                name,
                                "synthetic-value".toCharArray(),
                                vault.management().list().revision());
            }
            assertEquals(
                    List.of("_", "A", "a0_", "A".repeat(128)),
                    vault.management().list().entries().stream()
                            .map(Pkcs12Vault.Entry::name)
                            .toList());
        }
    }

    private static boolean save(final Pkcs12Vault vault, final String name, final char[] value, final String revision) {
        try {
            vault.management().put(name, value, revision);
            return true;
        } catch (final SecurityException stale) {
            return false;
        }
    }

    private static Pkcs12Vault vault(final Path directory) throws Exception {
        return new Pkcs12Vault(
                directory,
                (policy, purpose) -> CompletableFuture.completedFuture("synthetic".toCharArray()),
                new VaultUnlock.Policy(false),
                () -> {});
    }

    /** Constructs provider-encrypted boundary fixtures in one save, not 128 costly password saves. */
    private static void writeSyntheticCatalog(final Path directory, final int count) throws Exception {
        final var output = new ByteArrayOutputStream();
        try (final var data = new DataOutputStream(output)) {
            data.writeInt(1);
            data.writeUTF(UUID.randomUUID().toString());
            data.writeInt(count);
            for (int i = 0; i < count; i++) {
                data.writeUTF("S" + i);
                data.writeUTF(UUID.randomUUID().toString());
                data.writeInt(1);
                data.writeByte('x');
            }
        }
        final var password = "synthetic".toCharArray();
        final var protection = new KeyStore.PasswordProtection(password);
        try {
            final var store = KeyStore.getInstance("PKCS12", "SUN");
            store.load(null, password);
            store.setEntry(
                    "bestie-catalog-v1",
                    new KeyStore.SecretKeyEntry(new SecretKeySpec(output.toByteArray(), "HmacSHA256")),
                    protection);
            final var encrypted = new ByteArrayOutputStream();
            store.store(encrypted, password);
            final var file = directory.resolve("vault.p12");
            if (!Files.exists(file)) {
                Files.createFile(
                        file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            }
            Files.write(file, encrypted.toByteArray());
        } finally {
            Arrays.fill(password, '\0');
            protection.destroy();
        }
    }

    private static Path privateDirectory(final Path root) throws Exception {
        return Files.createDirectory(
                root.resolve("private"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static void assertWiped(final char[] chars) {
        assertArrayEquals(new char[chars.length], chars);
    }
}
