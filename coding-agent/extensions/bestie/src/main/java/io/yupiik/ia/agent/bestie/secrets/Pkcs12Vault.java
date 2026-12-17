/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Trusted controller-only vault, not a model tool. Constructor and capability factories must remain
 * behind owner authority. POSIX local filesystems with atomic rename, file locks and directory fsync
 * are required. No protection against malicious code running as the trusted account is claimed.
 *
 * The single PKCS12 SecretKeyEntry uses the SUN provider's HmacSHA256 encoding as a bounded binary
 * carrier, never as an AES key or to perform HMAC. PKCS12 encrypts that entry and authenticates the
 * entire file. Exact names and UTF-8 values live inside it, avoiding PKCS12 alias case folding.
 * Unlocked state retains the KeyStore, value-free revisions and bounded, process-keyed tags of
 * successful report credential checks. The KeyStore is reprotected with an empty in-memory entry
 * password; that empty password is NEVER used for a disk keystore. Provider copies cannot be erased
 * reliably. Persistence reacquires a nonempty password and verifies the previous file with it.
 * Management/use methods block for input: invoke off the UI event thread. Callbacks must not
 * reenter the vault. The unlock backend is configuration, not a closure over a submitted password.
 * Failed writes have an uncertain commit outcome: reload metadata before retrying; never report
 * deletion or erasure after a failure. No secure erasure of filesystem snapshots is promised.
 */
