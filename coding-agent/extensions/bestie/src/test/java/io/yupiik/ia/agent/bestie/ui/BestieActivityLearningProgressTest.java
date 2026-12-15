/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.learning.BestieLearningObservation;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieActivityLearningProgressTest {
    @Test
    void projectsExactLatestSelectionAndCumulativeProgressWithoutWrites(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(2000);
            commit(support, BestieLearningObservation.ENTITY_ID, sample(support));
            // Neither another entity nor unreadable receipt metadata is a substitute for last-tick.
            commit(support, "other", Map.of("private", "owner-secret"));
            commitKind(support, "learner-assessed", "receipt", Map.of("status", "unsupported"));
            final var before = files(home);
            final var result = assessment(support);
            assertEquals("last-recorded", result.get("status"));
            assertEquals("1970-01-01T00:00:01Z", result.get("asOf"));
            assertEquals(5L, result.get("boundedChunks"));
            assertEquals(3L, result.get("inspectedChunks"));
            assertEquals(2L, result.get("confirmedUnassessedChunks"));
            assertEquals(2L, result.get("uninspectedChunks"));
            assertEquals(1L, result.get("selectedChunks"));
            assertEquals(1L, result.get("stagedChunks"));
            assertEquals(1L, result.get("newlyAssessedChunks"));
            assertEquals("selection-limit-uninspected", result.get("capacityReason"));
            assertEquals(true, result.get("timeFresh"));
            assertEquals(false, result.get("revisionFresh"));
            assertEquals("stale", result.get("freshness"));
            assertNull(result.get("backlog"));
            assertNull(result.get("capacityBlocked"));
            assertEquals(result, assessment(support));
            assertEquals(before, files(home));
            assertFalse(result.toString().contains("owner-secret"));
        }
    }

    @Test
    void expirationRollbackAndRevisionAreOnlyFreshnessEvidence(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(2000);
            commit(support, BestieLearningObservation.ENTITY_ID, sample(support));
            final var before = files(home);
            final var current = assessment(support);
            assertEquals(true, current.get("revisionFresh"));
            assertEquals(true, current.get("timeFresh"));
            assertEquals("unknown-current-context-not-revalidated", current.get("freshness"));
            for (final var now : List.of(999L, 3000L, 4000L)) {
                support.clock().set(now);
                final var stale = assessment(support);
                assertEquals("last-recorded", stale.get("status"));
                assertEquals(false, stale.get("timeFresh"));
                assertEquals("stale", stale.get("freshness"));
                assertEquals(1L, stale.get("newlyAssessedChunks"));
                assertNull(stale.get("capacityBlocked"));
            }
            assertEquals(before, files(home));
        }
    }

    @Test
    void missingExactEntityNeverFallsBackToReceiptsOrOtherEntities(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            assertUnknown(object(summary(support).get().get("learning")));
            assertFalse(Files.exists(home.resolve("journal")));
            commit(support, "other", sample(support));
            commitKind(support, "learner-assessed", "receipt", Map.of("status", "handled", "atEpochMilli", 1234));
            final var before = files(home);
            assertUnknown(assessment(support));
            assertEquals(before, files(home));
        }
    }

    @Test
    void malformedLatestClosesOnlyAssessmentAndNeverFallsBack(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            commit(support, BestieLearningObservation.ENTITY_ID, sample(support));
            final var invalid = new LinkedHashMap<String, Object>();
            invalid.put("selectedChunks", -1);
            invalid.put("stagedChunks", null);
            invalid.put("inspectedChunks", 6);
            invalid.put("boundedChunks", 1.5);
            invalid.put("discoveryIssues", (long) Integer.MAX_VALUE + 1);
            invalid.put("phase", "unknown-phase");
            invalid.put("capacityReason", "owner-secret");
            invalid.put("recordedRevision", 9999);
            invalid.put("staleAfterEpochMilli", "invalid");
            invalid.put("schemaVersion", 2);
            for (final var change : invalid.entrySet()) {
                final var sample = sample(support);
                sample.put(change.getKey(), change.getValue());
                commit(support, BestieLearningObservation.ENTITY_ID, sample);
                final var before = files(home);
                final var summary = summary(support).get();
                final var learning = object(summary.get("learning"));
                assertEquals("last-recorded", learning.get("status"));
                assertUnknown(object(learning.get("assessment")));
                assertFalse(summary.toString().contains("owner-secret"));
                assertEquals(before, files(home));
            }
            final var missing = sample(support);
            missing.remove("stagedChunks");
            commit(support, BestieLearningObservation.ENTITY_ID, missing);
            final var before = files(home);
            assertUnknown(assessment(support));
            assertEquals(before, files(home));
            final var revision = support.journal().snapshot().revision();
            support.journal()
                    .commit(
                            "corrupt-json",
                            revision,
                            BestieLearningObservation.KIND,
                            BestieLearningObservation.ENTITY_ID,
                            new byte[] {'{'});
            final var corrupt = files(home);
            assertUnknown(assessment(support));
            assertEquals(corrupt, files(home));
        }
    }

    @Test
    void excludedUnreadableAndInterruptedLatestAreNotRecovered(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            commit(support, BestieLearningObservation.ENTITY_ID, sample(support));
            final var excluded = commit(support, BestieLearningObservation.ENTITY_ID, sample(support));
            support.journal().purge("purge", support.journal().snapshot().revision(), Set.copyOf(excluded.digests()));
            final var purged = files(home);
            assertUnknown(assessment(support));
            assertEquals(purged, files(home));
            final var unreadable = commit(support, BestieLearningObservation.ENTITY_ID, sample(support));
            Files.delete(
                    home.resolve("journal/blobs").resolve(unreadable.digests().getFirst()));
            final var deleted = files(home);
            assertUnknown(assessment(support));
            assertEquals(deleted, files(home));
            Files.write(home.resolve("journal/journal.bin"), new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
            final var interrupted = files(home);
            assertEquals(
                    "unknown", object(summary(support).get().get("learning")).get("status"));
            assertEquals(interrupted, files(home));
        }
    }

    private Map<String, Object> sample(final ArtifactTestSupport support) {
        final var revision = support.journal().snapshot().revision();
        return new LinkedHashMap<>(object(support.mapper()
                .fromBytes(
                        Object.class,
                        support.mapper()
                                .toBytes(new BestieLearningObservation(
                                        1000,
                                        revision,
                                        revision + 1,
                                        3000,
                                        "authorization",
                                        "execution-ended",
                                        2,
                                        0,
                                        0,
                                        5,
                                        3,
                                        1,
                                        2,
                                        1,
                                        0,
                                        1,
                                        1,
                                        2,
                                        1,
                                        1,
                                        1,
                                        0,
                                        0,
                                        "selection-limit-uninspected")))));
    }

    private BestieJournal.Entry commit(
            final ArtifactTestSupport support, final String entity, final Map<String, Object> sample) {
        return commitKind(support, BestieLearningObservation.KIND, entity, sample);
    }

    private BestieJournal.Entry commitKind(
            final ArtifactTestSupport support,
            final String kind,
            final String entity,
            final Map<String, Object> sample) {
        final var revision = support.journal().snapshot().revision();
        return support.journal()
                .commit(
                        "entry-" + revision,
                        revision,
                        kind,
                        entity,
                        support.mapper().toBytes(sample));
    }

    private BestieActivityBudgetSummary summary(final ArtifactTestSupport support) {
        return new BestieActivityBudgetSummary(
                support.journal(),
                support.mapper(),
                support.clock(),
                () -> {
                    throw new IllegalStateException("configuration-unavailable");
                },
                () -> new CoordinatorModels.Catalog("config", Map.of(), Map.of()),
                1);
    }

    private Map<String, Object> assessment(final ArtifactTestSupport support) {
        return object(object(summary(support).get().get("learning")).get("assessment"));
    }

    private void assertUnknown(final Map<String, Object> result) {
        assertEquals("unknown", result.get("status"));
        assertNull(result.get("selectedChunks"));
        assertNull(result.get("backlog"));
        assertNull(result.get("capacityBlocked"));
    }

    private Map<String, String> files(final Path home) throws IOException {
        final var result = new LinkedHashMap<String, String>();
        try (final var paths = Files.walk(home)) {
            for (final var path : paths.filter(Files::isRegularFile).sorted().toList()) {
                result.put(home.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
            }
        }
        return result;
    }
}
