/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FixtureJsonMappersTest {
    @Test
    void replyIncludesTransitiveRecordAndGenericMapValueCodecs() {
        final var spec = new CoordinatorModels.RunSpec(
                "task",
                "v1",
                "v1",
                null,
                Map.of("input", new TaskDefinition.Value("string", "value", null, null)),
                Map.of("pin", "value"),
                List.of("claim"),
                "2026-11-29T00:00:00Z",
                null,
                "run",
                "text");
        final var reply =
                new WorkerProtocol.Reply(1, true, "registered", 2, null, spec, Map.of("step", "done"), null, null);
        try (final var mapper = FixtureJsonMappers.forRecords(WorkerProtocol.Reply.class)) {
            assertEquals(reply, mapper.fromBytes(WorkerProtocol.Reply.class, mapper.toBytes(reply)));
        }
    }

    @Test
    void requestIncludesNestedOutcomeEnumAndCollections() {
        final var completion = new WorkerProtocol.Completion(
                new TaskOutcome(
                        TaskOutcome.Status.COMPLETED,
                        "done",
                        List.of("result"),
                        List.of(new TaskOutcome.Evidence("reference", "fixture")),
                        "checkpoint",
                        null,
                        null),
                Map.of("step", "done"),
                true,
                true);
        final var request = new WorkerProtocol.Request(
                1,
                "fixture",
                "boot",
                "run",
                "attempt",
                2,
                3,
                4,
                "request",
                WorkerProtocol.Operation.COMPLETE,
                123,
                "2026-11-29T00:00:00Z",
                null,
                10,
                5,
                completion,
                null);
        try (final var mapper = FixtureJsonMappers.forRecords(WorkerProtocol.Request.class)) {
            assertEquals(request, mapper.fromBytes(WorkerProtocol.Request.class, mapper.toBytes(request)));
        }
    }

    @Test
    void unrelatedModelsAreNotRetained() {
        try (final var mapper = FixtureJsonMappers.forRecords(WorkerProtocol.Launch.class)) {
            assertThrows(
                    IllegalStateException.class,
                    () -> mapper.toString(new ReportService.Context("task", "run", "invocation", "attempt", "v1")));
        }
    }

    @Test
    void emptySelectionCannotFallBackToAllCodecs() {
        assertThrows(IllegalArgumentException.class, FixtureJsonMappers::forRecords);
        assertThrows(IllegalArgumentException.class, () -> FixtureJsonMappers.forRecords(String.class));
    }

    @Test
    void containerCodecSelectionIsImmutableAndIncludesProtocolDependencies() {
        final var models = FixtureJsonMappers.modelTypes(WorkerProtocol.Request.class);
        assertTrue(models.contains(TaskOutcome.class));
        assertTrue(models.contains(TaskOutcome.Status.class));
        assertThrows(UnsupportedOperationException.class, models::clear);
        assertThrows(UnsupportedOperationException.class, () -> models.add(ReportService.Context.class));
        assertEquals(models, FixtureJsonMappers.modelTypes(WorkerProtocol.Request.class));
    }
}
