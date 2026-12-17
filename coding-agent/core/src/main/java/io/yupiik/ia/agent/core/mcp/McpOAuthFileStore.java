/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.mcp;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import io.yupiik.ai.mcp.client.McpOAuth;
import io.yupiik.ai.mcp.client.McpOAuth.Credentials;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.McpOAuthServerConfiguration;
import io.yupiik.ia.agent.core.security.ClearSensitiveDataVault;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Set;
import java.util.TreeMap;

final class McpOAuthFileStore implements McpOAuth.Store {
    private static final Object[] REFRESH_LOCKS =
            java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();
    private static final String DIRECTORY_MODE = "rwx------";
    private static final String FILE_MODE = "rw-------";
    private final Path directory;
    private final Path lock;
    private final String key;
    private final String serverName;
    private final SensitiveDataVault vault;
    private final JsonMapper mapper;
    private long generation;

    McpOAuthFileStore(final Path storageHome, final McpOAuthServerConfiguration server, final JsonMapper mapper) {
        this(storageHome, server, mapper, new ClearSensitiveDataVault(storageHome));
    }

    McpOAuthFileStore(
            final Path storageHome,
            final McpOAuthServerConfiguration server,
            final JsonMapper mapper,
            final SensitiveDataVault vault) {
        this.directory = storageHome.toAbsolutePath().normalize().resolve(McpOAuthCredentialKey.DIRECTORY);
        this.mapper = mapper;
        this.vault = vault;
        this.serverName = server.name();
        this.key = McpOAuthCredentialKey.of(server, mapper);
        this.lock = directory.getParent().resolve(key + ".lock");
    }

    @Override
    public synchronized Credentials load() throws IOException {
        final byte[] bytes;
        try {
            bytes = vault.read(key);
        } catch (final IOException | RuntimeException ignored) {
            throw McpOAuthStorageException.vaultUnavailable();
        }
        return bytes == null ? null : McpOAuthCredentialRecord.decode(mapper, bytes);
    }

    @Override
    public synchronized void save(final Credentials credentials) throws IOException {
        write(credentials);
        generation++;
    }

    synchronized boolean clear() throws IOException {
        generation++;
        try {
            return vault.delete(key);
        } catch (final IOException | RuntimeException ignored) {
            throw McpOAuthStorageException.vaultUnavailable();
        }
    }

    synchronized McpOAuth.Store forClient(final Credentials initial) {
        final var activeGeneration = ++generation;
        return new McpOAuth.Store() {
            private Credentials persisted = initial;

            @Override
            public Credentials load() throws IOException {
                synchronized (McpOAuthFileStore.this) {
                    return activeGeneration == generation ? McpOAuthFileStore.this.load() : null;
                }
            }

            @Override
            public void save(final Credentials credentials) throws IOException {
                synchronized (McpOAuthFileStore.this) {
                    if (activeGeneration != generation || !persisted.equals(McpOAuthFileStore.this.load())) {
                        throw new IOException("MCP OAuth credentials changed; reconnect before refreshing");
                    }
                    write(credentials);
                    persisted = credentials;
                }
            }

            @Override
            public Credentials refresh(final Credentials expected, final McpOAuth.Refresh exchange)
                    throws IOException, InterruptedException {
                synchronized (McpOAuthFileStore.this) {
                    final var current = load();
                    if (!expected.equals(current)) {
                        return current;
                    }
                    // FileChannel locks are process-wide; serialize same-JVM contenders before locking the file.
                    synchronized (lockMonitor()) {
                        try (final var channel = openRefreshLock();
                                final var ignored = acquireRefreshLock(channel, true)) {
                            final var latest = load();
                            if (!expected.equals(latest)) {
                                return latest;
                            }
                            final var fresh = exchange.apply(latest);
                            if (!latest.equals(load())) {
                                throw new IOException("MCP OAuth credentials changed; reconnect before refreshing");
                            }
                            write(fresh);
                            persisted = fresh;
                            return fresh;
                        }
                    }
                }
            }
        };
    }

