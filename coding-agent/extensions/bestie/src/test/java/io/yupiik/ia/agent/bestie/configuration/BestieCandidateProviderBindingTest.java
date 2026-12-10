/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES;

import io.yupiik.ia.agent.core.llm.ApiFlavor;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

class BestieCandidateProviderBindingTest {
    @Test
    @ResourceLock(SYSTEM_PROPERTIES)
    void missingValuesUseGeneratedDefaultsInsteadOfAmbientConfiguration() {
        final var previousModel = System.setProperty("yca.provider.model", "ambient-model");
        final var previousKey = System.setProperty("OPENAI_API_KEY", "ambient-key");
        try {
            final var bound = BestieCandidateProviders.bind(key -> null);
            assertTrue(bound.providers().isEmpty());
            assertEquals("", bound.apiKey());
            assertEquals("", bound.model());
            assertEquals("https://api.openai.com/v1", bound.baseUrl());
            assertEquals(ApiFlavor.AUTO, bound.api());
            assertEquals(300, bound.timeoutSeconds());
        } finally {
            restoreProperty("yca.provider.model", previousModel);
            restoreProperty("OPENAI_API_KEY", previousKey);
        }
    }

    @Test
    void bindsExplicitProviderAndPreservesNestedDefaults() {
        final var values = Map.of(
                "yca.provider.providers.length", "1",
                "yca.provider.providers.0.id", "candidate",
                "yca.provider.providers.0.model", "candidate-model",
                "yca.provider.providers.0.api", "CODEX",
                "yca.provider.providers.0.headers", "X-Test=header value",
                "OPENAI_API_KEY", "non-provider-value");
        final var bound = BestieCandidateProviders.bind(values::get);
        assertEquals("candidate", bound.resolvedDefaultProvider());
        final var provider = bound.providers().getFirst();
        assertEquals("candidate-model", provider.model());
        assertEquals(ApiFlavor.CODEX, provider.api());
        assertEquals(Map.of("X-Test", "header value"), provider.headers());
        assertEquals("", provider.apiKey());
        assertEquals(300, provider.timeoutSeconds());
    }

    private static void restoreProperty(final String name, final String previous) {
        if (previous == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, previous);
        }
    }
}
