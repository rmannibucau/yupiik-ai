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

@DefaultScoped
@Command(
        name = {"vault", "remove"},
        description = "Remove a named provider secret from the configured vault. Succeeds if it is already absent.")
public class VaultRemoveCommand implements Runnable {
    private final Options options;
    private final SensitiveDataVault vault;

    public VaultRemoveCommand(final Options options, final SensitiveDataVault vault) {
        this.options = options;
        this.vault = vault;
    }

    @RootConfiguration("vault-remove")
    public record Options(
            @Property(required = true, documentation = "Name of the provider secret; not its value.")
            String name) {}

    @Override
    public void run() {
        final var key = ProviderSecretKey.of(options.name());
        try {
            vault.delete(key);
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot remove provider secret from configured vault", e);
        }
    }
}
