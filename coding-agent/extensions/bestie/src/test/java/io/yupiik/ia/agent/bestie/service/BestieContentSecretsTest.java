/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.core.security.SecretMatcher;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class BestieContentSecretsTest {
    @Test
    void trustedEffectiveConfigurationIsCheckedOnEveryUseWithoutExecutingHeaders() {
        final var current = new AtomicReference<Map<String, Object>>(Map.of(
                "provider",
                Map.of(
                        "providers",
                        List.of(Map.of(
                                "apiKey",
                                "inherited-base-credential",
                                "headers",
                                Map.of("Authorization", "Bearer inherited-header-credential"))))));
        final var registry = new SecretRegistry(null, List.of(), null, List.of());
        final var check = new BestieContentSecrets(registry, current::get);
        assertTrue(check.safe("Ordinary preference text"));
        assertTrue(
                registry.harvestedValues().isEmpty(), "The ordinary disk harvester does not know Bestie's base file");
        assertFalse(check.safe("Remember inherited-base-credential"));
        assertFalse(check.safe("Remember inherited-header-credential"));
        current.set(Map.of("provider", Map.of("providers", List.of(Map.of("api_key", "rotated-overlay-credential")))));
        assertFalse(check.safe("Remember rotated-overlay-credential"));
        current.set(Map.of("nested", List.of(Map.of("password", "abc"))));
        assertFalse(
                check.safe("Remember abc"),
                "Current explicit credentials are protected even below harvest minimum length");
    }

    @Test
    void unreadableCurrentTrustedConfigurationDoesNotPermitContent() {
        final var registry = new SecretRegistry(null, List.of(), null, List.of());
        final var check = new BestieContentSecrets(registry, () -> {
            throw new IllegalStateException("Invalid current owner configuration");
        });
        assertThrows(IllegalStateException.class, () -> check.safe("Otherwise safe content"));
    }

    @Test
    void lazyHarvestAndLaterCredentialsAreCheckedWithoutReversibleReplacement() {
        final var registry = new SecretRegistry(null, List.of(), null, List.of(() -> List.of("harvested-value")));
        final var check = new BestieContentSecrets(registry);
        assertTrue(check.safe("Ordinary bounded report text"));
        assertFalse(check.safe("A prefix harvested-value and suffix"));
        assertTrue(check.safe("new-runtime-credential"));
        registry.registerValues("new-runtime-credential");
        assertFalse(check.safe("credential: new-runtime-credential"));
        assertNull(registry.vault(), "Detection must not require or populate a reversible vault");
    }

    @Test
    void patternsAndMatcherContributionsCannotBeDisabledByOutboundExclusions() {
        final var matcher = new SecretMatcher() {
            @Override
            public boolean matches(final String value) {
                return value.startsWith("custom_token_");
            }

            @Override
            public String replace(final String value) {
                fail("Persisted content checks must not call reversible replacement");
                return value;
            }
        };
        final var registry = new SecretRegistry(null, List.of(matcher), null, List.of()) {
            @Override
            public List<Pattern> customPatterns() {
                return List.of(Pattern.compile("sensitive-[0-9]+"));
            }

            @Override
            public boolean inExclude(final String segment) {
                return true;
            }
        };
        final var check = new BestieContentSecrets(registry);
        assertFalse(check.safe("A custom pattern: sensitive-12345"));
        assertFalse(check.safe("A contribution: \"custom_token_not_a_builtin\"."));
        assertTrue(check.safe("Ordinary text unaffected by the outbound exclusion policy"));
    }
}
