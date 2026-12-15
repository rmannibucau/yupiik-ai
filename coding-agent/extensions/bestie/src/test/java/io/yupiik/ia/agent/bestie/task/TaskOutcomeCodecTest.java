/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskCompletion;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskOutcomeCodecTest {
    @TempDir
    Path root;

    @Test
    void roundtripPreservesLowercaseWireNamesAndAllFields() {
        try (final var support = new ArtifactTestSupport(root)) {
            final var mapper = support.mapper();
            final var names = List.of("completed", "waiting", "blocked", "failed");
            for (final var status : TaskOutcome.Status.values()) {
                final var literal = "\"" + names.get(status.ordinal()) + "\"";
                assertEquals(literal, mapper.toString(status));
                assertEquals(status, mapper.fromString(TaskOutcome.Status.class, literal));
                final var outcome = new TaskOutcome(
                        status,
                        "Summary",
                        List.of("artifact"),
                        List.of(new TaskOutcome.Evidence("artifact", "agent-reported")),
                        "checkpoint",
                        "Reason",
                        status == TaskOutcome.Status.WAITING ? "2026-11-28T10:05:00Z" : null);
                final var encoded = mapper.toString(outcome);
                assertTrue(encoded.contains("\"status\":" + literal));
                assertEquals(outcome, mapper.fromString(TaskOutcome.class, encoded));
            }
        }
    }

    @Test
    void workerConvertsInvalidResponseToFixedFailureWithoutModelContent() {
        try (final var support = new ArtifactTestSupport(root)) {
            final var raw = """
                    {"status":"done","summary":"private model content","artifacts":[],"evidence":[]}
                    """;
            final var completion = BestieTaskCompletion.decodeOrFailure(support.mapper(), raw, 65536, Map.of());
            assertEquals(TaskOutcome.Status.FAILED, completion.outcome().status());
            assertEquals("invalid-completion", completion.outcome().reason());
            assertEquals(TaskFailure.OUTCOME_STATUS, completion.outcome().failure());
            assertEquals(
                    "Invalid task completion response", completion.outcome().summary());
            assertTrue(completion.checkpoints().isEmpty());
            assertEquals(
                    TaskOutcome.Status.COMPLETED,
                    BestieTaskCompletion.decodeOrFailure(
                                    support.mapper(), raw.replace("\"done\"", "\"completed\""), 65536, Map.of())
                            .outcome()
                            .status());
        }
    }

    @Test
    void failuresHaveSafeDistinctReasonsAndRoundTripIndependentlyOfModelProse() {
        try (final var support = new ArtifactTestSupport(root)) {
            final var mapper = support.mapper();
            final var base = """
                    {"status":"completed","summary":"private payload","artifacts":[],"evidence":[]}
                    """.strip();
            final var cases = Map.of(
                    "",
                    TaskFailure.MISSING_OUTPUT,
                    "not-json private payload",
                    TaskFailure.INVALID_JSON,
                    "[]",
                    TaskFailure.EXPECTED_OBJECT,
                    base.replace("\"artifacts\":[]", "\"artifacts\":[\"private payload\"]"),
                    TaskFailure.ARTIFACTS,
                    base.replace("\"evidence\":[]", "\"evidence\":[{}]"),
                    TaskFailure.EVIDENCE,
                    base.replace("\"summary\":", "\"checkpoint\":\"missing\",\"summary\":"),
                    TaskFailure.CHECKPOINT_DANGLING,
                    base.replace("\"summary\":", "\"failure\":\"TURN_INTERNAL\",\"summary\":"),
                    TaskFailure.OUTCOME_FIELDS,
                    base.replace("completed", "waiting"),
                    TaskFailure.CHECKPOINT_REQUIRED);
            cases.forEach((input, reason) -> {
                final var outcome = BestieTaskCompletion.decodeOrFailure(mapper, input, 65536, Map.of())
                        .outcome();
                assertEquals(reason, outcome.failure());
                final var encoded = mapper.toString(outcome);
                assertFalse(encoded.contains("private payload"));
                assertEquals(outcome, mapper.fromString(TaskOutcome.class, encoded));
            });
            assertNull(mapper.fromString(TaskOutcome.class, base).failure());
        }
    }

    @Test
    void unknownNullAndMissingStatusesFailClosedAtTheCodecBoundary() {
        try (final var support = new ArtifactTestSupport(root)) {
            final var mapper = support.mapper();
            for (final var invalid :
                    List.of("\"done\"", "\"succeeded\"", "\"future-state\"", "\"COMPLETED\"", "\"\"", "null")) {
                final var raw = "{\"status\":" + invalid + ",\"summary\":\"Summary\",\"artifacts\":[],\"evidence\":[]}";
                assertThrows(RuntimeException.class, () -> mapper.fromString(TaskOutcome.class, raw), invalid);
                assertThrows(
                        RuntimeException.class,
                        () -> BestieTaskCompletion.decode(mapper, raw, 65536, Map.of()),
                        invalid);
            }
            assertThrows(RuntimeException.class, () -> mapper.fromString(TaskOutcome.class, "{}"));
            assertThrows(RuntimeException.class, () -> BestieTaskCompletion.decode(mapper, "{}", 65536, Map.of()));
        }
    }
}
