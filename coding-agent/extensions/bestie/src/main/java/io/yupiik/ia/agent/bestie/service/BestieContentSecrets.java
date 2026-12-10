/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Adapts shared durable-content protection to the standalone static-report renderer. */
public final class BestieContentSecrets implements StaticReportSanitizer.SecretCheck {
    private final PersistentContentSecrets secrets;
    private final Supplier<Map<String, Object>> configuration;

    public BestieContentSecrets(final SecretRegistry registry) {
        this(registry, Map::of);
    }

    public BestieContentSecrets(final SecretRegistry registry, final Supplier<Map<String, Object>> configuration) {
        this.secrets = new PersistentContentSecrets(registry);
        this.configuration = Objects.requireNonNull(configuration);
    }

    @Override
    public boolean safe(final String content) {
        // Core's disk harvester does not know about the inherited Bestie base plus overlay.
        // Resolve current trusted values without executing provider/header helpers or activating a client.
        return secrets.safe(content) && safe(content, configuration.get(), false);
    }

    private boolean safe(final String content, final Object value, final boolean sensitive) {
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream().allMatch(entry -> {
                final var name = entry.getKey()
                        .toString()
                        .toLowerCase(Locale.ROOT)
                        .replace("-", "")
                        .replace("_", "");
                return safe(
                        content,
                        entry.getValue(),
                        sensitive
                                || name.contains("apikey")
                                || name.contains("password")
                                || name.contains("secret")
                                || name.endsWith("token")
                                || name.equals("authorization")
                                || name.equals("proxyauthorization")
                                || name.equals("cookie"));
            });
        }
        if (value instanceof Collection<?> values) {
            return values.stream().allMatch(item -> safe(content, item, sensitive));
        }
        if (sensitive && value instanceof String text && !text.isBlank()) {
            if (content.contains(text)) {
                return false;
            }
            // Also protect the credential part of literal Authorization/Proxy-Authorization headers.
            final var separator = text.indexOf(' ');
            if (separator < 0) {
                return true;
            }
            final var credential = text.substring(separator + 1);
            return credential.isBlank() || !content.contains(credential);
        }
        return true;
    }
}
