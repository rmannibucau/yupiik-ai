/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieRunsTest {
    @TempDir
    private Path directory;

    @Test
    void absentStateIsUnknownAndDoesNotCommitState() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var runs = new BestieRuns(support.journal(), support.mapper());
            assertFalse(runs.snapshot().recorded());
            assertTrue(runs.snapshot().runs().isEmpty());
            assertEquals("unavailable", runs.activity().status());
            assertNull(runs.activity().active());
            assertEquals(0, support.journal().snapshot().revision());
            assertTrue(support.journal().snapshot().entries().isEmpty());
        }
    }

    @Test
    void lastCommittedCountsAreFreshRedactedAndNotLivenessEvidence() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var runs = new BestieRuns(support.journal(), support.mapper());
            final var state = new State(
                    Map.of(
                            "z",
                            run("z", "running"),
                            "a",
                            run("a", "queued"),
                            "b",
                            run("b", "waiting"),
                            "c",
                            run("c", "blocked"),
                            "d",
                            run("d", "reconciliation-required")),
                    Map.of(),
                    Map.of());
            support.journal()
                    .commit(
                            "first",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(state));
            final var before = support.journal().snapshot();
            final var snapshot = runs.snapshot();
            assertTrue(snapshot.recorded());
            assertEquals(
                    List.of("a", "b", "c", "d", "z"),
                    snapshot.runs().stream().map(value -> value.id()).toList());
            assertThrows(
                    UnsupportedOperationException.class, () -> snapshot.runs().clear());
            final var json = support.mapper().toString(snapshot);
            assertFalse(json.contains("private-pin-content"));
            assertFalse(json.contains("private-checkpoint-content"));
            assertFalse(json.contains("private-workspace"));
            assertEquals("last-recorded", runs.activity().status());
            assertNull(runs.activity().sampledAt(), "No persisted commit timestamp must be fabricated");
            assertEquals(1L, runs.activity().active());
            assertEquals(1L, runs.activity().queued());
            assertEquals(1L, runs.activity().waiting());
            assertEquals(1L, runs.activity().blocked());
            assertEquals(1L, runs.activity().uncertain());
            final var activity = new BestieActivity(directory, support.clock(), runs::activity);
            assertTrue(new BestieActivityViews()
                    .markdown(activity.snapshot())
                    .contains("not controller liveness or termination evidence"));
            assertEquals(before, support.journal().snapshot());
            support.journal()
                    .commit(
                            "second",
                            1,
                            "coordinator",
                            "runtime",
                            support.mapper()
                                    .toBytes(new State(Map.of("a", run("a", "succeeded")), Map.of(), Map.of())));
            assertEquals(2, runs.snapshot().revision());
            assertEquals(0L, runs.activity().active());
            assertEquals(
                    1L,
                    snapshot.runs().stream()
                            .filter(value -> value.status() == RunStatus.RUNNING)
                            .count());
        }
    }

    @Test
    void missingCurrentContentDoesNotFallBackToAnOlderObservation() {
        try (final var support = new ArtifactTestSupport(directory)) {
            support.journal()
                    .commit(
                            "first",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(new State(Map.of("a", run("a", "queued")), Map.of(), Map.of())));
            final var next = support.journal()
                    .commit(
                            "second",
                            1,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(new State(Map.of("a", run("a", "running")), Map.of(), Map.of())));
            support.journal().purge("purge", 2, Set.copyOf(next.digests()));
            final var runs = new BestieRuns(support.journal(), support.mapper());
            assertThrows(BestieJournal.JournalException.class, runs::snapshot);
            assertEquals(
                    "unavailable",
                    new BestieActivity(directory, support.clock(), runs::activity)
                            .snapshot()
                            .work()
                            .status());
        }
    }

    @Test
    void launcherReadsTheSameJournalWithoutControllerOrWorkerActivation() throws Exception {
        final var base = directory.resolve("base");
        final var home = base.resolve("bestie");
        try (final var support = new ArtifactTestSupport(home.resolve("state"))) {
            support.journal()
                    .commit(
                            "seed",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper()
                                    .toBytes(new State(
                                            Map.of("a", run("a", "reconciliation-required")), Map.of(), Map.of())));
            final var before = support.journal().snapshot();
            final var command = List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:TieredStopAtLevel=1",
                    "-XX:ActiveProcessorCount="
                            + Math.min(2, Runtime.getRuntime().availableProcessors()),
                    "-cp",
                    System.getProperty("java.class.path"),
                    "io.yupiik.fusion.framework.api.main.CliLauncher",
                    "bestie",
                    "runs",
                    "list",
                    "--storageHome",
                    base.toString(),
                    "--bestie-execution-tempRoot",
                    directory.resolve("scratch").toString());
            final var output = directory.resolve("runs.json");
            final var error = directory.resolve("runs-error.txt");
            final var process = new ProcessBuilder(command)
                    .redirectOutput(output.toFile())
                    .redirectError(error.toFile())
                    .start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), Files.readString(error));
                final var json = Files.readString(output);
                final var result = (Map<?, ?>) support.mapper().fromString(Object.class, json);
                assertEquals(Boolean.TRUE, result.get("recorded"));
                assertEquals(1, ((Number) result.get("revision")).longValue());
                assertEquals(1, ((List<?>) result.get("runs")).size());
                assertFalse(json.contains("private-pin-content"));
                assertFalse(json.contains("private-checkpoint-content"));
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                }
            }
            assertEquals(before, support.journal().snapshot());
            assertFalse(Files.exists(home.resolve("sessions")));
            assertFalse(Files.exists(home.resolve("state/control")));
            assertFalse(Files.exists(home.resolve("configuration.json")));
        }
    }

    private Run run(final String id, final String status) {
        final var spec = new RunSpec(
                "task",
                "revision",
                "config",
                null,
                Map.of(),
                Map.of("pin", "private-pin-content"),
                List.of("private-workspace"),
                "2026-11-26T00:00:00Z",
                new RunBudgetLedger.Limits("2026-11-27T00:00:00Z", 1, 2, 1000, 1000, 10),
                "agent-task",
                null);
        return new Run(
                id,
                spec,
                "manual",
                "intent",
                RunStatus.valueOf(status.replace('-', '_').toUpperCase(Locale.ROOT)),
                1,
                1,
                true,
                false,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                null,
                Map.of("checkpoint", "private-checkpoint-content"),
                null);
    }
}
