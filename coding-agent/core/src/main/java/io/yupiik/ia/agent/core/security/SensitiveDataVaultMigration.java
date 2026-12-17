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

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.McpOAuthServerConfiguration;
import io.yupiik.ia.agent.core.mcp.McpOAuthCredentialKey;
import io.yupiik.ia.agent.core.mcp.McpOAuthCredentialRecord;
import io.yupiik.llm.client.codex.model.CodexTokenStore;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

/** Offline, one-way migration of the known legacy OAuth credential files. */
public final class SensitiveDataVaultMigration {
    private static final String CODEX_FILE = "codex.auth.json";
    private static final Pattern MCP_FILE = Pattern.compile("[0-9a-f]{64}\\.json");
    private static final int MAX_DIRECTORY_ENTRIES = 4_096;
    private static final long MAX_CREDENTIAL_BYTES = 1024 * 1024;

    private SensitiveDataVaultMigration() {}

    /**
     * Moves credentials one at a time, stopping at the first failure. All writers to both vaults must be stopped:
     * the vault SPI does not support conditional writes or deletes.
     *
     * @return the number of verified clear copies removed
     */
    public static int migrate(
            final Path storageHome,
            final SensitiveDataVault destination,
            final List<McpOAuthServerConfiguration> servers,
            final JsonMapper mapper)
            throws IOException {
        final var namesByKey = new HashMap<String, String>();
        for (final var server : servers) {
            if (server != null && server.name() != null && !server.name().isBlank() && server.url() != null) {
                namesByKey.put(McpOAuthCredentialKey.of(server, mapper), server.name());
            }
        }
        final var home = storageHome.toAbsolutePath().normalize();
        final var keys = keys(home);
        final var source = new ClearSensitiveDataVault(home);
        for (final var key : keys) {
            checkRegularFile(home.resolve(key), key);
            final var bytes = source.read(key);
            if (bytes == null) {
                throw new IOException("Clear credential disappeared during migration: " + key);
            }
            validate(key, bytes, mapper);
            final var existing = destination.read(key);
            if (existing == null) {
                final var name = namesByKey.get(key);
                if (name == null) {
                    destination.write(key, bytes);
                } else {
                    destination.write(key, bytes, name);
                }
                if (!Arrays.equals(bytes, destination.read(key))) {
                    throw new IOException("Could not verify the OS vault copy: " + key);
                }
            } else if (!Arrays.equals(bytes, existing)) {
                throw new IOException("OS vault already contains a different credential: " + key);
            }
            if (!checkRegularFile(home.resolve(key), key)
                    || !Arrays.equals(bytes, source.read(key))
                    || !source.delete(key)) {
                throw new IOException("Clear credential changed or disappeared during migration: " + key);
            }
        }
        return keys.size();
    }

    private static void validate(final String key, final byte[] bytes, final JsonMapper mapper) throws IOException {
        try {
            if (!key.startsWith("providers/")) {
                McpOAuthCredentialRecord.decode(mapper, bytes);
                return;
            }
            final var record = mapper.fromBytes(CodexTokenStore.class, bytes);
            if (record != null && (present(record.accessToken()) || present(record.refreshToken()))) {
                return;
            }
        } catch (final IOException | RuntimeException ignored) {
            // Parser diagnostics may include credential contents.
        }
        throw new IOException("Invalid clear OAuth credential record: " + key);
    }

    private static boolean present(final String value) {
        return value != null && !value.isBlank();
    }

    private static List<String> keys(final Path home) throws IOException {
        final var homeAttributes = attributes(home);
        if (homeAttributes == null) {
            return List.of();
        }
        if (!homeAttributes.isDirectory()) {
            throw new IOException("Vault migration requires a non-symlink storage home directory");
        }

        final var keys = new ArrayList<String>();
        for (final var provider : entries(home.resolve("providers"))) {
            final var name = provider.getFileName().toString();
            final var attributes = attributes(provider);
            if (attributes == null || !attributes.isDirectory()) {
                continue;
            }
            addIfRegular(keys, "providers/" + name + '/' + CODEX_FILE, provider.resolve(CODEX_FILE));
        }
        for (final var file : entries(home.resolve(McpOAuthCredentialKey.DIRECTORY))) {
            final var name = file.getFileName().toString();
            if (MCP_FILE.matcher(name).matches()) {
                addIfRegular(keys, McpOAuthCredentialKey.DIRECTORY + '/' + name, file);
            }
        }
        keys.sort(null);
        return keys;
    }

    private static List<Path> entries(final Path directory) throws IOException {
        final var attributes = attributes(directory);
        if (attributes == null) {
            return List.of();
        }
        if (!attributes.isDirectory()) {
            throw new IOException("Vault migration requires a non-symlink directory: " + directory.getFileName());
        }
        final var entries = new ArrayList<Path>();
        try (final var stream = Files.newDirectoryStream(directory)) {
            for (final var entry : stream) {
                if (entries.size() == MAX_DIRECTORY_ENTRIES) {
                    throw new IOException("Too many directory entries for vault migration: " + directory.getFileName());
                }
                entries.add(entry);
            }
        } catch (final DirectoryIteratorException e) {
            throw e.getCause();
        }
        return entries;
    }

    private static void addIfRegular(final List<String> keys, final String key, final Path path) throws IOException {
        if (checkRegularFile(path, key)) {
            keys.add(key);
        }
    }

    private static boolean checkRegularFile(final Path path, final String key) throws IOException {
        final var attributes = attributes(path);
        if (attributes == null) {
            return false;
        }
        if (!attributes.isRegularFile()) {
            throw new IOException("Vault migration requires a regular, non-symlink credential file: " + key);
        }
        if (attributes.size() > MAX_CREDENTIAL_BYTES) {
            throw new IOException("Credential file is too large for vault migration: " + key);
        }
        return true;
    }

    private static BasicFileAttributes attributes(final Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        } catch (final NoSuchFileException ignored) {
            return null;
        }
    }
}
