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
package io.yupiik.ia.agent.core.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;

class VaultUnlockCommandTest {
    @Test
    void delegatesToTheConfiguredVault() {
        final var vault = new FakeVault(null);
        new VaultUnlockCommand(new VaultUnlockCommand.Options(), vault).run();
        assertEquals(1, vault.unlocks);
    }

    @Test
    void propagatesUnlockFailure() {
        final var failure = new IOException("No session keyring");
        final var command = new VaultUnlockCommand(new VaultUnlockCommand.Options(), new FakeVault(failure));
        assertSame(
                failure, assertThrows(UncheckedIOException.class, command::run).getCause());
    }

    private static final class FakeVault implements SensitiveDataVault {
        private final IOException failure;
        private int unlocks;

        private FakeVault(final IOException failure) {
            this.failure = failure;
        }

        @Override
        public byte[] read(final String key) {
            throw new AssertionError("Unlock must not read credentials");
        }

        @Override
        public void write(final String key, final byte[] value) {
            throw new AssertionError("Unlock must not write credentials");
        }

        @Override
        public boolean delete(final String key) {
            throw new AssertionError("Unlock must not delete credentials");
        }

        @Override
        public void unlock() throws IOException {
            unlocks++;
            if (failure != null) {
                throw failure;
            }
        }
    }
}
