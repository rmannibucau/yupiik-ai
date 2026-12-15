/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class PersistentContentSecretsTest {
    @Test
    void overlappingInventoryValuesAreRedactedLongestFirstAfterRuntimeUpdates() {
        final var shortValue = "credential-123456";
        final var longValue = "prefix-" + shortValue;
        final var registry = new SecretRegistry(null, List.of(), null, List.of(() -> List.of(shortValue)));
        final var secrets = new PersistentContentSecrets(registry);
        registry.registerValues(longValue);
        assertEquals("[redacted] [redacted]", secrets.redact(longValue + " " + shortValue));
        assertTrue(secrets.safe(secrets.redact(longValue)));
    }

    @Test
    void usesLiveSharedInventoryWithoutOutboundExclusionsOrReversibleVault() {
        final var registry = new SecretRegistry(null, List.of(), null, List.of(() -> List.of("credential-original"))) {
            @Override
            public boolean inExclude(final String value) {
                return true;
            }
        };
        final var secrets = new PersistentContentSecrets(registry);
        assertTrue(secrets.safe("ordinary content"));
        assertFalse(secrets.safe("prefix credential-original suffix"));
        assertEquals("prefix [redacted] suffix", secrets.redact("prefix credential-original suffix"));
        registry.registerValues("credential-added-later");
        assertFalse(secrets.safe("credential-added-later"));
        assertEquals("[redacted]", secrets.redact("credential-added-later"));
        assertNull(registry.vault());
        assertNull(secrets.redact(null));
    }

    @Test
    void reusesContributedMatchersAndPatternsWithoutCallingTheirFakeGenerators() {
        final var matcher = new SecretMatcher() {
            @Override
            public boolean matches(final String value) {
                return value.startsWith("custom_secret_");
            }

            @Override
            public String replace(final String value) {
                fail("Durable redaction must not generate reversible fakes");
                return value;
            }
        };
        final var registry = new SecretRegistry(null, List.of(matcher), null, List.of()) {
            @Override
            public List<Pattern> customPatterns() {
                return List.of(Pattern.compile("sensitive-[0-9]+"));
            }
        };
        final var secrets = new PersistentContentSecrets(registry);
        final var content = "sensitive-1234 custom_secret_abc ordinary$literal\\path";
        assertFalse(secrets.safe(content));
        assertEquals("[redacted] [redacted] ordinary$literal\\path", secrets.redact(content));
        assertTrue(secrets.safe(secrets.redact(content)));
    }

    @Test
    void wholeMultilinePrivateKeysAreRemovedWithoutSessionConfiguration() {
        final var secrets = new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()));
        final var key = String.join(
                "\n", "-----BEGIN " + "PRIVATE KEY-----", "not-a-real-key", "-----END " + "PRIVATE KEY-----");
        assertFalse(secrets.safe(key));
        assertEquals("before [redacted] after", secrets.redact("before " + key + " after"));
    }
}
