/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.VaultMode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

@DefaultScoped
public class SensitiveDataVaultFacade {
    @Bean
    @ApplicationScoped
    @Order(0)
    public SensitiveDataVault vault(final CodingAgentConfiguration yca) {
        final var home = Path.of(yca.resolveStorageHome());
        return select(yca.vault().mode(), isLinux(), () -> new ClearSensitiveDataVault(home), () -> createOs(home));
    }

    /** Opens the OS backend explicitly, regardless of the runtime mode, for offline migration. */
    public static SensitiveDataVault os(final Path home) throws IOException {
        if (!isLinux()) {
            throw new IOException("The OS credential vault requires Linux");
        }
        return createOs(home);
    }

    private static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux");
    }

    private static SensitiveDataVault createOs(final Path home) throws IOException {
        final byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256")
                    .digest(home.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        return new OsSensitiveDataVault(HexFormat.of().formatHex(hash));
    }

    @FunctionalInterface
    interface BackendFactory {
        SensitiveDataVault create() throws IOException;
    }

    static SensitiveDataVault select(
            final VaultMode mode, final boolean linux, final BackendFactory clear, final BackendFactory os) {
        return new LazyVault(() -> {
            if (mode == VaultMode.CLEAR || (!linux && mode == VaultMode.AUTO)) {
                return clear.create();
            }
            if (!linux) {
                throw new IOException("The OS credential vault requires Linux");
            }
            try {
                return os.create();
            } catch (final OsSensitiveDataVault.LibraryUnavailable absent) {
                if (mode == VaultMode.AUTO) {
                    return clear.create();
                }
                throw absent;
            }
        });
    }

    private static final class LazyVault implements SensitiveDataVault {
        private final BackendFactory factory;
        private SensitiveDataVault delegate;
        private IOException failure;

        private LazyVault(final BackendFactory factory) {
            this.factory = factory;
        }

        private synchronized SensitiveDataVault backend() throws IOException {
            if (failure != null) {
                throw new IOException(failure.getMessage(), failure);
            }
            if (delegate == null) {
                try {
                    delegate = factory.create();
                } catch (final IOException error) {
                    failure = error;
                    throw error;
                }
            }
            return delegate;
        }

        @Override
        public byte[] read(final String key) throws IOException {
            return backend().read(key);
        }

        @Override
        public void write(final String key, final byte[] value) throws IOException {
            backend().write(key, value);
        }

        @Override
        public void write(final String key, final byte[] value, final String displayName) throws IOException {
            backend().write(key, value, displayName);
        }

        @Override
        public boolean delete(final String key) throws IOException {
            return backend().delete(key);
        }

        @Override
        public void unlock() throws IOException {
            backend().unlock();
        }
    }
}
