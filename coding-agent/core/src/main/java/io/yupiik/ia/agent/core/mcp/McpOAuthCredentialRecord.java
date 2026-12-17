/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.mcp;

import io.yupiik.ai.mcp.client.McpOAuth.Credentials;
import io.yupiik.fusion.json.JsonMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Decodes the persisted MCP OAuth format for both runtime and offline migration. */
public final class McpOAuthCredentialRecord {
    static final int MAX_BYTES = 64 * 1024;

    private McpOAuthCredentialRecord() {}

    public static Credentials decode(final JsonMapper mapper, final byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) {
            throw new IOException("MCP OAuth credential record is too large");
        }
        try {
            final Map<?, ?> values = mapper.fromBytes(Map.class, bytes);
            return new Credentials(
                    required(values, "issuer"),
                    required(values, "resource"),
                    required(values, "tokenEndpoint"),
                    required(values, "clientId"),
                    required(values, "accessToken"),
                    (String) values.get("refreshToken"),
                    ((Number) values.get("expiresAt")).longValue(),
                    scopes(values.get("requestedScopes")),
                    scopes(values.get("grantedScopes")));
        } catch (final RuntimeException ignored) {
            // JSON parser diagnostics may include credential contents.
            throw new IOException("Invalid MCP OAuth credential record");
        }
    }

    private static String required(final Map<?, ?> values, final String field) {
        if (values.get(field) instanceof String value && !value.isBlank()) {
            return value;
        }
        throw new IllegalArgumentException();
    }

    private static List<String> scopes(final Object value) {
        return value == null
                ? null
                : ((List<?>) value).stream().map(String.class::cast).toList();
    }
}
