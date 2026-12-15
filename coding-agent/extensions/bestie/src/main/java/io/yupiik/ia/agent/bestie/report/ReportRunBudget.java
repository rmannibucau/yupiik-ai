/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition.Reports.Stylesheet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Report slice of the logical-run ledger, using the coordinator's SAME journal and admission authority.
 * Every processing attempt is charged durably. Rejection, cancellation, deletion and uncertain writes
 * never refund bytes/counts. No worker strings are accepted as publication references.
 */
public final class ReportRunBudget implements ReportService.Budget {
    private static final String KIND = "run-report-budget";
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Clock clock;
    private final AdmissionAuthority authority;
    private final BooleanSupplier enabled;
    private final ReportService.Policy policy;

    public ReportRunBudget(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final AdmissionAuthority authority,
            final BooleanSupplier enabled,
            final ReportService.Policy policy) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.authority = Objects.requireNonNull(authority);
        this.enabled = Objects.requireNonNull(enabled);
        this.policy = Objects.requireNonNull(policy);
    }

    /** Trusted controller derives all context fields from the admitted run, including exact generation. */
    public ReportService.Context context(final String runId, final long generation) {
        PrivateArtifacts.identifier(runId);
        final var run =
                new CoordinatorRecords(journal, mapper).read().state().runs().get(runId);
        require(run != null, "not-found", "Admitted run not found");
        require(run.generation() == generation, "stale-revision", "Report generation changed");
        final var context = new ReportService.Context(
                run.spec().taskId(),
                run.id(),
                invocation(run),
                run.attempt(),
                run.spec().taskRevision());
        // Check the run and its generation from the same observation. Ledger, authority and
        // subsequent publication checks are still fresh; no observation is cached across calls.
        admitted(context, run);
        return context;
    }

    @Override
    public void validate(final ReportService.Context context) {
        admitted(context);
    }

    @Override
    public void validatePublication(
            final ReportService.Context context, final long rawBytes, final Duration retention) {
        final var reports = admitted(context).spec().task().reports();
        require(
                reports.maxReportBytes() == null || rawBytes <= reports.maxReportBytes(),
                "report-too-large",
                "Report exceeds the admitted task byte ceiling");
        require(
                reports.retention() == null || retention.compareTo(Duration.parse(reports.retention())) <= 0,
                "invalid-definition",
                "Report exceeds the admitted task retention ceiling");
    }

    @Override
    public Map<String, Stylesheet> stylesheets(final ReportService.Context context) {
        return admitted(context).spec().task().reports().stylesheets();
    }

    private Run admitted(final ReportService.Context context) {
        final var run =
                new CoordinatorRecords(journal, mapper).read().state().runs().get(context.runId());
        return admitted(context, run);
    }

    private Run admitted(final ReportService.Context context, final Run run) {
        ReportRevocation.require(run != null, ReportRevocation.Reason.RUN_UNAVAILABLE);
        ReportRevocation.require(enabled.getAsBoolean(), ReportRevocation.Reason.REPORTS_DISABLED);
        ReportRevocation.require(
                run.spec().task() != null
                        && run.spec().task().reports() != null
                        && Boolean.TRUE.equals(run.spec().task().reports().enabled()),
                ReportRevocation.Reason.TASK_REPORTS_DISABLED);
        ReportRevocation.require(
                run.spec().taskId().equals(context.taskId())
                        && run.spec().taskRevision().equals(context.definitionRevision())
                        && invocation(run).equals(context.invocationId())
                        && Objects.equals(run.attempt(), context.attemptId()),
                ReportRevocation.Reason.ATTEMPT_MISMATCH);
        ReportRevocation.require(
                !run.cancelRequested() && run.claimsHeld() && run.status() == RunStatus.RUNNING,
                ReportRevocation.Reason.RUN_FENCED);
        final var now = clock.instant();
        require(!now.isBefore(Instant.parse(run.spec().admittedAt())), "expired", "Report clock predates admission");
        require(
                run.leaseUntil() != null && now.isBefore(Instant.parse(run.leaseUntil())),
                "expired",
                "Report control lease ended");
        require(
                run.invocationDeadline() != null && now.isBefore(Instant.parse(run.invocationDeadline())),
                "expired",
                "Report invocation ended");
        require(now.isBefore(Instant.parse(run.spec().budget().expiresAt())), "expired", "Report run lifetime ended");
        final var ledger = new RunBudgetLedger(journal, clock).state(run.id());
        require(
                ledger != null
                        && ledger.limits().equals(run.spec().budget())
                        && ledger.invocations() == run.invocation(),
                "not-ready",
                "Admitted invocation ledger is unavailable");
        authority.revalidate(run.spec());
        return run;
    }

    @Override
    public ReportService.Reservation reserve(final ReportService.Context context, final long bytes, final int reports) {
        return reserve(context, bytes, reports, null, journal.snapshot().revision());
    }

    @Override
    public ReportService.Reservation reservePublication(
            final ReportService.Context context, final long bytes, final String reportId, final long expectedRevision) {
        PrivateArtifacts.identifier(reportId);
        return reserve(context, bytes, 1, reportId, expectedRevision);
    }

    private ReportService.Reservation reserve(
            final ReportService.Context context,
            final long bytes,
            final int reports,
            final String reportId,
            final long expectedRevision) {
        require(bytes > 0 && reports >= 0 && reports <= 1, "invalid-definition", "Invalid report reservation");
        // Read the fence BEFORE admission checks: a cancellation/purge/config update racing validation
        // must make this CAS fail, not silently become the publication's new expected revision.
        final var snapshot = journal.snapshot();
        require(snapshot.revision() == expectedRevision, "stale-revision", "Report reservation state changed");
        final var run = admitted(context);
        final var reservations = snapshot.entries().stream()
                .filter(e -> e.kind().equals(KIND))
                .map(e -> mapper.fromBytes(
                        Charge.class, journal.readBlob(e.digests().getFirst())))
                .filter(c -> c.context().runId().equals(context.runId()))
                .toList();
        final var limit = run.spec().task().limits().maxArtifactBytes();
        require(
                limit != null
                        && bytes <= limit
                        && reservations.stream().mapToLong(Charge::bytes).sum() <= limit - bytes,
                "budget-exhausted",
                "Cumulative run artifact byte budget exhausted");
        require(
                reservations.stream().mapToLong(Charge::reports).sum() + reports <= policy.maxReportsPerRun(),
                "budget-exhausted",
                "Cumulative run report count exhausted");
        require(
                snapshot.entries().stream().filter(e -> e.kind().equals(KIND)).count() < 10000,
                "capacity-exhausted",
                "Report accounting receipt ceiling reached");
        final var charge = new Charge(context, bytes, reports, reportId);
        final var receipt = journal.commit(
                UUID.randomUUID().toString(), snapshot.revision(), KIND, context.runId(), mapper.toBytes(charge));
        return new ReportService.Reservation() {
            @Override
            public long publicationRevision(final long expectedRevision) {
                return receipt.sequence();
            }

            @Override
            public void committed(final String id, final long publishedBytes) {
                require(
                        Objects.equals(reportId, id) && publishedBytes >= 0 && publishedBytes <= bytes,
                        "reconciliation-required",
                        "Published report exceeds its reservation");
            }

            @Override
            public void close() {
                // Deliberately retain the entire durable envelope, including uncertain writes.
            }
        };
    }

    /** Opaque committed references for inbox delivery; survives report-content expiry/purge. */
    public List<String> references(final String runId) {
        return new ReportReferences(journal, mapper).forRun(runId);
    }

    private static String invocation(final Run run) {
        return "g" + run.generation() + "-i" + run.invocation();
    }

    private static void require(final boolean condition, final String code, final String message) {
        if (!condition) {
            throw new BestieJournal.JournalException(code, message);
        }
    }

    /** Safety accounting contains only opaque identity and consumption, never report prose/HTML. */
    @JsonModel
    public record Charge(ReportService.Context context, long bytes, int reports, String reportId) {}
}
