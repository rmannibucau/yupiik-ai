/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.SeparatedCommit;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.service.TaskRunCleanup.Selection;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestiePendingRunRetentionTest {
    @Test
    void onlyExactFailedRunShowsRetainedEvidence(@TempDir final Path directory) throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(1),
                    8192,
                    16384);
            diagnostics.workerExited("after-admit", "attempt", "rev", 1);
            diagnostics.workerExited("after-delete", "other", "rev", 2);
            final var port = new BestiePendingRunRetention(
                    support.journal(),
                    support.mapper(),
                    runs(support.journal().snapshot().revision()),
                    diagnostics);
            final var owner = new BestieManagement.Owner("owner");
            assertFalse(port.read(owner, "")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .toString()
                    .contains("workerEvidence"));
            final var fields = port.read(owner, "after-admit")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .fields();
            assertEquals(
                    List.of("1970-01-01T00:00:01Z worker-exit / NONZERO_EXIT: Worker process exited with code 1."),
                    fields.get("workerEvidence"));
        }
    }

    @Test
    void showsOnlyCommittedNotDoneSelectionsWithoutOpeningUnrelatedBlobs(@TempDir final Path directory)
            throws IOException {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var terminal = new TerminalTransition(1, "2026-01-02T00:00:00Z");
            final var state = new SeparatedCommit(
                    Map.of(
                            "after-admit",
                            run("after-admit", false),
                            "after-delete",
                            run("after-delete", true),
                            "not-pending",
                            run("not-pending", false)),
                    Map.of(),
                    Map.of(),
                    Map.of("after-admit", terminal, "not-pending", terminal),
                    Map.of(),
                    Set.of("after-admit", "after-delete", "not-pending"),
                    2);
            final var missing = put(support, "unrelated-inbox", "inbox-content", "unrelated", "not an inbox record");
            put(
                    support,
                    "admission-prepare",
                    "task-gc-admit",
                    "admission",
                    new Selection(Map.of("after-admit", "2026-01-10T00:00:00Z")));
            put(support, "admission", "coordinator", "runtime", state);
            put(support, "delete-prepare", "task-gc-delete", "deletion", new Selection(Map.of("after-delete", "task")));
            put(
                    support,
                    "delete-intent",
                    "config-intent",
                    "deletion",
                    Map.of("cleanupSequence", support.journal().snapshot().revision()));
            put(support, "delete-result", "config-result", "deletion", Map.of("status", "applied"));
            put(
                    support,
                    "rejected-prepare",
                    "task-gc-delete",
                    "rejected",
                    new Selection(Map.of("not-pending", "task")));
            put(
                    support,
                    "reject-intent",
                    "config-intent",
                    "rejected",
                    Map.of("cleanupSequence", support.journal().snapshot().revision()));
            put(support, "rejected-result", "config-result", "rejected", Map.of("status", "not-applied"));
            put(support, "orphan-prepare", "task-gc-delete", "orphan", new Selection(Map.of("not-pending", "task")));
            final var completed = put(
                    support,
                    "finished-prepare",
                    "task-gc-admit",
                    "finished",
                    new Selection(Map.of("not-pending", "2026-01-10T00:00:00Z")));
            put(support, "finished", "coordinator", "runtime", state);
            put(support, "finished-done", "task-gc-done", "finished", "finished");

            final var journalDirectory = directory.resolve("journal");
            final var revision = support.journal().snapshot().revision();
            final var projected = new BestiePendingRunRetention(support.journal(), support.mapper(), runs(revision));
            final var owner = new BestieManagement.Owner("owner");
            final var unrelatedBlob =
                    journalDirectory.resolve("blobs").resolve(missing.digests().getFirst());
            final var archivedSelection = journalDirectory
                    .resolve("blobs")
                    .resolve(completed.digests().getFirst());
            final var unrelatedBackup = Files.move(unrelatedBlob, directory.resolve("unrelated-fixture"));
            final var completedBackup = Files.move(archivedSelection, directory.resolve("completed-fixture"));
            final var path = journalDirectory.resolve("journal.bin");
            final var before = Files.readAllBytes(path);

            final var list = projected.read(owner, "").toCompletableFuture().join();
            assertEquals("Recorded only.", list.message());
            assertEquals(
                    Map.of("trigger", "same-task-admission", "holds", List.of("delivery-unverified")),
                    list.rows().get(0).fields().get("pendingRetention"));
            final var deleted = Map.of(
                    "trigger",
                    "task-deletion",
                    "holds",
                    List.of("terminal-transition-required", "claims-held", "delivery-unverified"));
            assertEquals(deleted, list.rows().get(1).fields().get("pendingRetention"));
            assertFalse(list.rows().get(2).fields().containsKey("pendingRetention"));
            assertEquals(
                    deleted,
                    projected
                            .read(owner, "after-delete")
                            .toCompletableFuture()
                            .join()
                            .rows()
                            .getFirst()
                            .fields()
                            .get("pendingRetention"));
            assertArrayEquals(before, Files.readAllBytes(path));
            assertFalse(Files.exists(unrelatedBlob));
            Files.move(unrelatedBackup, unrelatedBlob);
            Files.move(completedBackup, archivedSelection);

            put(support, "delete-done", "task-gc-done", "deletion", "deletion");
            final var stale =
                    projected.read(owner, "after-delete").toCompletableFuture().join();
            assertFalse(stale.rows().getFirst().fields().containsKey("pendingRetention"));
            final var refreshed =
                    new BestiePendingRunRetention(support.journal(), support.mapper(), runs(revision + 1));
            assertFalse(refreshed
                    .read(owner, "after-delete")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .fields()
                    .containsKey("pendingRetention"));
        }
    }

    private Run run(final String id, final boolean claimsHeld) {
        return new Run(
                id,
                new RunSpec(
                        "task",
                        "task-revision",
                        "config-revision",
                        null,
                        Map.of(),
                        Map.of(),
                        List.of(),
                        "2026-01-01T00:00:00Z",
                        null,
                        null,
                        null),
                "manual",
                id,
                claimsHeld ? RunStatus.RUNNING : RunStatus.SUCCEEDED,
                1,
                0,
                claimsHeld,
                false,
                null,
                null,
                0,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                null);
    }

    private BestieJournal.Entry put(
            final ArtifactTestSupport support,
            final String transaction,
            final String kind,
            final String entity,
            final Object content) {
        return support.journal()
                .commit(
                        transaction,
                        support.journal().snapshot().revision(),
                        kind,
                        entity,
                        support.mapper().toBytes(content));
    }

    private BestieManagement.Port runs(final long revision) {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                final var rows = List.of("after-admit", "after-delete", "not-pending").stream()
                        .filter(id -> target.isEmpty() || target.equals(id))
                        .map(id -> new BestieManagement.Row(id, "1", id, Map.of("reason", "worker-failed"), List.of()))
                        .toList();
                return CompletableFuture.completedFuture(new BestieManagement.View(
                        "runs", Long.toString(revision), "observed", "Recorded only.", rows, List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                return fail("A retention observation cannot mutate a run");
            }
        };
    }
}
