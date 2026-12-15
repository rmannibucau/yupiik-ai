/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TaskSecretReferencesTest {
    @Test
    void exactCaseSensitiveReferenceAndExplicitDestination() {
        assertEquals("GitHub_TOKEN", TaskSecretReferences.name("${secrets.GitHub_TOKEN}"));
        assertEquals(
                Map.of("GH_TOKEN", "GitHub_TOKEN"),
                TaskSecretReferences.select(
                        Map.of("GH_TOKEN", "${secrets.GitHub_TOKEN}"), Map.of("GitHub_TOKEN", Set.of("GH_TOKEN"))));
        assertThrows(
                SecurityException.class,
                () -> TaskSecretReferences.select(
                        Map.of("GH_TOKEN", "${secrets.GitHub_TOKEN}"), Map.of("GITHUB_TOKEN", Set.of("GH_TOKEN"))));
        assertThrows(
                SecurityException.class,
                () -> TaskSecretReferences.select(
                        Map.of("GH_TOKEN", "${secrets.GitHub_TOKEN}"), Map.of("GitHub_TOKEN", Set.of("OTHER_TOKEN"))));
    }

    @Test
    void rejectsInterpolationAndLauncherVariables() {
        for (final var invalid : List.of(
                "",
                "literal",
                "x${secrets.NAME}",
                "${secrets.NAME}x",
                "${secrets.${NAME}}",
                "${secrets.NAME:-fallback}",
                "${secrets.NAME}${secrets.OTHER}",
                "${secrets.}",
                "${secrets.a.b}")) {
            assertThrows(IllegalArgumentException.class, () -> TaskSecretReferences.name(invalid));
        }
        for (final var variable : List.of("PATH", "BASH_ENV", "NODE_OPTIONS", "GIT_CONFIG_GLOBAL", "LD_PRELOAD")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> TaskSecretReferences.select(
                            Map.of(variable, "${secrets.NAME}"), Map.of("NAME", Set.of(variable))));
        }
    }

    @Test
    void completionIsBoundedNamesOnlyAndNeverFallsBack() {
        assertEquals(
                List.of("${secrets.ALPHA}", "${secrets.API_KEY}"),
                TaskSecretReferences.complete("${secrets.A", Set.of("OTHER", "API_KEY", "ALPHA")));
        assertTrue(TaskSecretReferences.complete("${secrets.UNKNOWN", Set.of("API_KEY"))
                .isEmpty());
        assertTrue(TaskSecretReferences.complete("literal${secrets.", Set.of("API_KEY"))
                .isEmpty());
        assertTrue(
                TaskSecretReferences.complete("${secrets.${", Set.of("API_KEY")).isEmpty());
        assertTrue(TaskSecretReferences.complete("${secrets.", Set.of()).isEmpty());
    }
}
