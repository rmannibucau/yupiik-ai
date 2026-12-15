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
import io.yupiik.ia.agent.bestie.learning.BestieLearningSourceObservation;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieActivitySourceFreshnessTest {
    @Test
    void sourceChunkEvidenceIsQualifiedBoundedAndReadOnly(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            support.clock().set(2000);
            final var sample = sample(support);
            final var busy = new LinkedHashMap<>(item());
            busy.remove("contentRevision");
            busy.remove("assessmentKey");
            busy.put("revisionUnknownReason", "stable-read-unavailable");
            busy.put("state", "waiting-for-stable-source");
            busy.put("reason", "stable-grace-not-met");
            sample.put("items", List.of(busy, item()));
            commit(support, sample);
            final var before = files(home);
            final var result = sources(support);
            assertEquals("last-recorded", result.get("status"));
            assertEquals("1970-01-01T00:00:01.500Z", result.get("asOf"));
            assertEquals("unknown-current-context-not-revalidated", result.get("freshness"));
            assertEquals(2L, result.get("omittedItems"));
            final var items = (List<?>) result.get("items");
            assertEquals(2, items.size());
            final var waiting = object(items.getFirst());
            assertEquals("waiting-for-stable-source", waiting.get("state"));
            assertNull(waiting.get("contentRevision"));
            assertNull(waiting.get("assessmentKey"));
            assertEquals("stable-read-unavailable", waiting.get("revisionUnknownReason"));
            final var queued = object(items.getLast());
            assertEquals("1".repeat(64), queued.get("sourceId"));
            assertEquals("2".repeat(64), queued.get("contentRevision"));
            assertEquals("3".repeat(64), queued.get("assessmentKey"));
            assertEquals("queued", queued.get("state"));
            assertEquals("1970-01-01T00:00:01.200Z", queued.get("lastProgressAt"));
            assertTrue(result.get("scope").toString().contains("not-whole-source-completion-or-retention"));
            assertTrue(result.get("reasons").toString().contains("queued-staged-or-assessing-is-not-retention"));
            assertEquals(result, sources(support));
            assertEquals(before, files(home));
            support.clock().set(3000);
            assertEquals("stale", sources(support).get("freshness"));
            support.clock().set(999);
            assertEquals("stale", sources(support).get("freshness"));
            assertEquals(before, files(home));
        }
    }

    @Test
    void malformedNewestEvidenceDoesNotExposeContentOrReviveAnOlderSample(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            commit(support, sample(support));
            for (final var key : List.of("sourceId", "state", "reason", "lastObservedProgressAtEpochMilli")) {
                final var invalid = sample(support);
                final var item = new LinkedHashMap<>(item());
                item.remove(key);
                invalid.put("items", List.of(item));
                commit(support, invalid);
                assertUnknown(sources(support));
            }
            for (final var key : List.of("sourceId", "contentRevision", "assessmentKey", "state", "reason")) {
                final var invalid = sample(support);
                final var item = new LinkedHashMap<>(item());
                item.put(key, "owner-secret");
                invalid.put("items", List.of(item));
                commit(support, invalid);
                final var result = sources(support);
                assertUnknown(result);
                assertFalse(result.toString().contains("owner-secret"));
            }
            final var oversized = sample(support);
            oversized.put("items", Collections.nCopies(33, item()));
            commit(support, oversized);
            assertUnknown(sources(support));
            final var futureProgress = sample(support);
            final var item = new LinkedHashMap<>(item());
            item.put("lastObservedProgressAtEpochMilli", 1501);
            futureProgress.put("items", List.of(item));
            commit(support, futureProgress);
            final var before = files(home);
            assertUnknown(sources(support));
            assertEquals(before, files(home));
        }
    }

    @Test
    void missingOrPurgedLatestNeverFallsBackAndRefreshDoesNotRecover(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            // An uninitialized journal makes the entire learning section unknown, without recovery.
            assertUnknown(learning(support));
            assertFalse(Files.exists(home.resolve("journal")));
            commit(support, sample(support));
            final var latest = commit(support, sample(support));
            support.journal().purge("purge", support.journal().snapshot().revision(), Set.copyOf(latest.digests()));
            final var before = files(home);
            assertUnknown(sources(support));
            assertEquals(before, files(home));
        }
    }

    private Map<String, Object> sample(final ArtifactTestSupport support) {
        final var revision = support.journal().snapshot().revision();
        return new LinkedHashMap<>(Map.of(
                "sampledAtEpochMilli",
                1000,
                "sampledRevision",
                revision,
                "recordedAtEpochMilli",
                1500,
                "recordedRevision",
                revision + 1,
                "staleAfterEpochMilli",
                3000,
                "authorizationRevision",
                "authorization",
                "items",
                List.of(item()),
                "omittedItems",
                2));
    }

    private Map<String, Object> item() {
        return Map.of(
                "sourceId",
                "1".repeat(64),
                "contentRevision",
                "2".repeat(64),
                "assessmentKey",
                "3".repeat(64),
                "state",
                "queued",
                "reason",
                "selected-chunk-not-retained",
                "lastObservedProgressAtEpochMilli",
                1200);
    }

    private BestieJournal.Entry commit(final ArtifactTestSupport support, final Map<String, Object> sample) {
        final var revision = support.journal().snapshot().revision();
        return support.journal()
                .commit(
                        "source-" + revision,
                        revision,
                        BestieLearningSourceObservation.KIND,
                        BestieLearningSourceObservation.ENTITY_ID,
                        support.mapper().toBytes(sample));
    }

    private Map<String, Object> sources(final ArtifactTestSupport support) {
        return object(learning(support).get("sources"));
    }

    private Map<String, Object> learning(final ArtifactTestSupport support) {
        final var summary = new BestieActivityBudgetSummary(
                support.journal(),
                support.mapper(),
                support.clock(),
                () -> {
                    throw new IllegalStateException("configuration-unavailable");
                },
                () -> new CoordinatorModels.Catalog("config", Map.of(), Map.of()),
                1);
        return object(summary.get().get("learning"));
    }

    private void assertUnknown(final Map<String, Object> result) {
        assertEquals("unknown", result.get("status"));
        assertNull(result.get("items"));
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
