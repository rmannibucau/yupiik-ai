/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BestieSkillJarConfigurationTest {
    private final BestieConfigurationMerger merger = new BestieConfigurationMerger();

    @Test
    void acceptsTrustedConfigurationAndKeepsScopeExplicit() {
        final var jar = Map.of("gav", "test.skills:check:1.0", "entry", "review/SKILL.md", "tasks", List.of("audit"));
        final var document = configuration(jar);
        assertEquals(document, merger.merge(Map.of(), document));
        assertThrows(IllegalArgumentException.class, () -> merger.rejectProjectAuthority(document));
        try (final var support = new BestieConfigurationTestSupport()) {
            final var settings = support.mapper()
                    .fromString(BestieConfiguration.class, support.mapper().toString(document.get("bestie")));
            final var registration = settings.knowledge().skillJars().get("review");
            assertEquals("test.skills:check:1.0", registration.gav());
            assertTrue(registration.enabledFor("audit"));
            assertFalse(registration.enabledFor("other"));
            assertFalse(registration.enabledFor(null));
        }
        final var overlay = Map.<String, Object>of("bestie", Map.of("knowledge", Map.of("skillJars", Map.of())));
        assertEquals(
                Map.of(
                        "bestie",
                        Map.of("tasks", Map.of("audit", Map.of()), "knowledge", Map.of("skillJars", Map.of()))),
                merger.merge(document, overlay));
    }

    @Test
    void rejectsDynamicCoordinatesUnsafeEntriesAndUntrustedScope() {
        for (final var jar : List.of(
                Map.of("gav", "test:check:LATEST", "entry", "SKILL.md"),
                Map.of("gav", "test:check:[1,2)", "entry", "SKILL.md"),
                Map.of("gav", "test:check:jar:1", "entry", "SKILL.md"),
                Map.of("gav", "test:check:1", "entry", "../SKILL.md"),
                Map.of("gav", "test:check:1", "entry", "review//instructions.md"),
                Map.of("gav", "test:check:1", "entry", "SKILL.md", "global", "true"),
                Map.of("gav", "test:check:1", "entry", "SKILL.md", "tasks", List.of("unknown")),
                Map.of("gav", "test:check:1", "entry", "SKILL.md", "tasks", List.of("audit", "audit")))) {
            assertThrows(
                    IllegalArgumentException.class, () -> merger.merge(Map.of(), configuration(jar)), jar.toString());
        }
    }

    private Map<String, Object> configuration(final Map<String, ?> registration) {
        return Map.of(
                "bestie",
                Map.of(
                        "tasks", Map.of("audit", Map.of()),
                        "knowledge", Map.of("skillJars", Map.of("review", registration))));
    }
}
