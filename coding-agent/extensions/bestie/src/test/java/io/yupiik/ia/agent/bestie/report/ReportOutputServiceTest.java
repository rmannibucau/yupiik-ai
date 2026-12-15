/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportOutputServiceTest {
    @Test
    void publishesPrivateRepositoryLabelAndCanonicalPullRequestLink(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var budget = ledger(new AtomicLong(), new AtomicBoolean());
            final var reports = support.reports(directory.resolve("bestie"), budget);
            final var output = new ReportOutputService(reports, budget, support.clock());
            final var context = new ReportService.Context("task", "run", "inv", "attempt", "v1");
            final var limits = new ReportOutputService.OutputContext(
                    true, "/reports", ReportService.MEDIA_TYPE, 4096, 16384, 5, 2000, null, "http-disabled");
            try (final var attempt = output.admit(context, directory.resolve("stage"), limits)) {
                final var stage = attempt.write("result.html", """
                        <p>acme/demo.repo</p>
                        <a href="https://github.com/acme/demo.repo/pull/42">Review PR</a>
                        """.getBytes(StandardCharsets.UTF_8));
                final var receipt =
                        attempt.publish("publication", 0, stage.id(), "Pull request review", "1 item", null);
                final var html = new String(reports.content(receipt.reportId()), StandardCharsets.UTF_8);
                assertTrue(html.contains("<p>acme/demo.repo</p>"));
                assertTrue(html.contains("href=\"https://github.com/acme/demo.repo/pull/42\""));
                assertEquals("1 item", receipt.summary());
            }
        }
    }

    @Test
    void absoluteAdmissionSurvivesClockAdvanceInsidePublicationAndElapsedDefaultReplay(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var reserved = new AtomicLong();
            final var base = ledger(reserved, new AtomicBoolean());
            final var budget = new ReportService.Budget() {
                @Override
                public void validate(final ReportService.Context context) {
                    base.validate(context);
                }

                @Override
                public void validatePublication(
                        final ReportService.Context context, final long bytes, final Duration retention) {
                    base.validate(context);
                    assertTrue(
                            retention.compareTo(Duration.ofMillis(1000)) <= 0,
                            "Implicit owner default must be bounded by task admission for budget validation");
                }

                @Override
                public ReportService.Reservation reserve(
                        final ReportService.Context context, final long bytes, final int count) {
                    if (count == 1) {
                        // The output adapter has already checked admission, but the service has
                        // not computed the committed timestamp yet.
                        support.clock().set(1100);
                    }
                    return base.reserve(context, bytes, count);
                }
            };
            final var reports = new ReportService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    new ReportService.Policy(4096, 5, 1048576, 20, 10000, "v1"),
                    budget,
                    directory.resolve("bestie"));
            final var output = new ReportOutputService(reports, budget, support.clock());
            final var context = new ReportService.Context("task", "run", "inv", "attempt", "v1");
            final var limits = new ReportOutputService.OutputContext(
                    true, "/reports", ReportService.MEDIA_TYPE, 4096, 16384, 5, 2000, null, "http-disabled");
            final var html = "<p>Result</p>".getBytes(StandardCharsets.UTF_8);
            try (final var attempt = output.admit(context, directory.resolve("stage"), limits)) {
                final var stage = attempt.write("result.html", html);
                final var first = attempt.publish("default", 0, stage.id(), "Title", "Summary", null);
                assertEquals(1100, first.publishedAt());
                assertEquals(2000, first.expiresAt());
                support.clock().set(1500);
                assertEquals(first, attempt.publish("default", 0, stage.id(), "Title", "Summary", null));
                assertEquals(1, support.journal().snapshot().revision());
                assertThrows(
                        JournalException.class,
                        () -> attempt.publish("default", 0, stage.id(), "Title", "Summary", Duration.ofMillis(900)));
            }
            // New controller capability, same pinned output context and no old staging reference.
            final var restarted = new ReportOutputService(
                    support.reports(directory.resolve("bestie"), budget), budget, support.clock());
            try (final var attempt = restarted.admit(context, directory.resolve("new-stage"), limits)) {
                final var recovered = attempt.recoverPublication("default", "Title", "Summary", null, html);
                assertEquals(2000, recovered.expiresAt());
                assertEquals(1, support.journal().snapshot().revision());
                support.clock().set(2000);
                assertThrows(
                        JournalException.class,
                        () -> attempt.recoverPublication("default", "Title", "Summary", null, html));
                support.clock().set(1500);
                assertThrows(
                        JournalException.class,
                        () -> attempt.recoverPublication("default", "Title", "Summary", null, html));
            }
        }
    }

    @Test
    void isolatedAttemptReferencesBoundedWritePublicationAndCleanup(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var ledger = ledger(new AtomicLong(), new AtomicBoolean());
            final var reports = support.reports(directory.resolve("bestie"), ledger);
            final var output = new ReportOutputService(reports, ledger, support.clock());
            final var context = new ReportService.Context("task", "run", "inv", "attempt", "v1");
            final var limits = new ReportOutputService.OutputContext(
                    true,
                    "/runtime-owned/reports",
                    ReportService.MEDIA_TYPE,
                    4096,
                    16384,
                    5,
                    2000,
                    null,
                    "http-disabled");
            final var staging = directory.resolve("stage1");
            final var first = output.admit(context, staging, limits);
            try (first;
                    final var second = output.admit(
                            new ReportService.Context("task", "run", "inv", "attempt2", "v1"),
                            directory.resolve("stage2"),
                            limits)) {
                final var html = "<html><body>Milestone</body></html>".getBytes(StandardCharsets.UTF_8);
                final var ref = first.write("result.html", html);
                assertThrows(
                        JournalException.class,
                        () -> second.publish("crossAttempt", 0, ref.id(), "Title", "Summary", null));
                assertThrows(JournalException.class, () -> first.write("../escape.html", html));
                assertThrows(JournalException.class, () -> first.write("result.html", new byte[4097]));
                assertThrows(
                        JournalException.class,
                        () -> first.publish("wide", 0, ref.id(), "Title", "Summary", Duration.ofDays(7)));
                final var report = first.publish("publication", 0, ref.id(), "Title", "Summary", null);
                assertEquals(2000, report.expiresAt());
                support.clock().set(1001);
                assertEquals(
                        report.reportId(),
                        first.publish("publication", 0, ref.id(), "Title", "Summary", null)
                                .reportId());
                final var replaced = first.write("result.html", html);
                assertNotEquals(ref.id(), replaced.id());
                assertThrows(
                        JournalException.class,
                        () -> first.publish("staleStage", 1, ref.id(), "Title", "Summary", null));
            }
            try (final var files = Files.list(staging)) {
                assertEquals(0, files.count());
            }
            assertThrows(JournalException.class, () -> first.write("late.html", new byte[0]));
        }
    }

    @Test
    void reservationsAreCumulativeAndRevokedAttemptsCannotWrite(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var bytes = new AtomicLong();
            final var revoked = new AtomicBoolean();
            final var ledger = ledger(bytes, revoked);
            final var reports = support.reports(directory.resolve("bestie"), ledger);
            final var output = new ReportOutputService(reports, ledger, support.clock());
            try (final var attempt = output.admit(
                    new ReportService.Context("task", "run", "inv", "attempt", "v1"),
                    directory.resolve("stage"),
                    new ReportOutputService.OutputContext(
                            true,
                            "/actual/reports",
                            ReportService.MEDIA_TYPE,
                            4096,
                            16384,
                            5,
                            2000,
                            null,
                            "http-disabled"))) {
                attempt.write("one.html", new byte[4000]);
                assertEquals(4000, bytes.get());
                assertThrows(JournalException.class, () -> attempt.write("two.html", new byte[4000]));
                revoked.set(true);
                assertThrows(JournalException.class, () -> attempt.write("three.html", new byte[1]));
            }
            assertEquals(0, bytes.get());
        }
    }

    private ReportService.Budget ledger(final AtomicLong reservedBytes, final AtomicBoolean revoked) {
        return new ReportService.Budget() {
            @Override
            public void validate(final ReportService.Context context) {
                if (revoked.get()) {
                    throw new JournalException("revoked", "Attempt fenced");
                }
            }

            @Override
            public ReportService.Reservation reserve(
                    final ReportService.Context context, final long bytes, final int count) {
                if (reservedBytes.addAndGet(bytes) > 7000) {
                    reservedBytes.addAndGet(-bytes);
                    throw new JournalException("capacity-exhausted", "Shared artifact budget exhausted");
                }
                return new ReportService.Reservation() {
                    private boolean closed;

                    @Override
                    public void committed(final String id, final long size) {}

                    @Override
                    public void close() {
                        if (!closed) {
                            closed = true;
                            reservedBytes.addAndGet(-bytes);
                        }
                    }
                };
            }
        };
    }
}
