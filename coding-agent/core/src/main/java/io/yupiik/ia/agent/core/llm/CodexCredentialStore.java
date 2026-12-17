/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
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
package io.yupiik.ia.agent.core.llm;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.security.ClearSensitiveDataVault;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import io.yupiik.llm.client.codex.model.CodexTokenStore;
import java.io.IOException;
import java.nio.file.Path;

/** Shared persistence contract for login and lazy refresh. */
record CodexCredentialStore(SensitiveDataVault vault, JsonMapper mapper, CodexSecretRegistration secrets) {
    static SensitiveDataVault clearVault(final CodingAgentConfiguration configuration) {
        final var home = configuration == null
                ? Path.of(System.getProperty("user.home", "."), ".yupiik", "coding-agent")
                : Path.of(configuration.resolveStorageHome());
        return new ClearSensitiveDataVault(home);
    }

    CodexTokenStore load(final String provider) {
        final byte[] bytes;
        try {
            bytes = vault.read(key(provider));
        } catch (final IOException e) {
            throw new IllegalStateException("Cannot read the Codex session: " + e.getMessage(), e);
        }
        if (bytes == null) {
            return null;
        }
        final CodexTokenStore store;
        try {
            store = mapper.fromBytes(CodexTokenStore.class, bytes);
        } catch (final RuntimeException e) {
            // JSON parser diagnostics may include credential contents.
            throw new IllegalStateException("Invalid Codex session in the credential vault");
        }
        secrets.register(store);
        return store;
    }

    byte[] prepare(final CodexTokenStore store) {
        secrets.register(store);
        return mapper.toBytes(store);
    }

    void commit(final String provider, final byte[] bytes) {
        try {
            vault.write(key(provider), bytes);
        } catch (final IOException e) {
            throw new IllegalStateException("Cannot persist the Codex session: " + e.getMessage(), e);
        }
    }

    private static String key(final String provider) {
        return "providers/" + provider + "/codex.auth.json";
    }
}
