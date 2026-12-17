/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import static io.yupiik.ia.agent.core.configuration.VaultMode.AUTO;
import static io.yupiik.ia.agent.core.configuration.VaultMode.CLEAR;
import static io.yupiik.ia.agent.core.configuration.VaultMode.OS;
import static io.yupiik.ia.agent.core.security.SensitiveDataVaultFacade.select;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.BaseBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.YcaCoreModule;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class SensitiveDataVaultFacadeTest {
    @Test
    void clearAndNonLinuxAutoNeverLoadNativeCode() throws IOException {
        assertArrayEquals(
                new byte[] {1},
                select(CLEAR, true, Stub::new, () -> fail("native")).read("key"));
        assertArrayEquals(
                new byte[] {1},
                select(AUTO, false, Stub::new, () -> fail("native")).read("key"));
        assertThrows(
                IOException.class,
                () -> select(OS, false, () -> fail("clear"), () -> fail("native"))
                        .read("key"));
    }

    @Test
    void autoNativeLibraryAbsenceSelectsClearOnce() throws IOException {
        final var calls = new AtomicInteger();
        final SensitiveDataVaultFacade.BackendFactory absent = () -> {
            calls.incrementAndGet();
            throw new OsSensitiveDataVault.LibraryUnavailable();
        };
        final var vault = select(AUTO, true, Stub::new, absent);
        assertEquals(0, calls.get());
        assertArrayEquals(new byte[] {1}, vault.read("key"));
        assertArrayEquals(new byte[] {1}, vault.read("key"));
        assertEquals(1, calls.get());
        assertThrows(
                OsSensitiveDataVault.LibraryUnavailable.class,
                () -> select(OS, true, () -> fail("clear"), absent).read("key"));
    }

    @Test
    void forwardsDisplayNameToTheSelectedBackend() throws IOException {
        final var key = "mcp-oauth/" + "a".repeat(64) + ".json";
        final var writes = new AtomicInteger();
        final var destination = new Stub() {
            @Override
            public void write(final String actualKey, final byte[] value, final String displayName) {
                assertEquals(key, actualKey);
                assertArrayEquals(new byte[] {1}, value);
                assertEquals("example", displayName);
                writes.incrementAndGet();
            }
        };
        select(OS, true, () -> fail("clear"), () -> destination).write(key, new byte[] {1}, "example");
        assertEquals(1, writes.get());
    }

    @Test
    void autoNeverDowngradesAfterBackendFailure() {
        final var calls = new AtomicInteger();
        final var vault = select(AUTO, true, () -> fail("clear"), () -> {
            calls.incrementAndGet();
            return new Stub() {
                @Override
                public byte[] read(final String key) throws IOException {
                    throw new IOException("locked");
                }
            };
        });
        assertEquals(
                "locked",
                assertThrows(IOException.class, () -> vault.read("key")).getMessage());
        assertEquals(
                "locked",
                assertThrows(IOException.class, () -> vault.read("key")).getMessage());
        assertEquals(1, calls.get());
        final var broken = select(AUTO, true, () -> fail("clear"), () -> {
            throw new IOException("ABI mismatch");
        });
        assertEquals(
                "ABI mismatch",
                assertThrows(IOException.class, () -> broken.read("key")).getMessage());
    }

    @Test
    void higherPriorityExactInterfaceBeanOverridesGeneratedDefault() throws IOException {
        final var custom =
                new BaseBean<SensitiveDataVault>(SensitiveDataVault.class, DefaultScoped.class, 1, Map.of()) {
                    @Override
                    public SensitiveDataVault create(
                            final RuntimeContainer container, final List<Instance<?>> dependents) {
                        return new Stub();
                    }
                };
        final var vaultOnly = new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (container, bean) -> bean.type() == SensitiveDataVault.class;
            }

            @Override
            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                return (container, listener) -> false;
            }
        };
        try (final var container = ConfiguringContainer.of()
                        .disableAutoDiscovery(true)
                        .register(new YcaCoreModule(), vaultOnly)
                        .register(custom)
                        .start();
                final var instance = container.lookup(SensitiveDataVault.class)) {
            assertEquals(
                    2,
                    container
                            .getBeans()
                            .getBeans()
                            .get(SensitiveDataVault.class)
                            .size());
            assertArrayEquals(new byte[] {1}, instance.instance().read("key"));
        }
    }

    private static class Stub implements SensitiveDataVault {
        @Override
        public byte[] read(final String key) throws IOException {
            return new byte[] {1};
        }

        @Override
        public void write(final String key, final byte[] value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean delete(final String key) {
            throw new UnsupportedOperationException();
        }
    }
}
