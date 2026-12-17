/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.core.security.ProviderSecretKey;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;

@DefaultScoped
@Command(
        name = {"vault", "set"},
        description = "Create or replace a named provider secret in the configured vault using standard input only.")
public class VaultSetCommand implements Runnable {
    private final Options options;
    private final SensitiveDataVault vault;

    public VaultSetCommand(final Options options, final SensitiveDataVault vault) {
        this.options = options;
        this.vault = vault;
    }

    @RootConfiguration("vault-set")
    public record Options(
            @Property(required = true, documentation = "Name of the provider secret; not its value.")
            String name) {}

    @Override
    public void run() {
        final var key = ProviderSecretKey.of(options.name());
        // Room for a trailing CRLF and an overflow sentinel.
        final var input = new byte[ProviderSecretKey.MAX_BYTES + 3];
        try {
            final int count;
            try {
                count = System.in.readNBytes(input, 0, input.length);
            } catch (final IOException e) {
                throw new UncheckedIOException("Cannot read provider secret from standard input", e);
            }
            int length = count;
            if (length > 0 && input[length - 1] == '\n') {
                length--;
            }
            if (length > 0 && input[length - 1] == '\r') {
                length--;
            }
            if (length > ProviderSecretKey.MAX_BYTES) {
                throw new IllegalArgumentException("Provider secret exceeds 64 KiB");
            }
            if (length == 0) {
                throw new IllegalArgumentException("Provider secret must not be empty");
            }

            final var value = Arrays.copyOf(input, length);
            try {
                vault.write(key, value);
            } catch (final IOException e) {
                throw new UncheckedIOException("Cannot store provider secret in configured vault", e);
            } finally {
                Arrays.fill(value, (byte) 0);
            }
        } finally {
            Arrays.fill(input, (byte) 0);
        }
    }
}