    private void write(final Credentials credentials) throws IOException {
        final var values = new TreeMap<String, Object>();
        values.put("issuer", credentials.issuer());
        values.put("resource", credentials.resource());
        values.put("tokenEndpoint", credentials.tokenEndpoint());
        values.put("clientId", credentials.clientId());
        values.put("accessToken", credentials.accessToken());
        values.put("refreshToken", credentials.refreshToken());
        values.put("expiresAt", credentials.expiresAt());
        values.put("requestedScopes", credentials.requestedScopes());
        values.put("grantedScopes", credentials.grantedScopes());
        final var bytes = mapper.toBytes(values);
        if (bytes.length > McpOAuthCredentialRecord.MAX_BYTES) {
            throw new IOException("MCP OAuth credentials are too large");
        }

        try {
            vault.write(key, bytes, serverName);
        } catch (final IOException | RuntimeException ignored) {
            throw McpOAuthStorageException.vaultUnavailable();
        }
    }

    void checkRefreshLock() throws IOException {
        synchronized (lockMonitor()) {
            // A lock held by another process is usable; do not wait for it before login.
            try (final var channel = openRefreshLock();
                    final var ignored = acquireRefreshLock(channel, false)) {
                // Do not hold the lock across interactive authorization.
            }
        }
    }

    private Object lockMonitor() {
        return REFRESH_LOCKS[Math.floorMod(lock.hashCode(), REFRESH_LOCKS.length)];
    }

    private FileChannel openRefreshLock() throws IOException {
        try {
            ensureLockDirectory();
            try {
                checkPrivate(lock, false);
            } catch (final NoSuchFileException ignored) {
                // Create the missing lock with private permissions.
            }
            final var channel = FileChannel.open(
                    lock,
                    Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FILE_MODE)));
            try {
                checkPrivate(lock, false);
                return channel;
            } catch (final IOException | RuntimeException e) {
                try (channel) {
                    throw e;
                }
            }
        } catch (final IOException | UnsupportedOperationException | SecurityException ignored) {
            throw McpOAuthStorageException.refreshLockUnavailable();
        }
    }

    private static FileLock acquireRefreshLock(final FileChannel channel, final boolean blocking) throws IOException {
        try {
            return blocking ? channel.lock() : channel.tryLock();
        } catch (final FileLockInterruptionException interrupted) {
            throw interrupted;
        } catch (final IOException | UnsupportedOperationException | SecurityException ignored) {
            throw McpOAuthStorageException.refreshLockUnavailable();
        }
    }

    // Keep the legacy lock path for cross-process refresh. This file carries no credential data
    // and is required even if the vault backend stores credentials outside the storage home.
    private void ensureLockDirectory() throws IOException {
        Files.createDirectories(directory.getParent());
        checkStorageHome();
        try {
            Files.createDirectory(
                    directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(DIRECTORY_MODE)));
        } catch (final FileAlreadyExistsException ignored) {
            // Verify the existing entry below, without following symbolic links.
        } catch (final UnsupportedOperationException e) {
            throw new IOException("MCP OAuth credential storage requires POSIX file permissions");
        }
        checkPrivate(directory, true);
    }

    private static void checkPrivate(final Path path, final boolean directory) throws IOException {
        final var attributes = attributes(path);
        if (!(directory ? attributes.isDirectory() : attributes.isRegularFile())
                || !attributes.owner().equals(currentOwner(path))
                || !attributes
                        .permissions()
                        .equals(PosixFilePermissions.fromString(directory ? DIRECTORY_MODE : FILE_MODE))) {
            throw new IOException("MCP OAuth credential storage is not private");
        }
    }

    private void checkStorageHome() throws IOException {
        final var home = directory.getParent();
        final var attributes = attributes(home);
        if (!attributes.isDirectory()
                || !attributes.owner().equals(currentOwner(home))
                || attributes.permissions().contains(PosixFilePermission.GROUP_WRITE)
                || attributes.permissions().contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new IOException("MCP OAuth requires owner-controlled storage home");
        }
    }

    private static PosixFileAttributes attributes(final Path path) throws IOException {
        try {
            return Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        } catch (final UnsupportedOperationException e) {
            throw new IOException("MCP OAuth credential storage requires POSIX file permissions");
        }
    }

    static UserPrincipal currentOwner(final Path path) throws IOException {
        return Files.isDirectory(Path.of("/proc/self"))
                ? Files.getOwner(Path.of("/proc/self"))
                : path.getFileSystem()
                        .getUserPrincipalLookupService()
                        .lookupPrincipalByName(System.getProperty("user.name"));
    }
}
