/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.configuration.AgentMode;
import java.util.List;
import org.junit.jupiter.api.Test;

class BestieTaskToolConfigurationTest {
    @Test
    void taskManagementIsExplicitBuildOnly() {
        final var execution =
                new BestieExecutionConfiguration(null, null, null, List.of("bestie_tasks"), AgentMode.BUILD);
        assertEquals(List.of("bestie_tasks"), execution.foregroundTools());
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieExecutionConfiguration(null, null, null, List.of("bestie_tasks"), AgentMode.PLAN));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieExecutionConfiguration(null, null, null, List.of("bestie_tasks"), null));
    }

    @Test
    void defaultBuildGrantsNoTaskToolAndDuplicatesStillFail() {
        assertTrue(new BestieExecutionConfiguration(null, null, null, null, AgentMode.BUILD)
                .foregroundTools()
                .isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieExecutionConfiguration(
                        null, null, null, List.of("bestie_tasks", "bestie_tasks"), AgentMode.BUILD));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieExecutionConfiguration(
                        null, null, null, List.of("bestie_tasks", "bash"), AgentMode.BUILD));
    }
}
