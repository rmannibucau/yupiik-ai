/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Irreversible content protection using the shared, live secret inventory and matcher contributions. */
@ApplicationScoped
public class PersistentContentSecrets {
    private static final String REMOVED = "[redacted]";
    private static final Pattern CANDIDATE = Pattern.compile("[^\\s<>\"'`,;\\[\\]{}()]+");
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "-----BEGIN (?:[A-Z ]+ )?PRIVATE KEY(?: BLOCK)?-----[\\s\\S]*?-----END (?:[A-Z ]+ )?PRIVATE KEY(?: BLOCK)?-----");
    private final SecretRegistry registry;

    protected PersistentContentSecrets() { // Fusion's lazy application-scoped proxy.
        registry = null;
    }

    public PersistentContentSecrets(final SecretRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
    }

    /** Outbound passthrough/exclusions never authorize retaining a credential in durable content. */
    public boolean safe(final String content) {
        Objects.requireNonNull(content);
        if (PRIVATE_KEY.matcher(content).find()
                || registry.mandatoryValues().stream().anyMatch(content::contains)
                || registry.harvestedValues().stream()
                        .filter(value -> !value.isEmpty())
                        .anyMatch(content::contains)
                || registry.customPatterns().stream()
                        .anyMatch(pattern -> pattern.matcher(content).find())) {
            return false;
        }
        final var candidates = CANDIDATE.matcher(content);
        while (candidates.find()) {
            final var candidate = candidates.group();
            if (registry.matchers().stream().anyMatch(matcher -> matcher.matches(candidate))) {
                return false;
            }
        }
        return true;
    }

    /** Does not consult session modes, generate format-preserving fakes, or populate the secret vault. */
    public String redact(final String content) {
        if (content == null) {
            return null;
        }
        var result = content;
        for (final var value : registry.mandatoryValues()) {
            result = result.replace(value, REMOVED);
        }
        // The live registry already supplies longest-first values, including runtime additions.
        for (final var value : registry.harvestedValues()) {
            if (!value.isEmpty()) {
                result = result.replace(value, REMOVED);
            }
        }
        for (final var pattern : registry.customPatterns()) {
            result = pattern.matcher(result).replaceAll(REMOVED);
        }
        result = PRIVATE_KEY.matcher(result).replaceAll(REMOVED);
        final var candidates = CANDIDATE.matcher(result);
        final var redacted = new StringBuilder();
        while (candidates.find()) {
            final var candidate = candidates.group();
            candidates.appendReplacement(
                    redacted,
                    registry.matchers().stream().anyMatch(matcher -> matcher.matches(candidate))
                            ? REMOVED
                            : Matcher.quoteReplacement(candidate));
        }
        candidates.appendTail(redacted);
        return redacted.toString();
    }
}