public final class Pkcs12Vault implements AutoCloseable {
    public static final int MAX_SECRET_BYTES = 65536;
    public static final int MAX_ENTRIES = 128;
    public static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
    public static final int MAX_REPORT_USERS = 128;
    public static final int MAX_REPORT_PASSWORD_CHARS = 1024;
    private static final Pattern REPORT_USERNAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.@-]{0,127}");
    private static final int MAX_REPORT_PROOFS = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final String ALIAS = "bestie-catalog-v1";
    private static final String EMPTY_REVISION = "absent";
    private final VaultFiles files;
    private final VaultUnlock backend;
    private final VaultUnlock.Policy policy;
    private final Runnable ownerAuthority;
    private final int reportIterations;
    private final ReentrantLock mutex = new ReentrantLock();
    private UnlockedState unlocked;
    private CompletableFuture<Void> pending;
    private long epoch;
    private boolean closed;

    public Pkcs12Vault(
            final Path privateDirectory,
            final VaultUnlock backend,
            final VaultUnlock.Policy policy,
            final Runnable ownerAuthority)
            throws IOException {
        this(privateDirectory, backend, policy, ownerAuthority, BestieVaultConfiguration.standalone());
    }

    public Pkcs12Vault(
            final Path privateDirectory,
            final VaultUnlock backend,
            final VaultUnlock.Policy policy,
            final Runnable ownerAuthority,
            final BestieVaultConfiguration configuration)
            throws IOException {
        this.reportIterations = configuration.reportPbkdf2Iterations();
        files = new VaultFiles(privateDirectory);
        this.backend = Objects.requireNonNull(backend);
        this.policy = Objects.requireNonNull(policy);
        this.ownerAuthority = Objects.requireNonNull(ownerAuthority);
    }

    /** Value-free owner metadata; revisions are opaque random identities, never value hashes. */
    public record Entry(String name, String revision, String preview) {}

    public record Catalog(String revision, List<Entry> entries) {
        public Catalog {
            entries = List.copyOf(entries);
        }
    }

    /** Authenticated opaque identities only; no values, previews or value-derived hashes. */
    public record Revisions(String revision, Map<String, String> entries) {
        public Revisions {
            entries = Map.copyOf(entries);
        }
    }

    /**
     * Owner-only, immutable account names, never Secrets metadata. Blocks off the UI thread.
     * Like verification, unlocks on demand (including after another process writes the vault).
     * An unchanged unlocked vault needs no password; a fresh unlock needs the configured backend.
     */
    public List<String> reportUsers() {
        return List.copyOf(reportUserRoles().keySet());
    }

    public enum ReportRole {
        VIEWER,
        ADMIN
    }

    public Map<String, ReportRole> reportUserRoles() {
        final var roles = new LinkedHashMap<String, ReportRole>();
        reportIdentities().forEach(identity -> roles.put(identity.username(), identity.role()));
        return java.util.Collections.unmodifiableMap(roles);
    }

    public List<ReportIdentity> reportIdentities() {
        return readReportState(state -> {
            try (final var data = extract(state.store, new char[0])) {
                return data.reportUsers.entrySet().stream()
                        .map(entry ->
                                new ReportIdentity(entry.getKey(), entry.getValue().role, entry.getValue().revision))
                        .toList();
            }
        });
    }

    /**
     * Creates an exact, case-sensitive username; duplicates fail rather than resetting a password.
     * Usernames are 1-128 ASCII letters/digits/underscore/dot/@/hyphen, starting with letter/digit/underscore.
     * Passwords are 1-1024 UTF-16 code units, with no control characters or unpaired surrogates.
     * Always reacquires the vault password for persistence; it is never cached.
     * String inputs cannot be wiped; callers must not retain or log passwords.
     */
    public void createReportUser(final String username, final String password) {
        createReportUser(username, password, ReportRole.VIEWER);
    }

    public void createReportUser(final String username, final String password, final ReportRole role) {
        validReportUsername(username);
        validReportPassword(password);
        ownerAuthority.run();
        try (final var account = ReportAccount.create(password, Objects.requireNonNull(role), reportIterations)) {
            mutateReportUser(username, account, null, null);
        } catch (final Exception failure) {
            throw unavailable();
        }
    }

    /** Owner-only, durable, idempotent removal from the latest disk state; reacquires the vault password. */
    public void removeReportUser(final String username) {
        validReportUsername(username);
        mutateReportUser(username, null, null, null);
    }

    public void changeReportUserRole(final String username, final ReportRole role, final UUID revision) {
        validReportUsername(username);
        mutateReportUser(
                username, null, java.util.Objects.requireNonNull(role), java.util.Objects.requireNonNull(revision));
    }

    /**
     * Fresh authority and vault identity checks under the file lock are required even when reusing
     * a successful credential proof from the exact current unlocked state; the authentication
     * decision is always fresh. Invalid credentials return false; unavailable or corrupt storage
     * fails with SecurityException, never succeeds.
     * Requires trusted host authority, not management authentication supplied by a report user.
     * Unlock policy is unchanged: noninteractive services need a configured credential backend,
     * including to reload after cross-process changes; there is no password or prompt fallback here.
     */
    public boolean verifyReportUser(final String username, final String password) {
        return authenticateReportUser(username, password) != null;
    }

    public record ReportIdentity(String username, ReportRole role, UUID revision) {}

    public boolean currentReportIdentity(final ReportIdentity identity) {
        return readReportState(state -> {
            try (final var data = extract(state.store, new char[0])) {
                final var account = data.reportUsers.get(identity.username());
                return account != null
                        && account.role == identity.role()
                        && account.revision.equals(identity.revision());
            }
        });
    }

    public ReportIdentity authenticateReportUser(final String username, final String password) {
        try {
            validReportUsername(username);
            validReportPassword(password);
        } catch (final IllegalArgumentException invalid) {
            return null;
        }
        return readReportState(state -> {
            final var tag = ReportProofKey.tag(username, password);
            try {
                try (final var data = extract(state.store, new char[0])) {
                    final var account = data.reportUsers.get(username);
                    if (state.reportProofs.stream().noneMatch(proof -> MessageDigest.isEqual(tag, proof))) {
                        if (!verifyReportPassword(account, password)) {
                            return null;
                        }
                        if (state.reportProofs.size() == MAX_REPORT_PROOFS) {
                            Arrays.fill(state.reportProofs.removeFirst(), (byte) 0);
                        }
                        state.reportProofs.add(tag.clone());
                    }
                    return new ReportIdentity(username, account.role, account.revision);
                }
            } finally {
                Arrays.fill(tag, (byte) 0);
            }
        });
    }

    private boolean verifyReportPassword(final ReportAccount account, final String password) throws Exception {
        // Spend the same KDF work for an unknown valid username.
        final var actual =
                ReportAccount.hash(password, account == null ? new byte[16] : account.salt, reportIterations);
        try {
            return MessageDigest.isEqual(account == null ? new byte[32] : account.hash, actual) && account != null;
        } finally {
            Arrays.fill(actual, (byte) 0);
        }
    }

    @FunctionalInterface
    private interface ReportRead<T> {
        T read(UnlockedState state) throws Exception;
    }

    private <T> T readReportState(final ReportRead<T> reader) {
        ownerAuthority.run();
        try {
            ensureUnlocked().toCompletableFuture().join();
        } catch (final Exception failure) {
            throw unavailable();
        }
        mutex.lock();
        try {
            final var result = new ArrayList<T>(1);
            files.writeLocked(() -> {
                ownerAuthority.run();
                if (!isUnlocked()) {
                    throw unavailable();
                }
                result.add(reader.read(unlocked));
            });
            return result.getFirst();
        } catch (final Exception failure) {
            // In particular, a failed post-action fence check must not leave a new proof behind.
            if (unlocked != null) {
                unlocked.reportProofs.forEach(proof -> Arrays.fill(proof, (byte) 0));
                unlocked.reportProofs.clear();
            }
            throw unavailable();
        } finally {
            mutex.unlock();
        }
    }

    private void mutateReportUser(
            final String username, final ReportAccount account, final ReportRole role, final UUID revision) {
        ownerAuthority.run();
        final long generation;
        mutex.lock();
        try {
            if (closed) {
                throw unavailable();
            }
            generation = epoch;
        } finally {
            mutex.unlock();
        }
        final char[] password;
        try {
            password = backend.acquire(policy, VaultUnlock.Purpose.PERSIST)
                    .toCompletableFuture()
                    .join();
        } catch (final Exception failure) {
            throw unavailable();
        }
        mutex.lock();
        try {
            requirePassword(password);
            if (closed || generation != epoch) {
                throw unavailable();
            }
            files.writeLocked(() -> {
                ownerAuthority.run();
                final var disk = files.exists("vault.p12") ? files.read("vault.p12", MAX_FILE_BYTES) : null;
                try (final var data =
                        disk == null ? new Data(EMPTY_REVISION, new LinkedHashMap<>()) : load(disk, password)) {
                    if (account != null) {
                        if (data.reportUsers.containsKey(username) || data.reportUsers.size() >= MAX_REPORT_USERS) {
                            throw unavailable();
                        }
                        data.reportUsers.put(
                                username,
                                new ReportAccount(
                                        account.salt.clone(), account.hash.clone(), account.role, account.revision));
                    } else if (role != null) {
                        final var previous = data.reportUsers.get(username);
                        if (previous == null || !previous.revision.equals(revision)) {
                            throw unavailable();
                        }
                        // Rotate the account revision even if the owner reapplies the same role.
                        data.reportUsers.put(
                                username, new ReportAccount(previous.salt, previous.hash, role, UUID.randomUUID()));
                    } else {
                        final var removed = data.reportUsers.remove(username);
                        if (removed != null) {
                            removed.close();
                        }
                    }
                    files.cleanPending();
                    data.revision = UUID.randomUUID().toString();
                    final var replacement = memory(data);
                    final var bytes = store(data, password);
                    try {
                        ownerAuthority.run();
                        files.replace("vault.p12", bytes);
                        unlocked = new UnlockedState(replacement, files.vaultIdentity(), revisions(data));
                    } finally {
                        Arrays.fill(bytes, (byte) 0);
                    }
                } finally {
                    if (disk != null) {
                        Arrays.fill(disk, (byte) 0);
                    }
                }
            });
        } catch (final Exception failure) {
            unlocked = null;
            throw unavailable();
        } finally {
            if (password != null) {
                Arrays.fill(password, '\0');
            }
            mutex.unlock();
        }
    }

    /** Never unlocks or prompts. Retained metadata is usable only while the live vault is unchanged. */
    public Revisions revisions() {
        ownerAuthority.run();
        mutex.lock();
        try {
            ownerAuthority.run();
            if (!isUnlocked()) {
                throw unavailable();
            }
            return unlocked.revisions;
        } finally {
            mutex.unlock();
        }
    }

    /**
     * Bind to authenticated owner endpoints only. No value retrieval exists on this surface.
     * put consumes and wipes its input, even on failure. Replacement needs owner confirmation
     * in the caller and the current catalog revision. remove acknowledges only durable catalog
     * removal and controlled crash-remnant cleanup, not external copies or physical erasure.
     */
    public interface Management {
        Catalog list();

        void put(String name, char[] value, String expectedCatalogRevision);

        void remove(String name, String expectedCatalogRevision);
    }

    /** Authority must check the exact pinned incarnation and intended use, including final revocation. */
    @FunctionalInterface
    public interface UseAuthority {
        void check(String name, String entryRevision);
    }

    /** Separate host-only capability. The callback must sanitize/register before any downstream use. */
    @FunctionalInterface
    public interface AuthorizedUse {
        void use(String name, String entryRevision, Consumer<char[]> consumer);
    }

    public Management management() {
        return new Management() {
            @Override
            public Catalog list() {
                ownerAuthority.run();
                ensureUnlocked().toCompletableFuture().join();
                mutex.lock();
                try {
                    ownerAuthority.run();
                    try (final var data = current()) {
                        final var entries = new ArrayList<Entry>();
                        data.entries.forEach(
                                (name, value) -> entries.add(new Entry(name, value.revision, preview(value.bytes))));
                        return new Catalog(data.revision, entries);
                    }
                } catch (final Exception failure) {
                    throw unavailable();
                } finally {
                    mutex.unlock();
                }
            }

            @Override
            public void put(final String name, final char[] value, final String expectedCatalogRevision) {
                Objects.requireNonNull(value);
                byte[] encoded = null;
                try {
                    validName(name);
                    encoded = utf8(value);
                    mutate(name, encoded, expectedCatalogRevision);
                } catch (final Exception failure) {
                    throw unavailable();
                } finally {
                    Arrays.fill(value, '\0');
                    if (encoded != null) {
                        Arrays.fill(encoded, (byte) 0);
                    }
                }
            }

            @Override
            public void remove(final String name, final String expectedCatalogRevision) {
                validName(name);
                mutate(name, null, expectedCatalogRevision);
            }
        };
    }

    /** Trusted wiring must hand this capability only to admitted controller credential consumers. */
    public AuthorizedUse authorizedUse(final UseAuthority authority) {
        Objects.requireNonNull(authority);
        return (name, revision, consumer) -> {
            validName(name);
            Objects.requireNonNull(consumer);
            authority.check(name, revision);
            ensureUnlocked().toCompletableFuture().join();
            mutex.lock();
            try {
                files.writeLocked(() -> {
                    authority.check(name, revision);
                    try (final var data = current()) {
                        final var value = data.entries.get(name);
                        if (value == null || !value.revision.equals(revision)) {
                            throw unavailable();
                        }
                        final var chars = decode(value.bytes);
                        try {
                            consumer.accept(chars);
                        } finally {
                            Arrays.fill(chars, '\0');
                        }
                    }
                });
            } catch (final Exception failure) {
                throw unavailable();
            } finally {
                mutex.unlock();
            }
        };
    }

    public CompletionStage<Void> unlock() {
        ownerAuthority.run();
        return ensureUnlocked();
    }

    /** Observes retained state without acquiring a password; stale, unsafe or closed state is locked. */
    public boolean isUnlocked() {
        mutex.lock();
        try {
            if (closed || unlocked == null) {
                return false;
            }
            try {
                if (Objects.equals(unlocked.identity, files.vaultIdentity())) {
                    return true;
                }
            } catch (final IOException failure) {
                // Fail closed without prompting or exposing filesystem details.
            }
            unlocked = null;
            return false;
        } finally {
            mutex.unlock();
        }
    }

    private CompletionStage<Void> ensureUnlocked() {
        final CompletableFuture<Void> result;
        final long generation;
        mutex.lock();
        try {
            if (closed) {
                return CompletableFuture.failedFuture(unavailable());
            }
            if (isUnlocked()) {
                return CompletableFuture.completedFuture(null);
            }
            if (pending != null) {
                return pending.copy();
            }
            result = new CompletableFuture<>();
            pending = result;
            generation = epoch;
        } finally {
            mutex.unlock();
        }
        try {
            backend.acquire(policy, VaultUnlock.Purpose.UNLOCK).whenComplete((password, failure) -> {
                mutex.lock();
                try {
                    if (failure != null || password == null || closed || generation != epoch) {
                        throw unavailable();
                    }
                    requirePassword(password);
                    files.writeLocked(() -> {
                        final var identity = files.vaultIdentity();
                        if (files.exists("vault.p12")) {
                            final var disk = files.read("vault.p12", MAX_FILE_BYTES);
                            try (final var data = load(disk, password)) {
                                unlocked = new UnlockedState(memory(data), identity, revisions(data));
                            } finally {
                                Arrays.fill(disk, (byte) 0);
                            }
                        } else {
                            try (final var data = new Data(EMPTY_REVISION, new LinkedHashMap<>())) {
                                unlocked = new UnlockedState(memory(data), identity, revisions(data));
                            }
                        }
                    });
                    Arrays.fill(password, '\0');
                    result.complete(null);
                } catch (final Exception error) {
                    if (generation == epoch && pending == result) {
                        unlocked = null;
                    }
                    result.completeExceptionally(unavailable());
                } finally {
                    if (password != null) {
                        Arrays.fill(password, '\0');
                    }
                    if (pending == result) {
                        pending = null;
                    }
                    mutex.unlock();
                }
            });
        } catch (final Exception failure) {
            mutex.lock();
            try {
                if (pending == result) {
                    pending = null;
                }
                result.completeExceptionally(unavailable());
            } finally {
                mutex.unlock();
            }
        }
        return result.copy();
    }

    private void mutate(final String name, final byte[] value, final String expected) {
        ownerAuthority.run();
        ensureUnlocked().toCompletableFuture().join();
        final long generation;
        mutex.lock();
        try (final var data = current()) {
            ownerAuthority.run();
            if (!data.revision.equals(expected)) {
                throw unavailable();
            }
            generation = epoch;
        } catch (final Exception failure) {
            throw unavailable();
        } finally {
            mutex.unlock();
        }
        // Never hold a vault lock across hidden input. Explicit lock/close can fence this save.
        final char[] password;
        try {
            password = backend.acquire(policy, VaultUnlock.Purpose.PERSIST)
                    .toCompletableFuture()
                    .join();
        } catch (final Exception failure) {
            throw unavailable();
        }
        mutex.lock();
        try {
            requirePassword(password);
            ownerAuthority.run();
            if (generation != epoch) {
                throw unavailable();
            }
            try (final var data = current()) {
                if (!data.revision.equals(expected)) {
                    throw unavailable();
                }
                files.writeLocked(() -> {
                    ownerAuthority.run();
                    String actual = EMPTY_REVISION;
                    if (files.exists("vault.p12")) {
                        final var disk = files.read("vault.p12", MAX_FILE_BYTES);
                        try (final var latest = load(disk, password)) {
                            actual = latest.revision;
                        } finally {
                            Arrays.fill(disk, (byte) 0);
                        }
                    }
                    if (!actual.equals(expected)) {
                        throw unavailable();
                    }
                    files.cleanPending();
                    final var old = data.entries.remove(name);
                    if (old != null) {
                        old.close();
                    }
                    if (value != null) {
                        if (data.entries.size() >= MAX_ENTRIES) {
                            throw unavailable();
                        }
                        data.entries.put(name, new Value(UUID.randomUUID().toString(), value.clone()));
                    }
                    data.revision = UUID.randomUUID().toString();
                    final var replacement = memory(data);
                    final var bytes = store(data, password);
                    try {
                        ownerAuthority.run();
                        files.replace("vault.p12", bytes);
                        unlocked = new UnlockedState(replacement, files.vaultIdentity(), revisions(data));
                    } finally {
                        Arrays.fill(bytes, (byte) 0);
                    }
                });
            }
        } catch (final Exception failure) {
            // Also fences ambiguous post-rename/fsync failures and stale in-memory revisions.
            unlocked = null;
            throw unavailable();
        } finally {
            if (password != null) {
                Arrays.fill(password, '\0');
            }
            mutex.unlock();
        }
    }

    /** Fences pending unlocks; late callback buffers are wiped and cannot resurrect the vault. */
    public void lock() {
        mutex.lock();
        try {
            epoch++;
            unlocked = null;
            if (pending != null) {
                pending.completeExceptionally(new CancellationException("Vault locked"));
                pending = null;
            }
        } finally {
            mutex.unlock();
        }
    }

    @Override
    public void close() {
        mutex.lock();
        try {
            closed = true;
            lock();
        } finally {
            mutex.unlock();
        }
    }

    private Data current() throws Exception {
        if (!isUnlocked()) {
            throw unavailable();
        }
        return extract(unlocked.store, new char[0]);
    }

    private static Revisions revisions(final Data data) {
        final var entries = new LinkedHashMap<String, String>();
        data.entries.forEach((name, value) -> entries.put(name, value.revision));
        return new Revisions(data.revision, entries);
    }

    // Guarded by mutex; proof storage is never transferred to a replacement state.
    private record UnlockedState(KeyStore store, Object identity, Revisions revisions, List<byte[]> reportProofs) {
        private UnlockedState(final KeyStore store, final Object identity, final Revisions revisions) {
            this(store, identity, revisions, new ArrayList<>());
        }
    }

    private static final class ReportProofKey {
        private static final String ALGORITHM = "HmacSHA256";
        private static final SecretKeySpec KEY = newKey();

        private static SecretKeySpec newKey() {
            final var bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            try {
                return new SecretKeySpec(bytes, ALGORITHM);
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }

        private static byte[] tag(final String username, final String password) throws Exception {
            final var mac = Mac.getInstance(ALGORITHM);
            mac.init(KEY);
            // Validated ASCII usernames cannot contain the delimiter; UTF-8 is exact for valid passwords.
            mac.update(username.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) 0);
            final var bytes = password.getBytes(StandardCharsets.UTF_8);
            try {
                return mac.doFinal(bytes);
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    private KeyStore memory(final Data data) throws Exception {
        final var store = KeyStore.getInstance("PKCS12", "SUN");
        store.load(null, null);
        insert(store, data, new char[0]);
        return store;
    }

    private byte[] store(final Data data, final char[] password) throws Exception {
        final var store = KeyStore.getInstance("PKCS12", "SUN");
        store.load(null, password);
        insert(store, data, password);
        final var output = new ByteArrayOutputStream();
        store.store(output, password);
        final var result = output.toByteArray();
        if (result.length > MAX_FILE_BYTES) {
            Arrays.fill(result, (byte) 0);
            throw unavailable();
        }
        return result;
    }

    private void insert(final KeyStore store, final Data data, final char[] password) throws Exception {
        final var bytes = encode(data);
        final var protection = new KeyStore.PasswordProtection(password);
        try {
            store.setEntry(ALIAS, new KeyStore.SecretKeyEntry(new SecretKeySpec(bytes, "HmacSHA256")), protection);
        } finally {
            protection.destroy();
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private Data load(final byte[] bytes, final char[] password) throws Exception {
        final var store = KeyStore.getInstance("PKCS12", "SUN");
        store.load(new ByteArrayInputStream(bytes), password);
        if (store.size() != 1 || !store.containsAlias(ALIAS)) {
            throw unavailable();
        }
        return extract(store, password);
    }

    private Data extract(final KeyStore store, final char[] password) throws Exception {
        final var protection = new KeyStore.PasswordProtection(password);
        byte[] bytes = null;
        try {
            final var entry = (KeyStore.SecretKeyEntry) store.getEntry(ALIAS, protection);
            if (!entry.getSecretKey().getAlgorithm().equalsIgnoreCase("HmacSHA256")) {
                throw unavailable();
            }
            bytes = entry.getSecretKey().getEncoded();
            return parse(bytes);
        } finally {
            protection.destroy();
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    private byte[] encode(final Data data) throws Exception {
        // Wipe the backing buffer as well as its returned copy.
        try (final var output = new WipingOutput();
                final var stream = new DataOutputStream(output)) {
            stream.writeInt(3);
            stream.writeUTF(data.revision);
            stream.writeInt(data.entries.size());
            for (final var entry : data.entries.entrySet()) {
                stream.writeUTF(entry.getKey());
                stream.writeUTF(entry.getValue().revision);
                stream.writeInt(entry.getValue().bytes.length);
                stream.write(entry.getValue().bytes);
            }
            stream.writeInt(data.reportUsers.size());
            for (final var entry : data.reportUsers.entrySet()) {
                stream.writeUTF(entry.getKey());
                stream.writeInt(reportIterations);
                stream.write(entry.getValue().salt);
                stream.write(entry.getValue().hash);
                stream.writeUTF(entry.getValue().role.name());
                stream.writeUTF(entry.getValue().revision.toString());
            }
            stream.flush();
            return output.toByteArray();
        }
    }

    private Data parse(final byte[] bytes) throws Exception {
        final var data = new Data("", new LinkedHashMap<>());
        try (final var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            final var version = input.readInt();
            if (version != 1 && version != 2 && version != 3) {
                throw unavailable();
            }
            data.revision = input.readUTF();
            if (!data.revision.equals(EMPTY_REVISION)) {
                UUID.fromString(data.revision);
            }
            final var size = input.readInt();
            if (size < 0 || size > MAX_ENTRIES) {
                throw unavailable();
            }
            for (int i = 0; i < size; i++) {
                final var name = input.readUTF();
                validName(name);
                final var revision = input.readUTF();
                UUID.fromString(revision);
                final var length = input.readInt();
                if (length < 0 || length > MAX_SECRET_BYTES || data.entries.containsKey(name)) {
                    throw unavailable();
                }
                final var value = input.readNBytes(length);
                data.entries.put(name, new Value(revision, value));
                if (value.length != length) {
                    throw unavailable();
                }
                final var chars = decode(value);
                Arrays.fill(chars, '\0');
            }
            if (version >= 2) {
                final var count = input.readInt();
                if (count < 0 || count > MAX_REPORT_USERS) {
                    throw unavailable();
                }
                for (int i = 0; i < count; i++) {
                    final var username = input.readUTF();
                    validReportUsername(username);
                    if (data.reportUsers.containsKey(username) || input.readInt() != reportIterations) {
                        throw unavailable();
                    }
                    final var salt = input.readNBytes(16);
                    final var account = new ReportAccount(
                            salt,
                            input.readNBytes(32),
                            version == 2 ? ReportRole.VIEWER : ReportRole.valueOf(input.readUTF()),
                            version == 2 ? UUID.nameUUIDFromBytes(salt) : UUID.fromString(input.readUTF()));
                    data.reportUsers.put(username, account);
                    if (account.salt.length != 16 || account.hash.length != 32) {
                        throw unavailable();
                    }
                }
            }
            if (input.read() != -1) {
                throw unavailable();
            }
            return data;
        } catch (final Exception failure) {
            data.close();
            throw failure;
        }
    }

    private static byte[] utf8(final char[] chars) throws Exception {
        if (chars.length > MAX_SECRET_BYTES) {
            throw unavailable();
        }
        final var encoded = StandardCharsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(chars));
        try {
            if (encoded.remaining() > MAX_SECRET_BYTES) {
                throw unavailable();
            }
            final var bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } finally {
            Arrays.fill(encoded.array(), (byte) 0);
        }
    }

    private static char[] decode(final byte[] bytes) throws Exception {
        final var buffer = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes));
        try {
            final var chars = new char[buffer.remaining()];
            buffer.get(chars);
            return chars;
        } finally {
            Arrays.fill(buffer.array(), '\0');
        }
    }

    private static String preview(final byte[] bytes) {
        char[] chars = null;
        try {
            chars = decode(bytes);
            final int count = Character.codePointCount(chars, 0, chars.length);
            if (count <= 8) {
                return "********";
            }
            for (int index = 0; index < chars.length; ) {
                final var point = Character.codePointAt(chars, index, chars.length);
                final var type = Character.getType(point);
                if (Character.isISOControl(point)
                        || type == Character.FORMAT
                        || type == Character.LINE_SEPARATOR
                        || type == Character.PARAGRAPH_SEPARATOR) {
                    return "********";
                }
                index += Character.charCount(point);
            }
            final int first = Character.offsetByCodePoints(chars, 0, chars.length, 0, 2);
            final int last = Character.offsetByCodePoints(chars, 0, chars.length, chars.length, -2);
            return new String(chars, 0, first) + "****" + new String(chars, last, chars.length - last);
        } catch (final Exception failure) {
            throw unavailable();
        } finally {
            if (chars != null) {
                Arrays.fill(chars, '\0');
            }
        }
    }

    private static void validName(final String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid secret name");
        }
    }

    private static void validReportUsername(final String username) {
        if (username == null
                || username.length() > 128
                || !REPORT_USERNAME.matcher(username).matches()) {
            throw new IllegalArgumentException("Invalid report username");
        }
    }

    private static void validReportPassword(final String password) {
        if (password == null || password.isEmpty() || password.length() > MAX_REPORT_PASSWORD_CHARS) {
            throw new IllegalArgumentException("Invalid report password");
        }
        for (int i = 0; i < password.length(); i++) {
            final char c = password.charAt(i);
            if (Character.isISOControl(c)
                    || (Character.isHighSurrogate(c)
                            ? ++i >= password.length() || !Character.isLowSurrogate(password.charAt(i))
                            : Character.isLowSurrogate(c))) {
                throw new IllegalArgumentException("Invalid report password");
            }
        }
    }

    private static void requirePassword(final char[] password) {
        if (password == null || password.length == 0 || password.length > 4096) {
            throw unavailable();
        }
    }

    private static SecurityException unavailable() {
        return new SecurityException("Vault operation unavailable");
    }

    private static final class WipingOutput extends ByteArrayOutputStream {
        @Override
        public void close() {
            Arrays.fill(buf, (byte) 0);
            reset();
        }
    }

    private static final class Value implements AutoCloseable {
        private final String revision;
        private final byte[] bytes;

        private Value(final String revision, final byte[] bytes) {
            this.revision = revision;
            this.bytes = bytes;
        }

        @Override
        public void close() {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static final class Data implements AutoCloseable {
        private String revision;
        private final Map<String, Value> entries;
        private final Map<String, ReportAccount> reportUsers = new LinkedHashMap<>();

        private Data(final String revision, final Map<String, Value> entries) {
            this.revision = revision;
            this.entries = entries;
        }

        @Override
        public void close() {
            entries.values().forEach(Value::close);
            entries.clear();
            reportUsers.values().forEach(ReportAccount::close);
            reportUsers.clear();
        }
    }

    private record ReportAccount(byte[] salt, byte[] hash, ReportRole role, UUID revision) implements AutoCloseable {
        private static ReportAccount create(final String password, final ReportRole role, final int iterations)
                throws Exception {
            final var salt = new byte[16];
            RANDOM.nextBytes(salt);
            try {
                return new ReportAccount(salt, hash(password, salt, iterations), role, UUID.randomUUID());
            } catch (final Exception failure) {
                Arrays.fill(salt, (byte) 0);
                throw failure;
            }
        }

        private static byte[] hash(final String password, final byte[] salt, final int iterations) throws Exception {
            final var chars = password.toCharArray();
            final var spec = new PBEKeySpec(chars, salt, iterations, 256);
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                        .generateSecret(spec)
                        .getEncoded();
            } finally {
                spec.clearPassword();
                Arrays.fill(chars, '\0');
            }
        }

        @Override
        public void close() {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(hash, (byte) 0);
        }
    }
}
