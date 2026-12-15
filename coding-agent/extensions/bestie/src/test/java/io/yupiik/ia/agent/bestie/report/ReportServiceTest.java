/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportServiceTest {
    private final ReportService.Context context =
            new ReportService.Context("task", "run", "invocation", "attempt", "r1");
    private final byte[] html = "<html><body><h1>Milestone</h1><p>Not a success receipt.</p></body></html>"
            .getBytes(StandardCharsets.UTF_8);

    @Test
    void browserIndexJoinsCommittedRunIdentityWithoutGuessing(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var runs = Map.of(
                    "daily-run", indexRun("daily-run", "scheduled", Map.of("bestie.automation.id", "daily")),
                    "weekly-run", indexRun("weekly-run", "scheduled", Map.of("bestie.automation.id", "weekly")),
                    "manual-run", indexRun("manual-run", "manual", Map.of("bestie.automation.id", "not-used")),
                    "no-pin", indexRun("no-pin", "scheduled", Map.of()),
                    "mismatch", indexRun("mismatch", "scheduled", Map.of("bestie.automation.id", "not-used")));
            // Legacy coordinator envelope with no separated-content fields; occurrence/intent does not convey
            // attribution.
            journal.commit(
                    "admitted",
                    0,
                    "coordinator",
                    "runtime",
                    support.mapper().toBytes(new State(runs, Map.of(), Map.of())));
            for (final var id : List.of("daily-run", "weekly-run", "manual-run", "no-pin", "mismatch", "missing")) {
                reports.publish(
                        id,
                        journal.snapshot().revision(),
                        new ReportService.Context(
                                "task",
                                id,
                                "original-invocation",
                                "original-attempt",
                                id.equals("mismatch") ? "different-revision" : "r1"),
                        id,
                        "Summary",
                        null,
                        html);
            }
            final var index = reports.browserIndex();
            final var knownOrder = List.of("weekly-run", "manual-run", "no-pin", "daily-run");
            assertEquals(
                    knownOrder,
                    index.stream()
                            .limit(4)
                            .map(ReportService.BrowserIndexEntry::title)
                            .toList());
            assertEquals(
                    knownOrder,
                    reports.listByRunStart("").stream()
                            .limit(4)
                            .map(ReportService.Reference::title)
                            .toList());
            final var byTitle = index.stream()
                    .collect(Collectors.toMap(ReportService.BrowserIndexEntry::title, Function.identity()));
            assertEquals(6, byTitle.size());
            assertEquals("daily", byTitle.get("daily-run").automationId());
            assertEquals("weekly", byTitle.get("weekly-run").automationId());
            assertEquals("scheduled", byTitle.get("daily-run").source());
            assertEquals(1000L, byTitle.get("daily-run").publishedAt());
            assertEquals(2000L, byTitle.get("daily-run").expiresAt());
            assertEquals("manual", byTitle.get("manual-run").source());
            assertNull(byTitle.get("manual-run").automationId());
            for (final var id : List.of("no-pin", "mismatch", "missing")) {
                assertNull(byTitle.get(id).source(), id);
                assertNull(byTitle.get(id).automationId(), id);
            }
            journal.commit("privacy", journal.snapshot().revision(), "run-privacy-fence", "weekly-run", new byte[] {1});
            final var fenced = reports.browserIndex();
            assertTrue(fenced.stream().noneMatch(entry -> "weekly".equals(entry.automationId())));
            assertEquals("manual-run", fenced.getFirst().title());
            support.clock().set(2000);
            assertTrue(reports.browserIndex().isEmpty());
        }
    }

    private Run indexRun(final String id, final String source, final Map<String, String> pins) {
        return new Run(
                id,
                new RunSpec(
                        "task",
                        "r1",
                        "cfg",
                        null,
                        Map.of(),
                        pins,
                        List.of(),
                        switch (id) {
                            case "weekly-run" -> "1970-01-01T00:00:04Z";
                            case "manual-run" -> "1970-01-01T00:00:03Z";
                            case "no-pin" -> "1970-01-01T00:00:02Z";
                            case "daily-run" -> "1970-01-01T00:00:01Z";
                            default -> "1970-01-01T00:01:00Z";
                        },
                        null,
                        null,
                        null),
                source,
                "opaque-occurrence",
                RunStatus.RUNNING,
                2,
                2,
                true,
                false,
                "new-attempt",
                null,
                0,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                null);
    }

    @Test
    void legacyMetadataMissingIdentityFieldsStillReadsButCannotReviveExpiredDefault(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var original = support.reports(directory.resolve("original"), ArtifactTestSupport.budget());
            final var report = original.publish("legacy", 0, context, "Title", "Summary", null, html);
            final var entry = support.journal().snapshot().entries().getFirst();
            final var envelope =
                    ByteBuffer.wrap(support.journal().readBlob(entry.digests().getFirst()));
            final var json = new byte[envelope.getInt()];
            envelope.get(json);
            final Map<?, ?> decoded = support.mapper().fromBytes(Map.class, json);
            final var metadata = new HashMap<String, Object>();
            decoded.forEach((key, value) -> metadata.put(key.toString(), value));
            metadata.remove("requestFingerprint");
            metadata.remove("expiresNoLaterThan");
            final var legacyJson = support.mapper().toBytes(metadata);
            final var legacyEnvelope = ByteBuffer.allocate(4 + legacyJson.length + envelope.remaining())
                    .putInt(legacyJson.length)
                    .put(legacyJson)
                    .put(envelope)
                    .array();
            final var journal = new BestieJournal(directory.resolve("legacy-journal"));
            journal.commit("legacy", 0, "report", report.reportId(), legacyEnvelope);
            final var ceiling = new AtomicReference<>(Duration.ofMillis(1000));
            final var legacy = new ReportService(
                    journal,
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                    ArtifactTestSupport.budget(),
                    directory.resolve("legacy-home"),
                    ceiling::get);
            support.clock().set(1050);
            assertEquals(
                    report,
                    legacy.recoverPublication("legacy", context, "Title", "Summary", null, html, Set.of(), 2000));
            assertThrows(
                    JournalException.class,
                    () -> legacy.recoverPublication(
                            "legacy", context, "Title", "Summary", Duration.ofMillis(1000), html, Set.of(), 2000));
            // Missing compatibility fields do not default to a fresh expiry or bypass current policy.
            ceiling.set(Duration.ofMillis(100));
            assertEquals(1100, legacy.receipt("legacy", context).expiresAt());
            support.clock().set(1100);
            assertThrows(
                    JournalException.class,
                    () -> legacy.recoverPublication("legacy", context, "Title", "Summary", null, html, Set.of(), 2000));
            support.clock().set(1000);
            ceiling.set(Duration.ofMillis(1000));
            final var restarted = new ReportService(
                    journal,
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                    ArtifactTestSupport.budget(),
                    directory.resolve("legacy-home"),
                    ceiling::get);
            assertThrows(
                    JournalException.class,
                    () -> restarted.recoverPublication(
                            "legacy", context, "Title", "Summary", null, html, Set.of(), 2000));
        }
    }

    @Test
    void requestIdentityUsesExactCallerDurationAndRawMetadataNotElapsedExpiry(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var duration = Duration.ofNanos(100_000_001);
            final var first =
                    reports.publishDependent("exact", 0, context, "Title", "Summary", duration, html, Set.of(), 2000);
            support.clock().set(1050);
            assertEquals(
                    first,
                    reports.recoverPublication("exact", context, "Title", "Summary", duration, html, Set.of(), 2000));
            for (final var changed : new Duration[] {null, Duration.ofMillis(100), Duration.ofMillis(101)}) {
                assertThrows(
                        JournalException.class,
                        () -> reports.recoverPublication(
                                "exact", context, "Title", "Summary", changed, html, Set.of(), 2000));
            }
            assertThrows(
                    JournalException.class,
                    () -> reports.recoverPublication(
                            "exact", context, "Title ", "Summary", duration, html, Set.of(), 2000));
            assertThrows(
                    JournalException.class,
                    () -> reports.recoverPublication(
                            "exact", context, "Title", "Summary ", duration, html, Set.of(), 2000));
            assertThrows(
                    JournalException.class,
                    () -> reports.recoverPublication(
                            "exact", context, "Title", "Summary", duration, new byte[] {1}, Set.of(), 2000));
            assertThrows(
                    JournalException.class,
                    () -> reports.recoverPublication(
                            "exact", context, "Title", "Summary", duration, html, Set.of("changed"), 2000));
            assertThrows(
                    JournalException.class,
                    () -> reports.recoverPublication(
                            "exact", context, "Title", "Summary", duration, html, Set.of(), 2001));
            assertEquals(1, support.journal().snapshot().revision());
            support.clock().set(1100);
            assertThrows(
                    JournalException.class,
                    () -> reports.recoverPublication(
                            "exact", context, "Title", "Summary", duration, html, Set.of(), 2000));
            support.clock().set(1000);
            final var restarted = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            assertThrows(
                    JournalException.class,
                    () -> restarted.recoverPublication(
                            "exact", context, "Title", "Summary", duration, html, Set.of(), 2000));
        }
    }

    @Test
    void currentOwnerCeilingAppliesToBytesAndReferencesAndCannotResurrectExpiredContent(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var ceiling = new AtomicReference<>(Duration.ofSeconds(1));
            final var service = new ReportService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                    ArtifactTestSupport.budget(),
                    directory.resolve("bestie"),
                    ceiling::get);
            final var report = service.publish("current-ceiling", 0, context, "Title", "Summary", null, html);
            assertEquals(2000, report.expiresAt());
            ceiling.set(Duration.ofMillis(100));
            assertEquals(1100, service.list().getFirst().expiresAt());
            assertEquals(1100, service.status(report.reportId()).expiresAt());
            final var content = service.readContent(report.reportId());
            assertEquals(1100, content.expiresAt());
            assertArrayEquals(service.content(report.reportId()), content.html());
            support.clock().set(1100);
            assertEquals(
                    "expired",
                    assertThrows(JournalException.class, () -> service.content(report.reportId()))
                            .code());
            ceiling.set(Duration.ofDays(1));
            support.clock().set(1000);
            assertThrows(JournalException.class, () -> service.content(report.reportId()));
            final var restarted = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            restarted.recover();
            assertThrows(JournalException.class, () -> restarted.content(report.reportId()));
        }
    }

    @Test
    void targetedReadRechecksExclusionsAfterResolvingTheReport(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var journal = support.journal();
            final var purge = new AtomicReference<Runnable>();
            final var reports = new ReportService(
                    journal,
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                    ArtifactTestSupport.budget(),
                    directory.resolve("bestie"),
                    () -> {
                        final var pending = purge.getAndSet(null);
                        if (pending != null) {
                            pending.run();
                        }
                        return Duration.ofSeconds(1);
                    });
            final var ref = reports.publish("target", 0, context, "Title", "Summary", null, html);
            final var state = journal.snapshot();
            final var entry = state.entries().getFirst();
            purge.set(() -> journal.purge("owner-purge", state.revision(), Set.copyOf(entry.digests())));
            assertEquals(
                    "revoked",
                    assertThrows(JournalException.class, () -> reports.readContent(ref.reportId()))
                            .code());
            final var status = reports.status(ref.reportId());
            assertEquals("deleted", status.status());
            assertNull(status.context());
            assertNull(status.title());
        }
    }

    @Test
    void unavailableCurrentRetentionFailsClosedBeforeDisclosureOrPublication(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var ceiling = new AtomicReference<>(Duration.ofSeconds(1));
            final var service = new ReportService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                    ArtifactTestSupport.budget(),
                    directory.resolve("bestie"),
                    () -> {
                        if (ceiling.get() == null) {
                            throw new IllegalStateException("Current owner configuration unavailable");
                        }
                        return ceiling.get();
                    });
            final var report = service.publish("valid", 0, context, "Title", "Summary", null, html);
            ceiling.set(null);
            final var before = support.journal().snapshot();
            assertThrows(IllegalStateException.class, () -> service.content(report.reportId()));
            assertThrows(IllegalStateException.class, service::list);
            assertThrows(
                    IllegalStateException.class,
                    () -> service.publish("unavailable", before.revision(), context, "Title", "Summary", null, html));
            assertEquals(before, support.journal().snapshot());
            ceiling.set(Duration.ofSeconds(1));
            assertTrue(service.content(report.reportId()).length > 0);
        }
    }

    @Test
    void routineProjectionRecoveryDoesNotRewriteUnchangedHtmlButRepairsModifiedCopies(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var home = directory.resolve("bestie");
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = reports.publish("stable-projection", 0, context, "Title", "Summary", null, html);
            final var path = home.resolve("reports/tasks/task/runs/run/" + report.reportId() + "/index.html");
            final var canonical = Files.readAllBytes(path);
            final var recordedTime = FileTime.fromMillis(500);
            Files.setLastModifiedTime(path, recordedTime);
            assertEquals(0, reports.retain());
            assertEquals(recordedTime, Files.getLastModifiedTime(path));
            assertArrayEquals(canonical, Files.readAllBytes(path));
            Files.writeString(path, "modified projection");
            assertEquals(0, reports.retain());
            assertArrayEquals(canonical, Files.readAllBytes(path));
        }
    }

    @Test
    void immutablePublicationRecoveryAndPurge(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var home = directory.resolve("bestie");
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = reports.publish("pub1", 0, context, "<untrusted>", "Summary", null, html);
            final var publicationRevision = support.journal().snapshot().revision();
            final var path = home.resolve("reports/tasks/task/runs/run/" + report.reportId() + "/index.html");
            assertTrue(Files.isRegularFile(path));
            assertEquals("<untrusted>", report.title()); // frontend must render text, never innerHTML
            assertTrue(new String(reports.content(report.reportId()), StandardCharsets.UTF_8)
                    .contains("Content-Security-Policy"));
            assertFalse(Files.readString(home.resolve("state/reports.json")).contains("untrusted"));
            assertEquals(
                    report.reportId(),
                    reports.publish("pub1", 0, context, "<untrusted>", "Summary", null, html)
                            .reportId());
            assertEquals(publicationRevision, support.journal().snapshot().revision());
            assertThrows(
                    JournalException.class,
                    () -> reports.publish("pub1", 0, context, "Changed", "Summary", null, html));
            final var restarted = support.reports(home, ArtifactTestSupport.budget());
            restarted.recover();
            assertArrayEquals(reports.content(report.reportId()), restarted.content(report.reportId()));
            restarted.remove("purge1", publicationRevision, report.reportId());
            assertFalse(Files.exists(path));
            assertEquals("deleted", restarted.list().getFirst().status());
            assertThrows(JournalException.class, () -> restarted.content(report.reportId()));
            // A lost owner response must not need a fresh revision or recreate controlled content.
            final var purgeRevision = support.journal().snapshot().revision();
            final var recovered = support.reports(home, ArtifactTestSupport.budget());
            recovered.recover();
            recovered.remove("purge1", publicationRevision, report.reportId());
            assertEquals(purgeRevision, support.journal().snapshot().revision());
            assertFalse(Files.exists(path));
            assertEquals("deleted", recovered.list().getFirst().status());
            assertThrows(JournalException.class, () -> recovered.content(report.reportId()));
            assertThrows(
                    JournalException.class,
                    () -> restarted.publish("pub1", 0, context, "<untrusted>", "Summary", null, html));
            assertTrue(support.journal().snapshot().entries().stream()
                    .noneMatch(e -> e.toString().contains("Milestone")));
        }
    }

    @Test
    void expiryOnAccessIsDurableAcrossClockRollbackAndRestart(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var home = directory.resolve("bestie");
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = reports.publish("pub", 0, context, "Title", "Summary", Duration.ofMillis(100), html);
            support.clock().set(1100);
            final var error = assertThrows(JournalException.class, () -> reports.content(report.reportId()));
            assertEquals("expired", error.code());
            support.clock().set(1001);
            final var restarted = support.reports(home, ArtifactTestSupport.budget());
            restarted.recover();
            assertThrows(JournalException.class, () -> restarted.content(report.reportId()));
            assertEquals("expired", restarted.list().getFirst().status());
        }
    }

    @Test
    void concurrentPublicationsUseJournalCasAndSharedReservations(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var barrier = new CountDownLatch(1);
            final var a = executor.submit(() -> {
                barrier.await();
                try {
                    reports.publish("a", 0, context, "A", "Summary", null, html);
                    return "ok";
                } catch (final JournalException error) {
                    return error.code();
                }
            });
            final var b = executor.submit(() -> {
                barrier.await();
                try {
                    reports.publish("b", 0, context, "B", "Summary", null, html);
                    return "ok";
                } catch (final JournalException error) {
                    return error.code();
                }
            });
            barrier.countDown();
            assertEquals(Set.of("ok", "stale-revision"), Set.of(a.get(), b.get()));
            assertEquals(1, reports.list().size());
        }
    }

    @Test
    void committedPublicationRecoversFromProjectionFailureAndInterruptedCopyDeletion(@TempDir final Path directory)
            throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var home = directory.resolve("bestie");
            final var files = new PrivateArtifacts(home);
            files.replace(Path.of("state", "placeholder"), new byte[0]);
            final var outside = Files.writeString(directory.resolve("outside"), "unrelated data");
            final var index = home.resolve("state/reports.json");
            Files.createSymbolicLink(index, outside);
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            assertThrows(
                    JournalException.class, () -> reports.publish("pub", 0, context, "Title", "Summary", null, html));
            assertEquals(1, support.journal().snapshot().revision());
            assertEquals("unrelated data", Files.readString(outside));
            support.clock().set(1050);
            assertThrows(
                    JournalException.class,
                    () -> reports.recoverPublication("pub", context, "Title", "Summary", null, html, Set.of()));
            final var receipt = reports.receipt("pub", context);
            assertNotNull(receipt);
            assertEquals(receipt, reports.receipt("pub", context));
            assertEquals(1, support.journal().snapshot().revision());
            assertTrue(Files.isSymbolicLink(index));
            Files.delete(index);
            final var recovered = reports.publish("pub", 0, context, "Title", "Summary", null, html);
            assertEquals(1, support.journal().snapshot().revision());
            final var projection = home.resolve("reports/tasks/task/runs/run/" + recovered.reportId() + "/index.html");
            assertTrue(Files.isRegularFile(projection));
            final var entry = support.journal().snapshot().entries().getFirst();
            support.journal().purge("interruptedPurge", 1, Set.copyOf(entry.digests()));
            assertTrue(Files.exists(projection)); // interruption before report-projection cleanup
            support.reports(home, ArtifactTestSupport.budget()).recover();
            assertFalse(Files.exists(projection));
            assertThrows(JournalException.class, () -> reports.content(recovered.reportId()));
            assertEquals("unrelated data", Files.readString(outside));
        }
    }

    @Test
    void rejectedReportsNeverCommitAndCannotBroadenRetention(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            assertThrows(
                    JournalException.class,
                    () -> reports.publish("tooLong", 0, context, "Title", "Summary", null, new byte[4097]));
            assertThrows(
                    JournalException.class,
                    () -> reports.publish("retention", 0, context, "Title", "Summary", Duration.ofDays(8), html));
            assertThrows(
                    JournalException.class,
                    () -> reports.publish("secret", 0, context, "owner-secret", "Summary", null, html));
            assertEquals(0, support.journal().snapshot().revision());
        }
    }
}
