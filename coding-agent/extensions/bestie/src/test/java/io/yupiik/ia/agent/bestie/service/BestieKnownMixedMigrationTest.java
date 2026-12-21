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
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieKnownMixedMigrationTest {
    private static final Instant TERMINAL = Instant.ofEpochSecond(1);
    private static final RetentionRules RULES = RetentionRules.defaults();

    @Test
    void mixedSafetyOnlySurvivorAndHistoricalReceiptsSurvivePhysicalReclamation(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(false, Map.of());
            final var bytes = support.mapper().toBytes(historical);
            final var source = support.journal().commit("legacy", 0, "coordinator", "runtime", bytes);
            final var backup = support.journal()
                    .createBackup(
                            "backup",
                            revision(support),
                            "copy",
                            Set.of(source.digests().getFirst()),
                            TERMINAL,
                            RULES,
                            null);
            final var backupSize = support.journal().readBlob(backup.digests().getFirst()).length;
            publishCurrent(support, historical);
            final var result = owner(support, support.journal()).maintain(RULES, 128);
            assertEquals(bytes.length + backupSize, result.reclaimedBytes());
            assertEquals("known-inline-history-reclaimed-other-legacy-held", result.storageStatus());
            assertFalse(Files.exists(blob(directory, source)));
            assertFalse(Files.exists(blob(directory, backup)));
            final var archive = archive(support, support.journal());
            assertEquals(historical.runs().get("survivor"), archive.runs().get("survivor"));
            assertEquals(historical.receipts(), archive.receipts());
            assertEquals(historical.schedules(), archive.schedules());
            assertEquals(historical.terminals(), archive.terminals());
            assertEquals(
                    historical.runs().get("terminal").spec(),
                    archive.runs().get("terminal").spec());
            assertEquals(
                    "historical disposition", archive.runs().get("terminal").reason());
            assertEquals(3, archive.runs().get("terminal").invocation());
            assertNull(archive.runs().get("terminal").outcome().summary());
            assertTrue(archive.runs().get("terminal").checkpoints().isEmpty());
            support.journal().checkpoint();
            Files.write(blob(directory, source), bytes);
            Files.setPosixFilePermissions(blob(directory, source), PosixFilePermissions.fromString("rw-------"));
            support.clock().set(0); // Durable fences and exclusions are not undone by clock rollback.
            final var restarted = new BestieJournal(directory.resolve("journal"));
            final var loaded = new CoordinatorRecords(restarted, support.mapper()).read();
            assertFalse(Files.exists(blob(directory, source)));
            assertNull(loaded.state().runs().get("terminal").outcome().summary());
            assertEquals(
                    historical.runs().get("survivor"), loaded.state().runs().get("survivor"));
            assertTrue(loaded.isolatedRuns().isEmpty());
            assertEquals(0, owner(support, restarted).maintain(RULES, 128).reclaimedBytes());
            assertEquals(
                    "revoked",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> restarted.restoreBackup(
                                            restarted.snapshot().revision(),
                                            backup.digests().getFirst(),
                                            TERMINAL,
                                            RULES))
                            .code());
            assertEquals(
                    "revoked",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> restarted.commit("legacy", 0, "coordinator", "runtime", bytes))
                            .code());
            assertEquals(historical.receipts(), archive(support, restarted).receipts());
        }
    }

    @Test
    void survivingContentIsTransferredWithLineageNotHiddenInSafetyOrDeleted(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(true, Map.of());
            final var bytes = support.mapper().toBytes(historical);
            final var source = support.journal().commit("legacy", 0, "coordinator", "runtime", bytes);
            publishCurrent(support, historical);
            final var result = owner(support, support.journal()).maintain(RULES, 128);
            assertEquals(bytes.length, result.reclaimedBytes());
            assertFalse(Files.exists(blob(directory, source)));
            final var safety = archive(support, support.journal());
            assertNull(safety.runs().get("survivor").outcome().summary());
            assertTrue(safety.runs().get("survivor").checkpoints().isEmpty());
            assertEquals(historical.receipts(), safety.receipts());
            final var transfers = support.journal().readEntries("coordinator-retention-content");
            assertEquals(1, transfers.size());
            final var transfer = support.mapper()
                    .fromBytes(
                            CoordinatorRecords.HistoricalRunContent.class,
                            transfers.values().iterator().next());
            assertEquals(source.digests().getFirst(), transfer.sourceDigest());
            assertEquals("survivor", transfer.content().runId());
            assertEquals("survivor summary", transfer.content().summary());
            assertEquals(
                    historical.runs().get("survivor").checkpoints(),
                    transfer.content().checkpoints());
            assertEquals(
                    1,
                    support.journal()
                            .readEntries("coordinator-retention-lineage")
                            .size());
            support.journal().checkpoint();
            final var restarted = new BestieJournal(directory.resolve("journal"));
            final var loaded = new CoordinatorRecords(restarted, support.mapper()).read();
            assertEquals(
                    "survivor summary",
                    loaded.state().runs().get("survivor").outcome().summary());
            assertNull(loaded.state().runs().get("terminal").outcome().summary());
            assertEquals(0, owner(support, restarted).maintain(RULES, 128).reclaimedBytes());
        }
    }

    @Test
    void missingSurvivorOwnershipIsNotInferredFromOldSnapshot(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(false, Map.of());
            final var bytes = support.mapper().toBytes(historical);
            final var source = support.journal().commit("legacy", 0, "coordinator", "runtime", bytes);
            final var current = new CoordinatorRecords.SeparatedCommit(
                    Map.of("terminal", historical.runs().get("terminal")),
                    Map.of(),
                    Map.of(),
                    historical.terminals(),
                    Map.of(),
                    Set.of(),
                    null);
            publishCurrent(support, current);
            final var result = owner(support, support.journal()).maintain(RULES, 128);
            assertEquals(0, result.reclaimedBytes());
            assertEquals("legacy-schema-or-ownership-held", result.storageStatus());
            assertArrayEquals(bytes, support.journal().readBlob(source.digests().getFirst()));
        }
    }

    @Test
    void transferredSurvivorHasIndependentRoutineRetentionAndBackupClosure(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(true, Map.of());
            support.journal()
                    .commit(
                            "legacy",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(historical));
            publishCurrent(support, historical);
            owner(support, support.journal()).maintain(RULES, 128);
            final var copy = support.journal()
                    .readEntries("coordinator-retention-content")
                    .keySet()
                    .iterator()
                    .next();
            final var copySize = support.journal().readBlob(copy.digests().getFirst()).length;
            final var backup = support.journal()
                    .createBackup(
                            "survivor-backup",
                            revision(support),
                            "survivor-copy",
                            Set.copyOf(copy.digests()),
                            support.clock().instant(),
                            RULES,
                            null);
            final var backupSize = support.journal().readBlob(backup.digests().getFirst()).length;
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var survivor = run("survivor", true, true, Map.of());
            support.clock().set(TERMINAL.toEpochMilli());
            records.publish(
                    revision(support),
                    new CoordinatorModels.Commit(
                            Map.of("terminal", records.read().state().runs().get("terminal"), "survivor", survivor),
                            Map.of(),
                            Map.of(),
                            Map.of(
                                    "terminal",
                                    new CoordinatorModels.TerminalTransition(1, TERMINAL.toString()),
                                    "survivor",
                                    new CoordinatorModels.TerminalTransition(1, TERMINAL.toString()))));
            final var inbox = new InboxService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    new StaticReportSanitizer(value -> true),
                    Duration.ofDays(7));
            new BestieRunDelivery(
                            support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD)
                    .deliver("survivor");
            support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
            final var result = owner(support, support.journal()).maintain(RULES, 128);
            assertEquals(copySize + backupSize, result.reclaimedBytes());
            assertFalse(Files.exists(blob(directory, copy)));
            assertFalse(Files.exists(blob(directory, backup)));
            assertEquals(
                    1,
                    support.journal()
                            .readEntries("coordinator-retention-lineage")
                            .size());
            support.journal().checkpoint();
            support.clock().set(0);
            final var restarted = new BestieJournal(directory.resolve("journal"));
            assertTrue(restarted.readEntries("coordinator-retention-content").isEmpty());
            assertNull(new CoordinatorRecords(restarted, support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get("survivor")
                    .outcome()
                    .summary());
            assertEquals(historical.receipts(), archive(support, restarted).receipts());
        }
    }

    @Test
    void activePinOrUnknownTerminalTimeCannotQualifyMixedBytes(@TempDir final Path directory) {
        for (final var pin : List.of(false, true)) {
            try (final var support = new ArtifactTestSupport(directory.resolve(Boolean.toString(pin)))) {
                final var historical = envelope(false, pin ? Map.of("active", "terminal") : Map.of());
                final var source = support.journal()
                        .commit(
                                "legacy",
                                0,
                                "coordinator",
                                "runtime",
                                support.mapper().toBytes(historical));
                final var current = new CoordinatorRecords.SeparatedCommit(
                        historical.runs(),
                        historical.schedules(),
                        historical.receipts(),
                        pin ? historical.terminals() : Map.of(),
                        Map.of(),
                        Set.of(),
                        null);
                publishCurrent(support, current);
                assertEquals(
                        0,
                        owner(support, support.journal()).maintain(RULES, 128).reclaimedBytes());
                assertTrue(Files.exists(blob(directory.resolve(Boolean.toString(pin)), source)));
                assertTrue(support.journal()
                        .readEntries("coordinator-retention-safety")
                        .isEmpty());
            }
        }
    }

    @Test
    void unknownHistoricalReceiptAndNestedSafetyFieldRemainHeld(@TempDir final Path directory) {
        for (final var field : List.of("unknownReceipt", "unknownAdmission")) {
            try (final var support = new ArtifactTestSupport(directory.resolve(field))) {
                final var historical = envelope(false, Map.of());
                final var encoded = new String(support.mapper().toBytes(historical), StandardCharsets.UTF_8);
                final var changed = field.equals("unknownReceipt")
                        ? encoded.replace("\"binding\":", "\"unknownReceipt\":null,\"binding\":")
                        : encoded.replace("\"taskId\":", "\"unknownAdmission\":{\"proof\":1},\"taskId\":");
                assertNotEquals(encoded, changed);
                final var source = support.journal()
                        .commit("legacy", 0, "coordinator", "runtime", changed.getBytes(StandardCharsets.UTF_8));
                publishCurrent(support, historical);
                assertEquals(
                        0,
                        owner(support, support.journal()).maintain(RULES, 128).reclaimedBytes());
                assertTrue(Files.exists(blob(directory.resolve(field), source)));
                assertTrue(support.journal()
                        .readEntries("coordinator-retention-safety")
                        .isEmpty());
            }
        }
    }

    @Test
    void unknownAliasCannotBeDeletedEvenWithExactSafetyProof(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(false, Map.of());
            final var bytes = support.mapper().toBytes(historical);
            final var source = support.journal().commit("legacy", 0, "coordinator", "runtime", bytes);
            publishCurrent(support, historical);
            support.journal().commit("alias", revision(support), "effect-receipt", "effect", bytes);
            final var result = owner(support, support.journal()).maintain(RULES, 128);
            assertEquals(0, result.reclaimedBytes());
            assertEquals("legacy-current-authority-alias-or-dependent-held", result.storageStatus());
            assertArrayEquals(bytes, support.journal().readBlob(source.digests().getFirst()));
            assertTrue(support.journal()
                    .readEntries("coordinator-retention-safety")
                    .isEmpty());
        }
    }

    @Test
    void otherJvmHoldInvalidatesSelectionAndPreventsArchiveAdoption(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(false, Map.of());
            final var source = support.journal()
                    .commit(
                            "legacy",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(historical));
            publishCurrent(support, historical);
            final var owner = owner(support, support.journal());
            final var holds = owner.currentHolds();
            final var loaded = new CoordinatorRecords(support.journal(), support.mapper()).read();
            final var proof = new CoordinatorRecords(support.journal(), support.mapper())
                    .historicalMigration(
                            support.journal().readBlob(source.digests().getFirst()),
                            Set.of("terminal"),
                            loaded.state().runs());
            assertNotNull(proof.safety());
            runHoldJvm(directory);
            assertEquals(
                    "stale-revision",
                    assertThrows(BestieJournal.JournalException.class, () -> owner.retain(RULES, holds, 128))
                            .code());
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> support.journal()
                                            .migrateHistoricalCoordinator(
                                                    holds.revision(), source, proof.safety(), proof.transfers(), 256))
                            .code());
            assertEquals(0, owner.maintain(RULES, 128).reclaimedBytes());
            assertTrue(Files.exists(blob(directory, source)));
            assertTrue(support.journal()
                    .readEntries("coordinator-retention-safety")
                    .isEmpty());
        }
    }

    @Test
    void uncommittedSafetyPreparationIsNotAuthorityAfterInterruptionAndNewHold(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(false, Map.of());
            final var source = support.journal()
                    .commit(
                            "legacy",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(historical));
            publishCurrent(support, historical);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var proof = records.historicalMigration(
                    support.mapper().toBytes(historical),
                    Set.of("terminal"),
                    records.read().state().runs());
            assertNotNull(proof.safety());
            final var digest = HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(proof.safety()));
            final var preparation = directory.resolve("journal/blobs").resolve(digest);
            final var failing = new BestieJournal(directory.resolve("journal"), path -> {
                if (path.getFileName().toString().equals("blobs") && Files.exists(preparation)) {
                    throw new IOException("uncommitted archive namespace failure");
                }
                sync(path);
            });
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> owner(support, failing).maintain(RULES, 128));
            assertTrue(Files.exists(preparation));
            assertTrue(Files.exists(blob(directory, source)));
            assertTrue(support.journal()
                    .readEntries("coordinator-retention-safety")
                    .isEmpty());
            runHoldJvm(directory);
            final var restarted = new BestieJournal(directory.resolve("journal"));
            assertEquals(0, owner(support, restarted).maintain(RULES, 128).reclaimedBytes());
            assertTrue(restarted.readEntries("coordinator-retention-safety").isEmpty());
            assertTrue(Files.exists(blob(directory, source)));
            assertEquals(
                    "not-ready",
                    assertThrows(BestieJournal.JournalException.class, () -> restarted.readBlob(digest))
                            .code());
        }
    }

    @Test
    void interruptedMixedMigrationRecoversOnlyAfterIndependentSafetyIsDurable(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(true, Map.of());
            final var source = support.journal()
                    .commit(
                            "legacy",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(historical));
            publishCurrent(support, historical);
            final var fail = new AtomicBoolean(true);
            final var failing = new BestieJournal(directory.resolve("journal"), path -> {
                if (path.getFileName().toString().equals("blobs")
                        && !Files.exists(blob(directory, source))
                        && fail.get()) {
                    throw new IOException("interrupted unlink durability");
                }
                sync(path);
            });
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> owner(support, failing).maintain(RULES, 128));
            fail.set(false);
            final var restarted = new BestieJournal(directory.resolve("journal"));
            final var snapshot = restarted.snapshot();
            final var safety = snapshot.entries().stream()
                    .filter(entry -> entry.kind().equals("coordinator-retention-safety"))
                    .findFirst()
                    .orElseThrow();
            final var intent = snapshot.entries().stream()
                    .filter(entry -> entry.operation() == BestieJournal.Operation.PURGE_INTENT)
                    .findFirst()
                    .orElseThrow();
            assertTrue(safety.sequence() < intent.sequence());
            final var transfer = snapshot.entries().stream()
                    .filter(entry -> entry.kind().equals("coordinator-retention-content"))
                    .findFirst()
                    .orElseThrow();
            final var lineage = snapshot.entries().stream()
                    .filter(entry -> entry.kind().equals("coordinator-retention-lineage"))
                    .findFirst()
                    .orElseThrow();
            assertTrue(transfer.sequence() < lineage.sequence());
            assertTrue(lineage.sequence() < intent.sequence());
            final var copied = support.mapper()
                    .fromBytes(
                            CoordinatorRecords.HistoricalRunContent.class,
                            restarted.readBlob(transfer.digests().getFirst()));
            assertEquals("survivor summary", copied.content().summary());
            assertEquals(historical.receipts(), archive(support, restarted).receipts());
            assertEquals(
                    historical.runs().get("survivor").spec(),
                    archive(support, restarted).runs().get("survivor").spec());
            assertNull(
                    archive(support, restarted).runs().get("survivor").outcome().summary());
            assertNull(new CoordinatorRecords(restarted, support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get("terminal")
                    .outcome()
                    .summary());
            assertEquals(0, owner(support, restarted).maintain(RULES, 128).reclaimedBytes());
        }
    }

    @Test
    void privacyReclaimsKnownMixedOutputsDespiteLiveClaimsAndTransfersUnselectedHistory(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(true, Map.of("independent", "pin"));
            final var bytes = support.mapper().toBytes(historical);
            final var source = support.journal().commit("legacy", 0, "coordinator", "runtime", bytes);
            final var backup = support.journal()
                    .createBackup(
                            "legacy-backup",
                            revision(support),
                            "legacy-copy",
                            Set.copyOf(source.digests()),
                            TERMINAL,
                            RULES,
                            null);
            publishCurrent(support, historical);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var selection = Set.of(new KnowledgeRecords(support.journal(), support.mapper())
                    .specFingerprint(historical.runs().get("survivor").spec()));
            records.purgeExcludedKnowledge(revision(support), selection);
            assertFalse(Files.exists(blob(directory, source)));
            assertFalse(Files.exists(blob(directory, backup)));
            final var run = records.read().state().runs().get("survivor");
            assertTrue(run.claimsHeld());
            assertTrue(run.cancelRequested());
            assertEquals(RunStatus.RUNNING, run.status());
            assertNull(run.outcome().summary());
            assertNull(run.outcome().reason());
            assertTrue(run.checkpoints().isEmpty());
            final var copied = support.journal().readEntries("coordinator-retention-content");
            assertEquals(1, copied.size());
            assertEquals("terminal", copied.keySet().iterator().next().entityId());
            assertEquals(
                    historical.receipts(), archive(support, support.journal()).receipts());
            assertNull(archive(support, support.journal())
                    .runs()
                    .get("terminal")
                    .outcome()
                    .summary());
            assertNull(archive(support, support.journal())
                    .runs()
                    .get("survivor")
                    .outcome()
                    .summary());
            final var after = revision(support);
            records.purgeExcludedKnowledge(after, selection);
            assertEquals(after, revision(support));
            support.journal().checkpoint();
            Files.write(blob(directory, source), bytes);
            Files.setPosixFilePermissions(blob(directory, source), PosixFilePermissions.fromString("rw-------"));
            final var restarted = new BestieJournal(directory.resolve("journal"));
            assertNull(new CoordinatorRecords(restarted, support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get("survivor")
                    .outcome()
                    .summary());
            assertFalse(Files.exists(blob(directory, source)));
        }
    }

    @Test
    void selectedPrivacyScansPackedAliasesAndMigratesDistinctHistoryWithoutDroppingHolds(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var records = new CoordinatorRecords(journal, support.mapper());
            final var historical = envelope(true, Map.of());
            final var json = support.mapper().toString(historical);
            final var packed = (" ".repeat(2 * 1024 * 1024) + json).getBytes(StandardCharsets.UTF_8);
            final var aliases = new ArrayList<BestieJournal.Entry>();
            aliases.add(journal.commit("legacy", 0, "coordinator", "runtime", packed));
            final var distinct = journal.commit(
                    "distinct", revision(support), "coordinator", "runtime", json.getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 36; i++) {
                aliases.add(journal.commit("alias-" + i, revision(support), "coordinator", "runtime", packed));
            }
            assertTrue(Files.size(blob(directory, aliases.getFirst())) < packed.length / 16);
            final var raw =
                    new HashMap<Object, Object>((Map<?, ?>) support.mapper().fromString(Object.class, json));
            raw.put("futureSafety", "must survive");
            final var held = journal.commit(
                    "held",
                    revision(support),
                    "coordinator",
                    "runtime",
                    support.mapper().toBytes(raw));
            publishCurrent(support, historical);
            journal.commit("fence", revision(support), "run-privacy-fence", "survivor", new byte[] {1});

            final var expected = new ArrayList<>(aliases);
            expected.add(1, distinct);
            expected.add(held);
            final var revision = revision(support);
            assertEquals(
                    expected,
                    records.previewReportRunPurge(revision, "survivor").stream()
                            .filter(entry -> entry.kind().equals("coordinator"))
                            .toList());
            assertEquals(
                    "stale-revision",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> records.previewReportRunPurge(revision - 1, "survivor"))
                            .code());

            assertEquals(
                    "reconciliation-required",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> records.purgeReportRun(revision, "survivor"))
                            .code());
            assertFalse(Files.exists(blob(directory, aliases.getFirst())));
            assertFalse(Files.exists(blob(directory, distinct)));
            assertTrue(Files.exists(blob(directory, held)));
            assertEquals(
                    2,
                    journal.readEntries("coordinator-retention-content").size(),
                    "Transfer the unselected owner's content once per distinct source");
            final var survivor = records.read().state().runs().get("survivor");
            assertTrue(survivor.claimsHeld());
            assertTrue(survivor.cancelRequested());
            assertNull(survivor.outcome().summary());
        }
    }

    @Test
    void privacyKeepsUnknownCurrentSafetyPendingWithoutDecodeAndDrop(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(true, Map.of("independent", "pin"));
            publishCurrent(support, historical);
            final var latest = support.journal()
                    .readEntries("coordinator")
                    .values()
                    .iterator()
                    .next();
            final var raw =
                    new HashMap<Object, Object>((Map<?, ?>) support.mapper().fromBytes(Object.class, latest));
            raw.put("unknownSafetyExtension", Map.of("receipt", "must-survive"));
            final var bytes = support.mapper().toBytes(raw);
            final var unknown =
                    support.journal().commit("unknown-current", revision(support), "coordinator", "runtime", bytes);
            final var selected = Set.of(new KnowledgeRecords(support.journal(), support.mapper())
                    .specFingerprint(historical.runs().get("survivor").spec()));
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            assertEquals(
                    "reconciliation-required",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> records.purgeExcludedKnowledge(revision(support), selected))
                            .code());
            assertArrayEquals(
                    bytes, support.journal().readBlob(unknown.digests().getFirst()));
            assertNull(records.read().state().runs().get("survivor").outcome().summary());
            assertFalse(support.journal().readEntries("run-content").isEmpty());
        }
    }

    @Test
    void identicalSpecificationsDoNotInventAnUnambiguousSourceOwner(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var historical = envelope(true, Map.of());
            publishCurrent(support, historical);
            final var records = new CoordinatorRecords(support.journal(), support.mapper());
            final var selected = Set.of(new KnowledgeRecords(support.journal(), support.mapper())
                    .specFingerprint(historical.runs().get("survivor").spec()));
            assertEquals(
                    "reconciliation-required",
                    assertThrows(
                                    BestieJournal.JournalException.class,
                                    () -> records.purgeExcludedKnowledge(revision(support), selected))
                            .code());
            assertTrue(support.journal().readEntries("run-privacy-fence").isEmpty());
            assertEquals(
                    "survivor summary",
                    records.read().state().runs().get("survivor").outcome().summary());
        }
    }

    @Test
    void excludedPinPurgesTransferredActiveSurvivorThroughConcreteKnowledgeOwner(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var pin = support.journal()
                    .commit(
                            "pin",
                            0,
                            "knowledge-pin",
                            "private-pin",
                            support.mapper().toBytes(Map.of("id", "private-pin")));
            final var historical = envelope(true, Map.of("bestie.worker-knowledge.v1", "private-pin"));
            support.journal()
                    .commit(
                            "legacy",
                            revision(support),
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(historical));
            publishCurrent(support, historical);
            owner(support, support.journal()).maintain(RULES, 128);
            final var copy = support.journal()
                    .readEntries("coordinator-retention-content")
                    .keySet()
                    .iterator()
                    .next();
            final var backup = support.journal()
                    .createBackup(
                            "copy-backup",
                            revision(support),
                            "copy-backup",
                            Set.copyOf(copy.digests()),
                            support.clock().instant(),
                            RULES,
                            null);
            support.journal().purge("privacy-pin", revision(support), Set.copyOf(pin.digests()));
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            records.purgeExcludedCoordinatorContent();
            final var run = new CoordinatorRecords(support.journal(), support.mapper())
                    .read()
                    .state()
                    .runs()
                    .get("survivor");
            assertTrue(run.claimsHeld());
            assertTrue(run.cancelRequested());
            assertNull(run.outcome().summary());
            assertFalse(Files.exists(blob(directory, copy)));
            assertFalse(Files.exists(blob(directory, backup)));
            assertTrue(support.journal()
                    .readEntries("coordinator-retention-content")
                    .isEmpty());
            assertEquals(
                    1,
                    support.journal()
                            .readEntries("coordinator-retention-lineage")
                            .size());
        }
    }

    private void publishCurrent(final ArtifactTestSupport support, final CoordinatorRecords.SeparatedCommit envelope) {
        new CoordinatorRecords(support.journal(), support.mapper())
                .publish(
                        revision(support),
                        new CoordinatorModels.Commit(envelope.runs(), Map.of(), Map.of(), envelope.terminals()));
        final var inbox = new InboxService(
                support.journal(),
                support.mapper(),
                support.clock(),
                new StaticReportSanitizer(value -> true),
                Duration.ofDays(7));
        assertEquals(
                BestieRunDelivery.Status.DELIVERED,
                new BestieRunDelivery(
                                support.journal(), support.mapper(), inbox, support.clock(), TestBestieEmitter.DISCARD)
                        .deliver("terminal")
                        .status());
        support.clock().set(TERMINAL.plus(Duration.ofDays(7)).toEpochMilli());
    }

    private CoordinatorRecords.SeparatedCommit archive(final ArtifactTestSupport support, final BestieJournal journal) {
        final var archives = journal.readEntries("coordinator-retention-safety");
        assertEquals(1, archives.size());
        return support.mapper()
                .fromBytes(
                        CoordinatorRecords.SeparatedCommit.class,
                        archives.values().iterator().next());
    }

    private BestieRunRetention owner(final ArtifactTestSupport support, final BestieJournal journal) {
        return new BestieRunRetention(journal, support.mapper(), support.clock(), 1000);
    }

    private long revision(final ArtifactTestSupport support) {
        return support.journal().snapshot().revision();
    }

    private Path blob(final Path directory, final BestieJournal.Entry entry) {
        return directory.resolve("journal/blobs").resolve(entry.digests().getFirst());
    }

    private CoordinatorRecords.SeparatedCommit envelope(final boolean survivorContent, final Map<String, String> pins) {
        return new CoordinatorRecords.SeparatedCommit(
                Map.of(
                        "terminal",
                        run("terminal", true, true, Map.of()),
                        "survivor",
                        run("survivor", false, survivorContent, pins)),
                Map.of(
                        "schedule",
                        new CoordinatorModels.Schedule("schedule", "old-v1", "a", "b", null, null, null, false)),
                Map.of("old-request", new CoordinatorModels.Receipt("historical-conflict-binding", "terminal")),
                Map.of("terminal", new CoordinatorModels.TerminalTransition(1, TERMINAL.toString())),
                Map.of(),
                Set.of(),
                null);
    }

    private Run run(final String id, final boolean terminal, final boolean content, final Map<String, String> pins) {
        final var spec = new CoordinatorModels.RunSpec(
                "task",
                "v1",
                "policy-v1",
                null,
                Map.of(),
                pins,
                List.of("claim"),
                Instant.EPOCH.toString(),
                null,
                "reminder",
                "admitted specification");
        return new Run(
                id,
                spec,
                "manual",
                "binding",
                terminal ? RunStatus.SUCCEEDED : RunStatus.RUNNING,
                1,
                3,
                !terminal,
                false,
                "attempt",
                "boot",
                123,
                "start",
                "lease",
                "deadline",
                null,
                content
                        ? new TaskOutcome(
                                TaskOutcome.Status.COMPLETED,
                                id + " summary",
                                List.of(),
                                List.of(),
                                null,
                                id + " reason",
                                null)
                        : new TaskOutcome(
                                TaskOutcome.Status.COMPLETED,
                                null,
                                List.of("survivor-artifact"),
                                List.of(),
                                "survivor-checkpoint-reference",
                                null,
                                "survivor-next-evaluation"),
                content ? Map.of("checkpoint", id + " checkpoint") : Map.of(),
                "historical disposition");
    }

    private void runHoldJvm(final Path directory) throws Exception {
        final var output = directory.resolve("hold-jvm.log");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:TieredStopAtLevel=1",
                        "-XX:ActiveProcessorCount=2",
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        BestieKnownMixedMigrationTest.class.getName(),
                        directory.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static void main(final String[] args) {
        final var journal = new BestieJournal(Path.of(args[0]).resolve("journal"));
        journal.commit("other-jvm-pin", journal.snapshot().revision(), "active-pin", "terminal", new byte[] {1});
    }

    private static void sync(final Path path) throws IOException {
        try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
