/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VaultRemoveCommandTest {
    @Test
    void removesOnlyTheNamedSecretAndSucceedsWhenAlreadyAbsent() {
        final var vault = new FakeVault();
        vault.keys.addAll(Set.of("provider-secrets/Team.api-key_1", "provider-secrets/other"));
        final var command = new VaultRemoveCommand(new VaultRemoveCommand.Options("Team.api-key_1"), vault);

        command.run();
        assertEquals(Set.of("provider-secrets/other"), vault.keys);
        command.run();
        assertEquals(Set.of("provider-secrets/other"), vault.keys);
        assertEquals(2, vault.deleteCalls);
    }

    @Test
    void rejectsInvalidNamesBeforeAccessingTheVault() {
        final var vault = new FakeVault();
        for (final var name : List.of("", ".hidden", "../escaped", "a\\b", "x:y", "a".repeat(129))) {
            final var command = new VaultRemoveCommand(new VaultRemoveCommand.Options(name), vault);
            assertThrows(IllegalArgumentException.class, command::run);
        }
        assertEquals(0, vault.deleteCalls);
    }

    @Test
    void propagatesConfiguredVaultFailureWithoutUnlocking() {
        final var vault = new FakeVault();
        final var failure = new IOException("locked");
        vault.failure = failure;
        final var command = new VaultRemoveCommand(new VaultRemoveCommand.Options("team-key"), vault);

        final var error = assertThrows(UncheckedIOException.class, command::run);
        assertSame(failure, error.getCause());
    }

    private static final class FakeVault implements SensitiveDataVault {
        private final Set<String> keys = new HashSet<>();
        private int deleteCalls;
        private IOException failure;

        @Override
        public byte[] read(final String key) {
            throw new AssertionError("Unexpected vault read");
        }

        @Override
        public void write(final String key, final byte[] value) {
            throw new AssertionError("Unexpected vault write");
        }

        @Override
        public boolean delete(final String key) throws IOException {
            deleteCalls++;
            if (failure != null) {
                throw failure;
            }
            return keys.remove(key);
        }

        @Override
        public void unlock() {
            throw new AssertionError("Unexpected vault unlock");
        }
    }
}
