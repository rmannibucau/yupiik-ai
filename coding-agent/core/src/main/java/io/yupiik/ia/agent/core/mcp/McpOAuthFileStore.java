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
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import io.yupiik.ai.mcp.client.McpOAuth;
import io.yupiik.ai.mcp.client.McpOAuth.Credentials;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.McpOAuthServerConfiguration;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

final class McpOAuthFileStore implements McpOAuth.Store {
    private static final Object[] REFRESH_LOCKS =
            java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();
    private static final int MAX_BYTES = 64 * 1024;
    private static final String DIRECTORY_MODE = "rwx------";
    private static final String FILE_MODE = "rw-------";
    private final Path directory;
    private final Path file;
    private final JsonMapper mapper;
    private long generation;

    McpOAuthFileStore(final Path storageHome, final McpOAuthServerConfiguration server, final JsonMapper mapper) {
        this.directory = storageHome.toAbsolutePath().normalize().resolve("mcp-oauth");
        this.mapper = mapper;
        try {
            final var identity = new ArrayList<>(List.of(
                    server.name(),
                    server.url(),
                    Objects.toString(server.clientId(), ""),
                    server.scopes(),
                    Objects.toString(server.resource(), ""),
                    server.trustedOrigins()));
            // Preserve existing confidential cache keys without hashing or persisting the client secret.
            if (server.issuer() != null) {
                identity.add(
                        server.clientSecret() == null ? List.of("public-issuer", server.issuer()) : server.issuer());
            }
            if (server.clientMetadataDocument() != null) {
                identity.add(List.of("client-metadata-document", server.clientMetadataDocument()));
            }
            final var key = mapper.toBytes(identity);
            file = directory.resolve(HexFormat.of()
                            .formatHex(MessageDigest.getInstance("SHA-256").digest(key)) + ".json");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public synchronized Credentials load() throws IOException {
        try {
            checkStorageHome();
            checkPrivate(directory, true);
            checkPrivate(file, false);
            try (final var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                final var bytes = in.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) {
                    throw new IOException("MCP OAuth credential file is too large");
                }
                final var values = mapper.fromString(Map.class, new String(bytes, StandardCharsets.UTF_8));
                return new Credentials(
                        (String) values.get("issuer"),
                        (String) values.get("resource"),
                        (String) values.get("tokenEndpoint"),
                        (String) values.get("clientId"),
                        (String) values.get("accessToken"),
                        (String) values.get("refreshToken"),
                        ((Number) values.get("expiresAt")).longValue(),
                        values.get("requestedScopes") instanceof List<?> scopes
                                ? scopes.stream().map(String.class::cast).toList()
                                : List.of(),
                        values.get("grantedScopes") instanceof List<?> scopes
                                ? scopes.stream().map(String.class::cast).toList()
                                : null);
            } catch (final RuntimeException e) {
                throw new IOException("Invalid MCP OAuth credential file");
            }
        } catch (final NoSuchFileException e) {
            return null;
        }
    }

    @Override
    public synchronized void save(final Credentials credentials) throws IOException {
        write(credentials);
        generation++;
    }

    synchronized boolean clear() throws IOException {
        generation++;
        try {
            checkStorageHome();
            checkPrivate(directory, true);
        } catch (final NoSuchFileException e) {
            return false;
        }
        // Deleting a bad entry is safe: deleteIfExists never follows a final symlink.
        return Files.deleteIfExists(file);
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
                    synchronized (REFRESH_LOCKS[Math.floorMod(file.hashCode(), REFRESH_LOCKS.length)]) {
                        final var lock = file.resolveSibling(file.getFileName() + ".lock");
                        try (final var channel = FileChannel.open(
                                lock,
                                Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS),
                                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FILE_MODE)))) {
                            checkPrivate(lock, false);
                            try (final var ignored = channel.lock()) {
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
        if (bytes.length > MAX_BYTES) {
            throw new IOException("MCP OAuth credentials are too large");
        }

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
        final var temporary = Files.createTempFile(
                directory,
                "credentials-",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FILE_MODE)));
        try {
            Files.write(temporary, bytes, NOFOLLOW_LINKS, StandardOpenOption.WRITE);
            Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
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
