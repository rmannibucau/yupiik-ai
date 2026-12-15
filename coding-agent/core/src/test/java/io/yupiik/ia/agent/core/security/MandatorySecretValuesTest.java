/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class MandatorySecretValuesTest {
    @Test
    void shortValuesNeverDependOnHeuristicLengthOrEnabledMode() {
        final var registry = new SecretRegistry(null, List.of(), new SecretVault(), List.of());
        final var redactor = new SecretRedactor(registry, null);
        assertFalse(redactor.enabled());
        registry.registerMandatoryValues("xy", "xy-long", " ");
        assertTrue(redactor.enabled());
        assertEquals("[REDACTED]/[REDACTED]", redactor.redact("xy-long/xy", "session"));
        assertEquals("[REDACTED]", redactor.redact(" ", "session"));
        assertEquals("[REDACTED]", redactor.restore("[REDACTED]", "session"));
        final var durable = new PersistentContentSecrets(registry);
        assertFalse(durable.safe("prefix xy suffix"));
        assertFalse(durable.redact("xy").contains("xy"));
        registry.scan();
        assertFalse(durable.safe("xy"));
    }

    @Test
    void registrationHasImmutableOwnershipAndRetainsRotationHistory() {
        final var registry = new SecretRegistry(null, List.of(), new SecretVault(), List.of());
        final var input = new String[] {"old-value", "new-value"};
        registry.registerMandatoryValues(input);
        input[0] = "replacement";
        assertEquals(List.of("old-value", "new-value"), registry.mandatoryValues());
        registry.registerMandatoryValues("new-value", "", null);
        assertEquals(2, registry.mandatoryValues().size());
        assertTrue(registry.harvestedValues().isEmpty());
    }
}
