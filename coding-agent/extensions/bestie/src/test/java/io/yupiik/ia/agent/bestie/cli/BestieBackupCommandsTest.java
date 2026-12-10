/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieDomainProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieBackupCommandsTest {
    private final TestStandardStreams streams = new TestStandardStreams();

    @TempDir
    Path directory;

    @Test
    void createIsExplicitBoundedAndIdempotentAndListDoesNotExpireOrRefreshContent() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var operations = operations(support, configurations);
            final var source = put(support, "source", "memory", "source", "private text not printed");
            final var created = create(operations, source.sequence(), "backup", "copy", List.of("source"), support);
            final var first = capture(created);
            final var before = support.journal().snapshot();
            assertEquals(first, capture(created));
            assertEquals(before, support.journal().snapshot());
            assertFalse(first.contains("private text"));
            final var result = json(support, first);
            assertEquals("copy", result.get("backupId"));
            assertEquals("backup", result.get("transactionId"));
            assertEquals(3, ((Number) result.get("journalRevision")).longValue());
            final var files = files(directory.resolve("journal"));
            support.clock().set(Duration.ofDays(8).toMillis());
            final var listed = json(
                    support,
                    capture(new BestieBackupListCommand(
                            new BestieBackupListCommand.Conf(), operations, streams.stdout())));
            assertEquals(3, ((Number) listed.get("journalRevision")).longValue());
            assertEquals(List.of(result), listed.get("backups"));
            assertEquals(files, files(directory.resolve("journal")));
            assertEquals(before, support.journal().snapshot());
        }
    }

    @Test
    void repairUsesCurrentRevisionRepairsOnlyMissingCommittedBytesAndNeverRollsBack() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var operations = operations(support, configurations);
            final var source = put(support, "source", "memory", "source", "remember");
            final var backup =
                    json(support, capture(create(operations, 1, "backup", "copy", List.of("source"), support)));
            final var digest = (String) backup.get("backupDigest");
            put(support, "receipt", "safety", "receipt", "uncertain-effect-no-replay");
            final var before = support.journal().snapshot();
            final var path = blob(source);
            Files.delete(path);
            assertCode(
                    "stale-revision",
                    () -> capture(new BestieBackupRepairCommand(
                            new BestieBackupRepairCommand.Conf(3, digest), operations, streams.stdout())));
            assertFalse(Files.exists(path));
            final var repair = new BestieBackupRepairCommand(
                    new BestieBackupRepairCommand.Conf(before.revision(), digest), operations, streams.stdout());
            final var repaired = capture(repair);
            assertEquals(repaired, capture(repair));
            assertEquals("remember", Files.readString(path));
            assertEquals(before, support.journal().snapshot());
            assertEquals(
                    "committed-references-repaired", json(support, repaired).get("status"));
            assertArrayEquals(
                    "uncertain-effect-no-replay".getBytes(UTF_8),
                    support.journal()
                            .readBlob(before.entries().getLast().digests().getFirst()));
            Files.writeString(path, "corruption");
            assertCode("reconciliation-required", () -> capture(repair));
            assertEquals("corruption", Files.readString(path));
        }
    }

    @Test
    void currentRetentionIncludingBackupCeilingIsResolvedPerOperationAndPurgeCannotBeUndone() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var operations = operations(support, configurations);
            final var source = put(support, "source", "memory", "source", "remember");
            final var result =
                    json(support, capture(create(operations, 1, "backup", "copy", List.of("source"), support)));
            final var digest = (String) result.get("backupDigest");
            // The facade already exists: current config must still be read at repair time.
            Files.writeString(
                    directory.resolve("configuration.json"),
                    "{\"bestie\":{\"retention\":{\"maxAge\":\"P7D\",\"backups\":{\"maxAge\":\"PT1H\"}}}}");
            support.clock().set(1000 + Duration.ofHours(1).toMillis());
            assertCode(
                    "revoked",
                    () -> capture(new BestieBackupRepairCommand(
                            new BestieBackupRepairCommand.Conf(3, digest), operations, streams.stdout())));
            assertTrue(support.journal().snapshot().exclusions().contains(digest));
            assertEquals("remember", Files.readString(blob(source)));
            Files.writeString(directory.resolve("configuration.json"), "{}");
            support.clock().set(1000);
            assertCode(
                    "revoked",
                    () -> operations.repair(support.journal().snapshot().revision(), digest));
            // Renaming an identical, expired envelope cannot evade its durable digest exclusion.
            assertCode(
                    "revoked",
                    () -> capture(create(
                            operations,
                            support.journal().snapshot().revision(),
                            "identical-backup",
                            "identical-copy",
                            List.of("source"),
                            support)));
            support.clock().set(1001);
            final var next = json(
                    support,
                    capture(create(
                            operations,
                            support.journal().snapshot().revision(),
                            "backup2",
                            "copy2",
                            List.of("source"),
                            support)));
            support.journal()
                    .purge(
                            "forget",
                            support.journal().snapshot().revision(),
                            Set.of(source.digests().getFirst()));
            final var before = support.journal().snapshot();
            assertCode("revoked", () -> operations.repair(before.revision(), (String) next.get("backupDigest")));
            assertEquals(before, support.journal().snapshot());
            assertFalse(Files.exists(blob(source)));
        }
    }

    @Test
    void selectionIsDerivedFromCurrentJournalReferencesNotPathsHistoricalVersionsReportsOrAliases() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var operations = operations(support, configurations);
            put(support, "old", "memory", "item", "old text");
            final var latest = put(support, "new", "memory", "item", "new text");
            put(support, "report", "report", "report", "report bytes");
            put(support, "alias", "memory", "alias", "report bytes");
            final var purged = put(support, "purged", "memory", "purged", "purged bytes");
            support.journal()
                    .purge("forget", purged.sequence(), Set.of(purged.digests().getFirst()));
            final var before = support.journal().snapshot();
            final var selections = new ArrayList<List<String>>(List.of(
                    List.of(),
                    List.of("old"),
                    List.of("report"),
                    List.of("alias"),
                    List.of("purged"),
                    List.of("missing"),
                    List.of("../worker"),
                    List.of("new", "new"),
                    List.of(latest.digests().getFirst())));
            selections.add(Collections.nCopies(129, "new"));
            for (final var selection : selections) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> capture(create(operations, before.revision(), "backup", "copy", selection, support)));
                assertEquals(before, support.journal().snapshot());
            }
            assertCode(
                    "stale-revision", () -> capture(create(operations, 0, "stale", "copy", List.of("new"), support)));
            final var created = create(operations, before.revision(), "backup", "copy", List.of("new"), support);
            capture(created);
            final var after = support.journal().snapshot();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> capture(create(operations, after.revision(), "nested", "copy", List.of("backup"), support)));
            assertCode(
                    "invalid-definition",
                    () -> capture(
                            create(operations, after.revision(), "backup", "different", List.of("new"), support)));
            assertEquals(after, support.journal().snapshot());
        }
    }

    @Test
    void explicitInputsAndExistingPrivateHomeOwnerAreRequiredBeforeStorageAccess() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var operations = operations(support, configurations);
            for (final var options : List.of(
                    new BestieBackupCreateCommand.Conf(null, 0, "copy", List.of("source"), "1970-01-01T00:00:01Z"),
                    new BestieBackupCreateCommand.Conf("txn", -1, "copy", List.of("source"), "1970-01-01T00:00:01Z"),
                    new BestieBackupCreateCommand.Conf(
                            "txn", 0, "../target", List.of("source"), "1970-01-01T00:00:01Z"),
                    new BestieBackupCreateCommand.Conf("txn", 0, "copy", List.of("source"), null),
                    new BestieBackupCreateCommand.Conf("txn", 0, "copy", List.of("source"), "1970-01-01T00:00:02Z"))) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> capture(new BestieBackupCreateCommand(options, operations, streams.stdout())));
            }
            for (final var options : List.of(
                    new BestieBackupRepairCommand.Conf(-1, "a".repeat(64)),
                    new BestieBackupRepairCommand.Conf(0, null),
                    new BestieBackupRepairCommand.Conf(0, "../backup"))) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> capture(new BestieBackupRepairCommand(options, operations, streams.stdout())));
            }
            assertFalse(Files.exists(directory.resolve("journal")));
            Files.setPosixFilePermissions(directory.resolve("home"), PosixFilePermissions.fromString("rwxr-x---"));
            assertThrows(IllegalStateException.class, () -> new BestieDomainProducer().managementOwner(profile()));
        }
    }

    private BestieBackupOperations operations(
            final ArtifactTestSupport support, final BestieConfigurationTestSupport configurations) throws Exception {
        Files.createDirectory(
                directory.resolve("home"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        return new BestieBackupOperations(
                support.journal(),
                support.mapper(),
                support.clock(),
                configurations.service(profile()),
                new BestieDomainProducer().managementOwner(profile()));
    }

    private BestieProductProfile profile() {
        return new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("home"),
                directory.resolve("home/configuration.json"));
    }

    private BestieBackupCreateCommand create(
            final BestieBackupOperations operations,
            final long revision,
            final String transaction,
            final String id,
            final List<String> sources,
            final ArtifactTestSupport support) {
        return new BestieBackupCreateCommand(
                new BestieBackupCreateCommand.Conf(
                        transaction,
                        revision,
                        id,
                        sources,
                        support.clock().instant().toString()),
                operations,
                streams.stdout());
    }

    private BestieJournal.Entry put(
            final ArtifactTestSupport support,
            final String transaction,
            final String kind,
            final String id,
            final String text) {
        return support.journal()
                .commit(transaction, support.journal().snapshot().revision(), kind, id, text.getBytes(UTF_8));
    }

    private Path blob(final BestieJournal.Entry entry) {
        return directory.resolve("journal/blobs").resolve(entry.digests().getFirst());
    }

    private Map<?, ?> json(final ArtifactTestSupport support, final String value) {
        return (Map<?, ?>) support.mapper().fromString(Object.class, value);
    }

    private Map<String, String> files(final Path root) throws Exception {
        final var result = new HashMap<String, String>();
        try (final var files = Files.walk(root)) {
            for (final var path : files.filter(Files::isRegularFile).toList()) {
                result.put(root.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
            }
        }
        return result;
    }

    private void assertCode(final String code, final Runnable action) {
        assertEquals(
                code,
                assertThrows(BestieJournal.JournalException.class, action::run).code());
    }

    private String capture(final Runnable command) {
        return streams.capture(command).strip();
    }
}
