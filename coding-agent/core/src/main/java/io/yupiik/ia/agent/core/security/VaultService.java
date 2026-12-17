/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.wiring.LazyJsonConfigurationSource;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Resolves named provider credentials after configuration sources have been merged. */
@ApplicationScoped
public class VaultService {
    private static final String PREFIX = "vault:";
    private final SensitiveDataVault vault;
    private final SecretRegistry secrets;
    private final Configuration configuration;

    public VaultService(
            final SensitiveDataVault vault, final SecretRegistry secrets, final Configuration configuration) {
        this.vault = vault;
        this.secrets = secrets;
        this.configuration = configuration;
    }

    public static boolean isReference(final String value) {
        return value != null && value.startsWith(PREFIX);
    }

    public String resolveReference(final String reference) {
        return read(reference.substring(PREFIX.length()));
    }

    public String read(final String key) {
        requireTrustedProviderSettings(configuration);
        final var logicalKey = ProviderSecretKey.of(key);
        final String value;
        try {
            final var bytes = vault.read(logicalKey);
            if (bytes != null && bytes.length > ProviderSecretKey.MAX_BYTES) {
                throw new IllegalArgumentException("Provider vault secret is too large");
            }
            value = bytes == null
                    ? null
                    : StandardCharsets.UTF_8
                            .newDecoder()
                            .decode(ByteBuffer.wrap(bytes))
                            .toString();
        } catch (final IOException e) {
            throw new IllegalArgumentException("Cannot read provider vault secret '" + key + "'");
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Provider vault secret '" + key + "' is missing or empty");
        }
        if (value.chars().anyMatch(c -> c < 32 || c == 127 || c > 255) || !value.equals(value.strip())) {
            throw new IllegalArgumentException("Provider vault secret is not a valid HTTP header value");
        }
        secrets.registerValues(value);
        return value;
    }

    public static void requireTrustedProviderSettings(final Configuration configuration) {
        if (configuration
                .get(LazyJsonConfigurationSource.PROJECT_PROVIDER_SETTINGS)
                .map(Boolean::parseBoolean)
                .orElse(false)) {
            throw new IllegalArgumentException(
                    "Saved provider credentials require trusted provider and HTTP settings; remove project overrides or disable project configuration");
        }
    }
}
