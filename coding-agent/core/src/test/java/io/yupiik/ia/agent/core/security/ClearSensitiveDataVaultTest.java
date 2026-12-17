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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClearSensitiveDataVaultTest {
    private static final String CODEX = "providers/team.dev/codex.auth.json";
    private static final String MCP = "mcp-oauth/" + "0123456789abcdef".repeat(4) + ".json";
    private static final byte[] INITIAL = {0, 1, 2};
    private static final byte[] UPDATED = {3, 4};

    @TempDir
    Path root;

    @Test
    void codexReadsLegacyFilesAndReplacesThemPrivately() throws IOException {
        final var home = root.resolve("absent").resolve("home");
        final var vault = new ClearSensitiveDataVault(home);
        final var file = home.resolve(CODEX);
        assertNull(vault.read(CODEX));
        assertFalse(vault.delete(CODEX));
        assertFalse(Files.exists(home));

        vault.write(CODEX, INITIAL);
        assertArrayEquals(INITIAL, Files.readAllBytes(file));
        final var posix = Files.getFileStore(root).supportsFileAttributeView("posix");
        if (posix) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        }
        assertArrayEquals(INITIAL, vault.read(CODEX));
        vault.write(CODEX, UPDATED);
        assertArrayEquals(UPDATED, Files.readAllBytes(file));
        if (posix) {
            assertMode(file, "rw-------");
        }
        try (final var children = Files.list(file.getParent())) {
            assertEquals(List.of(file), children.toList());
        }
        assertTrue(vault.delete(CODEX));
        assertNull(vault.read(CODEX));
        assertFalse(vault.delete(CODEX));
    }

    @Test
    void mcpChecksModesAndSizeAndCanReplaceOrDeleteInsecureLeaves() throws IOException {
        requirePosix();
        final var vault = new ClearSensitiveDataVault(root);
        final var file = root.resolve(MCP);
        final var directory = file.getParent();
        assertNull(vault.read(MCP));
        assertFalse(vault.delete(MCP));
        assertThrows(IOException.class, () -> vault.write(MCP, new byte[65_537]));
        assertFalse(Files.exists(directory));

        vault.write(MCP, INITIAL);
        assertMode(directory, "rwx------");
        assertMode(file, "rw-------");
        assertArrayEquals(INITIAL, Files.readAllBytes(file));
        assertArrayEquals(INITIAL, vault.read(MCP));
        Files.write(file, new byte[65_536]);
        assertEquals(65_536, vault.read(MCP).length);
        Files.write(file, new byte[65_537]);
        assertThrows(IOException.class, () -> vault.read(MCP));
        Files.write(file, INITIAL);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, () -> vault.read(MCP));
        vault.write(MCP, UPDATED);
        assertMode(file, "rw-------");
        assertArrayEquals(UPDATED, vault.read(MCP));

        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-x---"));
        reject(vault, MCP);
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxrwx---"));
        try {
            reject(vault, MCP);
        } finally {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertTrue(vault.delete(MCP));
        assertFalse(vault.delete(MCP));
    }

    @Test
    void rejectsInvalidKeysBeforeCreatingDirectories() {
        final var home = root.resolve("home");
        final var vault = new ClearSensitiveDataVault(home);
        for (final var key : List.of(
                "/" + CODEX,
                "providers/../codex.auth.json",
                "providers/./codex.auth.json",
                "providers//codex.auth.json",
                "providers/one/two/codex.auth.json",
                "providers/a\\b/codex.auth.json",
                "providers/C:/codex.auth.json",
                "providers/one/codex.auth.json/",
                "mcp-oauth/123.json",
                "mcp-oauth/" + "x".repeat(64) + ".json",
                "provider-secrets/",
                "provider-secrets/../escape",
                "provider-secrets/a\\b",
                "provider-secrets/C:",
                "provider-secrets/.env",
                "provider-secrets/" + "a".repeat(129))) {
            reject(vault, key);
        }
        assertFalse(Files.exists(home));
    }

    @Test
    void allowsSymlinkAboveHomeButRejectsLinkedHomeAndManagedDirectories() throws IOException {
        requirePosix();
        final var target = Files.createDirectory(root.resolve("target"));
        final var alias = Files.createSymbolicLink(root.resolve("alias"), target);
        final var vault = new ClearSensitiveDataVault(alias.resolve("home"));
        vault.write(MCP, INITIAL);
        assertArrayEquals(INITIAL, Files.readAllBytes(target.resolve("home").resolve(MCP)));
        assertArrayEquals(INITIAL, vault.read(MCP));
        assertTrue(vault.delete(MCP));

        final var linkedHome = new ClearSensitiveDataVault(alias);
        reject(linkedHome, MCP);
        reject(linkedHome, CODEX);
        final var home = target.resolve("home");
        Files.createSymbolicLink(home.resolve("providers"), target);
        reject(vault, CODEX);
        assertFalse(Files.exists(target.resolve("team.dev")));
        Files.delete(home.resolve("providers"));
        Files.createDirectory(home.resolve("providers"));
        Files.createSymbolicLink(home.resolve("providers/team.dev"), target);
        reject(vault, CODEX);
        Files.delete(home.resolve("mcp-oauth"));
        Files.createSymbolicLink(home.resolve("mcp-oauth"), target);
        reject(vault, MCP);
    }

    @Test
    void finalSymlinksAreNeverFollowed() throws IOException {
        requirePosix();
        final var vault = new ClearSensitiveDataVault(root);
        final var target = Files.write(root.resolve("target"), INITIAL);
        for (final var key : List.of(CODEX, MCP)) {
            final var file = root.resolve(key);
            vault.write(key, INITIAL);
            Files.delete(file);
            Files.createSymbolicLink(file, target);
            assertThrows(IOException.class, () -> vault.read(key));
            vault.write(key, UPDATED);
            assertFalse(Files.isSymbolicLink(file));
            assertArrayEquals(UPDATED, vault.read(key));
            Files.delete(file);
            Files.createSymbolicLink(file, target);
            assertTrue(vault.delete(key));
            assertArrayEquals(INITIAL, Files.readAllBytes(target));
        }
    }

    @Test
    void namedProviderSecretsArePrivateBoundedAndCaseSensitive() throws IOException {
        requirePosix();
        final var vault = new ClearSensitiveDataVault(root);
        final var key = "provider-secrets/CON.";
        final var alternateKey = "provider-secrets/con.";
        final var directory = root.resolve("provider-secrets");
        assertNull(vault.read(key));
        assertFalse(vault.delete(key));
        final var oversized = new byte[ProviderSecretKey.MAX_BYTES + 1];
        assertThrows(IOException.class, () -> vault.write(key, oversized));
        assertFalse(Files.exists(directory));

        vault.write(key, INITIAL);
        final Path file;
        try (final var children = Files.list(directory)) {
            file = children.toList().getFirst();
        }
        assertTrue(file.getFileName().toString().matches("[0-9a-f]{64}"));
        assertMode(directory, "rwx------");
        assertMode(file, "rw-------");
        vault.write(alternateKey, UPDATED);
        assertArrayEquals(INITIAL, vault.read(key));
        assertArrayEquals(UPDATED, vault.read(alternateKey));

        vault.write(key, new byte[ProviderSecretKey.MAX_BYTES]);
        assertEquals(ProviderSecretKey.MAX_BYTES, vault.read(key).length);
        Files.write(file, oversized);
        assertThrows(IOException.class, () -> vault.read(key));
        Files.write(file, INITIAL);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, () -> vault.read(key));
        vault.write(key, UPDATED);
        assertMode(file, "rw-------");
        assertTrue(vault.delete(key));
        assertNull(vault.read(key));
        assertArrayEquals(UPDATED, vault.read(alternateKey));
    }

    @Test
    void namedProviderSecretsNeverFollowManagedSymlinks() throws IOException {
        requirePosix();
        final var vault = new ClearSensitiveDataVault(root);
        final var key = "provider-secrets/team-key";
        final var directory = root.resolve("provider-secrets");
        final var target = Files.write(root.resolve("target"), INITIAL);
        Files.createSymbolicLink(directory, root);
        reject(vault, key);
        Files.delete(directory);

        vault.write(key, INITIAL);
        final Path file;
        try (final var children = Files.list(directory)) {
            file = children.toList().getFirst();
        }
        Files.delete(file);
        Files.createSymbolicLink(file, target);
        assertThrows(IOException.class, () -> vault.read(key));
        vault.write(key, UPDATED);
        assertFalse(Files.isSymbolicLink(file));
        assertArrayEquals(UPDATED, vault.read(key));
        assertArrayEquals(INITIAL, Files.readAllBytes(target));
    }

    @Test
    void removesStagingFileWhenReplacementFails() throws IOException {
        final var vault = new ClearSensitiveDataVault(root);
        final var file = root.resolve(CODEX);
        Files.createDirectories(file);
        final var child = Files.write(file.resolve("child"), INITIAL);
        assertThrows(IOException.class, () -> vault.write(CODEX, UPDATED));
        assertArrayEquals(INITIAL, Files.readAllBytes(child));
        try (final var children = Files.list(file.getParent())) {
            assertEquals(List.of(file), children.toList());
        }
    }

    private static void reject(final SensitiveDataVault vault, final String key) {
        assertThrows(IOException.class, () -> vault.read(key));
        assertThrows(IOException.class, () -> vault.write(key, INITIAL));
        assertThrows(IOException.class, () -> vault.delete(key));
    }

    private void requirePosix() throws IOException {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
    }

    private static void assertMode(final Path path, final String mode) throws IOException {
        assertEquals(PosixFilePermissions.fromString(mode), Files.getPosixFilePermissions(path));
    }
}
