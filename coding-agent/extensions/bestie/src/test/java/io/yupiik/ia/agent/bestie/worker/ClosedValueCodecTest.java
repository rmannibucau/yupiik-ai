/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClosedValueCodecTest {
    @TempDir
    Path directory;

    @Test
    void taskOutcomeStatusesPreserveTheDurableLowercaseVocabulary() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            assertEquals(
                    List.of("completed", "waiting", "blocked", "failed"),
                    Arrays.stream(TaskOutcome.Status.values())
                            .map(TaskOutcome.Status::toJsonString)
                            .toList());
            for (final var status : TaskOutcome.Status.values()) {
                final var outcome = new TaskOutcome(status, "Summary", List.of(), List.of(), null, null, null);
                final var json = mapper.toString(outcome);
                assertTrue(json.contains("\"status\":\"" + status.toJsonString() + "\""), json);
                assertEquals(outcome, mapper.fromString(TaskOutcome.class, json));
            }
        }
    }

    @Test
    void reportStatusesPreserveTheVersionOneUppercaseVocabulary() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            for (final var status : WorkerReportProtocol.Status.values()) {
                final var result = new WorkerProtocol.ReportResult(status, null, null, false);
                final var json = mapper.toString(result);
                assertTrue(json.contains("\"status\":\"" + status.name() + "\""), json);
                assertEquals(result, mapper.fromString(WorkerProtocol.ReportResult.class, json));
                assertEquals(status, result.result().status());
            }
        }
    }

    @Test
    void unknownMissingAndNullStatusesCannotConstructTypedBoundaryValues() throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            for (final var json : List.of(
                    "{}",
                    "{\"status\":null}",
                    "{\"status\":\"unknown\"}",
                    "{\"status\":true}",
                    "{\"status\":42}",
                    "{\"status\":{}}")) {
                assertThrows(RuntimeException.class, () -> mapper.fromString(TaskOutcome.class, json));
                assertThrows(RuntimeException.class, () -> mapper.fromString(WorkerProtocol.ReportResult.class, json));
            }
            assertThrows(
                    RuntimeException.class, () -> mapper.fromString(TaskOutcome.class, "{\"status\":\"succeeded\"}"));
            assertThrows(
                    RuntimeException.class, () -> mapper.fromString(TaskOutcome.class, "{\"status\":\"COMPLETED\"}"));
            assertThrows(
                    RuntimeException.class,
                    () -> mapper.fromString(WorkerProtocol.ReportResult.class, "{\"status\":\"committed\"}"));
        }
    }
}
