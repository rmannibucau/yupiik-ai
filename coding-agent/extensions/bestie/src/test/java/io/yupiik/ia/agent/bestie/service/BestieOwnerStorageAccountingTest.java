/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionAccounting;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieOwnerStorageAccountingTest {
    @TempDir
    Path home;

    @Test
    void inboxObservationAndExpiryPlanDoNotPublishExpiryFencesOrAcknowledgments() throws Exception {
        try (final var support = new ArtifactTestSupport(home.resolve("state"))) {
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            inbox.put(
                    "put",
                    0,
                    "item",
                    0,
                    new InboxService.Content("run", "summary", "succeeded", true, List.of(), List.of()),
                    Duration.ofSeconds(1));
            assertEquals(1, inbox.inspectList("owner", false, false).size());
            final var before = support.journal().snapshot();
            final var bytes = Files.readAllBytes(home.resolve("state/journal/journal.bin"));
            support.clock().set(2000);
            assertTrue(inbox.inspectList("owner", false, false).isEmpty());
            final var plan = support.journal()
                    .inspect(view -> inbox.planRetention(view, support.clock().instant()));
            assertEquals(1, plan.claims().size());
            assertTrue(plan.claims().getFirst().expired());
            assertEquals(
                    RetentionAccounting.Disposition.PROTECTED,
                    plan.claims().getFirst().disposition());
            assertArrayEquals(bytes, Files.readAllBytes(home.resolve("state/journal/journal.bin")));
            assertEquals(before, support.journal().inspect(BestieJournal.Inspection::snapshot));
        }
    }

    @Test
    void journalRevisionDriftDiscardsOwnerFiguresRatherThanRebasingTheirAuthority() {
        try (final var support = new ArtifactTestSupport(home.resolve("state"))) {
            support.journal().commit("one", 0, "future-owner", "one", new byte[3]);
            final var calls = new AtomicInteger();
            final var accounting = accounting(support, support.reports(home, ArtifactTestSupport.budget()), () -> {
                if (calls.incrementAndGet() == 2) {
                    support.journal().commit("two", 1, "future-owner", "two", new byte[7]);
                }
                return policy("1");
            });
            final var result = accounting.snapshot();
            assertEquals("stale-journal-revision", result.metadata().get("status"));
            assertEquals(2L, result.metadata().get("revisionAfterRead"));
            assertTrue(result.inventory().storage().stream()
                    .allMatch(s -> s.reclaimableBytes() == null && s.protectedBytes() == null));
        }
    }

    @Test
    void pendingPurgeIsObservedWithoutAppendingCompletionOrInferringPrivacyCompletion() throws Exception {
        final var failSync = new AtomicBoolean();
        final var journal = new BestieJournal(home.resolve("journal"), path -> {
            if (failSync.get() && path.getFileName().toString().equals("blobs")) {
                throw new IOException("Scripted namespace durability failure");
            }
        });
        final var entry = journal.commit("one", 0, "content", "one", new byte[7]);
        failSync.set(true);
        assertThrows(
                BestieJournal.JournalException.class,
                () -> journal.purge("purge", entry.sequence(), Set.copyOf(entry.digests())));
        final var bytes = Files.readAllBytes(home.resolve("journal/journal.bin"));
        final var plan = journal.inspect(
                view -> journal.planRetention(view, RetentionRules.defaults(), Instant.EPOCH, List.of()));
        assertEquals(1L, plan.pendingPurgeIntents());
        assertArrayEquals(bytes, Files.readAllBytes(home.resolve("journal/journal.bin")));
        assertEquals(2L, plan.revision());
    }

    @Test
    void qualifiedExpiredReportAndControlledBackupProduceRealValuesWithoutCleanup() throws Exception {
        try (final var support = new ArtifactTestSupport(home.resolve("state"))) {
            final var journal = support.journal();
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = reports.publish(
                    "report",
                    0,
                    new ReportService.Context("task", "run", "invocation", "attempt", "definition"),
                    "Report",
                    "Summary",
                    null,
                    "<p>private report</p>".getBytes(StandardCharsets.UTF_8));
            final var source =
                    journal.commit("source", journal.snapshot().revision(), "opaque-source", "source", new byte[37]);
            final var backup = journal.createBackup(
                    "backup",
                    source.sequence(),
                    "copy",
                    Set.copyOf(source.digests()),
                    support.clock().instant(),
                    RetentionRules.defaults(),
                    Duration.ofMillis(500));
            final var before = journal.snapshot();
            final var journalBytes = Files.readAllBytes(home.resolve("state/journal/journal.bin"));
            final var projection = home.resolve("reports/tasks/task/runs/run")
                    .resolve(report.reportId())
                    .resolve("index.html");
            final var reportBytes = Files.readAllBytes(projection);
            final var backupSize = Files.size(
                    home.resolve("state/journal/blobs").resolve(backup.digests().getFirst()));
            final var reportSize = journal.inspect(view -> view.blobSize(before.entries().stream()
                    .filter(e -> e.kind().equals("report"))
                    .findFirst()
                    .orElseThrow()
                    .digests()
                    .getFirst()));
            support.clock().set(2500);
            final var accounting = accounting(support, reports, () -> policy("1"));
            final var observed = accounting.snapshot();
            final var state = observed.inventory().storage().stream()
                    .filter(s -> s.category().equals("state"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(reportSize + backupSize, state.reclaimableBytes());
            final var reportRow = observed.inventory().storage().stream()
                    .filter(s -> s.category().equals("reports"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(reportBytes.length, reportRow.reclaimableBytes());
            final var plan = (Map<?, ?>) observed.metadata().get("journal");
            assertEquals(reportSize + backupSize, plan.get("pendingCleanupBytes"));
            assertEquals(2L, plan.get("pendingCleanupBlobs"));
            assertEquals(37L, plan.get("unknownBytes"));
            assertArrayEquals(journalBytes, Files.readAllBytes(home.resolve("state/journal/journal.bin")));
            assertArrayEquals(reportBytes, Files.readAllBytes(projection));
            assertEquals(before, journal.inspect(BestieJournal.Inspection::snapshot));
            assertEquals("PT168H", ((Map<?, ?>) observed.metadata().get("categoryCeilings")).get("runs"));
        }
    }

    @Test
    void physicalCacheRetainsOriginalAsOfButOwnerDecisionsAndRevisionsAreFresh() throws Exception {
        try (final var support = new ArtifactTestSupport(home.resolve("state"))) {
            final var journal = support.journal();
            journal.commit("opaque", 0, "future-owner", "opaque", new byte[5]);
            final var accounting =
                    accounting(support, support.reports(home, ArtifactTestSupport.budget()), () -> policy("1"));
            final var first = accounting.snapshot();
            final var firstState = first.inventory().storage().stream()
                    .filter(s -> s.category().equals("state"))
                    .findFirst()
                    .orElseThrow();
            journal.commit("safety", 1, "run-retention", "opaque-retention", new byte[7]);
            support.clock().set(2000);
            final var second = accounting.snapshot();
            final var secondState = second.inventory().storage().stream()
                    .filter(s -> s.category().equals("state"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(firstState.observedBytes(), secondState.observedBytes());
            assertEquals(firstState.sampledAt(), secondState.sampledAt());
            assertEquals(7L, secondState.protectedBytes());
            assertEquals(2L, ((Map<?, ?>) second.metadata().get("journal")).get("revision"));
            assertNotEquals(first.metadata().get("asOf"), second.metadata().get("asOf"));
            support.clock().set(61000);
            assertTrue(accounting.snapshot().inventory().storage().stream()
                            .filter(s -> s.category().equals("state"))
                            .findFirst()
                            .orElseThrow()
                            .observedBytes()
                    > firstState.observedBytes());
        }
    }

    @Test
    void policyRevisionDriftDiscardsClassifiedFigures() {
        try (final var support = new ArtifactTestSupport(home.resolve("state"))) {
            support.journal().commit("opaque", 0, "future-owner", "opaque", new byte[5]);
            final var calls = new AtomicInteger();
            final var accounting = accounting(
                    support,
                    support.reports(home, ArtifactTestSupport.budget()),
                    () -> policy(Integer.toString(calls.incrementAndGet())));
            final var result = accounting.snapshot();
            assertEquals("stale-policy-revision", result.metadata().get("status"));
            assertTrue(result.inventory().storage().stream()
                    .allMatch(s -> s.reclaimableBytes() == null && s.protectedBytes() == null));
        }
    }

    @Test
    void aliasesDependenciesAndUnknownOwnersAreNotMisreportedReclaimable() {
        final var journal = new BestieJournal(home.resolve("state/journal"));
        final var first = journal.commit("one", 0, "content", "one", new byte[17]);
        final var alias = journal.commit("alias", first.sequence(), "safety", "alias", new byte[17]);
        final var dependent = journal.commitDependent(
                "dependent", alias.sequence(), "safety", "dependent", new byte[19], Set.copyOf(first.digests()));
        final var claim = new RetentionAccounting.Claim(
                "one", RetentionAccounting.Disposition.RECLAIMABLE, true, Instant.EPOCH.toString(), "expired");
        final var plan = journal.inspect(
                view -> journal.planRetention(view, RetentionRules.defaults(), Instant.now(), List.of(claim)));
        assertEquals(0, plan.reclaimableBytes());
        assertEquals(36, plan.unknownBytes());
        assertEquals(17, plan.pendingCleanupBytes());
        assertEquals(17L, plan.reasons().get("alias-held"));
        assertEquals(dependent.sequence(), plan.revision());
        final var noAlias = new BestieJournal(home.resolve("other"));
        final var source = noAlias.commit("source", 0, "content", "source", new byte[23]);
        noAlias.commitDependent(
                "child", source.sequence(), "future-owner", "child", new byte[29], Set.copyOf(source.digests()));
        final var blocked = noAlias.inspect(view -> noAlias.planRetention(
                view,
                RetentionRules.defaults(),
                Instant.EPOCH,
                List.of(new RetentionAccounting.Claim(
                        "source", RetentionAccounting.Disposition.RECLAIMABLE, true, null, "expired"))));
        assertEquals(0, blocked.reclaimableBytes());
        assertEquals(23, blocked.protectedBytes());
        assertEquals(29, blocked.unknownBytes());
        assertEquals(23L, blocked.reasons().get("dependency-held"));
    }

    @Test
    void inspectionDoesNotInitializeOrRepairAnInterruptedAppend() throws Exception {
        final var path = home.resolve("missing");
        assertThrows(
                BestieJournal.JournalException.class,
                () -> new BestieJournal(path).inspect(BestieJournal.Inspection::snapshot));
        assertFalse(Files.exists(path));
        final var journal = new BestieJournal(home.resolve("journal"));
        journal.commit("one", 0, "content", "one", new byte[3]);
        final var file = home.resolve("journal/journal.bin");
        Files.write(file, new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
        final var bytes = Files.readAllBytes(file);
        assertThrows(BestieJournal.JournalException.class, () -> journal.inspect(BestieJournal.Inspection::snapshot));
        assertArrayEquals(bytes, Files.readAllBytes(file));
    }

    @Test
    void inspectionDoesNotReapplyCompletedExclusionsOrDeletePendingFiles() throws Exception {
        final var journal = new BestieJournal(home.resolve("journal"));
        final var receipt = journal.commit("one", 0, "content", "one", new byte[11]);
        final var hash = receipt.digests().getFirst();
        final var blob = home.resolve("journal/blobs").resolve(hash);
        final var bytes = Files.readAllBytes(blob);
        journal.purge("purge", receipt.sequence(), Set.of(hash));
        Files.write(blob, bytes);
        Files.setPosixFilePermissions(blob, PosixFilePermissions.fromString("rw-------"));
        final var pending = home.resolve("journal/checkpoint.pending");
        Files.write(pending, new byte[13]);
        final var before = Files.readAllBytes(home.resolve("journal/journal.bin"));
        final var observation = journal.inspect(BestieJournal.Inspection::snapshot);
        assertTrue(observation.exclusions().contains(hash));
        assertArrayEquals(bytes, Files.readAllBytes(blob));
        assertEquals(13, Files.size(pending));
        assertArrayEquals(before, Files.readAllBytes(home.resolve("journal/journal.bin")));
    }

    private BestieOwnerStorageAccounting.Policy policy(final String revision) {
        return new BestieOwnerStorageAccounting.Policy(revision, Duration.ofDays(7), Map.of("runs", "PT168H"));
    }

    private BestieOwnerStorageAccounting accounting(
            final ArtifactTestSupport support,
            final ReportService reports,
            final Supplier<BestieOwnerStorageAccounting.Policy> policy) {
        final var configuration =
                support.mapper().fromString(CodingAgentConfiguration.class, "{\"storageHome\":\"" + home + "\"}");
        return new BestieOwnerStorageAccounting(
                home,
                support.clock(),
                support.journal(),
                support.mapper(),
                new BestieRunRetention(support.journal(), support.mapper(), support.clock(), 1000),
                reports,
                new FileSessionStore(configuration, support.mapper(), support.clock()),
                new InboxService(
                        support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7)),
                policy);
    }
}
