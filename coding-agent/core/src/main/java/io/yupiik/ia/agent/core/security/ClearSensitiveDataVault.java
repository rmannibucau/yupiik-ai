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
package io.yupiik.ia.agent.core.security;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Stores unencrypted credentials under the storage home. MCP OAuth and named provider secrets
 * require POSIX permissions; Codex retains best-effort privacy on non-POSIX filesystems.
 */
public final class ClearSensitiveDataVault implements SensitiveDataVault {
    private static final Pattern MCP_FILE = Pattern.compile("[0-9a-f]{64}\\.json");
    private static final int MAX_MCP_BYTES = 64 * 1024;
    private static final String PROVIDERS = "providers";
    private static final String CODEX_FILE = "codex.auth.json";
    private static final String MCP_OAUTH = "mcp-oauth";
    private static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> DIRECTORY_MODE = PosixFilePermissions.fromString("rwx------");

    private final Path home;

    public ClearSensitiveDataVault(final Path home) {
        this.home = home.toAbsolutePath().normalize();
    }

    @Override
    public void unlock() {
        // Clear storage is never locked.
    }

    @Override
    public byte[] read(final String key) throws IOException {
        final var entry = entry(key);
        try {
            checkDirectories(entry, false);
            if (entry.kind().requiresPrivateStorage()) {
                checkPrivate(entry.file(), false);
            } else if (!basicAttributes(entry.file()).isRegularFile()) {
                throw new IOException("Codex credentials must be a regular file");
            }
            try (final var in = Files.newInputStream(entry.file(), NOFOLLOW_LINKS)) {
                if (!entry.kind().requiresPrivateStorage()) {
                    return in.readAllBytes();
                }
                final var bytes = in.readNBytes(entry.kind().maxBytes + 1);
                entry.kind().checkSize(bytes);
                return bytes;
            }
        } catch (final NoSuchFileException missing) {
            return null;
        }
    }

