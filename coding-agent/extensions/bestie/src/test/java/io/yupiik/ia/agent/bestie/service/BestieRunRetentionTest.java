/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting.Disposition;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieRunRetentionTest {
    private static final Instant TERMINAL = Instant.ofEpochMilli(1000);
    private static final RetentionRules RULES = RetentionRules.defaults();

    @Test
    void taskExpiryUsesTheAgeBoundaryAndReturnsAlreadyFencedOwners(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var selected = disposableRun("selected");
            final var unselected = disposableRun("unselected");
            final var foreign = disposableRun("foreign", "other-task");
            publishTaskRuns(support, selected, unselected, foreign);
            for (final var run : List.of(selected, unselected, foreign)) {
                deliver(support, run.id());
            }
            final var owner = owner(support, 1000);
            final var candidates = Set.of(selected.id(), foreign.id(), "missing");
            final var selectedDigest = support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("run-content")
                            && entry.entityId().equals(selected.id()))
                    .findFirst()
                    .orElseThrow()
                    .digests()
                    .getFirst();
            final var selectedBlob = directory.resolve("journal/blobs").resolve(selectedDigest);
            final var expiry = TERMINAL.plus(Duration.ofDays(7)).toEpochMilli();
            support.clock().set(expiry - 1);
            final var originalRevision = revision(support);
            assertEquals(Set.of(), owner.expireTask("task", candidates, RULES, false));
            assertEquals(originalRevision, revision(support));
            assertTrue(Files.exists(selectedBlob));

            support.clock().set(expiry);
            assertEquals(Set.of(selected.id()), owner.expireTask("task", candidates, RULES, false));
            assertFalse(Files.exists(selectedBlob));
            assertNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get(selected.id())
                    .outcome()
                    .summary());
            assertEquals(unselected, records(support).read().state().runs().get(unselected.id()));
            assertEquals(foreign, records(support).read().state().runs().get(foreign.id()));
            final var afterCleanup = revision(support);
            assertEquals(Set.of(selected.id()), owner(support, 1000).expireTask("task", candidates, RULES, false));
            assertEquals(afterCleanup, revision(support));

            support.journal().commit("late-hold", afterCleanup, "run-pin", selected.id(), new byte[] {1});
            assertEquals(Set.of(), owner.expireTask("task", candidates, RULES, true));
        }
    }

    @Test
    void taskDeletionWaivesAgeButNotDeliveryClaimsOrAccounting(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var ready = disposableRun("ready");
            final var undelivered = disposableRun("undelivered");
            final var unsettled = disposableRun("unsettled");
            final var claimed = run("claimed", RunStatus.SUCCEEDED, true);
            publishTaskRuns(support, ready, undelivered, unsettled, claimed);
            deliver(support, ready.id());
            deliver(support, unsettled.id());
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.open(
                    "open", unsettled.id(), new RunBudgetLedger.Limits("2099-01-01T00:00:00Z", 2, 2, 1000, 1000, 10));
            ledger.beginInvocation("invocation", unsettled.id());
            ledger.reserveRequest("request", unsettled.id(), "reservation", 10, 10);
            support.clock().set(TERMINAL.toEpochMilli());

            final var owner = owner(support, 1000);
            final var candidates = Set.of(ready.id(), undelivered.id(), unsettled.id(), claimed.id());
            assertEquals(Set.of(ready.id()), owner.expireTask("task", candidates, RULES, true));
            final var loaded = records(support).read();
            assertNull(loaded.state().runs().get(ready.id()).outcome().summary());
            assertEquals(undelivered, loaded.state().runs().get(undelivered.id()));
            assertEquals(unsettled, loaded.state().runs().get(unsettled.id()));
            assertEquals(claimed, loaded.state().runs().get(claimed.id()));
            assertEquals(Set.of(), owner.expireTask("task", candidates, RULES, false));
        }
    }

    @Test
    void taskDeletionDoesNotRetireFencedOwnersWithProtectedContentAliases(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("aliased");
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            final var content = support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("run-content")
                            && entry.entityId().equals(run.id()))
                    .findFirst()
                    .orElseThrow();
            final var digest = content.digests().getFirst();
            final var original = support.journal().readBlob(digest);
            support.journal().commit("independent-alias", revision(support), "independent-safety", "owner", original);

            final var owner = owner(support, 1000);
            assertEquals(Set.of(), owner.expireTask("task", Set.of(run.id()), RULES, true));
            assertNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get(run.id())
                    .outcome()
                    .summary());
            assertArrayEquals(original, support.journal().readBlob(digest));
            assertEquals(Set.of(), owner.expireTask("task", Set.of(run.id()), RULES, true));
        }
    }

    @Test
    void taskDeletionDoesNotInferIsolationFromLegacyAuthority(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("legacy");
            support.journal()
                    .commit(
                            "legacy-transition",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(terminalCommit(run)));
            deliver(support, run.id());
            final var before = revision(support);

            assertEquals(Set.of(), owner(support, 1000).expireTask("task", Set.of(run.id()), RULES, true));
            assertEquals(before, revision(support));
            assertEquals(run, records(support).read().state().runs().get(run.id()));
        }
    }

    private void publishTaskRuns(final ArtifactTestSupport support, final Run... runs) {
        final var records = new HashMap<String, Run>();
        final var terminals = new HashMap<String, CoordinatorModels.TerminalTransition>();
        for (final var run : runs) {
            records.put(run.id(), run);
            terminals.put(run.id(), new CoordinatorModels.TerminalTransition(run.generation(), TERMINAL.toString()));
        }
        records(support)
                .publish(revision(support), new CoordinatorModels.Commit(records, Map.of(), Map.of(), terminals));
    }

    @Test
    void readOnlyPlanUsesActualTerminalDeliveryAndAccountingWithoutBackfill(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("planned");
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            final var retention = owner(support, 1000);
            final var before = support.journal().snapshot();
            final var journalBytes = Files.readAllBytes(directory.resolve("journal/journal.bin"));
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var plan = support.journal()
                    .inspect(view -> support.journal()
                            .planRetention(
                                    view,
                                    RULES,
                                    support.clock().instant(),
                                    retention.planRetention(
                                            view, RULES, support.clock().instant())));
            assertTrue(plan.reclaimableBytes() > 0, plan.toString());
            assertEquals(plan.reclaimableBytes(), plan.pendingCleanupBytes());
            assertTrue(plan.protectedBytes() > 0);
            assertEquals(before, support.journal().inspect(BestieJournal.Inspection::snapshot));
            assertArrayEquals(journalBytes, Files.readAllBytes(directory.resolve("journal/journal.bin")));
            assertFalse(
                    before.entries().stream().anyMatch(e -> e.kind().equals("run-retention")),
                    "Planning must not backfill");
            support.journal().commit("pin", before.revision(), "routine-hold", run.id(), new byte[5]);
            final var held = support.journal()
                    .inspect(view -> support.journal()
                            .planRetention(
                                    view,
                                    RULES,
                                    support.clock().instant(),
                                    retention.planRetention(
                                            view, RULES, support.clock().instant())));
            assertEquals(0, held.reclaimableBytes());
            assertTrue(held.pendingCleanupBytes() > 0);
            assertTrue(held.reasons().containsKey("run-safety-pin-delivery-held"));
        }
    }

    @Test
    void accountingPlanKeepsUnsettledLedgerRequestsHeld(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("budget-plan");
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.open("open", run.id(), new RunBudgetLedger.Limits("2099-01-01T00:00:00Z", 2, 2, 1000, 1000, 10));
            ledger.beginInvocation("invocation", run.id());
            ledger.reserveRequest("request", run.id(), "reservation", 10, 10);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var retention = owner(support, 1000);
            final var held = support.journal()
                    .inspect(view -> support.journal()
                            .planRetention(
                                    view,
                                    RULES,
                                    support.clock().instant(),
                                    retention.planRetention(
                                            view, RULES, support.clock().instant())));
            assertEquals(0, held.reclaimableBytes());
            assertTrue(held.pendingCleanupBytes() > 0);
        }
    }

    @Test
    void planningClassifiesAllContentVersionsUsingLatestAccounting(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("versioned-plan");
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            final var history = support.journal()
                    .commit("historical-version", revision(support), "run-content", run.id(), new byte[] {1});
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            ledger.open("open", run.id(), new RunBudgetLedger.Limits("2099-01-01T00:00:00Z", 2, 2, 1000, 1000, 10));
            ledger.beginInvocation("invocation", run.id());
            ledger.reserveRequest("request", run.id(), "reservation", 10, 10);
            final var retention = owner(support, 1000);
            assertTrue(retention.currentHolds().runs().contains(run.id()));
            ledger.settleRequest("settle", run.id(), "reservation", 5, 5);
            assertFalse(retention.currentHolds().runs().contains(run.id()));
            final var claims = support.journal()
                    .inspect(view -> retention.planRetention(view, RULES, TERMINAL.plus(Duration.ofDays(7))));
            final var reclaimable = claims.stream()
                    .filter(claim -> claim.disposition() == Disposition.RECLAIMABLE)
                    .toList();
            assertEquals(2, reclaimable.size());
            assertTrue(
                    reclaimable.stream().anyMatch(claim -> claim.transactionId().equals(history.transactionId())));
        }
    }

    @Test
    void excludedLatestDeliveryNeverRevivesOlderReceipt(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("revoked-delivery");
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            final var retention = owner(support, 1000);
            assertFalse(retention.currentHolds().runs().contains(run.id()));
            final var entry = support.journal()
                    .commit(
                            "later-delivery",
                            revision(support),
                            "inbox-content",
                            PrivateArtifacts.transactionKey("run-inbox", run.id()),
                            new byte[] {1});
            support.journal()
                    .purge(
                            "exclude-latest-delivery",
                            entry.sequence(),
                            Set.of(entry.digests().getFirst()));
            assertTrue(retention.currentHolds().runs().contains(run.id()));
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var result = retention.maintain(RULES, 128);
            assertEquals(0, result.fencedRuns());
            assertEquals(0, result.reclaimedBytes());
            final var incompleteHolds = new BestieRunRetention.Holds(result.revision(), Set.of());
            assertEquals(0, retention.retain(RULES, incompleteHolds, 128).fencedRuns());
            assertTrue(
                    support
                            .journal()
                            .inspect(view -> retention.planRetention(
                                    view, RULES, support.clock().instant()))
                            .stream()
                            .anyMatch(claim -> claim.reason().equals("run-safety-pin-delivery-held")));
        }
    }

    @Test
    void workerReasonAndEvidenceProseAreNotIndependentSafetyReceipts(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var original = disposableRun("prose");
            final var outcome = new TaskOutcome(
                    TaskOutcome.Status.COMPLETED,
                    "private summary",
                    List.of(),
                    List.of(
                            new TaskOutcome.Evidence("evidence-one", "private first qualification"),
                            new TaskOutcome.Evidence("evidence-one", "private second qualification")),
                    null,
                    "private reason",
                    null);
            final var run = new Run(
                    original.id(),
                    original.spec(),
                    original.source(),
                    original.intent(),
                    original.status(),
                    original.generation(),
                    original.invocation(),
                    original.claimsHeld(),
                    original.cancelRequested(),
                    original.attempt(),
                    original.boot(),
                    original.pid(),
                    original.processStart(),
                    original.leaseUntil(),
                    original.invocationDeadline(),
                    original.nextEligible(),
                    outcome,
                    original.checkpoints(),
                    original.reason());
            records(support).publish(revision(support), terminalCommit(run));
            assertEquals(run, records(support).read().state().runs().get(run.id()));
            for (final var entry : support.journal().snapshot().entries()) {
                if (entry.kind().equals("coordinator")) {
                    final var bytes = new String(
                            support.journal().readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8);
                    assertFalse(bytes.contains("private reason"));
                    assertFalse(bytes.contains("private first qualification"));
                    assertFalse(bytes.contains("private second qualification"));
                    assertTrue(bytes.contains("evidence-one"));
                }
            }
            final var retention = owner(support, 1000);
            retention.maintain(RULES, 128);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            // Compatibility predicates only fence reads, never release unknown evidence for deletion.
            assertEquals(1, retention.retain(RULES, id -> false, 128).fencedRuns());
            final var fenced = records(support).read().state().runs().get(run.id());
            assertNull(fenced.outcome().reason());
            assertEquals(
                    List.of(
                            new TaskOutcome.Evidence("evidence-one", null),
                            new TaskOutcome.Evidence("evidence-one", null)),
                    fenced.outcome().evidence());
            assertEquals(original.reason(), fenced.reason());
            assertEquals(RunStatus.SUCCEEDED, fenced.status());
        }
    }

    @Test
    void earlierSeparatedFormatCannotPromoteHistoricalProseIntoDisposableContent(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var legacy = disposableRun("legacy-prose");
            final var commit = terminalCommit(legacy);
            support.journal()
                    .commit(
                            "older-separated",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper()
                                    .toBytes(Map.of(
                                            "runs",
                                            commit.runs(),
                                            "schedules",
                                            commit.schedules(),
                                            "receipts",
                                            commit.receipts(),
                                            "terminals",
                                            commit.terminals(),
                                            "contents",
                                            Map.of(),
                                            "isolatedRuns",
                                            Set.of(legacy.id()))));
            assertEquals(legacy, records(support).read().state().runs().get(legacy.id()));
            assertTrue(records(support).read().isolatedRuns().isEmpty());
            records(support).publish(revision(support), commit);
            assertTrue(records(support).read().isolatedRuns().isEmpty());
            final var fresh = disposableRun("fresh-prose");
            records(support)
                    .publish(
                            revision(support),
                            new CoordinatorModels.Commit(
                                    Map.of(legacy.id(), legacy, fresh.id(), fresh),
                                    Map.of(),
                                    commit.receipts(),
                                    commit.terminals()));
            assertEquals(Set.of(fresh.id()), records(support).read().isolatedRuns());
            assertEquals(fresh, records(support).read().state().runs().get(fresh.id()));
        }
    }

    @Test
    void unknownContentVersionCannotBeRewrittenAsKnownAuthority(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("unknown-format");
            final var commit = terminalCommit(run);
            support.journal()
                    .commit(
                            "unknown-format",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper()
                                    .toBytes(Map.of(
                                            "runs",
                                            commit.runs(),
                                            "schedules",
                                            commit.schedules(),
                                            "receipts",
                                            commit.receipts(),
                                            "terminals",
                                            commit.terminals(),
                                            "contentVersion",
                                            3)));
            assertEquals(
                    "reconciliation-required",
                    assertThrows(JournalException.class, () -> records(support).read())
                            .code());
            assertEquals(
                    "reconciliation-required",
                    assertThrows(JournalException.class, () -> records(support).publish(revision(support), commit))
                            .code());
        }
    }

    @Test
    void separatedProductionContentIsPhysicallyDeletedAndSafetySurvivesRestart(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            final var commit = terminalCommit(run);
            final var active = new Run(
                    run.id(),
                    run.spec(),
                    run.source(),
                    run.intent(),
                    RunStatus.RUNNING,
                    run.generation(),
                    run.invocation(),
                    true,
                    false,
                    run.attempt(),
                    run.boot(),
                    run.pid(),
                    run.processStart(),
                    run.leaseUntil(),
                    run.invocationDeadline(),
                    null,
                    null,
                    Map.of("first-checkpoint", "first private checkpoint body"),
                    null);
            records(support)
                    .publish(
                            revision(support),
                            new CoordinatorModels.Commit(
                                    Map.of(run.id(), active), Map.of(), commit.receipts(), Map.of()));
            final var firstContent = support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("run-content"))
                    .findFirst()
                    .orElseThrow();
            final var firstPath = directory
                    .resolve("journal/blobs")
                    .resolve(firstContent.digests().getFirst());
            records(support).publish(revision(support), commit);
            final var content = support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("run-content"))
                    .findFirst()
                    .orElseThrow();
            final var path =
                    directory.resolve("journal/blobs").resolve(content.digests().getFirst());
            long bytes = 0;
            for (final var entry : support.journal().snapshot().entries()) {
                if (entry.kind().equals("run-content")) {
                    bytes += Files.size(directory
                            .resolve("journal/blobs")
                            .resolve(entry.digests().getFirst()));
                }
            }
            assertEquals(run, records(support).read().state().runs().get(run.id()));
            for (final var entry : support.journal().snapshot().entries()) {
                if (entry.kind().equals("coordinator")) {
                    final var stored = new String(
                            support.journal().readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8);
                    assertFalse(stored.contains("private summary"));
                    assertFalse(stored.contains("private checkpoint"));
                    assertFalse(stored.contains("private reason"));
                }
            }
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            final var limits = new RunBudgetLedger.Limits(
                    TERMINAL.plus(Duration.ofDays(30)).toString(), 2, 2, 100, 100, 2);
            final var opened = ledger.open("budget-open", run.id(), limits);
            ledger.beginInvocation("budget-invocation", run.id());
            ledger.reserveRequest("budget-reservation", run.id(), "provider-operation", 10, 10);
            assertTrue(owner(support, 1000).currentHolds().runs().contains(run.id()));
            final var settled = ledger.settleRequest("budget-settle", run.id(), "provider-operation", 3, 4);
            deliver(support, run.id());
            final var owner = owner(support, 1000);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli() - 1);
            assertEquals(0, owner.maintain(RULES, 128).reclaimedBytes());
            assertTrue(Files.exists(path));
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var result = owner.maintain(RULES, 128);
            assertEquals(1, result.fencedRuns());
            assertEquals(bytes, result.reclaimedBytes());
            assertFalse(Files.exists(firstPath));
            for (final var entry : support.journal().snapshot().entries()) {
                if (entry.kind().equals("run-content")) {
                    assertFalse(Files.exists(directory
                            .resolve("journal/blobs")
                            .resolve(entry.digests().getFirst())));
                }
            }
            assertFalse(Files.exists(path));
            support.clock().set(0); // Neither restart nor a reversed clock restores fenced content.
            records(support).publish(revision(support), commit); // A stale retained object cannot republish its body.
            final var restarted = new BestieJournal(directory.resolve("journal"));
            final var read = new CoordinatorRecords(restarted, support.mapper()).read();
            assertNull(read.state().runs().get(run.id()).outcome().summary());
            assertTrue(read.state().runs().get(run.id()).checkpoints().isEmpty());
            assertEquals(commit.receipts(), read.state().receipts());
            assertEquals(commit.terminals(), read.terminals());
            final var restartedLedger = new RunBudgetLedger(restarted, support.clock());
            assertEquals(opened, restartedLedger.open("budget-open", run.id(), limits));
            assertEquals(settled, restartedLedger.state(run.id()));
            assertEquals(settled, restartedLedger.settleRequest("budget-settle", run.id(), "provider-operation", 3, 4));
            assertEquals(1, restartedLedger.state(run.id()).requests().size());
            runInAnotherJvm(directory, "read-fenced");
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED,
                    delivery(support).deliver(run.id()).status());
            assertEquals(0, owner(support, 1000).maintain(RULES, 128).reclaimedBytes());
            assertEquals(
                    "revoked",
                    assertThrows(
                                    JournalException.class,
                                    () -> restarted.readBlob(content.digests().getFirst()))
                            .code());
        }
    }

    @Test
    void contentVersionsOrphansAndProtectedAliasesDoNotDeleteMixedSafety(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var legacy = publish(support, mixed());
            final var run = disposableRun("fresh");
            records(support).publish(revision(support), terminalCommit(run));
            final var content = support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("run-content"))
                    .findFirst()
                    .orElseThrow();
            final var protectedBytes =
                    support.journal().readBlob(content.digests().getFirst());
            support.journal()
                    .commit("protected-alias", revision(support), "independent-safety", "fresh", protectedBytes);
            // An interrupted preparation is independently disposable; no authority commit refers to it.
            final var orphan = support.journal()
                    .commit(
                            "orphan",
                            revision(support),
                            "run-content",
                            "fresh",
                            support.mapper()
                                    .toBytes(new CoordinatorRecords.RunContent(
                                            "fresh", 0, "older summary", Map.of(), null)));
            deliver(support, run.id());
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var result = owner(support, 1000).maintain(RULES, 128);
            assertTrue(result.reclaimedBytes() > 0);
            assertEquals("separated-content-pending-or-held", result.storageStatus());
            assertEquals(1, result.heldRuns());
            assertTrue(Files.exists(
                    directory.resolve("journal/blobs").resolve(content.digests().getFirst())));
            assertFalse(Files.exists(
                    directory.resolve("journal/blobs").resolve(orphan.digests().getFirst())));
            assertEquals(
                    mixed(),
                    support.mapper().fromBytes(State.class, support.journal().readBlob(legacy)));
            assertArrayEquals(
                    protectedBytes, support.journal().readBlob(content.digests().getFirst()));
        }
    }

    @Test
    void interruptedPhysicalExpiryCannotCompleteBeforeNamespaceDurability(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            final var digest = support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("run-content"))
                    .findFirst()
                    .orElseThrow()
                    .digests()
                    .getFirst();
            final var path = directory.resolve("journal/blobs").resolve(digest);
            final var fail = new AtomicBoolean(true);
            final var journal = new BestieJournal(directory.resolve("journal"), synced -> {
                if (synced.getFileName().toString().equals("blobs") && !Files.exists(path) && fail.get()) {
                    throw new IOException("injected deletion namespace failure");
                }
                try (final var channel = FileChannel.open(synced, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var owner = new BestieRunRetention(journal, support.mapper(), support.clock(), 1000);
            assertThrows(JournalException.class, () -> owner.maintain(RULES, 128));
            assertFalse(Files.exists(path));
            assertThrows(JournalException.class, journal::snapshot); // Cannot acknowledge failed durability.
            fail.set(false);
            support.clock().set(0);
            final var recovered = journal.snapshot();
            assertTrue(recovered.exclusions().contains(digest));
            assertEquals(
                    1,
                    recovered.entries().stream()
                            .filter(entry -> entry.operation() == BestieJournal.Operation.PURGE_COMPLETE)
                            .count());
            assertNull(new CoordinatorRecords(journal, support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get(run.id())
                    .outcome()
                    .summary());
        }
    }

    @Test
    void anotherJvmHoldFencesPhysicalSelection(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            final var owner = owner(support, 1000);
            owner.maintain(RULES, 128);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var holds = owner.currentHolds();
            runInAnotherJvm(directory, "hold");
            assertEquals(
                    "stale-revision",
                    assertThrows(JournalException.class, () -> owner.retain(RULES, holds, 128))
                            .code());
            final var result = owner.maintain(RULES, 128);
            assertEquals(1, result.heldRuns());
            assertEquals(0, result.reclaimedBytes());
            assertEquals(
                    "private summary",
                    records(support)
                            .read()
                            .state()
                            .runs()
                            .get(run.id())
                            .outcome()
                            .summary());
        }
    }

    private void runInAnotherJvm(final Path directory, final String operation) throws Exception {
        final var output = directory.resolve(operation + ".log");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:TieredStopAtLevel=1",
                        "-XX:ActiveProcessorCount=2",
                        "-XX:+UseSerialGC",
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        BestieRunRetentionTest.class.getName(),
                        directory.toString(),
                        operation)
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Child JVM timed out");
            assertEquals(0, process.exitValue(), () -> {
                try {
                    return Files.readString(output);
                } catch (final IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static void main(final String[] args) {
        final var directory = Path.of(args[0]);
        if (args[1].equals("hold")) {
            // This child writes an opaque receipt; it needs the real journal, not Fusion or JSON codecs.
            final var journal = new BestieJournal(directory.resolve("journal"));
            journal.commit("other-jvm-hold", journal.snapshot().revision(), "safety-hold", "terminal", new byte[] {1});
            return;
        }
        try (final var support = new ArtifactTestSupport(directory)) {
            if (args[1].equals("migrate-legacy")) {
                support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
                assertTrue(new BestieRunRetention(support.journal(), support.mapper(), support.clock(), 1000)
                                .maintain(RULES, 128)
                                .reclaimedBytes()
                        > 0);
                assertEquals(
                        1,
                        support.journal()
                                .readEntries("coordinator-retention-safety")
                                .size());
            } else {
                final var state = new CoordinatorRecords(support.journal(), support.mapper()).read();
                assertNull(state.state().runs().get("terminal").outcome().summary());
                assertTrue(state.state().runs().get("terminal").checkpoints().isEmpty());
                assertEquals(
                        "retry-binding", state.state().receipts().get("intent").binding());
                assertEquals(
                        1,
                        new RunBudgetLedger(support.journal(), support.clock())
                                .state("terminal")
                                .requests()
                                .size());
            }
        }
    }

    private CoordinatorModels.Commit terminalCommit(final Run run) {
        return new CoordinatorModels.Commit(
                Map.of(run.id(), run),
                Map.of(),
                Map.of("intent", new CoordinatorModels.Receipt("retry-binding", run.id())),
                Map.of(run.id(), new CoordinatorModels.TerminalTransition(run.generation(), TERMINAL.toString())));
    }

    private Run disposableRun(final String id) {
        return disposableRun(id, "task");
    }

    private Run disposableRun(final String id, final String taskId) {
        final var original = run(id, RunStatus.SUCCEEDED, false, taskId);
        return new Run(
                id,
                original.spec(),
                original.source(),
                original.intent(),
                original.status(),
                original.generation(),
                original.invocation(),
                false,
                false,
                original.attempt(),
                original.boot(),
                original.pid(),
                original.processStart(),
                original.leaseUntil(),
                original.invocationDeadline(),
                null,
                new TaskOutcome(
                        TaskOutcome.Status.COMPLETED,
                        "private summary",
                        List.of(),
                        List.of(),
                        null,
                        "private reason",
                        null),
                original.checkpoints(),
                original.reason());
    }

    private BestieRunDelivery delivery(final ArtifactTestSupport support) {
        final var inbox = new InboxService(
                support.journal(),
                support.mapper(),
                support.clock(),
                new StaticReportSanitizer(value -> true),
                Duration.ofDays(7));
        return new BestieRunDelivery(
                support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
    }

    private void deliver(final ArtifactTestSupport support, final String id) {
        assertEquals(
                BestieRunDelivery.Status.DELIVERED,
                delivery(support).deliver(id).status());
    }

    @Test
    void heldCandidatesCountAgainstSelectionBoundWithoutStarvingLaterRuns(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var runs = new HashMap<String, Run>();
            final var metadata = new HashMap<String, CoordinatorRecords.ContentRetention>();
            for (int index = 0; index < 130; index++) {
                final var id = "run-%03d".formatted(index);
                runs.put(id, run(id, RunStatus.SUCCEEDED, false));
                metadata.put(
                        id,
                        new CoordinatorRecords.ContentRetention(
                                1,
                                TERMINAL.toString(),
                                TERMINAL.plus(Duration.ofDays(7)).toString(),
                                false));
            }
            publish(support, new State(runs, Map.of(), Map.of()));
            support.journal()
                    .commit(
                            "manifest",
                            revision(support),
                            "run-retention",
                            "terminal-content",
                            support.mapper().toBytes(new CoordinatorRecords.ContentRetentions(metadata)));
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var owner = owner(support, 1000);
            final var first = owner.retain(RULES, id -> !id.equals("run-129"), 128);
            assertEquals(128, first.heldRuns());
            assertEquals(0, first.fencedRuns());
            final var next = owner.retain(RULES, id -> !id.equals("run-129"), 128);
            assertEquals(127, next.heldRuns());
            assertEquals(1, next.fencedRuns());
            assertNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get("run-129")
                    .outcome()
                    .summary());
        }
    }

    @Test
    void productionManifestKeepsLegacyAgeUnknownAndCurrentHoldsAreRevisionBound(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            publish(support, mixed());
            final var owner = owner(support, 1000);
            support.clock().set(TERMINAL.plus(Duration.ofDays(100)).toEpochMilli());
            assertEquals(0, owner.maintain(RULES, 128).fencedRuns());
            assertTrue(records(support).retention(support.journal().snapshot()).isEmpty());
            assertTrue(owner.currentHolds().runs().contains("terminal"));
            final var holds = owner.currentHolds();
            support.journal().commit("hold", revision(support), "safety-hold", "terminal", new byte[] {1});
            assertEquals(
                    "stale-revision",
                    assertThrows(JournalException.class, () -> owner.retain(RULES, holds, 128))
                            .code());
            assertNotNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get("terminal")
                    .outcome()
                    .summary());
        }
    }

    @Test
    void productionHoldsPreserveReferencesAndPinsEvenAfterTerminalDelivery(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var original = mixed();
            support.journal()
                    .commit(
                            "transition",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper()
                                    .toBytes(new CoordinatorModels.Commit(
                                            original.runs(),
                                            original.schedules(),
                                            original.receipts(),
                                            Map.of(
                                                    "terminal",
                                                    new CoordinatorModels.TerminalTransition(
                                                            1, TERMINAL.toString())))));
            final var inbox = new InboxService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    new StaticReportSanitizer(value -> true),
                    Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED,
                    delivery.deliver("terminal").status());
            final var owner = owner(support, 1000);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            assertEquals(0, owner.maintain(RULES, 128).fencedRuns());
            assertTrue(owner.currentHolds().runs().contains("terminal"));
            assertEquals(original, records(support).read().state());
            support.journal().commit("pin", revision(support), "run-pin", "terminal", new byte[] {1});
            assertEquals(0, owner.maintain(RULES, 128).fencedRuns());
            assertEquals(0, owner.maintain(RULES, 128).reclaimedBytes());
        }
    }

    @Test
    void ownerCannotExtendRunContentBeyondSevenDays(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            publish(support, mixed());
            final var owner = owner(support, 1000);
            final var extended = new RetentionRules(Duration.ofDays(30));
            owner.recordTerminal(revision(support), "terminal", 1, TERMINAL, extended, null);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            assertEquals(1, owner.retain(extended, id -> false, 128).fencedRuns());
        }
    }

    @Test
    void exactBoundaryPreservesMixedLiveStateAndAllReceipts(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var original = mixed();
            final var blob = publish(support, original);
            final var receipt =
                    support.journal().commit("accounting", revision(support), "usage", "run", new byte[] {1, 2, 3});
            final var owner = owner(support, 1000);
            record(owner, support, "terminal", null);
            final var before = revision(support);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli() - 1);
            assertEquals(0, owner.retain(RULES, id -> false, 1).fencedRuns());
            assertEquals(before, revision(support));
            assertEquals(original, records(support).read().state());
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var result = owner.retain(RULES, id -> false, 1);
            assertEquals(1, result.fencedRuns());
            assertEquals(0, result.reclaimedBytes());
            assertEquals("shared-coordinator-content-reclamation-blocked", result.storageStatus());
            final var state = records(support).read().state();
            final var terminal = state.runs().get("terminal");
            assertNull(terminal.outcome().summary());
            assertTrue(terminal.checkpoints().isEmpty());
            assertEquals(original.runs().get("terminal").spec(), terminal.spec());
            assertEquals(
                    original.runs().get("terminal").outcome().evidence().stream()
                            .map(TaskOutcome.Evidence::reference)
                            .toList(),
                    terminal.outcome().evidence().stream()
                            .map(TaskOutcome.Evidence::reference)
                            .toList());
            assertTrue(terminal.outcome().evidence().stream().allMatch(item -> item.qualification() == null));
            assertEquals(
                    original.runs().get("terminal").outcome().artifacts(),
                    terminal.outcome().artifacts());
            assertNull(terminal.outcome().reason());
            assertEquals(original.runs().get("terminal").reason(), terminal.reason());
            assertEquals(
                    original.runs().get("terminal").outcome().status(),
                    terminal.outcome().status());
            assertEquals(
                    original.runs().get("terminal").outcome().checkpoint(),
                    terminal.outcome().checkpoint());
            assertEquals(original.runs().get("uncertain"), state.runs().get("uncertain"));
            assertEquals(original.runs().get("waiting"), state.runs().get("waiting"));
            assertEquals(original.runs().get("running"), state.runs().get("running"));
            assertEquals(original.receipts(), state.receipts());
            assertEquals(original.schedules(), state.schedules());
            assertArrayEquals(
                    new byte[] {1, 2, 3},
                    support.journal().readBlob(receipt.digests().getFirst()));
            assertEquals(
                    original,
                    support.mapper().fromBytes(State.class, support.journal().readBlob(blob)));
            assertTrue(support.journal().snapshot().exclusions().isEmpty());
        }
    }

    @Test
    void fencesSurviveRestartRollbackCheckpointAndContentOrIndexReplay(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var state = mixed();
            publish(support, state);
            final var owner = owner(support, 1000);
            record(owner, support, "terminal", Duration.ofDays(1));
            final var oldMetadata = records(support).retention(support.journal().snapshot());
            support.clock().set(TERMINAL.plus(Duration.ofDays(1)).toEpochMilli());
            assertEquals(1, owner.retain(RULES, id -> false, 1).fencedRuns());
            support.journal().checkpoint();
            support.clock().set(1000);
            publish(support, state);
            support.journal()
                    .commit(
                            "replay-index",
                            revision(support),
                            "run-retention",
                            "terminal-content",
                            support.mapper().toBytes(new CoordinatorRecords.ContentRetentions(oldMetadata)));
            assertNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get("terminal")
                    .outcome()
                    .summary());
            assertEquals(0, owner(support, 1000).retain(RULES, id -> false, 1).fencedRuns());
            final var runs = new HashMap<>(state.runs());
            runs.put("terminal", run("terminal", RunStatus.RUNNING, true));
            publish(support, new State(runs, state.schedules(), state.receipts()));
            assertEquals(
                    "reconciliation-required",
                    assertThrows(JournalException.class, () -> records(support).read())
                            .code());
        }
    }

    @Test
    void trustedMetadataIsRequiredAndNeverInferredFromAge(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            publish(support, mixed());
            final var owner = owner(support, 1000);
            support.clock().set(TERMINAL.plus(Duration.ofDays(100)).toEpochMilli());
            assertEquals(0, owner.retain(RULES, id -> false, 1).fencedRuns());
            for (final var id : List.of("running", "waiting", "uncertain")) {
                assertEquals(
                        "reconciliation-required",
                        assertThrows(JournalException.class, () -> record(owner, support, id, null))
                                .code());
            }
            assertEquals(
                    "invalid-definition",
                    assertThrows(
                                    JournalException.class,
                                    () -> owner.recordTerminal(
                                            revision(support),
                                            "terminal",
                                            1,
                                            support.clock().instant().plusSeconds(1),
                                            RULES,
                                            null))
                            .code());
            assertThrows(JournalException.class, () -> record(owner, support, "terminal", Duration.ofDays(8)));
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    JournalException.class,
                                    () -> owner.recordTerminal(0, "terminal", 1, TERMINAL, RULES, null))
                            .code());
            assertEquals(mixed(), records(support).read().state());
        }
    }

    @Test
    void loweredCeilingHoldsBatchingAndFullReceiptCapacity(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var runs = Map.of(
                    "first",
                    run("first", RunStatus.SUCCEEDED, false),
                    "second",
                    run("second", RunStatus.FAILED, false),
                    "third",
                    run("third", RunStatus.CANCELLED, false));
            publish(support, new State(runs, Map.of(), Map.of()));
            final var owner = owner(support, 2);
            record(owner, support, "first", null);
            record(owner, support, "second", null);
            final var recorded = revision(support);
            record(owner, support, "first", null);
            assertEquals(recorded, revision(support));
            assertEquals(
                    "capacity-exhausted",
                    assertThrows(JournalException.class, () -> record(owner, support, "third", null))
                            .code());
            support.clock().set(TERMINAL.plus(Duration.ofDays(1)).toEpochMilli());
            final var shortened = new RetentionRules(Duration.ofDays(1));
            final var first = owner.retain(shortened, id -> id.equals("first"), 2);
            assertEquals(1, first.fencedRuns());
            assertEquals(1, first.heldRuns());
            assertNotNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get("first")
                    .outcome()
                    .summary());
            assertEquals(1, owner.retain(shortened, id -> false, 1).fencedRuns());
            assertEquals(0, owner.retain(shortened, id -> false, 1).fencedRuns());
            assertEquals(
                    "capacity-exhausted",
                    assertThrows(JournalException.class, () -> record(owner, support, "third", null))
                            .code());
            assertThrows(JournalException.class, () -> owner.retain(RULES, id -> false, 0));
            assertThrows(JournalException.class, () -> owner.retain(RULES, id -> false, 129));
        }
    }

    @Test
    void loweredExpiryIsDurableEvenWhileHeldAndCannotBeExtended(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            publish(support, mixed());
            final var owner = owner(support, 1000);
            record(owner, support, "terminal", null);
            final var lowered = new RetentionRules(Duration.ofDays(1));
            assertEquals(0, owner.retain(lowered, id -> true, 1).fencedRuns());
            support.clock().set(TERMINAL.plus(Duration.ofDays(1)).toEpochMilli());
            assertEquals(1, owner(support, 1000).retain(RULES, id -> false, 1).fencedRuns());
            assertNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get("terminal")
                    .outcome()
                    .summary());
        }
    }

    @Test
    void concurrentHoldCannotBeRebasedIntoRedaction(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            publish(support, mixed());
            final var owner = owner(support, 1000);
            record(owner, support, "terminal", null);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    JournalException.class,
                                    () -> owner.retain(
                                            RULES,
                                            id -> {
                                                support.journal()
                                                        .commit(
                                                                "new-hold",
                                                                revision(support),
                                                                "safety-hold",
                                                                "terminal",
                                                                new byte[] {1});
                                                return false;
                                            },
                                            1))
                            .code());
            assertEquals(mixed(), records(support).read().state());
            assertEquals(0, owner.retain(RULES, id -> true, 1).fencedRuns());
        }
    }

    @Test
    void knownInlineHistoryMigratesWithoutPromotingLegacyIsolation(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            final var commit = terminalCommit(run);
            final var mixed = support.journal()
                    .commit(
                            "legacy-mixed",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(commit));
            // A codec upgrade is not evidence that all historical content copies were separated.
            records(support).publish(revision(support), commit);
            final var ledger = new RunBudgetLedger(support.journal(), support.clock());
            final var limits = new RunBudgetLedger.Limits(
                    TERMINAL.plus(Duration.ofDays(30)).toString(), 2, 2, 100, 100, 2);
            final var opened = ledger.open("legacy-budget-open", run.id(), limits);
            ledger.beginInvocation("legacy-budget-invocation", run.id());
            ledger.reserveRequest("legacy-budget-reservation", run.id(), "legacy-provider-operation", 10, 10);
            final var settled =
                    ledger.settleRequest("legacy-budget-settle", run.id(), "legacy-provider-operation", 3, 4);
            deliver(support, run.id());
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var owner = owner(support, 1000);
            assertFalse(owner.currentHolds().runs().contains(run.id()));
            final var result = owner.maintain(RULES, 128);
            assertEquals(support.mapper().toBytes(commit).length, result.reclaimedBytes());
            assertEquals("known-inline-history-reclaimed-other-legacy-held", result.storageStatus());
            assertFalse(Files.exists(
                    directory.resolve("journal/blobs").resolve(mixed.digests().getFirst())));
            final var restarted = new BestieJournal(directory.resolve("journal"));
            final var read = new CoordinatorRecords(restarted, support.mapper()).read();
            assertTrue(read.isolatedRuns().isEmpty());
            assertNull(read.state().runs().get(run.id()).outcome().summary());
            assertEquals(commit.receipts(), read.state().receipts());
            assertEquals(commit.terminals(), read.terminals());
            final var restartedLedger = new RunBudgetLedger(restarted, support.clock());
            final var beforeRetries = restarted.snapshot().revision();
            assertEquals(opened, restartedLedger.open("legacy-budget-open", run.id(), limits));
            assertEquals(
                    settled,
                    restartedLedger.settleRequest("legacy-budget-settle", run.id(), "legacy-provider-operation", 3, 4));
            assertEquals(settled, restartedLedger.state(run.id()));
            assertEquals(1, restartedLedger.state(run.id()).requests().size());
            assertEquals(beforeRetries, restarted.snapshot().revision());
            assertTrue(restarted.snapshot().entries().contains(mixed));
            assertEquals(
                    "revoked",
                    assertThrows(
                                    JournalException.class,
                                    () -> restarted.readBlob(mixed.digests().getFirst()))
                            .code());
            assertEquals(
                    "revoked",
                    assertThrows(
                                    JournalException.class,
                                    () -> restarted.commit(
                                            "legacy-mixed",
                                            0,
                                            "coordinator",
                                            "runtime",
                                            support.mapper().toBytes(commit)))
                            .code());
            assertEquals(
                    "invalid-definition",
                    assertThrows(
                                    JournalException.class,
                                    () -> restarted.commit("legacy-mixed", 0, "coordinator", "runtime", new byte[] {1}))
                            .code());
            assertEquals(0, owner.maintain(RULES, 128).reclaimedBytes());
        }
    }

    @Test
    void originalStateSafetyAndOlderProofSurviveBackupInvalidationAndCheckpoint(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = new State(
                    Map.of("terminal", run("terminal", RunStatus.RUNNING, true)),
                    mixed().schedules(),
                    mixed().receipts());
            final var bytes = support.mapper().toBytes(historical);
            final var source =
                    support.journal().commit("original-state", revision(support), "coordinator", "runtime", bytes);
            final var proof = support.journal()
                    .commit("older-termination", revision(support), "termination-proof", "generation-zero", new byte[] {
                        1, 2, 3
                    });
            final var backup = support.journal()
                    .createBackup(
                            "legacy-backup",
                            revision(support),
                            "legacy-copy",
                            Set.of(source.digests().getFirst()),
                            TERMINAL,
                            RULES,
                            null);
            final var current = disposableRun("terminal");
            records(support).publish(revision(support), terminalCommit(current));
            deliver(support, current.id());
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var result = owner(support, 1000).maintain(RULES, 128);
            assertTrue(result.reclaimedBytes() > bytes.length);
            assertFalse(Files.exists(
                    directory.resolve("journal/blobs").resolve(source.digests().getFirst())));
            assertFalse(Files.exists(
                    directory.resolve("journal/blobs").resolve(backup.digests().getFirst())));
            final var archives = support.journal().readEntries("coordinator-retention-safety");
            assertEquals(1, archives.size());
            assertEquals(
                    source.digests().getFirst(),
                    archives.keySet().iterator().next().entityId());
            final var archive = support.mapper()
                    .fromBytes(
                            CoordinatorRecords.SeparatedCommit.class,
                            archives.values().iterator().next());
            final var retained = archive.runs().get("terminal");
            final var original = historical.runs().get("terminal");
            assertEquals(original.spec(), retained.spec());
            assertEquals(original.status(), retained.status());
            assertEquals(original.generation(), retained.generation());
            assertEquals(original.claimsHeld(), retained.claimsHeld());
            assertEquals(original.reason(), retained.reason());
            assertEquals(original.outcome().artifacts(), retained.outcome().artifacts());
            assertEquals(
                    List.of(new TaskOutcome.Evidence("evidence-reference", null)),
                    retained.outcome().evidence());
            assertEquals(original.outcome().checkpoint(), retained.outcome().checkpoint());
            assertNull(retained.outcome().summary());
            assertNull(retained.outcome().reason());
            assertTrue(retained.checkpoints().isEmpty());
            assertEquals(historical.receipts(), archive.receipts());
            assertEquals(historical.schedules(), archive.schedules());
            assertArrayEquals(
                    new byte[] {1, 2, 3},
                    support.journal().readBlob(proof.digests().getFirst()));
            support.journal().checkpoint();
            // Simulate reintroducing a stale controlled copy. Recovery re-applies durable exclusions.
            final var sourcePath =
                    directory.resolve("journal/blobs").resolve(source.digests().getFirst());
            Files.write(sourcePath, bytes);
            Files.setPosixFilePermissions(sourcePath, PosixFilePermissions.fromString("rw-------"));
            final var restarted = new BestieJournal(directory.resolve("journal"));
            assertTrue(
                    restarted.snapshot().exclusions().contains(source.digests().getFirst()));
            assertFalse(Files.exists(sourcePath));
            assertEquals(
                    1, restarted.readEntries("coordinator-retention-safety").size());
            assertEquals(
                    "revoked",
                    assertThrows(
                                    JournalException.class,
                                    () -> restarted.restoreBackup(
                                            restarted.snapshot().revision(),
                                            backup.digests().getFirst(),
                                            TERMINAL,
                                            RULES))
                            .code());
        }
    }

    @Test
    void legacyMigrationRunsInAnotherJvmAndHonorsAnotherJvmHold(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            final var source = publish(support, new State(Map.of(run.id(), run), Map.of(), Map.of()));
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            owner(support, 1000).maintain(RULES, 128);
            runInAnotherJvm(directory, "migrate-legacy");
            assertFalse(Files.exists(directory.resolve("journal/blobs").resolve(source)));
            assertNull(records(support)
                    .read()
                    .state()
                    .runs()
                    .get(run.id())
                    .outcome()
                    .summary());
        }
        final var heldDirectory = directory.resolve("held");
        try (final var support = new ArtifactTestSupport(heldDirectory)) {
            final var run = disposableRun("terminal");
            final var source = publish(support, new State(Map.of(run.id(), run), Map.of(), Map.of()));
            records(support).publish(revision(support), terminalCommit(run));
            deliver(support, run.id());
            owner(support, 1000).maintain(RULES, 128);
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var owner = owner(support, 1000);
            final var holds = owner.currentHolds();
            runInAnotherJvm(heldDirectory, "hold");
            assertEquals(
                    "stale-revision",
                    assertThrows(JournalException.class, () -> owner.retain(RULES, holds, 128))
                            .code());
            assertEquals(0, owner.maintain(RULES, 128).reclaimedBytes());
            assertTrue(Files.exists(heldDirectory.resolve("journal/blobs").resolve(source)));
            assertTrue(support.journal()
                    .readEntries("coordinator-retention-safety")
                    .isEmpty());
        }
    }

    @Test
    void unknownFieldsOpaqueStateMixedOwnershipAndVersionsRemainHeld(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            final var commit = terminalCommit(run);
            final var unknown = new HashMap<String, Object>();
            unknown.put("runs", commit.runs());
            unknown.put("schedules", commit.schedules());
            unknown.put("receipts", commit.receipts());
            unknown.put("legacyState", Map.of("safety", "opaque original proof"));
            final var sources = new ArrayList<BestieJournal.Entry>();
            sources.add(support.journal()
                    .commit(
                            "opaque-source",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(unknown)));
            unknown.remove("legacyState");
            unknown.put("contentVersion", 99);
            sources.add(support.journal()
                    .commit(
                            "unknown-version-source",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(unknown)));
            unknown.remove("contentVersion");
            final var runFields = new HashMap<String, Object>();
            runFields.put("unknownNestedProof", "must survive");
            // Preserve all known fields too, so this is specifically a nested unknown-field test.
            final var rawRun =
                    support.mapper().fromBytes(Object.class, support.mapper().toBytes(run));
            if (rawRun instanceof Map<?, ?> fields) {
                fields.forEach((key, value) -> runFields.put(key.toString(), value));
            } else {
                fail("Run must encode an object");
            }
            unknown.put("runs", Map.of(run.id(), runFields));
            sources.add(support.journal()
                    .commit(
                            "nested-source",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(unknown)));
            sources.add(support.journal()
                    .commit(
                            "mixed-owner-source",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(mixed())));
            records(support).publish(revision(support), commit);
            deliver(support, run.id());
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            assertEquals(0, owner(support, 1000).maintain(RULES, 128).reclaimedBytes());
            assertTrue(support.journal()
                    .readEntries("coordinator-retention-safety")
                    .isEmpty());
            for (final var source : sources) {
                assertTrue(Files.exists(directory
                        .resolve("journal/blobs")
                        .resolve(source.digests().getFirst())));
            }
        }
    }

    @Test
    void latestInlineAuthorityAndProtectedAliasesAreNotDeleted(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            final var commit = terminalCommit(run);
            final var bytes = support.mapper().toBytes(commit);
            final var source =
                    support.journal().commit("latest-inline", revision(support), "coordinator", "runtime", bytes);
            deliver(support, run.id());
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            assertEquals(0, owner(support, 1000).maintain(RULES, 128).reclaimedBytes());
            assertArrayEquals(bytes, support.journal().readBlob(source.digests().getFirst()));
            records(support).publish(revision(support), commit);
            support.journal()
                    .commit("protected-original-alias", revision(support), "independent-safety", "receipt", bytes);
            assertEquals(0, owner(support, 1000).maintain(RULES, 128).reclaimedBytes());
            assertArrayEquals(bytes, support.journal().readBlob(source.digests().getFirst()));
            assertTrue(support.journal()
                    .readEntries("coordinator-retention-safety")
                    .isEmpty());
        }
    }

    @Test
    void earlierInlineSeparatedMarkersMigrateOnlyWithSafetyReplacement(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var run = disposableRun("terminal");
            final var commit = terminalCommit(run);
            final var envelope = new CoordinatorRecords.SeparatedCommit(
                    commit.runs(),
                    commit.schedules(),
                    commit.receipts(),
                    commit.terminals(),
                    Map.of(),
                    Set.of(run.id()),
                    null);
            final var source = support.journal()
                    .commit(
                            "v1-inline",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(envelope));
            records(support).publish(revision(support), commit);
            deliver(support, run.id());
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            assertTrue(owner(support, 1000).maintain(RULES, 128).reclaimedBytes() > 0);
            assertTrue(records(support).read().isolatedRuns().isEmpty());
            assertTrue(support.journal()
                    .snapshot()
                    .exclusions()
                    .contains(source.digests().getFirst()));
            assertEquals(
                    1,
                    support.journal()
                            .readEntries("coordinator-retention-safety")
                            .size());
        }
    }

    private BestieRunRetention owner(final ArtifactTestSupport support, final int max) {
        return new BestieRunRetention(support.journal(), support.mapper(), support.clock(), max);
    }

    private CoordinatorRecords records(final ArtifactTestSupport support) {
        return new CoordinatorRecords(support.journal(), support.mapper());
    }

    private void record(
            final BestieRunRetention owner, final ArtifactTestSupport support, final String id, final Duration age) {
        owner.recordTerminal(revision(support), id, 1, TERMINAL, RULES, age);
    }

    private long revision(final ArtifactTestSupport support) {
        return support.journal().snapshot().revision();
    }

    private String publish(final ArtifactTestSupport support, final State state) {
        return support.journal()
                .commit(
                        UUID.randomUUID().toString(),
                        revision(support),
                        "coordinator",
                        "runtime",
                        support.mapper().toBytes(state))
                .digests()
                .getFirst();
    }

    private State mixed() {
        return new State(
                Map.of(
                        "terminal",
                        run("terminal", RunStatus.SUCCEEDED, false),
                        "uncertain",
                        run("uncertain", RunStatus.RECONCILIATION_REQUIRED, true),
                        "waiting",
                        run("waiting", RunStatus.WAITING, true),
                        "running",
                        run("running", RunStatus.RUNNING, true)),
                Map.of("schedule", new CoordinatorModels.Schedule("schedule", "v1", "a", "b", null, null, null, false)),
                Map.of("intent", new CoordinatorModels.Receipt("binding", "terminal")));
    }

    private Run run(final String id, final RunStatus status, final boolean claims) {
        return run(id, status, claims, "task");
    }

    private Run run(final String id, final RunStatus status, final boolean claims, final String taskId) {
        final var spec = new CoordinatorModels.RunSpec(
                taskId,
                "v1",
                "v1",
                null,
                Map.of(),
                Map.of("policy", "retained-policy"),
                List.of("repository-claim"),
                Instant.EPOCH.toString(),
                null,
                "reminder",
                "admitted prompt");
        final var outcome = new TaskOutcome(
                TaskOutcome.Status.COMPLETED,
                "private summary",
                List.of("artifact-receipt"),
                List.of(new TaskOutcome.Evidence("evidence-reference", "unverified")),
                "checkpoint",
                "reason",
                null);
        return new Run(
                id,
                spec,
                "manual",
                "intent-binding",
                status,
                1,
                2,
                claims,
                true,
                "attempt",
                "boot",
                123,
                "start",
                "lease",
                "deadline",
                null,
                outcome,
                Map.of("checkpoint", "private checkpoint"),
                "disposition");
    }
}
