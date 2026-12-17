/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.secrets;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

@Execution(ExecutionMode.CONCURRENT) // Each test owns a separate vault and lock directory.
class Pkcs12VaultReportUsersTest {
    private static final int TEST_ITERATIONS =
            BestieVaultConfiguration.standalone().reportPbkdf2Iterations();

    @TempDir
    Path root;

    @Test
    void typedAccountsAreSaltedEncryptedAndIsolatedFromSecrets() throws Exception {
        final var directory = directory();
        try (final var vault = vault(directory)) {
            vault.management()
                    .put(
                            "Alice",
                            "secret-value".toCharArray(),
                            vault.management().list().revision());
            vault.createReportUser("Alice", "report-password");
            vault.createReportUser("alice", "report-password");
            final var users = vault.reportUsers();
            assertEquals(List.of("Alice", "alice"), users);
            assertThrows(UnsupportedOperationException.class, users::clear);
            assertFalse(vault.verifyReportUser("ALICE", "report-password"));
            assertFalse(vault.verifyReportUser("Alice", "wrong-password"));
            assertTrue(vault.verifyReportUser("Alice", "report-password"));
            assertEquals(
                    List.of("Alice"),
                    vault.management().list().entries().stream()
                            .map(Pkcs12Vault.Entry::name)
                            .toList());
            final var revisions = vault.revisions();
            assertEquals(List.of("Alice"), revisions.entries().keySet().stream().toList());
            final var revision = revisions.entries().get("Alice");
            vault.authorizedUse((name, rev) -> {})
                    .use("Alice", revision, chars -> assertEquals("secret-value", new String(chars)));
            assertThrows(
                    SecurityException.class,
                    () -> vault.authorizedUse((name, rev) -> {})
                            .use("alice", revision, chars -> fail("Account exposed as a secret")));
            vault.management().put("OTHER", "another-secret".toCharArray(), revisions.revision());
            // A rejected mutation invalidates the unlocked state. Check that the original
            // password still works on the fresh handle below rather than reloading twice.
            assertThrows(SecurityException.class, () -> vault.createReportUser("Alice", "replacement"));
        }
        final var store = KeyStore.getInstance("PKCS12", "SUN");
        final var disk = Files.readAllBytes(directory.resolve("vault.p12"));
        store.load(new ByteArrayInputStream(disk), "synthetic".toCharArray());
        final var payload =
                store.getKey("bestie-catalog-v1", "synthetic".toCharArray()).getEncoded();
        assertFalse(new String(payload, StandardCharsets.ISO_8859_1).contains("report-password"));
        try (final var input = new DataInputStream(new ByteArrayInputStream(payload))) {
            assertEquals(3, input.readInt());
            input.readUTF();
            final int secrets = input.readInt();
            assertEquals(2, secrets);
            for (int i = 0; i < secrets; i++) {
                input.readUTF();
                input.readUTF();
                input.skipNBytes(input.readInt());
            }
            assertEquals(2, input.readInt());
            assertEquals("Alice", input.readUTF());
            assertEquals(TEST_ITERATIONS, input.readInt());
            final var firstSalt = input.readNBytes(16);
            final var firstHash = input.readNBytes(32);
            assertEquals("VIEWER", input.readUTF());
            final var firstRevision = input.readUTF();
            assertEquals("alice", input.readUTF());
            assertEquals(TEST_ITERATIONS, input.readInt());
            assertFalse(Arrays.equals(firstSalt, input.readNBytes(16)));
            assertFalse(Arrays.equals(firstHash, input.readNBytes(32)));
            assertEquals("VIEWER", input.readUTF());
            assertFalse(firstRevision.equals(input.readUTF()));
            assertEquals(-1, input.read());
        }
        try (final var reopened = vault(directory)) {
            assertTrue(reopened.verifyReportUser("Alice", "report-password"));
            reopened.removeReportUser("Alice");
            reopened.removeReportUser("Alice");
            assertFalse(reopened.verifyReportUser("Alice", "report-password"));
            assertEquals(List.of("alice"), reopened.reportUsers());
            assertEquals(2, reopened.management().list().entries().size());
        }
    }

