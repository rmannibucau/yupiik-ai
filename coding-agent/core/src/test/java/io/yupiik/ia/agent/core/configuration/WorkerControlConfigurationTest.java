/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.configuration;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class WorkerControlConfigurationTest {
    @Test
    void omittedSettingsAndLegacyConstructorsKeepSharedDefaults(final JsonMapper mapper) {
        final var defaults = WorkerControlConfiguration.defaults();
        assertEquals(defaults, mapper.fromString(ToolsConfiguration.class, "{}").workerControl());
        assertEquals(
                defaults,
                mapper.fromString(ToolsConfiguration.class, "{\"workerControl\":{}}")
                        .workerControl());
        assertEquals(
                defaults,
                new ToolsConfiguration(null, null, null, null, false, 0, 0, false, null, null).workerControl());
        assertEquals(
                defaults,
                new ToolsConfiguration(null, null, null, null, false, 0, 0, false, null, null, List.of())
                        .workerControl());
    }

    @Test
    void trustedYcaConfigurationOverridesTimingsWithoutToolTimeouts(final JsonMapper mapper) {
        final var configured = mapper.fromString(ToolsConfiguration.class, """
                {"workerControl":{"heartbeatIntervalMillis":50,"leaseMillis":1000,"exchangeTimeoutMillis":500,
                  "pollIntervalMillis":20,"authorityCheckIntervalMillis":25,"cancellationGraceMillis":800}}
                """);
        assertEquals(new WorkerControlConfiguration(50, 1000, 500, 20, 25, 800), configured.workerControl());
        assertEquals(configured, mapper.fromString(ToolsConfiguration.class, mapper.toString(configured)));
        assertTrue(configured.custom().isEmpty());
    }

    @Test
    void invalidControlBoundsFailClosed() {
        assertThrows(
                IllegalArgumentException.class, () -> new WorkerControlConfiguration(0, 10000, 10000, 100, 100, 10000));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerControlConfiguration(10000, 10000, 10000, 100, 100, 10000));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerControlConfiguration(2000, 10000, 10001, 100, 100, 10000));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerControlConfiguration(2000, 10000, 10000, -1, 100, 10000));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerControlConfiguration(2000, 10000, 10000, 100, 3600001, 10000));
    }
}
