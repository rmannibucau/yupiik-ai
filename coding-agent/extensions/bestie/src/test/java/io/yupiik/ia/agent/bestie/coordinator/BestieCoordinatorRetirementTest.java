/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Catalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Receipt;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.service.BestieRunRetention;
import io.yupiik.ia.agent.bestie.service.TaskRunCleanup;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieCoordinatorRetirementTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final RetentionRules RULES = new RetentionRules(Duration.ofSeconds(1));

    @TempDir
    Path home;

    @Test
    void dailyWorkloadAcrossReplayWindowKeepsOnlyTwoHotRuns() {
        try (final var h = new Harness(home)) {
            final var rules = new RetentionRules(Duration.parse("PT48H"));
            var cleanup = h.cleanup();
            String previous = null;
            for (int day = 0; day < 35; day++) {
                h.at(START.plus(Duration.ofDays(day)));
                final var id = h.queue("day-" + day);
                h.cancelAndDeliver("cancel-" + day, id);
                if (day % 7 == 6) {
                    h.restart();
                    cleanup = h.cleanup();
                }
                h.drain(cleanup, rules);
                assertEquals(
                        previous == null ? Set.of(id) : Set.of(previous, id),
                        h.records.read().state().runs().keySet(),
                        "day " + day);
                previous = id;
            }
        }
    }

    @Test
    void reusedConfigurationRequestDoesNotAuthorizeAbandonedDeletion() {
        try (final var h = new Harness(home)) {
            final var journal = h.support.journal();
            final var mapper = h.support.mapper();
            final var id = h.queue("protected");
            h.cancelAndDeliver("cancel", id);
            TaskRunCleanup.prepareDeletion(journal, mapper, "request", "task");
            journal.commit(
                    "ci-request", journal.snapshot().revision(), "config-intent", "request", mapper.toBytes(Map.of()));
            journal.commit(
                    "cr-request",
                    journal.snapshot().revision(),
                    "config-result",
                    "request",
                    mapper.toBytes(Map.of("status", "applied")));
            assertFalse(h.cleanup().resume(journal.snapshot(), RULES));
            assertEquals(Set.of(id), h.records.read().state().runs().keySet());
        }
    }

    @Test
    void dailyAdmissionAndConfirmedDeletionResumeAfterRestart() {
        try (final var h = new Harness(home)) {
            final var journal = h.support.journal();
            final var rules = new RetentionRules(Duration.parse("PT48H"));
            final var first = h.queue("first");
            h.cancelAndDeliver("cancel-first", first);
            h.at(START.plus(Duration.ofDays(1)));
            final var second = h.queue("second");
            h.cancelAndDeliver("cancel-second", second);
            h.at(START.plus(Duration.ofDays(2)));
            assertFalse(h.cleanup().resume(journal.snapshot(), rules));
            assertTrue(h.records.read().state().runs().containsKey(first), "Idle time is not an admission");
            final var third = h.queue("third");
            h.restart();
            assertTrue(h.cleanup().resume(journal.snapshot(), rules));
            h.restart();
            h.drain(h.cleanup(), rules);
            assertEquals(Set.of(second, third), h.records.read().state().runs().keySet());
            h.cancelAndDeliver("cancel-third", third);
            final var sequence = TaskRunCleanup.prepareDeletion(journal, h.support.mapper(), "remove", "task");
            journal.commit(
                    "ci-remove",
                    journal.snapshot().revision(),
                    "config-intent",
                    "remove",
                    h.support.mapper().toBytes(Map.of("cleanupSequence", sequence)));
            assertFalse(h.cleanup().resume(journal.snapshot(), rules));
            assertEquals(2, h.records.read().state().runs().size());
            journal.commit(
                    "cr-remove",
                    journal.snapshot().revision(),
                    "config-result",
                    "remove",
                    h.support.mapper().toBytes(Map.of("status", "applied")));
            h.drain(h.cleanup(), rules);
            assertTrue(h.records.read().state().runs().isEmpty());
            assertTrue(journal.snapshot().entries().stream()
                    .filter(e -> "inbox-content".equals(e.kind()))
                    .allMatch(e -> journal.snapshot().exclusions().containsAll(e.digests())));
        }
    }

    @Test
    void explicitRetirementPreservesReplayAndLeavesOtherOwnersHot() {
        try (final var h = new Harness(home)) {
            final var id = h.queue("target");
            final var other = h.queue("other");
            h.cancelAndDeliver("cancel", id);
            h.fenceAt(START.plusSeconds(1));

            assertTrue(h.coordinator.retireExpiredRun(id));
            final var loaded = h.records.read();
            assertEquals(Set.of(other), loaded.state().runs().keySet());
            assertEquals(Set.of(other), loaded.state().receipts().keySet());
            assertFalse(loaded.terminals().containsKey(id));
            assertFalse(loaded.isolatedRuns().contains(id));
            assertFalse(h.coordinator.retireExpiredRun(other));
            assertTrue(h.coordinator.retireExpiredRun(id));
            assertTrue(h.coordinator.retireExpiredRun("unknown"));
            assertEquals(loaded.revision(), h.records.read().revision());
            assertEquals(1, h.archives(id).size(), "The replay window has not expired");

            h.restart();
            final var revision = h.records.read().revision();
            assertEquals(
                    id,
                    h.coordinator
                            .runNow("cli", "target", "task", "r1", Map.of())
                            .id());
            assertEquals(
                    RunStatus.CANCELLED,
                    h.coordinator.cancel("cli", "cancel", id, 0).status());
            assertEquals(
                    "invalid-definition",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.coordinator.cancel("cli", "cancel", other, 0))
                            .code());
            assertEquals(revision, h.records.read().revision());
        }
    }

    @Test
    void alreadyOldReplayIsReplacedByConsumedKeysAndSourceIsRevoked() {
        try (final var h = new Harness(home)) {
            final var id = h.queue("target");
            final var other = h.queue("other");
            h.cancelAndDeliver("cancel", id);
            h.fenceAt(START.plus(RetentionRules.TERMINAL_REPLAY_AGE));

            assertTrue(h.coordinator.retireExpiredRun(id));
            final var history = h.archives(id);
            assertEquals(2, history.size());
            final var source = history.getFirst().digests().getFirst();
            final var marker =
                    h.support.journal().readBlob(history.getLast().digests().getFirst());
            final var tombstone = h.records.terminalReplayTombstone(id, marker);
            assertEquals(source, tombstone.sourceDigest());
            assertEquals(Set.of(id, h.key("control", "cancel")), Set.copyOf(tombstone.receiptKeys()));
            assertFalse(Files.exists(home.resolve("journal/blobs").resolve(source)));
            assertEquals(
                    "revoked",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> h.support.journal().readBlob(source))
                            .code());

            h.restart();
            h.at(START);
            assertTrue(h.coordinator.retireExpiredRun(id));
            assertExpired(() -> h.coordinator.task(id));
            assertExpired(() -> h.coordinator.runNow("cli", "target", "task", "r1", Map.of()));
            assertExpired(() -> h.coordinator.runNow("cli", "target", "task", "changed", Map.of()));
            assertExpired(() -> h.coordinator.cancel("cli", "cancel", other, 0));
            assertEquals(RunStatus.QUEUED, h.coordinator.task(other).status());
        }
    }

    @Test
    void retirementDoesNotFenceOrBypassDeliveryExpiryAccountingOrRunAddressedHolds() {
        try (final var h = new Harness(home)) {
            final var id = h.queue("target");
            h.assertHeld(id); // Still queued.
            final var claimed = h.seed("claimed", RunStatus.CANCELLED, true);
            h.coordinator.cancel("cli", "cancel", id, 0);
            h.fenceAt(START.plusSeconds(1));
            h.assertHeld(claimed); // Terminal status alone cannot retire a run with held claims.
            h.assertHeld(id); // No delivery receipt.
            h.deliver(id);
            h.assertHeld(id); // Expired and delivered, but not yet fenced.
            h.fenceAt(START.plusSeconds(1));
            h.at(START);
            h.assertHeld(id); // Durable fence does not authorize removal before expiry.
            h.at(START.plusSeconds(1));

            final var ledger = new RunBudgetLedger(h.support.journal(), h.support.clock());
            ledger.open(
                    "open", id, h.records.read().state().runs().get(id).spec().budget());
            ledger.beginInvocation("invocation", id);
            ledger.reserveRequest("request", id, "reservation", 1, 1);
            h.assertHeld(id);

            // Use an independently fenced owner to check a hold arriving after content expiry.
            final var pinned = h.queue("pinned");
            h.cancelAndDeliver("cancel-pinned", pinned);
            h.fenceAt(START.plusSeconds(2));
            final var journal = h.support.journal();
            journal.commit("new-hold", journal.snapshot().revision(), "run-hold", pinned, new byte[] {1});
            h.assertHeld(pinned);
        }
    }

    private static void assertExpired(final Runnable operation) {
        assertEquals(
                "receipt-expired",
                assertThrows(BestieJournal.JournalException.class, operation::run)
                        .code());
    }

    private static final class Harness implements AutoCloseable {
        private final Path home;
        private final ArtifactTestSupport support;
        private final CoordinatorRecords records;
        private BestieCoordinator coordinator;

        private Harness(final Path home) {
            this.home = home;
            support = new ArtifactTestSupport(home);
            records = new CoordinatorRecords(support.journal(), support.mapper());
            at(START);
            coordinator = newCoordinator();
        }

        private BestieCoordinator newCoordinator() {
            return new BestieCoordinator(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    () -> new Catalog("config", Map.of(), Map.of()),
                    new AdmissionAuthority() {
                        @Override
                        public Pin authorize(
                                final Catalog catalog,
                                final String taskId,
                                final TaskDefinition task,
                                final Map<String, TaskDefinition.Value> inputs) {
                            throw new AssertionError("Retirement and replay must not authorize work");
                        }

                        @Override
                        public void revalidate(final RunSpec spec) {
                            throw new AssertionError("Retirement and replay must not dispatch work");
                        }
                    },
                    WorkerLauncher.create(
                            home.resolve("control"),
                            support.mapper(),
                            () -> {
                                throw new AssertionError("No worker launch");
                            },
                            TestBestieEmitter.DISCARD),
                    new ResultSanitizer(
                            new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                    1,
                    4,
                    null,
                    TestBestieEmitter.DISCARD);
        }

        private void drain(final TaskRunCleanup cleanup, final RetentionRules rules) {
            final var journal = support.journal();
            final var limit = journal.snapshot().entries().size();
            int turns = 0;
            while (cleanup.resume(journal.snapshot(), rules)) {
                assertTrue(++turns <= limit, "History cleanup failed to converge");
            }
        }

        private TaskRunCleanup cleanup() {
            final var journal = support.journal();
            final var mapper = support.mapper();
            return new TaskRunCleanup(
                    journal,
                    mapper,
                    new BestieRunRetention(journal, mapper, support.clock(), 1000),
                    coordinator,
                    support.reports(home, ArtifactTestSupport.budget()),
                    new InboxService(
                            journal,
                            mapper,
                            support.clock(),
                            new StaticReportSanitizer(value -> true),
                            Duration.ofDays(7)),
                    new BestieOwnedSessionPurge(new KnowledgeRecords(journal, mapper), coordinator.serviceGate()));
        }

        private String key(final String operation, final String request) {
            return BestieCoordinator.hash(operation + "|" + support.mapper().toString(List.of("cli", request)));
        }

        private String queue(final String request) {
            return seed(request, RunStatus.QUEUED, false);
        }

        private String seed(final String request, final RunStatus status, final boolean claimsHeld) {
            final var id = key("manual", request);
            final var spec = new RunSpec(
                    "task",
                    "r1",
                    "config",
                    null,
                    Map.of(),
                    Map.of(),
                    List.of("project"),
                    support.clock().instant().toString(),
                    new RunBudgetLedger.Limits(START.plus(Duration.ofDays(40)).toString(), 2, 2, 100, 100, 0),
                    "reminder",
                    "fixture");
            final var loaded = records.read();
            final var runs = new LinkedHashMap<>(loaded.state().runs());
            runs.put(
                    id,
                    new Run(
                            id,
                            spec,
                            "manual",
                            id,
                            status,
                            0,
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
                            null));
            final var receipts = new LinkedHashMap<>(loaded.state().receipts());
            receipts.put(id, new Receipt(BestieCoordinator.hash("task|r1|{}"), id));
            final var terminals = new LinkedHashMap<>(loaded.terminals());
            if (status.terminal()) {
                terminals.put(
                        id, new TerminalTransition(0, support.clock().instant().toString()));
            }
            records.publish(loaded.revision(), new Commit(runs, loaded.state().schedules(), receipts, terminals));
            return id;
        }

        private void cancelAndDeliver(final String request, final String id) {
            assertEquals(
                    RunStatus.CANCELLED,
                    coordinator.cancel("cli", request, id, 0).status());
            deliver(id);
        }

        private void deliver(final String id) {
            final var inbox = new InboxService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    new StaticReportSanitizer(value -> true),
                    Duration.ofDays(7));
            final var delivery = new BestieRunDelivery(
                    support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD);
            assertEquals(
                    BestieRunDelivery.Status.DELIVERED, delivery.deliver(id).status());
        }

        private void fenceAt(final Instant time) {
            at(time);
            new BestieRunRetention(support.journal(), support.mapper(), support.clock(), 4).maintain(RULES, 4);
        }

        private void assertHeld(final String id) {
            final var before = support.journal().snapshot().revision();
            assertFalse(coordinator.retireExpiredRun(id));
            assertEquals(before, support.journal().snapshot().revision());
            assertTrue(archives(id).isEmpty());
        }

        private List<BestieJournal.Entry> archives(final String id) {
            return support.journal().snapshot().entries().stream()
                    .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                            && BestieJournal.TERMINAL_ARCHIVE_KIND.equals(entry.kind())
                            && id.equals(entry.entityId()))
                    .toList();
        }

        private void at(final Instant time) {
            support.clock().set(time.toEpochMilli());
        }

        private void restart() {
            coordinator.close();
            support.journal().checkpoint();
            coordinator = newCoordinator();
        }

        @Override
        public void close() {
            try {
                coordinator.close();
            } finally {
                support.close();
            }
        }
    }
}