    @Test
    @Timeout(60)
    void otherJvmRevokesAndStaleRemovalPreservesLatestSecretsAndAccounts() throws Exception {
        final var directory = directory();
        try (final var stale = vault(directory);
                final var observer = vault(directory)) {
            stale.createReportUser("reader", "old-password");
            final var oldIdentity = observer.authenticateReportUser("reader", "old-password");
            assertEquals(Pkcs12Vault.ReportRole.VIEWER, oldIdentity.role());

            // Both handles have the old state. Refresh only the observer after the child writes.
            runWriter(directory);
            assertFalse(observer.currentReportIdentity(oldIdentity));
            assertFalse(observer.verifyReportUser("reader", "old-password"));
            assertTrue(observer.verifyReportUser("reader", "new-password"));
            stale.removeReportUser("reader");
            assertEquals(List.of("other"), stale.reportUsers());
            assertEquals(
                    List.of("LATEST"), List.copyOf(stale.revisions().entries().keySet()));
        }
        try (final var reopened = vault(directory)) {
            assertFalse(reopened.verifyReportUser("reader", "new-password"));
            assertTrue(reopened.verifyReportUser("other", "other-password"));
            reopened.authorizedUse((name, rev) -> {})
                    .use(
                            "LATEST",
                            reopened.revisions().entries().get("LATEST"),
                            chars -> assertArrayEquals("latest-secret".toCharArray(), chars));
        }
    }

    @Test
    void warmedCredentialsTrackCrossInstanceRemovalAndRecreationImmediately() throws Exception {
        final var directory = directory();
        try (final var observer = vault(directory);
                final var writer = vault(directory)) {
            writer.createReportUser("reader", "old-password");
            final var viewer = observer.authenticateReportUser("reader", "old-password");
            assertEquals(Pkcs12Vault.ReportRole.VIEWER, viewer.role());
            writer.changeReportUserRole("reader", Pkcs12Vault.ReportRole.ADMIN, viewer.revision());
            assertFalse(observer.currentReportIdentity(viewer));
            final var admin = observer.authenticateReportUser("reader", "old-password");
            assertEquals(Pkcs12Vault.ReportRole.ADMIN, admin.role());
            assertThrows(
                    SecurityException.class,
                    () -> writer.changeReportUserRole("reader", Pkcs12Vault.ReportRole.VIEWER, viewer.revision()));

            writer.removeReportUser("reader");
            assertFalse(observer.currentReportIdentity(admin));
            assertFalse(observer.verifyReportUser("reader", "old-password"));

            writer.createReportUser("reader", "new-password");
            assertFalse(observer.verifyReportUser("reader", "old-password"));
            assertTrue(observer.verifyReportUser("reader", "new-password"));
        }
    }

    @Test
    @SuppressWarnings("try") // Verify denial after explicit close; the resource still needs cleanup on test failure.
    void warmProofCannotBypassExplicitLockOrUnsafeFence() throws Exception {
        final var directory = directory();
        final var unlockAvailable = new AtomicBoolean(true);
        final var authorityChecksBeforeDenial = new AtomicInteger(Integer.MAX_VALUE);
        try (final var vault = new Pkcs12Vault(
                directory,
                (policy, purpose) -> unlockAvailable.get()
                        ? CompletableFuture.completedFuture("synthetic".toCharArray())
                        : CompletableFuture.failedFuture(new SecurityException()),
                new VaultUnlock.Policy(false),
                () -> {
                    if (authorityChecksBeforeDenial.getAndDecrement() <= 0) {
                        throw new SecurityException();
                    }
                })) {
            vault.createReportUser("reader", "password");
            assertTrue(vault.verifyReportUser("reader", "password"));
            assertTrue(vault.verifyReportUser("reader", "password"));

            // Admit before unlock, but deny the fresh authority check under the file lock.
            authorityChecksBeforeDenial.set(1);
            assertThrows(SecurityException.class, () -> vault.verifyReportUser("reader", "password"));
            authorityChecksBeforeDenial.set(Integer.MAX_VALUE);
            assertTrue(vault.verifyReportUser("reader", "password"));

            final var fence = directory.resolve("vault.lock");
            Files.setPosixFilePermissions(fence, PosixFilePermissions.fromString("rw-r--r--"));
            assertThrows(SecurityException.class, () -> vault.verifyReportUser("reader", "password"));
            Files.setPosixFilePermissions(fence, PosixFilePermissions.fromString("rw-------"));
            assertTrue(vault.verifyReportUser("reader", "password"));

            unlockAvailable.set(false);
            vault.lock();
            assertFalse(vault.isUnlocked());
            assertThrows(SecurityException.class, () -> vault.verifyReportUser("reader", "password"));
            unlockAvailable.set(true);
            assertTrue(vault.verifyReportUser("reader", "password"));
            vault.close();
            assertThrows(SecurityException.class, () -> vault.verifyReportUser("reader", "password"));
        }
    }