    @Override
    public void write(final String key, final byte[] value) throws IOException {
        final var entry = entry(key);
        Objects.requireNonNull(value, "value");
        entry.kind().checkSize(value);
        checkDirectories(entry, true);
        final var directory = entry.file().getParent();
        final var temporary = stage(directory, entry.kind().requiresPrivateStorage());
        try {
            if (entry.kind().requiresPrivateStorage()) {
                checkPrivate(temporary, false);
            }
            Files.write(temporary, value, NOFOLLOW_LINKS, StandardOpenOption.WRITE);
            // Replace the directory entry, never write through an existing symlink or hard link.
            try {
                Files.move(temporary, entry.file(), ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException unsupported) {
                if (entry.kind().requiresPrivateStorage()) {
                    throw unsupported;
                }
                Files.move(temporary, entry.file(), REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path stage(final Path directory, final boolean requirePrivate) throws IOException {
        if (requirePrivate || supportsPosix(directory)) {
            try {
                return Files.createTempFile(
                        directory, "credentials-", ".tmp", PosixFilePermissions.asFileAttribute(FILE_MODE));
            } catch (final UnsupportedOperationException unsupported) {
                throw new IOException("Cannot create a private sensitive data vault file", unsupported);
            }
        }
        return Files.createTempFile(directory, "credentials-", ".tmp");
    }

    @Override
    public boolean delete(final String key) throws IOException {
        final var entry = entry(key);
        try {
            checkDirectories(entry, false);
        } catch (final NoSuchFileException missing) {
            return false;
        }
        // As with legacy MCP logout, a malformed leaf (including a symlink) can be removed.
        return Files.deleteIfExists(entry.file());
    }

    private Entry entry(final String key) throws IOException {
        if (key != null) {
            final var parts = key.split("/", -1);
            if (parts.length == 2
                    && MCP_OAUTH.equals(parts[0])
                    && MCP_FILE.matcher(parts[1]).matches()) {
                return new Entry(home.resolve(MCP_OAUTH).resolve(parts[1]), Kind.MCP);
            }
            if (parts.length == 2 && ProviderSecretKey.DIRECTORY.equals(parts[0])) {
                final String logicalKey;
                try {
                    logicalKey = ProviderSecretKey.of(parts[1]);
                } catch (final IllegalArgumentException invalid) {
                    throw new IOException("Invalid sensitive data vault key", invalid);
                }
                // Avoid device names, trailing dots, and aliases on case-insensitive filesystems.
                return new Entry(home.resolve(parts[0]).resolve(providerSecretFile(logicalKey)), Kind.PROVIDER_SECRET);
            }
            if (parts.length == 3 && PROVIDERS.equals(parts[0]) && CODEX_FILE.equals(parts[2])) {
                final var name = parts[1];
                // Allow legacy provider names, but never a separator, traversal component or Windows stream/drive.
                if (!name.isBlank()
                        && !".".equals(name)
                        && !"..".equals(name)
                        && !name.contains("\\")
                        && !name.contains(":")
                        && !("\\".equals(home.getFileSystem().getSeparator()) && name.endsWith("."))) {
                    try {
                        final var segment = home.getFileSystem().getPath(name);
                        if (segment.getRoot() == null
                                && segment.getNameCount() == 1
                                && name.equals(segment.toString())) {
                            return new Entry(
                                    home.resolve(PROVIDERS).resolve(segment).resolve(CODEX_FILE), Kind.CODEX);
                        }
                    } catch (final InvalidPathException ignored) {
                        // Do not echo an invalid key in the exception.
                    }
                }
            }
        }
        throw new IOException("Invalid sensitive data vault key");
    }

    private void checkDirectories(final Entry entry, final boolean create) throws IOException {
        final var parent = home.getParent();
        if (create && parent != null) {
            // Ancestors above the configured home may be symlinks (e.g. a relocated home).
            // From home downward each directory must be checked without following its final component.
            if (!Files.isDirectory(parent)) {
                Files.createDirectories(parent);
            }
            createDirectory(home, supportsPosix(parent));
        }
        if (entry.kind().requiresPrivateStorage()) {
            final var attributes = posixAttributes(home);
            if (!attributes.isDirectory()
                    || !attributes.owner().equals(currentOwner(home))
                    || attributes.permissions().contains(PosixFilePermission.GROUP_WRITE)
                    || attributes.permissions().contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IOException("Sensitive data vault requires owner-controlled storage home");
            }
            final var directory = entry.file().getParent();
            if (create) {
                createDirectory(directory, true);
            }
            checkPrivate(directory, true);
        } else {
            checkDirectory(home, false);
            checkDirectory(home.resolve(PROVIDERS), create);
            checkDirectory(entry.file().getParent(), create);
        }
    }

    private static void checkDirectory(final Path directory, final boolean create) throws IOException {
        if (create) {
            createDirectory(directory, supportsPosix(directory.getParent()));
        }
        if (!basicAttributes(directory).isDirectory()) {
            throw new IOException("Sensitive data vault requires a real directory");
        }
    }

    private static void createDirectory(final Path directory, final boolean posix) throws IOException {
        try {
            if (posix) {
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(DIRECTORY_MODE));
            } else {
                Files.createDirectory(directory);
            }
        } catch (final FileAlreadyExistsException ignored) {
            // The caller verifies the existing entry, without following symbolic links.
        } catch (final UnsupportedOperationException unsupported) {
            throw new IOException("Cannot create a private sensitive data vault directory", unsupported);
        }
    }

    private static BasicFileAttributes basicAttributes(final Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
    }

    private static PosixFileAttributes posixAttributes(final Path path) throws IOException {
        try {
            return Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        } catch (final UnsupportedOperationException unsupported) {
            throw new IOException("Private sensitive data vault storage requires POSIX file permissions", unsupported);
        }
    }

    private static boolean supportsPosix(final Path directory) throws IOException {
        return Files.getFileStore(directory).supportsFileAttributeView(PosixFileAttributeView.class);
    }

    private static void checkPrivate(final Path path, final boolean directory) throws IOException {
        final var attributes = posixAttributes(path);
        if (!(directory ? attributes.isDirectory() : attributes.isRegularFile())
                || !attributes.owner().equals(currentOwner(path))
                || !attributes.permissions().equals(directory ? DIRECTORY_MODE : FILE_MODE)) {
            throw new IOException("Sensitive data vault storage is not private");
        }
    }

    private static UserPrincipal currentOwner(final Path path) throws IOException {
        final var process = Path.of("/proc/self");
        return path.getFileSystem().equals(process.getFileSystem()) && Files.isDirectory(process)
                ? Files.getOwner(process)
                : path.getFileSystem()
                        .getUserPrincipalLookupService()
                        .lookupPrincipalByName(System.getProperty("user.name"));
    }

    private static String providerSecretFile(final String key) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Required SHA-256 unavailable", impossible);
        }
    }

    private enum Kind {
        CODEX(0),
        MCP(MAX_MCP_BYTES),
        PROVIDER_SECRET(ProviderSecretKey.MAX_BYTES);

        private final int maxBytes;

        Kind(final int maxBytes) {
            this.maxBytes = maxBytes;
        }

        private boolean requiresPrivateStorage() {
            return this != CODEX;
        }

        private void checkSize(final byte[] bytes) throws IOException {
            if (requiresPrivateStorage() && bytes.length > maxBytes) {
                throw new IOException(
                        this == MCP ? "MCP OAuth credentials are too large" : "Provider secret is too large");
            }
        }
    }

    private record Entry(Path file, Kind kind) {}
}
