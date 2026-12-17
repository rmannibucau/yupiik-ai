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
package io.yupiik.ia.agent.core.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;

/**
 * Linux Secret Service vault backed by libsecret and the user's default collection.
 * Namespace and key are lookup attributes, not secret values.
 */
public final class OsSensitiveDataVault implements SensitiveDataVault {
    private final String namespace;
    private final LinuxLibSecret libsecret;

    public OsSensitiveDataVault(final String namespace) throws IOException {
        this.namespace = attribute(namespace, "namespace");
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux")) {
            throw new IOException("The OS vault requires Linux Secret Service");
        }
        this.libsecret = LinuxLibSecret.load();
    }

    @Override
    public byte[] read(final String key) throws IOException {
        return libsecret.read(namespace, attribute(key, "key"));
    }

    @Override
    public void write(final String key, final byte[] value) throws IOException {
        write(key, value, null);
    }

    @Override
    public void write(final String key, final byte[] value, final String displayName) throws IOException {
        libsecret.write(namespace, attribute(key, "key"), Objects.requireNonNull(value, "value"), displayName);
    }

    @Override
    public boolean delete(final String key) throws IOException {
        return libsecret.delete(namespace, attribute(key, "key"));
    }

    /** Unlocks the default collection. This is the only operation allowed to prompt. */
    @Override
    public void unlock() throws IOException {
        libsecret.unlock();
    }

    private static String attribute(final String value, final String name) {
        Objects.requireNonNull(value, name);
        if (value.contains("\0") || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("Vault " + name + " must be valid UTF-8 without NUL characters");
        }
        return value;
    }

    /** The libsecret runtime library itself is absent; callers may select another vault. */
    public static final class LibraryUnavailable extends IOException {
        private static final long serialVersionUID = 1L;

        LibraryUnavailable() {
            super("Linux OS vault requires libsecret-1.so.0 (not found)");
        }
    }
}