    @Test
    void boundsRejectBeforeUnlockAndUnavailableNeverAuthenticates() throws Exception {
        final var calls = new AtomicInteger();
        final var allowed = new AtomicBoolean(true);
        try (final var vault = new Pkcs12Vault(
                directory(),
                (policy, purpose) -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture("synthetic".toCharArray());
                },
                new VaultUnlock.Policy(false),
                () -> {
                    if (!allowed.get()) {
                        throw new SecurityException();
                    }
                })) {
            for (final var name : List.of("", ":", "a b", "a\n", "é", "a".repeat(129))) {
                assertThrows(IllegalArgumentException.class, () -> vault.createReportUser(name, "password"));
                assertThrows(IllegalArgumentException.class, () -> vault.removeReportUser(name));
                assertFalse(vault.verifyReportUser(name, "password"));
            }
            for (final var password : List.of("", "p".repeat(1025), "a\n", "a\u0000", "\ud800", "\udc00")) {
                assertThrows(IllegalArgumentException.class, () -> vault.createReportUser("valid", password));
                assertFalse(vault.verifyReportUser("valid", password));
            }
            assertThrows(IllegalArgumentException.class, () -> vault.createReportUser(null, "password"));
            assertThrows(IllegalArgumentException.class, () -> vault.createReportUser("valid", null));
            assertFalse(vault.verifyReportUser(null, null));
            assertEquals(0, calls.get());
            final var name = "a".repeat(128);
            final var password = "é😀" + "p".repeat(1021);
            vault.createReportUser(name, password);
            assertTrue(vault.verifyReportUser(name, password));
            final int before = calls.get();
            assertTrue(vault.verifyReportUser(name, password));
            assertEquals(List.of(name), vault.reportUsers());
            assertEquals(before, calls.get(), "Unchanged unlocked reads do not reacquire credentials");
            allowed.set(false);
            assertThrows(SecurityException.class, () -> vault.verifyReportUser(name, password));
            assertThrows(SecurityException.class, vault::reportUsers);
            assertThrows(SecurityException.class, () -> vault.removeReportUser(name));
            allowed.set(true);
        }
    }

    @Test
    void legacyCatalogUpgradesWithoutChangingSecretIdentity() throws Exception {
        final var directory = directory();
        final var revision = UUID.randomUUID().toString();
        final var entryRevision = UUID.randomUUID().toString();
        final var payload = new ByteArrayOutputStream();
        try (final var out = new DataOutputStream(payload)) {
            out.writeInt(1);
            out.writeUTF(revision);
            out.writeInt(1);
            out.writeUTF("TOKEN");
            out.writeUTF(entryRevision);
            out.writeInt(1);
            out.writeByte('x');
        }
        writePayload(directory, payload.toByteArray());
        try (final var vault = vault(directory)) {
            assertTrue(vault.reportUsers().isEmpty());
            assertEquals(revision, vault.revisions().revision());
            vault.createReportUser("reader", "password");
            assertEquals(entryRevision, vault.revisions().entries().get("TOKEN"));
            vault.authorizedUse((name, rev) -> {})
                    .use("TOKEN", entryRevision, chars -> assertArrayEquals(new char[] {'x'}, chars));
        }
        try (final var reopened = vault(directory)) {
            assertTrue(reopened.verifyReportUser("reader", "password"));
            assertEquals(
                    entryRevision,
                    reopened.management().list().entries().getFirst().revision());
        }
    }

    @Test
    void accountLimitIsIndependentOfSecretsAndEnforcedOnCreate() throws Exception {
        final var directory = directory();
        writePayload(directory, reportPayload(Pkcs12Vault.MAX_REPORT_USERS, TEST_ITERATIONS, false, false));
        try (final var vault = vault(directory)) {
            assertEquals(Pkcs12Vault.MAX_REPORT_USERS, vault.reportUsers().size());
            vault.management().put("TOKEN", "x".toCharArray(), vault.revisions().revision());
            assertThrows(SecurityException.class, () -> vault.createReportUser("overflow", "password"));
            vault.removeReportUser("reader0");
            vault.createReportUser("replacement", "password");
            assertTrue(vault.verifyReportUser("replacement", "password"));
            assertEquals(Pkcs12Vault.MAX_REPORT_USERS, vault.reportUsers().size());
            assertEquals(1, vault.management().list().entries().size());
        }
    }

    @Test
    void malformedAccountPayloadsFailClosed() throws Exception {
        final var directory = directory();
        final var valid = reportPayload(1, TEST_ITERATIONS, false, false);
        final var fixtures = List.of(
                reportPayload(-1, TEST_ITERATIONS, false, false),
                reportPayload(Pkcs12Vault.MAX_REPORT_USERS + 1, TEST_ITERATIONS, false, false),
                reportPayload(1, TEST_ITERATIONS - 1, false, false),
                reportPayload(1, Integer.MAX_VALUE, false, false),
                reportPayload(2, TEST_ITERATIONS, true, false),
                reportPayload(1, TEST_ITERATIONS, false, true),
                Arrays.copyOf(valid, valid.length - 1),
                Arrays.copyOf(valid, valid.length + 1));
        for (final var fixture : fixtures) {
            writePayload(directory, fixture);
            try (final var vault = vault(directory)) {
                assertThrows(SecurityException.class, vault::reportUsers);
                assertThrows(SecurityException.class, () -> vault.verifyReportUser("reader0", "password"));
                assertThrows(SecurityException.class, () -> vault.removeReportUser("reader0"));
                assertFalse(vault.isUnlocked());
            }
        }
    }

    @Test
    void failedCredentialReacquisitionDoesNotAcknowledgeRemovalOrCachePasswords() throws Exception {
        final var directory = directory();
        final var wrong = new AtomicBoolean();
        final var submitted = new ArrayList<char[]>();
        try (final var vault = new Pkcs12Vault(
                directory,
                (policy, purpose) -> {
                    assertFalse(policy.interactive());
                    final var chars = (wrong.get() ? "wrong" : "synthetic").toCharArray();
                    submitted.add(chars);
                    return CompletableFuture.completedFuture(chars);
                },
                new VaultUnlock.Policy(false),
                () -> {})) {
            vault.createReportUser("reader", "password");
            wrong.set(true);
            assertThrows(SecurityException.class, () -> vault.removeReportUser("reader"));
            assertThrows(SecurityException.class, () -> vault.verifyReportUser("reader", "password"));
            assertFalse(vault.isUnlocked());
            wrong.set(false);
            assertTrue(vault.verifyReportUser("reader", "password"));
            submitted.forEach(chars -> assertArrayEquals(new char[chars.length], chars));
        }
        try (final var unavailable = new Pkcs12Vault(
                directory,
                VaultUnlock.interactive(purpose -> {
                    fail("Noninteractive policy must never prompt");
                    return null;
                }),
                new VaultUnlock.Policy(false),
                () -> {})) {
            assertThrows(SecurityException.class, () -> unavailable.verifyReportUser("reader", "password"));
            assertThrows(SecurityException.class, () -> unavailable.removeReportUser("reader"));
        }
    }

    private static byte[] reportPayload(
            final int count, final int iterations, final boolean duplicate, final boolean invalidName)
            throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var out = new DataOutputStream(bytes)) {
            out.writeInt(2);
            out.writeUTF(UUID.randomUUID().toString());
            out.writeInt(0);
            out.writeInt(count);
            if (count >= 0 && count <= Pkcs12Vault.MAX_REPORT_USERS) {
                for (int i = 0; i < count; i++) {
                    out.writeUTF(invalidName ? "bad:name" : "reader" + (duplicate ? 0 : i));
                    out.writeInt(iterations);
                    out.write(new byte[16]);
                    out.write(new byte[32]);
                }
            }
        }
        return bytes.toByteArray();
    }

    private static void writePayload(final Path directory, final byte[] payload) throws Exception {
        final var password = "synthetic".toCharArray();
        final var protection = new KeyStore.PasswordProtection(password);
        try {
            final var store = KeyStore.getInstance("PKCS12", "SUN");
            store.load(null, password);
            store.setEntry(
                    "bestie-catalog-v1",
                    new KeyStore.SecretKeyEntry(new SecretKeySpec(payload, "HmacSHA256")),
                    protection);
            final var bytes = new ByteArrayOutputStream();
            store.store(bytes, password);
            final var file = directory.resolve("vault.p12");
            if (!Files.exists(file)) {
                Files.createFile(
                        file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            }
            Files.write(file, bytes.toByteArray());
        } finally {
            protection.destroy();
            Arrays.fill(password, '\0');
        }
    }

    private void runWriter(final Path directory) throws Exception {
        final var output = root.resolve("writer.log");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:ActiveProcessorCount=2",
                        "-XX:TieredStopAtLevel=1",
                        "-D" + BestieVaultConfiguration.ITERATIONS_PROPERTY + "=" + TEST_ITERATIONS,
                        "-cp",
                        System.getProperty("java.class.path"),
                        Writer.class.getName(),
                        directory.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(25, TimeUnit.SECONDS), "Independent vault writer timed out");
            assertEquals(0, process.exitValue(), () -> {
                try {
                    return Files.readString(output);
                } catch (final Exception failure) {
                    return failure.toString();
                }
            });
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Independent vault writer did not terminate");
            }
        }
    }

    public static class Writer {
        public static void main(final String[] args) throws Exception {
            try (final var vault = vault(Path.of(args[0]))) {
                vault.removeReportUser("reader");
                vault.createReportUser("reader", "new-password");
                vault.createReportUser("other", "other-password");
                vault.management()
                        .put(
                                "LATEST",
                                "latest-secret".toCharArray(),
                                vault.revisions().revision());
            }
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
}
