/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/** Owner-only report management. Preview content is isolated from the management projection. */
public final class BestieReportPage implements BestieManagement.Port {
    private final BestieManagement.Owner owner;
    private final BestieJournal journal;
    private final ReportService reports;
    private final ReportPrivacyService privacy;
    private final Function<String, ReportHttpService.Location> locations;

    public BestieReportPage(
            final BestieManagement.Owner owner,
            final BestieJournal journal,
            final ReportService reports,
            final ReportPrivacyService privacy,
            final Function<String, ReportHttpService.Location> locations) {
        this.owner = Objects.requireNonNull(owner);
        this.journal = Objects.requireNonNull(journal);
        this.reports = Objects.requireNonNull(reports);
        this.privacy = Objects.requireNonNull(privacy);
        this.locations = Objects.requireNonNull(locations);
    }

    Map<String, Object> preview(final BestieManagement.Owner caller, final String id, final boolean includeContent) {
        authorize(caller);
        if (includeContent) {
            final var content = reports.readContent(id);
            return Map.of("html", StaticReportSanitizer.forDelivery(content.html()), "expiresAt", content.expiresAt());
        }
        final var status = reports.status(id);
        if (!"published".equals(status.status())) {
            throw new BestieJournal.JournalException("expired", "Report content is no longer available");
        }
        return Map.of("status", status.status(), "expiresAt", status.expiresAt());
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner caller, final String target) {
        authorize(caller);
        // Listing enforces access-time expiry and can commit expiry exclusions. Capture revision afterwards.
        final var references = reports.listByRunStart(target);
        final var state = journal.snapshot();
        final var rows = references.stream()
                .filter(item -> "published".equals(item.status())
                        || privacy.status(item.reportId()).stream()
                                .anyMatch(progress -> "pending".equals(progress.status())))
                .map(item -> {
                    final var entry = publication(state, item.reportId());
                    final var fields = new LinkedHashMap<String, Object>();
                    fields.put("status", item.status());
                    fields.put("expiresAt", item.expiresAt());
                    fields.put("publishedAt", item.publishedAt());
                    fields.put("publishedBytes", item.publishedBytes());
                    if (item.context() != null) {
                        fields.put("taskId", item.context().taskId());
                        fields.put("runId", item.context().runId());
                    }
                    final var location = locations.apply(item.reportId());
                    final var serving = new LinkedHashMap<String, Object>();
                    final var bound = location != null && item.reportId().equals(location.reportId());
                    serving.put("reportId", bound ? location.reportId() : null);
                    serving.put("servingStatus", bound ? location.servingStatus() : "readiness-unknown");
                    // Only the existing explicitly started viewer can advertise readiness.
                    serving.put(
                            "viewerUrl",
                            bound
                                            && "published".equals(item.status())
                                            && "ready".equals(location.servingStatus())
                                            && exactUrl(location.viewerUrl(), item.reportId())
                                    ? location.viewerUrl()
                                    : null);
                    fields.put("location", serving);
                    final var purges = privacy.status(item.reportId());
                    fields.put(
                            "privacyPurgeStatus",
                            purges.isEmpty()
                                    ? "not-requested"
                                    : purges.getLast().status());
                    fields.put("privacyPurges", privacy.requests(item.reportId()));
                    fields.put(
                            "privacyPurgeLimits",
                            "PURGE fences the producing run, requests cancellation, and reconciles selected run,"
                                    + " report, inbox, owned task/child transcript and attempt staging copies. It does not"
                                    + " establish termination, memory zeroization or external erasure.");
                    return new BestieManagement.Row(
                            item.reportId(),
                            Long.toString(entry.sequence()),
                            "published".equals(item.status()) ? item.title() : "Pending privacy cleanup",
                            fields,
                            "published".equals(item.status())
                                    ? List.of(BestieManagement.Action.DELETE, BestieManagement.Action.PURGE)
                                    : purges.stream().anyMatch(p -> p.status().equals("pending"))
                                            ? List.of(BestieManagement.Action.PURGE)
                                            : List.of());
                })
                .toList();
        return completedFuture(new BestieManagement.View(
                "reports",
                Long.toString(state.revision()),
                "available",
                "Unverified task output. Delete removes journal-dependent content and report projections, not"
                        + " execution, delivery or learning receipts. PURGE includes the producing logical run and its"
                        + " selected controlled copies, not canonical input knowledge or unrelated runs. Retry uses the"
                        + " same request and original revisions; privacyPurges exposes participant debt. Viewer requires"
                        + " separate explicit enablement and pairing; navigation never starts it.",
                rows,
                List.of()));
    }

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner caller, final BestieManagement.Command command) {
        authorize(caller);
        if (!command.page().equals("reports")
                || !List.of(BestieManagement.Action.DELETE, BestieManagement.Action.PURGE)
                        .contains(command.action())
                || !command.input().isEmpty()
                || command.target().isEmpty()) {
            throw new IllegalArgumentException("Unsupported report command");
        }
        if (!command.consent()) {
            throw new SecurityException("Explicit report deletion consent required");
        }
        if (command.action() == BestieManagement.Action.PURGE) {
            final var progress = privacy.purge(
                    owner.id(),
                    command.requestId(),
                    command.target(),
                    Long.parseLong(command.expectedRevision()),
                    Long.parseLong(command.targetRevision()));
            return completedFuture(new BestieManagement.Result(
                    progress.status(),
                    "Selected controlled-copy purge " + progress.status()
                            + ". Cancellation is not termination. No memory zeroization or external erasure is"
                            + " asserted.",
                    Map.of(
                            "reportId",
                            command.target(),
                            "requestId",
                            command.requestId(),
                            "privacyPurge",
                            progress.status(),
                            "participants",
                            progress.participants(),
                            "termination",
                            "not-established",
                            "effects",
                            "unresolved")));
        }
        if (privacy.ownsRequest(owner.id(), command.requestId())) {
            throw new BestieJournal.JournalException("invalid-definition", "Report request already authorizes PURGE");
        }
        final var entry = publication(journal.snapshot(), command.target());
        if (!Long.toString(entry.sequence()).equals(command.targetRevision())) {
            throw new BestieJournal.JournalException("stale-revision", "Report publication revision changed");
        }
        final var expected = Long.parseLong(command.expectedRevision());
        // Persist only a non-content command fingerprint. Same owner/request identity cannot authorize
        // changed action, target, input or CAS fences. Admission is CAS checked before any destruction.
        // A lost acknowledgment resumes this already admitted command, not a newly authorized action.
        final var identity = hash(owner.id() + "\n" + command.requestId());
        final var fingerprint = hash(command.action() + "\n" + command.target() + "\n" + command.expectedRevision()
                + "\n" + command.targetRevision());
        journal.commit(
                hash("report-command\n" + identity),
                expected,
                "report-owner-receipt",
                identity,
                fingerprint.getBytes(UTF_8));
        reports.remove(hash("report-delete:" + identity), journal.snapshot().revision(), command.target());
        return completedFuture(new BestieManagement.Result(
                "deleted",
                "Report and journal-dependent bytes and report projections deleted. Execution, delivery and"
                        + " learning are independent; deletion is not termination. External copies are not"
                        + " erased.",
                Map.of(
                        "reportId",
                        command.target(),
                        "requestId",
                        command.requestId(),
                        "reportContent",
                        "deleted",
                        "privacyPurge",
                        "not-requested",
                        "termination",
                        "not-established")));
    }

    private void authorize(final BestieManagement.Owner caller) {
        if (!owner.equals(caller)) {
            throw new SecurityException("Report owner authority required");
        }
    }

    private boolean exactUrl(final String value, final String reportId) {
        if (value == null) {
            return false;
        }
        try {
            final var url = URI.create(value);
            return "http".equals(url.getScheme())
                    && Set.of("127.0.0.1", "[::1]", "::1", "localhost").contains(url.getHost())
                    && url.getPort() > 0
                    && url.getPort() <= 65535
                    && url.getRawPath().equals("/reports/" + reportId)
                    && url.getRawUserInfo() == null
                    && url.getRawQuery() == null
                    && url.getRawFragment() == null;
        } catch (final IllegalArgumentException malformed) {
            return false;
        }
    }

    private BestieJournal.Entry publication(final BestieJournal.Snapshot state, final String reportId) {
        return state.entries().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT
                        && entry.kind().equals("report")
                        && entry.entityId().equals(reportId))
                .findFirst()
                .orElseThrow(() -> new BestieJournal.JournalException("not-found", "Report not found"));
    }

    private String hash(final String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
