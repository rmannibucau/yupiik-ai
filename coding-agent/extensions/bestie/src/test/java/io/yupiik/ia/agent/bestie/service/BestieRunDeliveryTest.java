/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.observability.BestieObservation.DeliveryObserved;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieRunDeliveryTest {
    @Test
    void currentRetentionSuppressesUnchangedAndChangedDeliveryWithoutRevivingAfterRestart(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var age = new AtomicReference<>(Duration.ofDays(7));
            final var inbox = InboxService.withRetentionCeiling(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), age::get);
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            record(support, RunStatus.WAITING, "Waiting");
            final var first = delivery.deliver("run");
            assertEquals(BestieRunDelivery.Status.DELIVERED, first.status());
            support.clock().set(1100);
            age.set(Duration.ofMillis(100));
            final var expired = delivery.deliver("run");
            assertEquals(BestieRunDelivery.Status.SUPPRESSED, expired.status());
            assertEquals("expired", expired.failureCode());
            assertEquals(1, expired.contentRevision());
            assertFalse(inbox.available(first.inboxId()));
            age.set(Duration.ofDays(7));
            support.clock().set(1001);
            record(support, RunStatus.SUCCEEDED, "Changed after expiry");
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED, delivery.deliver("run").status());
            assertTrue(inbox.list("owner", false, false).isEmpty());
            assertEquals(
                    1,
                    support.journal().snapshot().entries().stream()
                            .filter(entry -> entry.kind().equals("inbox-content"))
                            .count());
            assertEquals(RunStatus.SUCCEEDED, current(support).status());
        }
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var before = support.journal().snapshot();
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED, delivery.deliver("run").status());
            assertEquals(before, support.journal().snapshot());
        }
    }

    @Test
    void explicitDeliveryCoalescesMaterialChangesAndPreservesPresentedAcknowledgments(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var events = new TestBestieEmitter();
            final var delivery =
                    new BestieRunDelivery(support.journal(), support.mapper(), inbox, support.clock(), events);
            record(support, RunStatus.WAITING, "Waiting for input");
            new CoordinatorRecords(support.journal(), support.mapper()).read();
            assertTrue(inbox.list("owner", false, false).isEmpty());
            final var first = delivery.deliver("run");
            assertEquals(BestieRunDelivery.Status.DELIVERED, first.status());
            assertEquals(1, first.contentRevision());
            final var id = first.inboxId();
            final var deliveredRevision = support.journal().snapshot().revision();
            assertEquals(
                    BestieRunDelivery.Status.UNCHANGED, delivery.deliver("run").status());
            assertEquals(deliveredRevision, support.journal().snapshot().revision());
            assertTrue(inbox.get("owner", id).unread());
            inbox.acknowledge("ack1", support.journal().snapshot().revision(), "owner", id, 1);
            final var before = support.journal().snapshot().revision();
            assertEquals(
                    BestieRunDelivery.Status.UNCHANGED, delivery.deliver("run").status());
            assertEquals(before, support.journal().snapshot().revision());
            assertFalse(inbox.get("owner", id).unread());
            record(support, RunStatus.SUCCEEDED, "Waiting for input"); // Same prose, changed authoritative status.
            assertEquals(2, delivery.deliver("run").contentRevision());
            assertEquals(1, inbox.list("owner", false, false).size());
            inbox.acknowledge("delayed", support.journal().snapshot().revision(), "owner", id, 1);
            assertTrue(inbox.get("owner", id).unread());
            assertFalse(inbox.get("owner", id).content().needsAttention());
            assertEquals("succeeded", inbox.get("owner", id).content().outcome());
            assertTrue(inbox.get("owner", id).content().reportIds().isEmpty());
            assertTrue(inbox.get("owner", id).content().diagnosticIds().isEmpty());
            assertEquals(RunStatus.SUCCEEDED, current(support).status());
            assertEquals(
                    List.of(
                            BestieRunDelivery.Status.DELIVERED,
                            BestieRunDelivery.Status.UNCHANGED,
                            BestieRunDelivery.Status.UNCHANGED,
                            BestieRunDelivery.Status.DELIVERED),
                    events.events().stream()
                            .map(DeliveryObserved.class::cast)
                            .map(DeliveryObserved::status)
                            .toList());
            assertFalse(events.events().toString().contains("Waiting for input"));
        }
    }

    @Test
    void oversizedSummaryDeliversStatusWithoutPersistingATruncatedSecretFragment(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var summary = "sensitive-prefix-" + "x".repeat(5000);
            record(support, RunStatus.SUCCEEDED, summary);
            final var result = delivery.deliver("run");
            assertEquals(BestieRunDelivery.Status.DELIVERED, result.status());
            assertEquals(
                    "Run status: succeeded",
                    inbox.get("owner", result.inboxId()).content().summary());
            assertEquals(summary, current(support).outcome().summary(), "Delivery must not rewrite execution evidence");
            assertEquals(
                    BestieRunDelivery.Status.UNCHANGED, delivery.deliver("run").status());
        }
    }

    @Test
    void multilineSummaryDeliversInertStatusInsteadOfFailingOrRewritingItsProse(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            record(support, RunStatus.BLOCKED, "First line\nSecond line");
            final var result = delivery.deliver("run");
            assertEquals(BestieRunDelivery.Status.DELIVERED, result.status());
            final var content = inbox.get("owner", result.inboxId()).content();
            assertEquals("Run status: blocked", content.summary());
            assertTrue(content.needsAttention());
            assertEquals("First line\nSecond line", current(support).outcome().summary());
        }
    }

    @Test
    void uncertainExecutionNeverBorrowsSuccessFromOutcome(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            record(support, RunStatus.RECONCILIATION_REQUIRED, "Everything succeeded");
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED, delivery.deliver("run").status());
            final var view = inbox.get("owner", delivery.inboxId("run"));
            assertEquals("reconciliation-required", view.content().outcome());
            assertEquals("Run status: reconciliation-required", view.content().summary());
            assertTrue(view.content().needsAttention());
            assertTrue(current(support).claimsHeld());
            assertEquals(RunStatus.RECONCILIATION_REQUIRED, current(support).status());
        }
    }

    @Test
    void restartBeforeDeliveryAndLostCommittedResponseNeedOnlyDeliveryReplay(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            record(support, RunStatus.FAILED, "Failed safely");
        }
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            delivery.deliver("run"); // Simulate caller losing the committed response, no separate receipt write.
        }
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var before = support.journal().snapshot().revision();
            assertEquals(
                    BestieRunDelivery.Status.UNCHANGED, delivery.deliver("run").status());
            assertEquals(before, support.journal().snapshot().revision());
            assertEquals(1, inbox.list("owner", false, false).size());
            assertEquals(RunStatus.FAILED, current(support).status());
        }
    }

    @Test
    void concurrentRetriesCreateOneContentRevision(@TempDir final Path home) throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            record(support, RunStatus.BLOCKED, "Blocked");
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var start = new CountDownLatch(1);
            final var results = IntStream.range(0, 8)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return delivery.deliver("run");
                    }))
                    .toList();
            start.countDown();
            int delivered = 0;
            for (final var future : results) {
                final var result = future.get();
                if (result.status() == BestieRunDelivery.Status.DELIVERED) {
                    delivered++;
                } else {
                    assertEquals(BestieRunDelivery.Status.UNCHANGED, result.status());
                }
            }
            assertEquals(1, delivered);
            assertEquals(1, inbox.get("owner", delivery.inboxId("run")).contentRevision());
        }
    }

    @Test
    void independentDeliveryInstancesConvergeThroughJournalCas(@TempDir final Path home) throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            record(support, RunStatus.CANCELLED, "Cancelled");
            final var inbox = inbox(support, support.journal(), support.clock());
            final var start = new CountDownLatch(1);
            final var results = IntStream.range(0, 8)
                    .mapToObj(i -> executor.submit(() -> {
                        final var delivery = new BestieRunDelivery(
                                support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
                        start.await();
                        return delivery.deliver("run");
                    }))
                    .toList();
            start.countDown();
            for (final var future : results) {
                final var result = future.get();
                assertTrue(
                        List.of(
                                        BestieRunDelivery.Status.DELIVERED,
                                        BestieRunDelivery.Status.UNCHANGED,
                                        BestieRunDelivery.Status.CONFLICT)
                                .contains(result.status()),
                        result.toString());
            }
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.UNCHANGED, delivery.deliver("run").status());
            assertEquals(
                    1,
                    support.journal().snapshot().entries().stream()
                            .filter(e -> e.kind().equals("inbox-content"))
                            .count());
            assertEquals(1, inbox.get("owner", delivery.inboxId("run")).contentRevision());
        }
    }

    @Test
    void rejectedSummaryFailsDeliveryWithoutChangingRunAndCanBeExplicitlyRetried(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            record(support, RunStatus.SUCCEEDED, "owner-secret");
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var failure = delivery.deliver("run");
            assertEquals(BestieRunDelivery.Status.FAILED, failure.status());
            assertFalse(failure.toString().contains("owner-secret"));
            assertEquals(RunStatus.SUCCEEDED, current(support).status());
            assertTrue(inbox.list("owner", false, false).isEmpty());
            record(support, RunStatus.SUCCEEDED, "Safe revised summary");
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED, delivery.deliver("run").status());
            assertEquals(1, inbox.get("owner", delivery.inboxId("run")).contentRevision());
            inbox.acknowledge("ack", support.journal().snapshot().revision(), "owner", delivery.inboxId("run"), 1);
            record(support, RunStatus.SUCCEEDED, "Materially different summary");
            assertEquals(2, delivery.deliver("run").contentRevision());
            assertTrue(inbox.get("owner", delivery.inboxId("run")).unread());
        }
    }

    @Test
    void purgeAndObservedExpiryFenceChangedResultsAcrossRestartAndClockRollback(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            record(support, RunStatus.WAITING, "Waiting");
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var id = delivery.deliver("run").inboxId();
            support.clock().set(1100);
            record(support, RunStatus.SUCCEEDED, "Completed after expiry");
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED, delivery.deliver("run").status());
            support.clock().set(1001);
            assertTrue(inbox.list("owner", false, false).isEmpty());
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED, delivery.deliver("run").status());
            assertTrue(support.journal().snapshot().entries().stream()
                    .anyMatch(e -> e.operation() == BestieJournal.Operation.PURGE_INTENT));
            assertEquals(id, delivery.inboxId("run"));
        }
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED, delivery.deliver("run").status());
            assertTrue(inbox.list("owner", false, false).isEmpty());
        }
    }

    @Test
    void purgedRunContentFencesFirstDeliveryAcrossRestart(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            record(support, RunStatus.SUCCEEDED, "Selected source content");
            final var journal = support.journal();
            final var content = journal.commit(
                    "run-body",
                    journal.snapshot().revision(),
                    "run-content",
                    "run",
                    "Selected source content".getBytes(StandardCharsets.UTF_8));
            journal.purge("forget-run-body", journal.snapshot().revision(), Set.copyOf(content.digests()));
            final var revision = journal.snapshot().revision();
            final var inbox = inbox(support, journal, support.clock());
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED,
                    new BestieRunDelivery(journal, support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD)
                            .deliver("run")
                            .status());
            assertTrue(inbox.list("owner", false, false).isEmpty());
            final var restarted = new BestieJournal(home.resolve("journal"));
            final var restoredInbox = inbox(support, restarted, support.clock());
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED,
                    new BestieRunDelivery(
                                    restarted,
                                    support.mapper(),
                                    restoredInbox,
                                    support.clock(),
                                    TestBestieEmitter.DISCARD)
                            .deliver("run")
                            .status());
            assertEquals(revision, restarted.snapshot().revision(), "Suppression must not create a new delivery");
            assertEquals(RunStatus.SUCCEEDED, current(support).status(), "Purge is not execution reconciliation");
        }
    }

    @Test
    void explicitPrivacyPurgePreventsReplayEvenWithNewOutcome(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            record(support, RunStatus.BLOCKED, "Blocked");
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var id = delivery.deliver("run").inboxId();
            inbox.purge("privacy", support.journal().snapshot().revision(), id);
            record(support, RunStatus.SUCCEEDED, "New summary");
            assertEquals(
                    BestieRunDelivery.Status.SUPPRESSED, delivery.deliver("run").status());
            assertTrue(inbox.list("owner", false, false).isEmpty());
        }
    }

    @Test
    void staleSourceGetsOneAttemptAndExplicitRetryUsesLatestState(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            record(support, RunStatus.WAITING, "Old");
            final var changed = new AtomicBoolean();
            final Clock clock = new Clock() {
                @Override
                public ZoneId getZone() {
                    return support.clock().getZone();
                }

                @Override
                public Clock withZone(final ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    if (changed.compareAndSet(false, true)) {
                        record(support, RunStatus.SUCCEEDED, "Latest");
                    }
                    return support.clock().instant();
                }
            };
            final var inbox = inbox(support, support.journal(), clock);
            final var delivery =
                    new BestieRunDelivery(support.journal(), support.mapper(), inbox, clock, TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.CONFLICT, delivery.deliver("run").status());
            assertTrue(inbox.list("owner", false, false).isEmpty());
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED, delivery.deliver("run").status());
            assertEquals(
                    "Latest",
                    inbox.get("owner", delivery.inboxId("run")).content().summary());
        }
    }

    @Test
    void storageFailureIsIndependentAndRetryDoesNotChangeExecution(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            record(support, RunStatus.SUCCEEDED, "Done");
            final var fail = new AtomicBoolean(true);
            final var journal = new BestieJournal(home.resolve("journal"), directory -> {
                if (fail.get()) {
                    throw new IOException("sensitive filesystem detail");
                }
            });
            final var inbox = inbox(support, journal, support.clock());
            final var delivery =
                    new BestieRunDelivery(journal, support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            final var failure = delivery.deliver("run");
            assertEquals(BestieRunDelivery.Status.FAILED, failure.status());
            assertFalse(failure.toString().contains("sensitive"));
            assertEquals(RunStatus.SUCCEEDED, current(support).status());
            fail.set(false);
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED, delivery.deliver("run").status());
        }
    }

    @Test
    void missingAndActiveRunsDoNotDeliver(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = inbox(support, support.journal(), support.clock());
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.NOT_FOUND, delivery.deliver("run").status());
            for (final var status : List.of(
                    RunStatus.QUEUED,
                    RunStatus.PREPARING,
                    RunStatus.RUNNING,
                    RunStatus.FINISHING,
                    RunStatus.CANCELLATION_PENDING)) {
                record(support, status, "Worker claims success");
                final var before = support.journal().snapshot().revision();
                assertEquals(
                        BestieRunDelivery.Status.NOT_READY,
                        delivery.deliver("run").status());
                assertEquals(before, support.journal().snapshot().revision());
            }
            assertTrue(inbox.list("owner", false, false).isEmpty());
        }
    }

    private InboxService inbox(final ArtifactTestSupport support, final BestieJournal journal, final Clock clock) {
        return new InboxService(journal, support.mapper(), clock, support.scanner(), Duration.ofMillis(100));
    }

    private void record(final ArtifactTestSupport support, final RunStatus status, final String summary) {
        final var run = new Run(
                "run",
                null,
                "manual",
                "intent",
                status,
                1,
                1,
                status == RunStatus.RECONCILIATION_REQUIRED,
                false,
                "attempt",
                "boot",
                0,
                null,
                null,
                null,
                null,
                new TaskOutcome(
                        TaskOutcome.Status.COMPLETED,
                        summary,
                        List.of("untrusted-artifact"),
                        List.of(),
                        null,
                        null,
                        null),
                Map.of(),
                "reason");
        final var revision = support.journal().snapshot().revision();
        support.journal()
                .commit(
                        "source" + revision,
                        revision,
                        "coordinator",
                        "state",
                        support.mapper().toBytes(new State(Map.of("run", run), Map.of(), Map.of())));
    }

    private Run current(final ArtifactTestSupport support) {
        return new CoordinatorRecords(support.journal(), support.mapper())
                .read()
                .state()
                .runs()
                .get("run");
    }
}
