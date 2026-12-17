/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import java.util.regex.Pattern;

/** Logical vault keys for named provider secrets. */
public final class ProviderSecretKey {
    public static final int MAX_BYTES = 64 * 1024;
    static final String DIRECTORY = "provider-secrets";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");

    private ProviderSecretKey() {}

    /** Returns {@code provider-secrets/<name>}, or throws if the name is invalid. */
    public static String of(final String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Provider secret name must match " + NAME.pattern());
        }
        return DIRECTORY + '/' + name;
    }
}
