/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ia.agent.core.security.ProviderSecretKey;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

@ResourceLock("java.lang.System.in")
class VaultSetCommandTest {
    @Test
    void writesToTheConfiguredVaultAndStripsOnlyOneTerminator() {
        final var vault = new FakeVault();
        final var command = new VaultSetCommand(new VaultSetCommand.Options("Team.api-key_1"), vault);
        for (final var terminator : List.of("\n", "\r\n", "\r")) {
            final var payload = " secret\nwith spaces \n";
            withInput(new ByteArrayInputStream((payload + terminator).getBytes(UTF_8)), command);
            assertEquals("provider-secrets/Team.api-key_1", vault.key);
            assertArrayEquals(payload.getBytes(UTF_8), vault.value);
        }
    }

    @Test
    void rejectsInvalidNamesBeforeReadingStdin() {
        for (final var name : List.of("", ".hidden", "../escaped", "a\\b", "x:y", "a".repeat(129))) {
            final var vault = new FakeVault();
            final var command = new VaultSetCommand(new VaultSetCommand.Options(name), vault);
            final var in = new ByteArrayInputStream(new byte[] {1});
            assertThrows(IllegalArgumentException.class, () -> withInput(in, command));
            assertEquals(1, in.available());
            assertNull(vault.key);
        }
    }

    @Test
    void rejectsEmptyAndOversizedInputWithoutWriting() {
        final var vault = new FakeVault();
        final var command = new VaultSetCommand(new VaultSetCommand.Options("team-key"), vault);
        for (final var value : List.of("", "\r\n", "x".repeat(ProviderSecretKey.MAX_BYTES + 1) + "\r\n")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> withInput(new ByteArrayInputStream(value.getBytes(UTF_8)), command));
            assertNull(vault.key);
        }

        final var in = new ByteArrayInputStream(new byte[ProviderSecretKey.MAX_BYTES * 2]);
        assertThrows(IllegalArgumentException.class, () -> withInput(in, command));
        assertEquals(ProviderSecretKey.MAX_BYTES - 3, in.available());
        assertNull(vault.key);
    }

    @Test
    void acceptsTheSizeLimitWithOrWithoutCrLf() {
        final var vault = new FakeVault();
        final var command = new VaultSetCommand(new VaultSetCommand.Options("a".repeat(128)), vault);
        final var payload = "x".repeat(ProviderSecretKey.MAX_BYTES);
        for (final var terminator : List.of("", "\r\n")) {
            withInput(new ByteArrayInputStream((payload + terminator).getBytes(UTF_8)), command);
            assertArrayEquals(payload.getBytes(UTF_8), vault.value);
        }
    }

    @Test
    void propagatesConfiguredVaultFailureWithoutUnlocking() {
        final var vault = new FakeVault();
        final var failure = new IOException("locked");
        vault.failure = failure;
        final var command = new VaultSetCommand(new VaultSetCommand.Options("team-key"), vault);
        final var error = assertThrows(
                UncheckedIOException.class, () -> withInput(new ByteArrayInputStream(new byte[] {1}), command));
        assertSame(failure, error.getCause());
        assertNull(vault.key);
    }

    private static void withInput(final ByteArrayInputStream input, final VaultSetCommand command) {
        final var original = System.in;
        try {
            System.setIn(input);
            command.run();
        } finally {
            System.setIn(original);
        }
    }

    private static final class FakeVault implements SensitiveDataVault {
        private String key;
        private byte[] value;
        private IOException failure;

        @Override
        public byte[] read(final String key) {
            throw new AssertionError("Unexpected vault read");
        }

        @Override
        public void write(final String key, final byte[] value) throws IOException {
            if (failure != null) {
                throw failure;
            }
            this.key = key;
            this.value = value.clone();
        }

        @Override
        public boolean delete(final String key) {
            throw new AssertionError("Unexpected vault delete");
        }

        @Override
        public void unlock() {
            throw new AssertionError("Unexpected vault unlock");
        }
    }
}
