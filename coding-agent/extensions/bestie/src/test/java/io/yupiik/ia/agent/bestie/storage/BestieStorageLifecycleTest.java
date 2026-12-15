/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

class BestieStorageLifecycleTest {
    private static final Instant CREATED = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant EXPIRED = CREATED.plus(Duration.ofDays(7));

    @TempDir
    Path temporary;

    @Test
    void dependentPurgeDeletesTransitiveContentAndBackupButKeepsIndependentSafetyReceipts() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var source = put(journal, "source", "memory", "source secret");
        final var derived = journal.commitDependent(
                "derived", 1, "skill", "derived", "derived secret".getBytes(UTF_8), Set.of(hash(source)));
        final var proposal = journal.commitDependent(
                "proposal",
                derived.sequence(),
                "proposal",
                "proposal",
                "proposal secret".getBytes(UTF_8),
                Set.of(hash(derived)));
        final var receipt = put(journal, "safety", "safety", "uncertain-effect-id-1");
        final var backup = journal.createBackup(
                "backup",
                receipt.sequence(),
                "backup",
                Set.of(hash(source), hash(proposal)),
                CREATED,
                RetentionRules.defaults(),
                null);
        final var beforePurge = journal.checkpoint();
        final var preview = journal.previewPurge(beforePurge.revision(), Set.of(hash(source)));
        assertEquals(Set.of(hash(source), hash(derived), hash(proposal), hash(backup)), preview.digests());
        assertEquals(Set.of(source, derived, proposal, backup), Set.copyOf(preview.affectedReferences()));
        assertEquals(beforePurge, journal.snapshot(), "Preview must not change authority or imply fencing");
        final var done = journal.purge("forget", beforePurge.revision(), Set.of(hash(source)));
        assertEquals(done, journal.purge("forget", beforePurge.revision(), Set.of(hash(source))));
        final var expected = Set.of(hash(source), hash(derived), hash(proposal), hash(backup));
        assertEquals(expected, journal.snapshot().exclusions());
        for (final var excluded : expected) {
            assertFalse(Files.exists(directory.resolve("blobs").resolve(excluded)));
            assertCode("revoked", () -> journal.readBlob(excluded));
        }
        assertArrayEquals("uncertain-effect-id-1".getBytes(UTF_8), journal.readBlob(hash(receipt)));
        final var afterPurge = journal.checkpoint();
        assertEquals(afterPurge, new BestieJournal(directory).snapshot());
        assertTrue(afterPurge.entries().contains(receipt));
        assertCode(
                "revoked",
                () -> journal.restoreBackup(
                        afterPurge.revision(), hash(backup), CREATED.plusSeconds(1), RetentionRules.defaults()));
        assertCode(
                "revoked",
                () -> journal.commitDependent(
                        "late",
                        afterPurge.revision(),
                        "skill",
                        "late",
                        "new derivative".getBytes(UTF_8),
                        Set.of(hash(source))));
        assertCode(
                "invalid-definition",
                () -> journal.commitDependent(
                        "derived", 0, "skill", "derived", "derived secret".getBytes(UTF_8), Set.of(hash(proposal))));
    }

    @Test
    void lineageIsDurableBeforeBlobInstallationAndInterruptedPublicationCanBeRetried() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var parent = put(journal, "parent", "memory", "parent text");
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("blobs"))) {
                throw new IOException("injected install namespace failure");
            }
            sync(path);
        });
        assertCode(
                "not-ready",
                () -> failing.commitDependent(
                        "child", 1, "skill", "child", "child text".getBytes(UTF_8), Set.of(hash(parent))));
        final var pending = journal.snapshot();
        assertEquals(2, pending.revision());
        assertEquals(
                BestieJournal.Operation.DEPENDENCIES,
                pending.entries().getLast().operation());
        assertCode(
                "invalid-definition",
                () -> journal.commitDependent(
                        "child",
                        pending.revision(),
                        "other-kind",
                        "child",
                        "child text".getBytes(UTF_8),
                        Set.of(hash(parent))));
        put(journal, "unrelated", "safety", "unrelated-receipt");
        final var child = journal.commitDependent(
                "child",
                journal.snapshot().revision(),
                "skill",
                "child",
                "child text".getBytes(UTF_8),
                Set.of(hash(parent)));
        assertEquals(4, child.sequence());
        assertEquals(
                child,
                journal.commitDependent(
                        "child", 1, "skill", "child", "child text".getBytes(UTF_8), Set.of(hash(parent))));
        assertEquals(4, journal.snapshot().revision());
    }

    @Test
    void purgeAlsoDeletesInstalledButUnpublishedDependentBytes() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var parent = put(journal, "parent", "memory", "parent text");
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("blobs"))) {
                throw new IOException("injected install namespace failure");
            }
            sync(path);
        });
        assertThrows(
                BestieJournal.JournalException.class,
                () -> failing.commitDependent(
                        "child", 1, "skill", "child", "unpublished child".getBytes(UTF_8), Set.of(hash(parent))));
        final var pending = journal.snapshot();
        final var childHash = pending.entries().getLast().entityId();
        assertTrue(Files.exists(directory.resolve("blobs").resolve(childHash)));
        journal.purge("forget", pending.revision(), Set.of(hash(parent)));
        assertFalse(Files.exists(directory.resolve("blobs").resolve(childHash)));
        assertTrue(journal.snapshot().exclusions().contains(childHash));
        assertCode(
                "revoked",
                () -> journal.commitDependent(
                        "child",
                        journal.snapshot().revision(),
                        "skill",
                        "child",
                        "unpublished child".getBytes(UTF_8),
                        Set.of(hash(parent))));
    }

    @Test
    void pendingDependentPurgeRecoversDeletionAndKeepsUncertaintySeparate() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var source = put(journal, "source", "memory", "private");
        final var child = journal.commitDependent(
                "child", 1, "checkpoint", "child", "private checkpoint".getBytes(UTF_8), Set.of(hash(source)));
        final var receipt = put(journal, "receipt", "safety", "termination-unknown");
        final var fail = new AtomicBoolean(true);
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("blobs")) && fail.get()) {
                throw new IOException("injected deletion durability failure");
            }
            sync(path);
        });
        assertCode("not-ready", () -> failing.purge("forget", receipt.sequence(), Set.of(hash(source))));
        assertCode("not-ready", failing::snapshot);
        fail.set(false);
        final var recovered = failing.snapshot();
        assertEquals(Set.of(hash(source), hash(child)), recovered.exclusions());
        assertEquals(
                BestieJournal.Operation.PURGE_COMPLETE,
                recovered.entries().getLast().operation());
        assertArrayEquals("termination-unknown".getBytes(UTF_8), journal.readBlob(hash(receipt)));
    }

    @Test
    void routineRetentionIsRevisionCheckedBoundedAndConservativeForAliasesAndMissingMetadata() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var expired = put(journal, "expired", "history", "old");
        final var pinned = put(journal, "pinned", "history", "pinned");
        final var safety = put(journal, "safety", "safety", "effect-unknown");
        final var unknown = put(journal, "unknown", "history", "unclassified");
        final var alias = put(journal, "alias", "memory", "old");
        final var second = put(journal, "second", "history", "other expired");
        final var targets = List.of(
                target("expired", RetentionRules.Category.ROUTINE_HISTORY, false, false),
                target("pinned", RetentionRules.Category.ROUTINE_HISTORY, true, false),
                target("safety", RetentionRules.Category.SAFETY_RECEIPT, false, false),
                target("alias", RetentionRules.Category.ACTIVE_KNOWLEDGE, false, false),
                target("second", RetentionRules.Category.ROUTINE_HISTORY, false, false));
        assertCode(
                "stale-revision", () -> journal.retain("cleanup", 0, RetentionRules.defaults(), EXPIRED, targets, 1));
        final var cleaned =
                journal.retain("cleanup", second.sequence(), RetentionRules.defaults(), EXPIRED, targets, 1);
        assertEquals(Set.of(hash(second)), cleaned.deleted());
        assertEquals(
                cleaned.deleted(),
                journal.retain("cleanup", 0, RetentionRules.defaults(), EXPIRED, targets, 1)
                        .deleted());
        assertCode(
                "invalid-definition",
                () -> journal.retain("cleanup", 0, RetentionRules.defaults(), EXPIRED.plusSeconds(1), targets, 1));
        for (final var entry : List.of(expired, pinned, safety, unknown, alias)) {
            assertTrue(journal.readBlob(hash(entry)).length > 0);
        }
        assertCode(
                "invalid-definition",
                () -> journal.retain("invalid", cleaned.revision(), RetentionRules.defaults(), EXPIRED, targets, 257));
    }

    @Test
    void retentionBlocksProtectedDependentsButPrivacyPurgeOverridesContentHolds() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var history = put(journal, "history", "history", "old history");
        final var active = journal.commitDependent(
                "active", 1, "skill", "active", "active skill".getBytes(UTF_8), Set.of(hash(history)));
        final var result = journal.retain(
                "routine",
                active.sequence(),
                RetentionRules.defaults(),
                EXPIRED,
                List.of(
                        target("history", RetentionRules.Category.ROUTINE_HISTORY, false, false),
                        target("active", RetentionRules.Category.ACTIVE_KNOWLEDGE, true, true)),
                256);
        assertTrue(result.deleted().isEmpty());
        assertEquals(Set.of(hash(history)), result.blocked());
        journal.purge("privacy", result.revision(), Set.of(hash(history)));
        assertEquals(Set.of(hash(history), hash(active)), journal.snapshot().exclusions());
    }

    @Test
    void loweredCeilingAndStoredExpiryCannotBeExtendedAndReportPinsDoNotRetainBytes() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var history = put(journal, "history", "history", "old history");
        final var report = put(journal, "report", "report", "<html>report</html>");
        final var targets = List.of(
                new BestieJournal.RetentionTarget(
                        "history",
                        RetentionRules.Category.ROUTINE_HISTORY,
                        CREATED,
                        Duration.ofDays(5),
                        CREATED.plus(Duration.ofDays(5)),
                        false,
                        false),
                new BestieJournal.RetentionTarget(
                        "report",
                        RetentionRules.Category.REPORT,
                        CREATED,
                        null,
                        CREATED.plus(Duration.ofDays(1)),
                        true,
                        true));
        final var before = journal.retain(
                "before",
                report.sequence(),
                RetentionRules.defaults(),
                CREATED.plus(Duration.ofDays(1)).minusNanos(1),
                targets,
                2);
        assertTrue(before.deleted().isEmpty());
        final var lowered = journal.retain(
                "lowered",
                before.revision(),
                new RetentionRules(Duration.ofDays(2)),
                CREATED.plus(Duration.ofDays(2)),
                targets,
                2);
        assertEquals(Set.of(hash(history), hash(report)), lowered.deleted());
        final var restoredCeiling = journal.retain(
                "raised", lowered.revision(), new RetentionRules(Duration.ofDays(30)), EXPIRED, targets, 2);
        assertTrue(restoredCeiling.deleted().isEmpty());
        assertCode("revoked", () -> journal.readBlob(hash(report)));
    }

    @Test
    void retentionDeletesControlledCopiesEvenWhenBackupIsYoungerThanSource() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var history = put(journal, "history", "history", "old history");
        final var backup = journal.createBackup(
                "backup",
                1,
                "backup",
                Set.of(hash(history)),
                EXPIRED.minusSeconds(10),
                RetentionRules.defaults(),
                null);
        final var targets = List.of(target("history", RetentionRules.Category.ROUTINE_HISTORY, false, false));
        final var tooSmall = journal.retain("small", backup.sequence(), RetentionRules.defaults(), EXPIRED, targets, 1);
        assertTrue(tooSmall.deleted().isEmpty());
        assertEquals(Set.of(hash(history)), tooSmall.blocked());
        final var cleaned = journal.retain("clean", backup.sequence(), RetentionRules.defaults(), EXPIRED, targets, 2);
        assertEquals(Set.of(hash(history), hash(backup)), cleaned.deleted());
    }

    @Test
    void controlledRestoreRepairsMissingContentWithoutRollingBackNewerSafetyState() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var memory = put(journal, "memory", "memory", "remember me");
        final var backup = journal.createBackup(
                "backup", 1, "backup", Set.of(hash(memory)), CREATED, RetentionRules.defaults(), null);
        assertEquals(
                backup,
                journal.createBackup(
                        "backup", 1, "backup", Set.of(hash(memory)), CREATED, RetentionRules.defaults(), null));
        final var receipt = put(journal, "safety", "safety", "reserved-uncertain-no-replay");
        final var latest = journal.checkpoint();
        Files.delete(directory.resolve("blobs").resolve(hash(memory)));
        assertEquals(latest, journal.snapshot());
        assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
        assertCode(
                "stale-revision",
                () -> journal.restoreBackup(
                        backup.sequence(), hash(backup), CREATED.plusSeconds(1), RetentionRules.defaults()));
        assertEquals(
                latest,
                journal.restoreBackup(
                        latest.revision(), hash(backup), CREATED.plusSeconds(1), RetentionRules.defaults()));
        assertEquals(
                latest,
                journal.restoreBackup(
                        latest.revision(), hash(backup), CREATED.plusSeconds(1), RetentionRules.defaults()));
        assertArrayEquals("remember me".getBytes(UTF_8), journal.readBlob(hash(memory)));
        assertArrayEquals("reserved-uncertain-no-replay".getBytes(UTF_8), journal.readBlob(hash(receipt)));
        assertEquals(latest, new BestieJournal(directory).snapshot());
    }

    @Test
    void restorationRefusesRollbackClockCorruptionAndSymlinkTargets() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var source = put(journal, "source", "memory", "remember");
        final var backup = journal.createBackup(
                "backup", 1, "backup", Set.of(hash(source)), CREATED, RetentionRules.defaults(), Duration.ofDays(2));
        final var path = directory.resolve("blobs").resolve(hash(source));
        Files.delete(path);
        assertCode(
                "reconciliation-required",
                () -> journal.restoreBackup(
                        backup.sequence(), hash(backup), CREATED.minusSeconds(1), RetentionRules.defaults()));
        final var outside = temporary.resolve("outside");
        Files.writeString(outside, "outside");
        Files.createSymbolicLink(path, outside);
        assertCode(
                "not-ready",
                () -> journal.restoreBackup(backup.sequence(), hash(backup), CREATED, RetentionRules.defaults()));
        assertEquals("outside", Files.readString(outside));
        Files.delete(path);
        Files.writeString(path, "corrupt");
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        assertCode(
                "reconciliation-required",
                () -> journal.restoreBackup(backup.sequence(), hash(backup), CREATED, RetentionRules.defaults()));
        assertEquals("corrupt", Files.readString(path));
    }

    @Test
    void observedBackupExpirySurvivesClockRollbackRestartAndRaisedCeiling() throws Exception {
        for (final var loweredCeiling : List.of(false, true)) {
            final var directory = temporary.toRealPath().resolve("state-" + loweredCeiling);
            final var journal = new BestieJournal(directory);
            final var source = put(journal, "source", "memory", "active knowledge");
            final var backup = journal.createBackup(
                    "backup",
                    source.sequence(),
                    "backup",
                    Set.of(hash(source)),
                    CREATED,
                    RetentionRules.defaults(),
                    Duration.ofDays(2));
            final var receipt = put(journal, "receipt", "safety", "usage-and-effect-unknown");
            assertCode(
                    "revoked",
                    () -> journal.restoreBackup(
                            receipt.sequence(),
                            hash(backup),
                            CREATED.plus(Duration.ofDays(loweredCeiling ? 1 : 2)),
                            new RetentionRules(Duration.ofHours(loweredCeiling ? 12 : 24 * 30))));
            final var state = new BestieJournal(directory).snapshot();
            assertEquals(Set.of(hash(backup)), state.exclusions());
            assertEquals(
                    BestieJournal.Operation.PURGE_COMPLETE,
                    state.entries().getLast().operation());
            assertFalse(Files.exists(directory.resolve("blobs").resolve(hash(backup))));
            assertCode(
                    "revoked",
                    () -> new BestieJournal(directory)
                            .restoreBackup(
                                    state.revision(), hash(backup), CREATED, new RetentionRules(Duration.ofDays(30))));
            assertArrayEquals("active knowledge".getBytes(UTF_8), journal.readBlob(hash(source)));
            assertArrayEquals("usage-and-effect-unknown".getBytes(UTF_8), journal.readBlob(hash(receipt)));
        }
    }

    @Test
    void interruptedExpiryPersistsIntentAndCannotAcknowledgeDeletionBeforeNamespaceDurability() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var source = put(journal, "source", "memory", "active knowledge");
        final var backup = journal.createBackup(
                "backup", source.sequence(), "backup", Set.of(hash(source)), CREATED, RetentionRules.defaults(), null);
        final var fail = new AtomicBoolean(true);
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("blobs")) && fail.get()) {
                throw new IOException("injected expiry deletion durability failure");
            }
            sync(path);
        });
        assertCode(
                "not-ready",
                () -> failing.restoreBackup(backup.sequence(), hash(backup), EXPIRED, RetentionRules.defaults()));
        assertFalse(Files.exists(directory.resolve("blobs").resolve(hash(backup))));
        assertCode("not-ready", failing::snapshot);
        fail.set(false);
        final var recovered = failing.snapshot();
        assertEquals(Set.of(hash(backup)), recovered.exclusions());
        assertEquals(
                BestieJournal.Operation.PURGE_COMPLETE,
                recovered.entries().getLast().operation());
        assertCode(
                "revoked",
                () -> failing.restoreBackup(recovered.revision(), hash(backup), CREATED, RetentionRules.defaults()));
        assertArrayEquals("active knowledge".getBytes(UTF_8), failing.readBlob(hash(source)));
    }

    @Test
    void backupIsALeafCopyNotAnAuthorityForPublishingLiveKnowledgeOrSafety() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var source = put(journal, "source", "memory", "active knowledge");
        final var backup = journal.createBackup(
                "backup", source.sequence(), "backup", Set.of(hash(source)), CREATED, RetentionRules.defaults(), null);
        final var before = journal.snapshot();
        for (final var kind : List.of("memory", "skill", "safety", "storage-backup")) {
            assertCode(
                    "invalid-definition",
                    () -> journal.commitDependent(
                            "invalid-" + kind,
                            before.revision(),
                            kind,
                            "invalid",
                            "dependent content".getBytes(UTF_8),
                            Set.of(hash(backup))));
            assertEquals(before, journal.snapshot(), "Invalid inputs must not leave lineage or content behind");
        }
        assertCode(
                "invalid-definition",
                () -> journal.createBackup(
                        "nested",
                        before.revision(),
                        "nested",
                        Set.of(hash(backup)),
                        CREATED,
                        RetentionRules.defaults(),
                        null));
        final var child = journal.commitDependent(
                "child", before.revision(), "skill", "child", "valid live skill".getBytes(UTF_8), Set.of(hash(source)));
        final var cleaned =
                journal.retain("expire-backup", child.sequence(), RetentionRules.defaults(), EXPIRED, List.of(), 1);
        assertEquals(Set.of(hash(backup)), cleaned.deleted());
        assertArrayEquals("valid live skill".getBytes(UTF_8), journal.readBlob(hash(child)));
        assertArrayEquals("active knowledge".getBytes(UTF_8), journal.readBlob(hash(source)));
    }

    @Test
    void backupCountByteAndReportBoundsAreEnforcedAndExpiryFreesOnlyBackupCopies() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var source = put(journal, "source", "memory", "active memory");
        final var report = put(journal, "report", "report", "report bytes");
        assertCode(
                "invalid-definition",
                () -> journal.createBackup(
                        "report-backup",
                        report.sequence(),
                        "report-backup",
                        Set.of(hash(report)),
                        CREATED,
                        RetentionRules.defaults(),
                        null));
        assertCode(
                "invalid-definition",
                () -> journal.commit("fake", report.sequence(), "storage-backup", "fake", new byte[0]));
        final var backups = new ArrayList<BestieJournal.Entry>();
        for (int i = 0; i < 20; i++) {
            backups.add(journal.createBackup(
                    "backup" + i,
                    journal.snapshot().revision(),
                    "backup" + i,
                    Set.of(hash(source)),
                    CREATED.plusSeconds(i),
                    RetentionRules.defaults(),
                    Duration.ofDays(1)));
        }
        assertCode(
                "capacity-exhausted",
                () -> journal.createBackup(
                        "overflow",
                        journal.snapshot().revision(),
                        "overflow",
                        Set.of(hash(source)),
                        CREATED,
                        RetentionRules.defaults(),
                        null));
        final var clean = journal.retain(
                "expire-backups", journal.snapshot().revision(), RetentionRules.defaults(), EXPIRED, List.of(), 256);
        assertEquals(20, clean.deleted().size());
        assertArrayEquals("active memory".getBytes(UTF_8), journal.readBlob(hash(source)));
        assertArrayEquals("report bytes".getBytes(UTF_8), journal.readBlob(hash(report)));
        final var large = journal.commit("large", clean.revision(), "memory", "large", new byte[8 * 1024 * 1024]);
        assertCode(
                "capacity-exhausted",
                () -> journal.createBackup(
                        "large-backup",
                        large.sequence(),
                        "large-backup",
                        Set.of(hash(large)),
                        CREATED,
                        RetentionRules.defaults(),
                        null));
        assertEquals(large.sequence(), journal.snapshot().revision());
    }

    @Test
    void restoreAppliesExclusionsBeforeReadingRestoredBackupBytesAndNeverResurrectsThem() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var source = put(journal, "source", "memory", "secret");
        final var backup = journal.createBackup(
                "backup", 1, "backup", Set.of(hash(source)), CREATED, RetentionRules.defaults(), null);
        final var backupBytes = journal.readBlob(hash(backup));
        journal.purge("purge", backup.sequence(), Set.of(hash(source)));
        final var latest = journal.checkpoint();
        final var backupPath = directory.resolve("blobs").resolve(hash(backup));
        Files.write(backupPath, backupBytes);
        Files.setPosixFilePermissions(backupPath, PosixFilePermissions.fromString("rw-------"));
        assertCode(
                "revoked",
                () -> journal.restoreBackup(latest.revision(), hash(backup), CREATED, RetentionRules.defaults()));
        assertFalse(Files.exists(backupPath));
        assertFalse(Files.exists(directory.resolve("blobs").resolve(hash(source))));
        assertEquals(latest, journal.snapshot());
    }

    @Test
    void backupCapacityIsRecheckedWhenAnotherPublisherWinsAfterPreflight() throws Exception {
        final var parent = temporary.toRealPath();
        final var directory = parent.resolve("state");
        final var journal = new BestieJournal(directory);
        final var source = put(journal, "source", "memory", "active knowledge");
        for (int i = 0; i < 19; i++) {
            journal.createBackup(
                    "backup" + i,
                    journal.snapshot().revision(),
                    "backup" + i,
                    Set.of(hash(source)),
                    CREATED.plusSeconds(i),
                    RetentionRules.defaults(),
                    null);
        }
        final var before = journal.snapshot();
        final var parentSyncs = new AtomicInteger();
        final var competing = new BestieJournal(directory, path -> {
            // readBlob enters after the preflight snapshot, before taking the file lock.
            // Publish in that gap, without scheduling races, sleeps or a reentrant file lock.
            if (path.equals(parent) && parentSyncs.incrementAndGet() == 2) {
                journal.createBackup(
                        "winner",
                        before.revision(),
                        "winner",
                        Set.of(hash(source)),
                        CREATED.plusSeconds(19),
                        RetentionRules.defaults(),
                        null);
            }
            sync(path);
        });
        assertCode(
                "capacity-exhausted",
                () -> competing.createBackup(
                        "loser",
                        before.revision() + 2,
                        "loser",
                        Set.of(hash(source)),
                        CREATED.plusSeconds(20),
                        RetentionRules.defaults(),
                        null));
        final var after = journal.snapshot();
        assertEquals(before.revision() + 2, after.revision());
        assertEquals(
                20,
                after.entries().stream()
                        .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                                && entry.kind().equals("storage-backup"))
                        .count());
        assertFalse(
                after.entries().stream().anyMatch(entry -> entry.transactionId().equals("loser")));
        final var winner = after.entries().getLast();
        assertEquals(
                winner,
                journal.createBackup(
                        "winner",
                        before.revision(),
                        "winner",
                        Set.of(hash(source)),
                        CREATED.plusSeconds(19),
                        RetentionRules.defaults(),
                        null),
                "Retry at capacity must remain idempotent");
    }

    @Test
    void failedRestoreNamespaceDurabilityBlocksOrdinaryReadsUntilRecovered() throws Exception {
        final var directory = temporary.toRealPath().resolve("state");
        final var journal = new BestieJournal(directory);
        final var source = put(journal, "source", "memory", "remember");
        final var backup = journal.createBackup(
                "backup", 1, "backup", Set.of(hash(source)), CREATED, RetentionRules.defaults(), null);
        final var latest = journal.snapshot();
        Files.delete(directory.resolve("blobs").resolve(hash(source)));
        final var fail = new AtomicBoolean(true);
        final var failing = new BestieJournal(directory, path -> {
            if (path.equals(directory.resolve("blobs")) && fail.get()) {
                throw new IOException("injected repair namespace failure");
            }
            sync(path);
        });
        assertCode(
                "not-ready",
                () -> failing.restoreBackup(latest.revision(), hash(backup), CREATED, RetentionRules.defaults()));
        assertTrue(Files.exists(directory.resolve("restore.pending")));
        assertCode("not-ready", failing::snapshot);
        fail.set(false);
        assertEquals(latest, failing.snapshot());
        assertFalse(Files.exists(directory.resolve("restore.pending")));
        assertEquals(latest, new BestieJournal(directory).snapshot());
    }

    @Test
    void purgePreviewRevisionCannotBeUsedAfterAConcurrentDependencyPublication() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var source = put(journal, "source", "memory", "private");
        final var preview = journal.previewPurge(1, Set.of(hash(source)));
        final var child = journal.commitDependent(
                "child", 1, "skill", "child", "new dependent".getBytes(UTF_8), Set.of(hash(source)));
        assertCode("stale-revision", () -> journal.purge("forget", preview.revision(), Set.of(hash(source))));
        assertTrue(journal.snapshot().exclusions().isEmpty());
        final var updated = journal.previewPurge(child.sequence(), Set.of(hash(source)));
        assertEquals(Set.of(hash(source), hash(child)), updated.digests());
        journal.purge("forget", updated.revision(), Set.of(hash(source)));
        assertEquals(updated.digests(), journal.snapshot().exclusions());
    }

    @Test
    void oversizedDependencyClosureBlocksWithoutPartialExclusionsOrLostReceipts() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var source = put(journal, "source", "memory", "private");
        for (int i = 0; i < 256; i++) {
            journal.commitDependent(
                    "child" + i,
                    journal.snapshot().revision(),
                    "proposal",
                    "child" + i,
                    ("dependent" + i).getBytes(UTF_8),
                    Set.of(hash(source)));
        }
        final var before = journal.checkpoint();
        assertCode("capacity-exhausted", () -> journal.previewPurge(before.revision(), Set.of(hash(source))));
        assertCode("capacity-exhausted", () -> journal.purge("forget", before.revision(), Set.of(hash(source))));
        assertEquals(before, journal.snapshot());
        assertArrayEquals("private".getBytes(UTF_8), journal.readBlob(hash(source)));
        // An explicitly selected leaf batch can reduce the remaining closure; old exclusions do
        // not permanently consume the next batch's bound, and no prior receipt is discarded.
        final var leaf = before.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("proposal"))
                .findFirst()
                .orElseThrow();
        journal.purge("leaf-batch", before.revision(), Set.of(hash(leaf)));
        final var preview = journal.previewPurge(journal.snapshot().revision(), Set.of(hash(source)));
        assertEquals(256, preview.digests().size());
        final var done = journal.purge("forget", preview.revision(), Set.of(hash(source)));
        assertEquals(done, journal.purge("forget", preview.revision(), Set.of(hash(source))));
        assertEquals(257, journal.snapshot().exclusions().size());
    }

    @Test
    void increasedCeilingDoesNotExtendPreviouslyAdmittedExpiry() throws Exception {
        final var journal = new BestieJournal(temporary.toRealPath().resolve("state"));
        final var history = put(journal, "history", "history", "terminal history");
        final var target = new BestieJournal.RetentionTarget(
                "history",
                RetentionRules.Category.ROUTINE_HISTORY,
                CREATED,
                null,
                CREATED.plus(Duration.ofDays(1)),
                false,
                false);
        final var result = journal.retain(
                "cleanup",
                history.sequence(),
                new RetentionRules(Duration.ofDays(30)),
                CREATED.plus(Duration.ofDays(1)),
                List.of(target),
                1);
        assertEquals(Set.of(hash(history)), result.deleted());
    }

    private BestieJournal.RetentionTarget target(
            final String transaction,
            final RetentionRules.Category category,
            final boolean pinned,
            final boolean unresolved) {
        return new BestieJournal.RetentionTarget(transaction, category, CREATED, null, null, pinned, unresolved);
    }

    private BestieJournal.Entry put(
            final BestieJournal journal, final String transaction, final String kind, final String text) {
        return journal.commit(transaction, journal.snapshot().revision(), kind, transaction, text.getBytes(UTF_8));
    }

    private String hash(final BestieJournal.Entry entry) {
        return entry.digests().getFirst();
    }

    private void assertCode(final String code, final Executable action) {
        assertEquals(
                code, assertThrows(BestieJournal.JournalException.class, action).code());
    }

    private void sync(final Path directory) throws IOException {
        try (final var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
