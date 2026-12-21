/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieActivityObservationsTest {
    private final BestieManagement.Owner owner = new BestieManagement.Owner("owner");

    @Test
    void journalStorageReportsByteUsageAndReserveWithoutCreatingState(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var journal = support.journal();
            final var observations = new BestieActivityObservations(
                            () -> journal.inspect(BestieJournal.Inspection::snapshot),
                            inbox(support),
                            support.clock(),
                            BestieActivity.Work::unavailable,
                            BestieActivityObservations.Inventory::unknown,
                            () -> new BestieActivityObservations.Retention("config", "P7D", "PT2S"))
                    .observeJournalStorage(journal::storageUsage);
            final var page = new BestieServicePages(support.mapper(), journal).activity(observations);
            final var absent = object(observations.snapshot(owner).get("journalStorage"));
            assertFalse(Files.exists(home.resolve("journal")), "Status must not create journal state");
            assertTrue(absent.get("usedBytes") == null || Long.valueOf(0).equals(absent.get("usedBytes")));

            journal.commit("existing", 0, "effect", "run", new byte[] {1});
            final var usage = journal.storageUsage();
            final var before = journal.inspect(BestieJournal.Inspection::snapshot);
            final var fields = page.read(owner, "")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .fields();
            final var storage = object(fields.get("journalStorage"));
            assertEquals("measured", storage.get("status"));
            assertEquals(usage.usedBytes(), storage.get("usedBytes"));
            assertEquals(usage.limitBytes(), storage.get("limitBytes"));
            assertEquals(usage.reservedBytes(), storage.get("reservedBytes"));
            assertEquals(usage.reclaimableBytes(), storage.get("reclaimableBytes"));
            assertEquals("lower-bound", storage.get("reclaimableScope"));
            assertEquals(before, journal.inspect(BestieJournal.Inspection::snapshot));
            assertTrue(usage.usedBytes() > 0);
            assertTrue(usage.reservedBytes() > 0);
        }
    }

    @Test
    void ownerProjectionRemainsModelFreeReadOnlyAndUnavailableIsExplicit(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home)) {
            final var owners = new BestieActivityOwners(support.clock());
            final var observations = new BestieActivityObservations(
                            support.journal()::snapshot,
                            inbox(support),
                            support.clock(),
                            BestieActivity.Work::unavailable,
                            BestieActivityObservations.Inventory::unknown,
                            () -> new BestieActivityObservations.Retention("config", "P7D", "PT2S"))
                    .observeOwners(owners::snapshot);
            final var before = support.journal().snapshot().revision();
            final var page = new BestieServicePages(support.mapper(), support.journal()).activity(observations);
            final var fields = page.read(owner, "")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .fields();
            assertEquals(
                    "unknown-owner-not-attached", object(fields.get("owners")).get("foregroundStatus"));
            assertNull(object(object(fields.get("owners")).get("service")).get("ready"));
            assertThrows(BestieManagement.UnavailableException.class, () -> page.mutate(owner, null));
            observations.observeOwners(() -> {
                throw new IllegalStateException("offline");
            });
            assertEquals(
                    "unavailable",
                    object(observations.snapshot(owner).get("owners")).get("status"));
            assertEquals(before, support.journal().snapshot().revision());
        }
    }

    @Test
    void repeatedUiRefreshKeepsPhysicalAccountingAsOfUntilCacheExpiry(@TempDir final Path home) throws IOException {
        try (final var support = new ArtifactTestSupport(home.resolve("state/journal"))) {
            support.clock().set(0);
            Files.createDirectories(home.resolve("workspaces"));
            Files.write(home.resolve("workspaces/data"), new byte[7]);
            final var observations = new BestieActivityObservations(
                    home,
                    support.journal()::snapshot,
                    inbox(support),
                    support.clock(),
                    BestieActivity.Work::unavailable,
                    BestieActivityObservations.Inventory::unknown,
                    () -> new BestieActivityObservations.Retention("config", "P7D", "PT2S"));
            final var first = observations.snapshot(owner);
            Files.write(home.resolve("workspaces/data"), new byte[21]);
            support.clock().set(2000);
            assertEquals(first.get("storage"), observations.snapshot(owner).get("storage"));
            support.clock().set(60000);
            final var storage = (List<?>) observations.snapshot(owner).get("storage");
            final var workspace = storage.stream()
                    .map(item -> object(item))
                    .filter(item -> item.get("category").equals("workspaces"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(21L, workspace.get("observedBytes"));
            assertEquals("1970-01-01T00:01:00Z", workspace.get("sampledAt"));
        }
    }

    @Test
    void observesJournalAndOwnerInboxWithoutExpiryCleanupOrAcknowledgement(@TempDir final Path home)
            throws IOException {
        try (final var support = new ArtifactTestSupport(home.resolve("state/journal"))) {
            final var inbox = inbox(support);
            inbox.put(
                    "item",
                    0,
                    "item",
                    0,
                    new InboxService.Content("run", "private-summary", "blocked", true, List.of(), List.of()),
                    null);
            final var reports = support.reports(home.resolve("reports"), ArtifactTestSupport.budget());
            reports.publish(
                    "publish",
                    1,
                    new ReportService.Context("task", "run", "invocation", "attempt", "r1"),
                    "private-title",
                    "private-report-summary",
                    null,
                    "<html><body>private-content</body></html>".getBytes(StandardCharsets.UTF_8));
            support.clock().set(2500); // Report expired; listing reports would persist a fence and delete content.
            Files.createDirectories(home.resolve("state/journal"));
            Files.write(home.resolve("state/journal/accounting.bin"), new byte[7]);
            final long expectedStateBytes;
            final long expectedStateFiles;
            try (final var paths = Files.walk(home.resolve("state"))) {
                final var files = paths.filter(Files::isRegularFile).toList();
                long bytes = 0;
                for (final var file : files) {
                    bytes += Files.size(file);
                }
                expectedStateBytes = bytes;
                expectedStateFiles = files.size();
            }
            final var before = support.journal().snapshot();
            final var observations = new BestieActivityObservations(
                    home,
                    support.journal()::snapshot,
                    inbox,
                    support.clock(),
                    BestieActivity.Work::unavailable,
                    BestieActivityObservations.Inventory::unknown,
                    () -> new BestieActivityObservations.Retention("configuration-r2", "P3D", "PT3S"));
            final var page = new BestieServicePages(support.mapper(), support.journal()).activity(observations);
            final var view = page.read(owner, "").toCompletableFuture().join();
            assertEquals("partial", view.status());
            assertEquals("2", view.revision());
            final var snapshot = view.rows().getFirst().fields();
            assertEquals(2L, snapshot.get("committedRevision"));
            assertEquals(2L, snapshot.get("revisionAfterRead"));
            assertEquals(1L, object(snapshot.get("journal")).get("reportPublicationRecords"));
            assertEquals(2L, object(snapshot.get("journal")).get("nonExcludedBlobReferences"));
            assertEquals(1L, object(snapshot.get("inbox")).get("unread"));
            assertEquals(1L, object(snapshot.get("inbox")).get("attention"));
            assertEquals("P3D", object(snapshot.get("retention")).get("maxAge"));
            assertEquals(3000L, snapshot.get("refreshIntervalMillis"));
            assertEquals("configuration-r2", object(snapshot.get("retention")).get("configurationRevision"));
            assertNull(object(snapshot.get("work")).get("active"));
            assertTrue(((Number) snapshot.get("availableStorageBytes")).longValue() >= 0);
            assertNotNull(snapshot.get("availableStorageSampledAt"));
            assertEquals(10, ((List<?>) snapshot.get("storage")).size());
            for (final var item : (List<?>) snapshot.get("storage")) {
                final var storage = object(item);
                if (Set.of("knowledge", "proposals", "inbox", "diagnostics", "scratch")
                        .contains(storage.get("category"))) {
                    assertEquals("unknown", storage.get("status"));
                    assertNull(storage.get("observedBytes"));
                } else {
                    assertEquals("measured", storage.get("status"));
                    assertNotNull(storage.get("observedBytes"));
                }
                if (storage.get("category").equals("state")) {
                    assertEquals(expectedStateBytes, storage.get("observedBytes"));
                    assertEquals(expectedStateFiles, storage.get("observedFiles"));
                }
                assertNull(storage.get("reclaimableBytes"));
                assertNull(storage.get("protectedBytes"));
            }
            assertFalse(view.json().toString().contains("private-"));
            assertTrue(view.actions().isEmpty());
            assertTrue(view.rows().getFirst().actions().isEmpty());
            assertEquals(before, support.journal().snapshot());
            assertTrue(inbox.get("owner", "item").unread());
            inbox.acknowledge("ack-other", 2, "other", "item", 1);
            assertEquals(1L, object(observations.snapshot(owner).get("inbox")).get("unread"));
            inbox.acknowledge("ack-owner", 3, "owner", "item", 1);
            assertEquals(0L, object(observations.snapshot(owner).get("inbox")).get("unread"));
        }
    }

    @Test
    void preservesSuppliedAccountingAgeAndDoesNotInferUnmeasuredCapacity(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var accountingTime = "1970-01-01T00:00:00.500Z";
            final var observations = new BestieActivityObservations(
                    home,
                    support.journal()::snapshot,
                    inbox(support),
                    support.clock(),
                    () -> new BestieActivity.Work("last-recorded", accountingTime, null, 2L, 1L, 1L, 1L),
                    () -> new BestieActivityObservations.Inventory(List.of(new BestieActivityObservations.Storage(
                            "reports",
                            accountingTime,
                            BestieActivityObservations.Quality.STALE,
                            123L,
                            4L,
                            null,
                            100L))),
                    () -> new BestieActivityObservations.Retention("config", "P7D", "PT2S"));
            final var management = new BestieManagement(Map.of(
                    "activity", new BestieServicePages(support.mapper(), support.journal()).activity(observations)));
            final var fields = management
                    .read(owner, "activity", "")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .fields();
            final var reports = ((List<?>) fields.get("storage"))
                    .stream()
                            .map(value -> object(value))
                            .filter(value -> value.get("category").equals("reports"))
                            .findFirst()
                            .orElseThrow();
            assertEquals("stale", reports.get("status"));
            assertEquals(accountingTime, reports.get("sampledAt"));
            assertEquals(123L, reports.get("observedBytes"));
            assertEquals(100L, reports.get("protectedBytes"));
            assertNull(reports.get("reclaimableBytes"));
            assertNotEquals(fields.get("sampledAt"), reports.get("sampledAt"));
            assertNull(object(fields.get("work")).get("active"));
            assertDoesNotThrow(() -> support.mapper()
                    .toString(management
                            .read(owner, "activity", "")
                            .toCompletableFuture()
                            .join()
                            .json()));
            assertThrows(UnsupportedOperationException.class, () -> reports.put("observedBytes", 0L));
        }
    }

    @Test
    void sectionFailuresAreUnknownAndDoNotExposeFailureDetails(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var observations = new BestieActivityObservations(
                    home,
                    support.journal()::snapshot,
                    inbox(support),
                    support.clock(),
                    () -> {
                        throw new IllegalStateException("secret-work");
                    },
                    () -> {
                        throw new IllegalStateException("secret-path");
                    },
                    () -> {
                        throw new IllegalStateException("secret-configuration");
                    });
            final var snapshot = observations.snapshot(owner);
            assertEquals("unavailable", object(snapshot.get("work")).get("status"));
            assertEquals("unavailable", object(snapshot.get("retention")).get("status"));
            assertEquals("last-recorded", object(snapshot.get("journal")).get("status"));
            assertEquals(0L, object(snapshot.get("inbox")).get("unread"));
            for (final var item : (List<?>) snapshot.get("storage")) {
                assertEquals("unavailable", object(item).get("status"));
                assertNull(object(item).get("observedBytes"));
            }
            assertFalse(snapshot.toString().contains("secret-"));
        }
    }

    @Test
    void boundedJournalSkipsInboxEnumerationAndMarksRecordCountsAsPartial(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var entries = Collections.nCopies(
                    1001,
                    new BestieJournal.Entry(
                            1, "record", BestieJournal.Operation.PUT, "report", "report", List.of("digest")));
            final var state = new BestieJournal.Snapshot(1001, entries, Set.of("digest"));
            final var observations = new BestieActivityObservations(
                    home,
                    () -> state,
                    inbox(support),
                    support.clock(),
                    BestieActivity.Work::unavailable,
                    BestieActivityObservations.Inventory::unknown,
                    () -> new BestieActivityObservations.Retention("config", "P7D", "PT2S"));
            final var snapshot = observations.snapshot(owner);
            final var journal = object(snapshot.get("journal"));
            assertEquals("bounded", journal.get("status"));
            assertEquals("first-1000-entries", journal.get("countsScope"));
            assertEquals(1000L, journal.get("reportPublicationRecords"));
            assertEquals(0L, journal.get("nonExcludedBlobReferences"));
            assertEquals("bounded", object(snapshot.get("inbox")).get("status"));
            assertNull(object(snapshot.get("inbox")).get("unread"));
        }
    }

    @Test
    void unreadableJournalIsNotAnEmptyJournal(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var observations = new BestieActivityObservations(
                    home,
                    () -> {
                        throw new IllegalStateException("private-path");
                    },
                    inbox(support),
                    support.clock(),
                    BestieActivity.Work::unavailable,
                    BestieActivityObservations.Inventory::unknown,
                    () -> new BestieActivityObservations.Retention("config", "P7D", "PT2S"));
            final var view = new BestieServicePages(support.mapper(), support.journal())
                    .activity(observations)
                    .read(owner, "")
                    .toCompletableFuture()
                    .join();
            assertEquals("unavailable", view.revision());
            final var snapshot = view.rows().getFirst().fields();
            assertNull(snapshot.get("committedRevision"));
            assertEquals("unavailable", object(snapshot.get("journal")).get("status"));
            assertNull(object(snapshot.get("journal")).get("committedEntries"));
            assertFalse(view.json().toString().contains("private-path"));
        }
    }

    @Test
    void accountingIsBoundedAndUnknownCannotClaimZero() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieActivityObservations.Storage(
                        "arbitrary/path", null, BestieActivityObservations.Quality.UNKNOWN, null, null, null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieActivityObservations.Storage(
                        "reports", null, BestieActivityObservations.Quality.MEASURED, 1L, 1L, null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieActivityObservations.Storage(
                        "reports", null, BestieActivityObservations.Quality.UNKNOWN, 0L, null, null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieActivityObservations.Storage(
                        "reports", null, BestieActivityObservations.Quality.UNAVAILABLE, null, -1L, null, null));
        final var unknown = new BestieActivityObservations.Storage(
                "reports", null, BestieActivityObservations.Quality.UNKNOWN, null, null, null, null);
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieActivityObservations.Inventory(List.of(unknown, unknown)));
    }

    private InboxService inbox(final ArtifactTestSupport support) {
        return new InboxService(
                support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
    }
}
