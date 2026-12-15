/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieLearningStagingCoherentReadTest {
    private static final String MANIFEST = "learner-staging-manifest";

    @Test
    void journalOrderAndLatestAuthorityUseOneRecoveryWithAllNamespaceBarriers(@TempDir final Path directory) {
        for (final var size : List.of(1, 4)) {
            for (final var excluded : List.of(false, true)) {
                try (final var fixture = new Fixture(directory.resolve("items-" + size + "-" + excluded))) {
                    final var expected = new ArrayList<BestieLearningStaging.Manifest>();
                    for (var i = 0; i < size; i++) {
                        final var id = fixture.freeze();
                        expected.add(fixture.staging.debt().getLast());
                        assertEquals(id, expected.getLast().id());
                    }
                    final var first = expected.getFirst();
                    fixture.manifest(fixture.records, cleaned(first));
                    final var abandoned = pending("abandoned");
                    fixture.manifest(fixture.records, abandoned);
                    expected.add(abandoned);
                    // Reopening the first ID must not move it after IDs inserted later.
                    fixture.manifest(fixture.records, first);
                    if (excluded) {
                        final var unrelated = fixture.journal.commit(
                                KnowledgeRecords.transaction(),
                                fixture.records.revision(),
                                "unrelated",
                                "purged",
                                new byte[] {1});
                        fixture.records.purge(
                                KnowledgeRecords.transaction(),
                                fixture.records.revision(),
                                Set.copyOf(unrelated.digests()));
                    }
                    final var historicalCount =
                            fixture.records.entries(MANIFEST).size();
                    final var barriersPerRecovery = excluded ? 5 : 4;
                    fixture.reset();
                    assertEquals(expected, oldDebt(fixture.records));
                    assertEquals(1 + historicalCount, fixture.boundaries.get());
                    assertEquals(barriersPerRecovery * (1 + historicalCount), fixture.syncs.get());
                    for (var call = 0; call < 2; call++) {
                        fixture.reset();
                        assertEquals(expected, fixture.staging.debt());
                        assertEquals(1, fixture.boundaries.get(), "One fresh locked recovery per debt call");
                        assertEquals(barriersPerRecovery, fixture.syncs.get(), "No durability barriers removed");
                    }
                    fixture.manifest(fixture.records, cleaned(first));
                    expected.removeFirst();
                    assertEquals(expected, fixture.staging.debt(), "Latest cleaned manifest wins");
                    assertEquals(oldDebt(fixture.records), fixture.staging.debt());
                }
            }
        }
    }

    @Test
    void freshWriterPurgePublicationAndRestartCleanupAreVisibleOnNextCall(@TempDir final Path directory) {
        try (final var fixture = new Fixture(directory)) {
            final var id = fixture.freeze();
            final var frozen = fixture.staging.debt().getFirst();
            final var writer = fixture.freshRecords();
            writer.purge(KnowledgeRecords.transaction(), writer.revision(), Set.of(frozen.digest()));
            assertEquals(List.of(frozen), fixture.staging.debt(), "Purged content does not erase cleanup debt");
            assertThrows(RuntimeException.class, () -> fixture.staging.read(id, 1));
            final var abandoned = pending("before-content-publication");
            fixture.manifest(writer, abandoned);
            assertEquals(List.of(frozen, abandoned), fixture.staging.debt());
            assertEquals(oldDebt(fixture.records), fixture.staging.debt());
            final var restarted = new BestieLearningStaging(fixture.freshRecords(), fixture.support.mapper());
            assertEquals(List.of(frozen, abandoned), restarted.debt());
            restarted.cleanup();
            assertTrue(fixture.staging.debt().isEmpty(), "Retained staging object must see the fresh writer");
            assertTrue(new BestieLearningStaging(fixture.freshRecords(), fixture.support.mapper())
                    .debt()
                    .isEmpty());
            assertEquals(oldDebt(fixture.records), fixture.staging.debt());
            assertFalse(Files.exists(fixture.blob(frozen.digest())));
        }
    }

    @Test
    void purgedHistoricalOrLatestManifestFailsClosedEvenWhenLatestIsCleaned(@TempDir final Path directory) {
        for (final var purgeLatest : List.of(false, true)) {
            try (final var fixture = new Fixture(directory.resolve("latest-" + purgeLatest))) {
                final var pending = pending("same-id");
                final var older = fixture.manifest(fixture.records, pending);
                final var latest = fixture.manifest(fixture.records, cleaned(pending));
                assertTrue(fixture.staging.debt().isEmpty());
                final var writer = fixture.freshRecords();
                writer.purge(
                        KnowledgeRecords.transaction(),
                        writer.revision(),
                        Set.copyOf((purgeLatest ? latest : older).digests()));
                final var previous = assertThrows(BestieJournal.JournalException.class, () -> oldDebt(fixture.records));
                final var current = assertThrows(BestieJournal.JournalException.class, fixture.staging::debt);
                assertEquals("revoked", previous.code());
                assertEquals(previous.code(), current.code());
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> new BestieLearningStaging(fixture.freshRecords(), fixture.support.mapper()).debt());
            }
        }
    }

    @Test
    void malformedSupersededManifestIsNotSkipped(@TempDir final Path directory) {
        try (final var fixture = new Fixture(directory)) {
            fixture.journal.commit(
                    KnowledgeRecords.transaction(),
                    fixture.records.revision(),
                    MANIFEST,
                    "malformed",
                    "{\"id\":{}}".getBytes(StandardCharsets.UTF_8));
            fixture.manifest(fixture.records, cleaned(pending("malformed")));
            assertThrows(RuntimeException.class, () -> oldDebt(fixture.records));
            assertThrows(RuntimeException.class, fixture.staging::debt);
            assertThrows(
                    RuntimeException.class,
                    () -> new BestieLearningStaging(fixture.freshRecords(), fixture.support.mapper()).debt());
        }
    }

    @Test
    void everyCallValidatesSelectedLiveBlobsIncludingMissingContent(@TempDir final Path directory) throws Exception {
        for (final var selected : List.of(false, true)) {
            for (final var missing : List.of(false, true)) {
                try (final var fixture =
                        new Fixture(directory.resolve("selected-" + selected + "-missing-" + missing))) {
                    fixture.freeze();
                    final var entry = selected
                            ? fixture.records.entries(MANIFEST).getFirst()
                            : fixture.journal.commit(
                                    KnowledgeRecords.transaction(),
                                    fixture.records.revision(),
                                    "unselected",
                                    "live",
                                    new byte[] {1});
                    final var expected = fixture.staging.debt();
                    assertFalse(expected.isEmpty());
                    final var blob = fixture.blob(entry.digests().getFirst());
                    final var original = Files.readAllBytes(blob);
                    if (missing) {
                        Files.delete(blob);
                    } else {
                        Files.write(blob, new byte[] {2});
                    }
                    final var reopened = new BestieLearningStaging(fixture.freshRecords(), fixture.support.mapper());
                    if (selected) {
                        assertThrows(BestieJournal.JournalException.class, fixture.staging::debt);
                        assertThrows(BestieJournal.JournalException.class, () -> oldDebt(fixture.records));
                        assertThrows(BestieJournal.JournalException.class, reopened::debt);
                    } else {
                        assertEquals(expected, fixture.staging.debt());
                        assertEquals(expected, oldDebt(fixture.records));
                        assertEquals(expected, reopened.debt());
                    }
                    assertThrows(BestieJournal.JournalException.class, fixture.journal::verifyIntegrity);
                    if (!missing) {
                        Files.write(blob, original);
                        assertEquals(oldDebt(fixture.records), fixture.staging.debt(), "Fresh validation after repair");
                    }
                }
            }
        }
    }

    private static List<BestieLearningStaging.Manifest> oldDebt(final KnowledgeRecords records) {
        final var latest = new LinkedHashMap<String, BestieLearningStaging.Manifest>();
        records.entries(MANIFEST)
                .forEach(e -> latest.put(e.entityId(), records.read(e, BestieLearningStaging.Manifest.class)));
        return latest.values().stream().filter(m -> !m.cleaned()).toList();
    }

    private static BestieLearningStaging.Manifest pending(final String id) {
        return new BestieLearningStaging.Manifest(id, KnowledgeCatalog.claimDigest(id), 100, 0, 60_000, false);
    }

    private static BestieLearningStaging.Manifest cleaned(final BestieLearningStaging.Manifest manifest) {
        return new BestieLearningStaging.Manifest(
                manifest.id(), manifest.digest(), manifest.bytes(), manifest.started(), manifest.deadline(), true);
    }

    private static final class Fixture implements AutoCloseable {
        private final Path root;
        private final ArtifactTestSupport support;
        private final AtomicInteger boundaries = new AtomicInteger();
        private final AtomicInteger syncs = new AtomicInteger();
        private final BestieJournal journal;
        private final KnowledgeRecords records;
        private final BestieLearningStaging staging;

        private Fixture(final Path directory) {
            root = directory.toAbsolutePath().normalize();
            support = new ArtifactTestSupport(root.resolve("fixture"));
            journal = new BestieJournal(root.resolve("journal"), path -> {
                syncs.incrementAndGet();
                if (path.equals(root)
                        && StackWalker.getInstance()
                                .walk(frames -> frames.anyMatch(
                                        frame -> frame.getClassName().equals(BestieJournal.class.getName())
                                                && frame.getMethodName().equals("locked")))) {
                    boundaries.incrementAndGet();
                }
                // Observe the actual barriers without replacing their force operation with a no-op.
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            records = new KnowledgeRecords(journal, support.mapper());
            staging = new BestieLearningStaging(records, support.mapper());
        }

        private String freeze() {
            return staging.freeze(
                    new BestieLearningService.Request(
                            "instructions",
                            "evidence",
                            "catalog",
                            new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                                    "staging-test",
                                    "v1",
                                    List.of(new KnowledgePolicy.Destination("provider", "account")),
                                    true,
                                    true,
                                    60_000))),
                            List.of(),
                            new KnowledgePolicy.Destination("provider", "account"),
                            128,
                            null,
                            null,
                            0),
                    Set.of(),
                    0,
                    60_000);
        }

        private BestieJournal.Entry manifest(
                final KnowledgeRecords writer, final BestieLearningStaging.Manifest value) {
            return writer.commit(KnowledgeRecords.transaction(), writer.revision(), MANIFEST, value.id(), value);
        }

        private KnowledgeRecords freshRecords() {
            return new KnowledgeRecords(new BestieJournal(root.resolve("journal")), support.mapper());
        }

        private Path blob(final String digest) {
            return root.resolve("journal/blobs").resolve(digest);
        }

        private void reset() {
            boundaries.set(0);
            syncs.set(0);
        }

        @Override
        public void close() {
            support.close();
        }
    }
}
