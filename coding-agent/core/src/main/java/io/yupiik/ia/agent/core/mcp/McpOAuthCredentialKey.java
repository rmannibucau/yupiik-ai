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
package io.yupiik.ia.agent.core.mcp;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.McpOAuthServerConfiguration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Stable vault key shared by runtime credential storage and offline migration. */
public final class McpOAuthCredentialKey {
    public static final String DIRECTORY = "mcp-oauth";

    private McpOAuthCredentialKey() {}

    public static String of(final McpOAuthServerConfiguration server, final JsonMapper mapper) {
        final var identity = new ArrayList<>(List.of(
                server.name(),
                server.url(),
                Objects.toString(server.clientId(), ""),
                server.scopes(),
                Objects.toString(server.resource(), ""),
                server.trustedOrigins()));
        // Preserve existing confidential cache keys without hashing or persisting the client secret.
        if (server.issuer() != null) {
            identity.add(server.clientSecret() == null ? List.of("public-issuer", server.issuer()) : server.issuer());
        }
        if (server.clientMetadataDocument() != null) {
            identity.add(List.of("client-metadata-document", server.clientMetadataDocument()));
        }
        try {
            return DIRECTORY + '/'
                    + HexFormat.of()
                            .formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.toBytes(identity)))
                    + ".json";
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
