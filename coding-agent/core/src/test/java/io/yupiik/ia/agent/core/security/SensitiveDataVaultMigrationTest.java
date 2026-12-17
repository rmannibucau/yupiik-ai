/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.McpOAuthServerConfiguration;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class SensitiveDataVaultMigrationTest {
    private static final String CODEX = "providers/example/codex.auth.json";
    private static final String MCP = "mcp-oauth/" + "a".repeat(64) + ".json";
    private static final byte[] ORIGINAL = "{\"accessToken\":\"original\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] DIFFERENT = "{\"accessToken\":\"different\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] MCP_RECORD = """
            {"accessToken":"mcp","issuer":"https://issuer.example","resource":"https://mcp.example/mcp",
             "tokenEndpoint":"https://issuer.example/token","clientId":"test","expiresAt":0}
            """.getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path home;

    private JsonMapper mapper;

    @BeforeEach
    void setMapper(final JsonMapper mapper) {
        this.mapper = mapper;
    }

    @Test
    void movesOnlyKnownEntriesAndCanRunAgain() throws IOException {
        assumeTrue(Files.getFileStore(home).supportsFileAttributeView(PosixFileAttributeView.class));
        final var clear = new ClearSensitiveDataVault(home);
        clear.write(CODEX, ORIGINAL);
        clear.write(MCP, MCP_RECORD);
        final var other = Files.writeString(home.resolve("mcp-oauth/not-a-hash.json"), "unrelated");
        final var nested = Files.createDirectories(home.resolve("providers/example/nested"));
        Files.writeString(nested.resolve("codex.auth.json"), "unrelated");

        final var destination = new FakeVault();
        assertEquals(2, migrate(destination));
        assertArrayEquals(ORIGINAL, destination.read(CODEX));
        assertArrayEquals(MCP_RECORD, destination.read(MCP));
        assertFalse(Files.exists(home.resolve(CODEX)));
        assertFalse(Files.exists(home.resolve(MCP)));
        assertTrue(Files.exists(other));
        assertTrue(Files.exists(nested.resolve("codex.auth.json")));
        assertEquals(0, migrate(destination));
        assertEquals(2, destination.writes);
    }

    @Test
    void labelsLegacyMcpRecordsOnlyWhenTheConfiguredIdentityMatches() throws IOException {
        assumeTrue(Files.getFileStore(home).supportsFileAttributeView(PosixFileAttributeView.class));
        final var matchingKey = "mcp-oauth/896f1a8a471e94a966994511de26bc2593e72e3aebee2644b4617257bf0b4149.json";
        final var server =
                new McpOAuthServerConfiguration("example", "https://mcp.example/mcp", null, List.of(), true, List.of());
        final var clear = new ClearSensitiveDataVault(home);
        clear.write(matchingKey, MCP_RECORD);
        clear.write(MCP, MCP_RECORD);

        final var names = new HashMap<String, String>();
        final var destination = new FakeVault() {
            @Override
            public void write(final String key, final byte[] value, final String displayName) throws IOException {
                names.put(key, displayName);
                super.write(key, value);
            }
        };
        assertEquals(2, SensitiveDataVaultMigration.migrate(home, destination, List.of(server), mapper));
        assertEquals(Map.of(matchingKey, "example"), names);
        assertArrayEquals(MCP_RECORD, destination.read(matchingKey));
        assertArrayEquals(MCP_RECORD, destination.read(MCP));
    }

    @Test
    void neverOverwritesConflictsButAcceptsAnIdenticalCopy() throws IOException {
        new ClearSensitiveDataVault(home).write(CODEX, ORIGINAL);
        final var destination = new FakeVault();
        destination.entries.put(CODEX, DIFFERENT);

        assertThrows(IOException.class, () -> migrate(destination));
        assertArrayEquals(DIFFERENT, destination.read(CODEX));
        assertArrayEquals(ORIGINAL, Files.readAllBytes(home.resolve(CODEX)));

        destination.entries.put(CODEX, ORIGINAL);
        assertEquals(1, migrate(destination));
        assertFalse(Files.exists(home.resolve(CODEX)));
        assertEquals(0, destination.writes);
    }

    @Test
    void leavesSourceWhenWriteFailsOrCannotBeVerified() throws IOException {
        new ClearSensitiveDataVault(home).write(CODEX, ORIGINAL);
        final var destination = new FakeVault() {
            @Override
            public void write(final String key, final byte[] value) throws IOException {
                throw new IOException("Unavailable");
            }
        };
        assertThrows(IOException.class, () -> migrate(destination));
        assertArrayEquals(ORIGINAL, Files.readAllBytes(home.resolve(CODEX)));

        final var corrupt = new FakeVault() {
            @Override
            public void write(final String key, final byte[] value) throws IOException {
                super.write(key, DIFFERENT);
            }
        };
        assertThrows(IOException.class, () -> migrate(corrupt));
        assertArrayEquals(ORIGINAL, Files.readAllBytes(home.resolve(CODEX)));
    }

    @Test
    void leavesSourceIfItChangedDuringTheCopy() throws IOException {
        final var clear = new ClearSensitiveDataVault(home);
        clear.write(CODEX, ORIGINAL);
        final var destination = new FakeVault() {
            @Override
            public void write(final String key, final byte[] value) throws IOException {
                super.write(key, value);
                clear.write(key, DIFFERENT);
            }
        };
        assertThrows(IOException.class, () -> migrate(destination));
        assertArrayEquals(DIFFERENT, Files.readAllBytes(home.resolve(CODEX)));
    }

    @Test
    void rejectsSymlinkCredentialFiles() throws IOException {
        final var file = home.resolve(CODEX);
        Files.createDirectories(file.getParent());
        final var target = Files.write(home.resolve("unrelated.json"), ORIGINAL);
        try {
            Files.createSymbolicLink(file, target);
        } catch (final UnsupportedOperationException | IOException e) {
            assumeTrue(false, "Symbolic links unavailable: " + e.getMessage());
        }
        final var destination = new FakeVault();
        assertThrows(IOException.class, () -> migrate(destination));
        assertEquals(0, destination.writes);
        assertTrue(Files.isSymbolicLink(file));
        assertArrayEquals(ORIGINAL, Files.readAllBytes(target));
    }

    @Test
    void rejectsOversizedCredentialFilesBeforeWriting() throws IOException {
        final var clear = new ClearSensitiveDataVault(home);
        clear.write(CODEX, new byte[1024 * 1024 + 1]);
        final var destination = new FakeVault();
        assertThrows(IOException.class, () -> migrate(destination));
        assertEquals(0, destination.writes);
        assertTrue(Files.exists(home.resolve(CODEX)));
    }

    @Test
    void leavesInvalidRecordsInClearStorage() throws IOException {
        assertInvalid(CODEX, """
                {"accessToken":"do-not-report-this","expiresAt":["invalid"]}
                """);
        assertInvalid(CODEX, """
                {"unrelated":"do-not-report-this"}
                """);
    }

    @Test
    void leavesMcpRecordsWithMalformedScopeListsInClearStorage() throws IOException {
        assumeTrue(Files.getFileStore(home).supportsFileAttributeView(PosixFileAttributeView.class));
        assertInvalid(MCP, """
                {"accessToken":"do-not-report-this","issuer":"https://issuer.example",
                 "resource":"https://mcp.example/mcp","tokenEndpoint":"https://issuer.example/token",
                 "clientId":"test","expiresAt":0,"requestedScopes":[5]}
                """);
    }

    private void assertInvalid(final String key, final String record) throws IOException {
        final var clear = new ClearSensitiveDataVault(home);
        final var invalid = record.getBytes(StandardCharsets.UTF_8);
        clear.write(key, invalid);
        final var destination = new FakeVault();
        final var error = assertThrows(IOException.class, () -> migrate(destination));
        assertFalse(error.getMessage().contains("do-not-report-this"));
        assertNull(error.getCause());
        assertEquals(0, destination.writes);
        assertArrayEquals(invalid, clear.read(key));
    }

    private int migrate(final FakeVault destination) throws IOException {
        return SensitiveDataVaultMigration.migrate(home, destination, List.of(), mapper);
    }

    private static class FakeVault implements SensitiveDataVault {
        private final Map<String, byte[]> entries = new HashMap<>();
        private int writes;

        @Override
        public byte[] read(final String key) {
            final var bytes = entries.get(key);
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public void write(final String key, final byte[] value) throws IOException {
            writes++;
            entries.put(key, value.clone());
        }

        @Override
        public boolean delete(final String key) {
            throw new AssertionError("Migration must not delete OS vault entries");
        }

        @Override
        public void unlock() {
            throw new AssertionError("Migration must not prompt to unlock");
        }
    }
}
