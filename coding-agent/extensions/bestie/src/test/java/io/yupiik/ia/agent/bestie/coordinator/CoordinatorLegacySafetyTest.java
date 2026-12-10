/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorLegacySafetyTest {
    @Test
    void knownInlineSafetyPreservesAllNonContentFieldsAndOrderedReferences(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = run("binding", 1);
            final var envelope = envelope(run, Map.of(), null);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var safety = records.historicalSafety(support.mapper().toBytes(envelope), Map.of(run.id(), run));
            assertNotNull(safety);
            final var decoded = support.mapper().fromBytes(CoordinatorRecords.SeparatedCommit.class, safety);
            final var retained = decoded.runs().get(run.id());
            assertEquals(run.spec(), retained.spec());
            assertEquals(run.reason(), retained.reason());
            assertEquals(run.attempt(), retained.attempt());
            assertEquals(run.boot(), retained.boot());
            assertEquals(run.pid(), retained.pid());
            assertEquals(run.processStart(), retained.processStart());
            assertEquals(run.leaseUntil(), retained.leaseUntil());
            assertEquals(run.invocationDeadline(), retained.invocationDeadline());
            assertEquals(run.nextEligible(), retained.nextEligible());
            assertEquals(run.cancelRequested(), retained.cancelRequested());
            assertEquals(run.invocation(), retained.invocation());
            assertEquals(run.outcome().artifacts(), retained.outcome().artifacts());
            assertEquals(run.outcome().checkpoint(), retained.outcome().checkpoint());
            assertEquals(run.outcome().nextEvaluation(), retained.outcome().nextEvaluation());
            assertEquals(
                    List.of(
                            new TaskOutcome.Evidence("same-reference", null),
                            new TaskOutcome.Evidence("same-reference", null)),
                    retained.outcome().evidence());
            assertNull(retained.outcome().summary());
            assertNull(retained.outcome().reason());
            assertTrue(retained.checkpoints().isEmpty());
            assertEquals(envelope.receipts(), decoded.receipts());
            assertEquals(envelope.terminals(), decoded.terminals());
            assertNull(decoded.contentVersion());
            assertEquals(Set.of(run.id()), decoded.isolatedRuns()); // Historical marker, NOT v2 authority.
        }
    }

    @Test
    void knownRunIdentityIncludesAdmissionBindingAndGeneration(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = run("binding", 1);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            assertNull(records.historicalSafety(
                    support.mapper().toBytes(envelope(run("other-binding", 1), Map.of(), null)),
                    Map.of(run.id(), run)));
            assertNull(records.historicalSafety(
                    support.mapper().toBytes(envelope(run("binding", 2), Map.of(), null)), Map.of(run.id(), run)));
            assertNull(records.historicalSafety(support.mapper().toBytes(envelope(run, Map.of(), null)), Map.of()));
            assertNotNull(records.historicalSafety(
                    support.mapper().toBytes(envelope(run("binding", 0), Map.of(), null)), Map.of(run.id(), run)));
        }
    }

    @Test
    void separatedReferencesAndEveryExplicitVersionRemainOutsideInlineSubset(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = run("binding", 1);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            for (final var version : List.of(1, 2, 3)) {
                assertNull(records.historicalSafety(
                        support.mapper().toBytes(envelope(run, Map.of(), version)), Map.of(run.id(), run)));
            }
            assertNull(records.historicalSafety(
                    support.mapper().toBytes(envelope(run, Map.of(run.id(), "opaque-reference"), null)),
                    Map.of(run.id(), run)));
        }
    }

    @Test
    void unknownTopLevelAndNestedFieldsIncludingNullAreHeld(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = run("binding", 1);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var source =
                    new String(support.mapper().toBytes(envelope(run, Map.of(), null)), StandardCharsets.UTF_8);
            for (final var json : List.of(
                    "{\"legacyState\":{\"opaque\":true}," + source.substring(1),
                    "{\"unknownProof\":null," + source.substring(1),
                    source.replace("\"summary\":", "\"unknownOutcomeProof\":null,\"summary\":"),
                    source.replace("\"taskId\":", "\"unknownAdmissionProof\":true,\"taskId\":"))) {
                assertNotEquals(source, json);
                assertNull(records.historicalSafety(json.getBytes(StandardCharsets.UTF_8), Map.of(run.id(), run)));
            }
        }
    }

    @Test
    void mismatchedMapIdentityAndOpaqueOrMalformedStateAreHeld(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = run("binding", 1);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var source = new HashMap<String, Object>();
            source.put("runs", Map.of("different-run", run));
            source.put("schedules", Map.of());
            source.put("receipts", Map.of());
            assertNull(records.historicalSafety(support.mapper().toBytes(source), Map.of("different-run", run)));
            assertNull(records.historicalSafety(new byte[] {1, 2}, Map.of(run.id(), run)));
            assertNull(records.historicalSafety(
                    support.mapper().toBytes(Map.of("legacyState", "opaque")), Map.of(run.id(), run)));
        }
    }

    @Test
    void safetyOnlyInlineSnapshotsAreNotMigrationTargets(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = run("binding", 1);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var safety = records.historicalSafety(
                    support.mapper().toBytes(envelope(run, Map.of(), null)), Map.of(run.id(), run));
            assertNotNull(safety);
            assertNull(records.historicalSafety(safety, Map.of(run.id(), run)));
        }
    }

    private CoordinatorRecords.SeparatedCommit envelope(
            final Run run, final Map<String, String> contents, final Integer version) {
        return new CoordinatorRecords.SeparatedCommit(
                Map.of(run.id(), run),
                Map.of(),
                Map.of("request", new CoordinatorModels.Receipt("request-fingerprint", run.id())),
                Map.of(run.id(), new CoordinatorModels.TerminalTransition(1, "1970-01-01T00:00:01Z")),
                contents,
                Set.of(run.id()),
                version);
    }

    private Run run(final String binding, final long generation) {
        final var spec = new CoordinatorModels.RunSpec(
                "task",
                "task-v1",
                "policy-v1",
                null,
                Map.of(),
                Map.of("policy", "retained-pin"),
                List.of("claim"),
                "1970-01-01T00:00:00Z",
                null,
                "reminder",
                "retained admitted specification");
        return new Run(
                "run",
                spec,
                "manual",
                binding,
                RunStatus.SUCCEEDED,
                generation,
                3,
                false,
                true,
                "attempt",
                "boot",
                123,
                "start",
                "lease",
                "deadline",
                "next-eligible",
                new TaskOutcome(
                        TaskOutcome.Status.COMPLETED,
                        "selected summary",
                        List.of("artifact"),
                        List.of(
                                new TaskOutcome.Evidence("same-reference", "selected first annotation"),
                                new TaskOutcome.Evidence("same-reference", "selected second annotation")),
                        "checkpoint-reference",
                        "selected reason",
                        "retained-next-evaluation"),
                Map.of("checkpoint", "selected checkpoint body"),
                "trusted disposition");
    }
}
