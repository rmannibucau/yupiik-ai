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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ai.mcp.client.McpOAuth.Credentials;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.McpOAuthServerConfiguration;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class McpOAuthFileStoreTest {
    @TempDir
    Path home;

    @BeforeEach
    void requirePosix() throws IOException {
        assumeTrue(Files.getFileStore(home).supportsFileAttributeView("posix"));
    }

    @Test
    void persistsRefreshAndRejectsLateWriteAfterLogout(final JsonMapper mapper) throws IOException {
        final var store = store("https://mcp.example/mcp", mapper);
        assertNull(store.load());
        assertFalse(Files.exists(home.resolve("mcp-oauth")));
        store.save(credentials("initial"));
        final var client = store.forClient(store.load());
        client.save(credentials("refreshed"));
        assertEquals(
                credentials("refreshed"),
                store("https://mcp.example/mcp", mapper).load());
        assertNull(store("https://other.example/mcp", mapper).load());

        final var directory = home.resolve("mcp-oauth");
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
        try (final var children = Files.list(directory)) {
            final var files = children.toList();
            assertEquals(1, files.size());
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(files.getFirst()));
        }
        assertTrue(store.clear());
        assertNull(client.load());
        assertThrows(IOException.class, () -> client.save(credentials("late-refresh")));
        assertNull(store.load());
        assertFalse(store.clear());
    }

    @Test
    void refreshThroughVaultRetainsLockAndLogoutInvalidatesClient(final JsonMapper mapper) throws Exception {
        final var records = new HashMap<String, byte[]>();
        final var vault = new SensitiveDataVault() {
            @Override
            public byte[] read(final String key) {
                return records.get(key);
            }

            @Override
            public void write(final String key, final byte[] value) {
                throw new AssertionError("MCP writes must provide a display name");
            }

            @Override
            public void write(final String key, final byte[] value, final String displayName) {
                assertEquals("example", displayName);
                records.put(key, value);
            }

            @Override
            public boolean delete(final String key) {
                return records.remove(key) != null;
            }
        };
        final var server =
                new McpOAuthServerConfiguration("example", "https://mcp.example/mcp", null, List.of(), true, List.of());
        final var store = new McpOAuthFileStore(home, server, mapper, vault);
        final var anotherStore = new McpOAuthFileStore(home, server, mapper, vault);
        final var initial = credentials("initial");
        final var rotated = credentials("rotated");
        store.save(initial);
        final var client = store.forClient(store.load());
        final var otherClient = anotherStore.forClient(anotherStore.load());

        final var key = records.keySet().iterator().next();
        assertEquals("mcp-oauth/896f1a8a471e94a966994511de26bc2593e72e3aebee2644b4617257bf0b4149.json", key);
        store.checkRefreshLock();
        final var lock = home.resolve(key + ".lock");
        Files.setPosixFilePermissions(lock, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(
                McpOAuthStorageException.class,
                () -> client.refresh(initial, ignored -> {
                    throw new AssertionError("must not exchange a refresh token without a private lock");
                }));
        Files.setPosixFilePermissions(lock, PosixFilePermissions.fromString("rw-------"));
        assertEquals(rotated, client.refresh(initial, ignored -> rotated));
        assertEquals(rotated, otherClient.refresh(initial, ignored -> {
            throw new AssertionError("The other client must reuse the rotated credentials");
        }));
        assertFalse(Files.exists(home.resolve(key)));
        assertEquals(0, Files.size(lock));
        assertTrue(store.clear());
        assertTrue(records.isEmpty());
        assertNull(client.load());
        assertThrows(IOException.class, () -> client.save(rotated));
    }

    @Test
    void doesNotReadPublicFilesOrFollowCredentialSymlinks(final JsonMapper mapper) throws IOException {
        final var store = store("https://mcp.example/mcp", mapper);
        store.save(credentials("initial"));
        final Path file;
        try (final var children = Files.list(home.resolve("mcp-oauth"))) {
            file = children.findFirst().orElseThrow();
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, store::load);
        Files.delete(file);
        final var unrelated = Files.writeString(home.resolve("other"), "unchanged");
        Files.createSymbolicLink(file, unrelated);
        assertThrows(IOException.class, store::load);
        assertTrue(store.clear());
        assertEquals("unchanged", Files.readString(unrelated));
    }

    @Test
    void changingTheMetadataDocumentDoesNotReuseCredentials(final JsonMapper mapper) throws IOException {
        final var url = "https://mcp.example/mcp";
        final var document = "https://clients.example/yca.json";
        final var initialStore = documentStore(url, document, mapper);
        initialStore.save(credentials("initial"));

        assertEquals(
                credentials("initial"), documentStore(url, document, mapper).load());
        assertNull(
                documentStore(url, "https://clients.example/other.json", mapper).load());
        assertNull(store(url, mapper).load());
    }

    private McpOAuthFileStore documentStore(final String url, final String document, final JsonMapper mapper) {
        return new McpOAuthFileStore(
                home,
                new McpOAuthServerConfiguration(
                        "example",
                        url,
                        null,
                        List.of(),
                        true,
                        List.of(),
                        null,
                        List.of(),
                        null,
                        null,
                        "http://127.0.0.1:53682/callback",
                        document),
                mapper);
    }

    private McpOAuthFileStore store(final String url, final JsonMapper mapper) {
        return new McpOAuthFileStore(
                home, new McpOAuthServerConfiguration("example", url, null, List.of(), true, List.of()), mapper);
    }

    private Credentials credentials(final String token) {
        return new Credentials(
                "https://auth.example",
                "https://mcp.example/mcp",
                "https://auth.example/token",
                "client",
                token,
                "refresh",
                1234);
    }
}
