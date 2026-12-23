/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieRetentionConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Receipt;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetention;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetentions;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.SeparatedCommit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.TerminalReplayTombstone;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieRetiredSnapshotCleanupTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final String OWNER = "retired";
    private static final String PROSE = "retired-user-request ".repeat(2048);

    @Test
    void configuredPageResumesAfterUnrelatedSnapshot(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var mapper = support.mapper();
            assertEquals(
                    8,
                    mapper.fromBytes(BestieRetentionConfiguration.class, mapper.toBytes(Map.of()))
                            .maxSnapshotsInspectedPerRunPerCycle());
            final var config = mapper.fromBytes(
                    BestieRetentionConfiguration.class,
                    mapper.toBytes(Map.of("maxSnapshotsInspectedPerRunPerCycle", 1)));
            final var rules =
                    new RetentionRules(Duration.parse(config.maxAge()), config.maxSnapshotsInspectedPerRunPerCycle());
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, mapper);
            final var first =
                    journal.commit("empty", 0, "coordinator", "runtime", mapper.toBytes(Map.of("runs", Map.of())));
            seed(support, true);
            final var page = records.reclaimRetiredSnapshots(journal.snapshot().revision(), OWNER, 0, rules);
            assertFalse(page.complete());
            assertFalse(page.held());
            assertEquals(first.sequence(), page.cursor());
            assertEquals(0, page.reclaimedBytes());
            assertTrue(records.reclaimRetiredSnapshots(page.revision(), OWNER, page.cursor(), rules)
                            .reclaimedBytes()
                    > 0);
        }
    }

    @Test
    void rejectsUnboundedOrNonProgressingPages() {
        for (final var invalid : List.of(0, -1, 65)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieRetentionConfiguration(null, null, null, null, null, null, null, invalid));
        }
    }

    @Test
    void removesHistoricalBytesAndBackupWithoutDroppingSafety(@TempDir final Path home) throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var fixture = seed(support, true);
            final var old = hash(fixture.old());
            final var statePath = home.resolve("journal");
            final var sourceFile = statePath.resolve("blobs").resolve(old);
            final var packedSource = Files.readAllBytes(sourceFile);
            assertTrue(new CoordinatorBlobStore(statePath, path -> {}).packed(old));
            final var backup = journal.createBackup(
                    "backup", journal.snapshot().revision(), "copy", Set.of(old), NOW, RetentionRules.defaults(), null);
            final var backupFile = statePath.resolve("blobs").resolve(hash(backup));
            final var savedBackup = Files.readAllBytes(backupFile);

            final var cleanup = records.reclaimRetiredSnapshots(backup.sequence(), OWNER, 0, RetentionRules.defaults());
            assertTrue(cleanup.reclaimedBytes() > 0);
            assertFalse(cleanup.held());
            assertFalse(Files.exists(sourceFile));
            assertFalse(Files.exists(backupFile));
            final var archives = journal.readEntries("coordinator-retention-safety");
            assertEquals(1, archives.size());
            final var safety = archives.keySet().iterator().next();
            assertEquals(old, safety.entityId());
            final var safetyBytes = journal.readBlob(hash(safety));
            assertFalse(new String(safetyBytes, StandardCharsets.UTF_8).contains("retired-user-request"));
            final var decoded = support.mapper().fromBytes(SeparatedCommit.class, safetyBytes);
            assertEquals("controller-disposition", decoded.runs().get(OWNER).reason());
            assertEquals(List.of("project"), decoded.runs().get(OWNER).spec().claims());
            assertEquals(
                    new Receipt("request-binding", OWNER), decoded.receipts().get(OWNER));
            assertEquals(Set.of("other"), records.read().state().runs().keySet());
            assertEquals(
                    "live-user-request",
                    records.read().state().runs().get("other").spec().text());
            assertArrayEquals(fixture.fence(), journal.readBlob(hash(fixture.fenceEntry())));

            journal.checkpoint();
            // Simulate copied-back final bytes as well as an explicit controlled restore attempt.
            final var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            Files.write(Files.createFile(backupFile, mode), savedBackup);
            Files.write(Files.createFile(sourceFile, mode), packedSource);
            final var restarted = new BestieJournal(statePath);
            assertEquals(
                    "revoked",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> restarted.restoreBackup(
                                            cleanup.revision(), hash(backup), NOW, RetentionRules.defaults()))
                            .code());
            assertFalse(Files.exists(sourceFile));
            assertFalse(Files.exists(backupFile));
            final var snapshot = restarted.snapshot();
            assertTrue(snapshot.entries().contains(fixture.old()));
            assertTrue(snapshot.exclusions().containsAll(Set.of(old, hash(backup))));
        }
    }

    @Test
    void independentAliasAndNonBackupDependentsAreHolds(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var fixture = seed(support, false);
            final var old = hash(fixture.old());
            final var dependent = journal.commitDependent(
                    "dependent",
                    journal.snapshot().revision(),
                    "independent-safety",
                    "effect",
                    new byte[] {1},
                    Set.of(old));
            final var held = records.reclaimRetiredSnapshots(dependent.sequence(), OWNER, 0, RetentionRules.defaults());
            assertTrue(held.held());
            assertEquals(0, held.reclaimedBytes());
            assertEquals(dependent.sequence(), held.revision());
            assertTrue(journal.readEntries("coordinator-retention-safety").isEmpty());

            final var purged = journal.purge("remove-dependent", held.revision(), Set.of(hash(dependent)));
            final var alias =
                    journal.commit("alias", purged.sequence(), "independent-safety", "alias", journal.readBlob(old));
            final var stillHeld =
                    records.reclaimRetiredSnapshots(alias.sequence(), OWNER, 0, RetentionRules.defaults());
            assertTrue(stillHeld.held());
            assertEquals(0, stillHeld.reclaimedBytes());
            assertFalse(journal.snapshot().exclusions().contains(old));
        }
    }

    private Fixture seed(final ArtifactTestSupport support, final boolean expireReplay) {
        final var journal = support.journal();
        final var mapper = support.mapper();
        final var retired = run(OWNER, PROSE, RunStatus.FAILED);
        final var other = run("other", "live-user-request", RunStatus.QUEUED);
        final var terminal = new TerminalTransition(1, NOW.toString());
        final var receipts = Map.of(OWNER, new Receipt("request-binding", OWNER));
        final var old = journal.commit(
                "original",
                journal.snapshot().revision(),
                "coordinator",
                "runtime",
                mapper.toBytes(new SeparatedCommit(
                        Map.of(OWNER, retired, "other", other),
                        Map.of(),
                        receipts,
                        Map.of(OWNER, terminal),
                        Map.of(),
                        Set.of(OWNER, "other"),
                        2)));
        final var fence = mapper.toBytes(
                new ContentRetentions(Map.of(OWNER, new ContentRetention(1, NOW.toString(), NOW.toString(), true))));
        final var fenceEntry = journal.commit("fence", old.sequence(), "run-retention", "terminal-content", fence);
        final var archive = journal.commit(
                "archive",
                fenceEntry.sequence(),
                BestieJournal.TERMINAL_ARCHIVE_KIND,
                OWNER,
                mapper.toBytes(new Commit(Map.of(OWNER, retired), Map.of(), receipts, Map.of(OWNER, terminal))));
        final var latest = journal.commit(
                "hot",
                archive.sequence(),
                "coordinator",
                "runtime",
                mapper.toBytes(new SeparatedCommit(
                        Map.of("other", other), Map.of(), Map.of(), Map.of(), Map.of(), Set.of("other"), 2)));
        if (expireReplay) {
            journal.expireTerminalReplay(
                    latest.sequence(),
                    archive,
                    mapper.toBytes(new TerminalReplayTombstone(1, hash(archive), List.of(OWNER))));
        }
        return new Fixture(old, fenceEntry, fence);
    }

    private Run run(final String id, final String text, final RunStatus status) {
        final var spec = new RunSpec(
                "task",
                "r1",
                "cfg",
                null,
                Map.of(),
                Map.of(),
                List.of("project"),
                NOW.toString(),
                new RunBudgetLedger.Limits(NOW.toString(), 2, 2, 100, 100, 0),
                "reminder",
                text);
        return new Run(
                id,
                spec,
                "manual",
                id,
                status,
                1,
                0,
                false,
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
                "controller-disposition");
    }

    private String hash(final BestieJournal.Entry entry) {
        return entry.digests().getFirst();
    }

    private record Fixture(BestieJournal.Entry old, BestieJournal.Entry fenceEntry, byte[] fence) {}
}
