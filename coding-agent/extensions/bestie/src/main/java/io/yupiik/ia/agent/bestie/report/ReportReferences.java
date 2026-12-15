/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.util.AbstractMap;
import java.util.List;
import java.util.Objects;

/** Journal-derived opaque publication bindings, independent of purgeable report labels and HTML. */
public final class ReportReferences {
    private final BestieJournal journal;
    private final JsonMapper mapper;

    public ReportReferences(final BestieJournal journal, final JsonMapper mapper) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
    }

    /** Reverse lookup uses accounting plus a real publication, never a display label or path. */
    public Publication publication(
            final ReportService reports, final String reportId, final long sequence, final long revision) {
        PrivateArtifacts.identifier(reportId);
        final var snapshot = journal.snapshot();
        if (snapshot.revision() != revision) {
            throw new BestieJournal.JournalException("stale-revision", "Report selection changed");
        }
        if (snapshot.entries().size() > 10000) {
            throw new BestieJournal.JournalException("capacity-exhausted", "Report lineage exceeds selection bound");
        }
        final var publications = snapshot.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals("report")
                        && e.entityId().equals(reportId))
                .toList();
        if (publications.size() != 1 || publications.getFirst().sequence() != sequence) {
            throw new BestieJournal.JournalException("stale-revision", "Exact report publication required");
        }
        final var entry = publications.getFirst();
        final var charges = snapshot.entries().stream()
                .filter(e ->
                        e.operation() == BestieJournal.Operation.PUT && e.kind().equals("run-report-budget"))
                .map(e -> new AbstractMap.SimpleImmutableEntry<>(
                        e,
                        mapper.fromBytes(
                                ReportRunBudget.Charge.class,
                                journal.readBlob(e.digests().getFirst()))))
                .filter(e -> reportId.equals(e.getValue().reportId()))
                .toList();
        if (charges.size() != 1
                || charges.getFirst().getKey().sequence() >= sequence
                || charges.getFirst().getValue().context() == null
                || !charges.getFirst()
                        .getKey()
                        .entityId()
                        .equals(charges.getFirst().getValue().context().runId())) {
            throw new BestieJournal.JournalException(
                    "reconciliation-required", "Report reservation lineage is ambiguous or missing");
        }
        final var context = charges.getFirst().getValue().context();
        // Available metadata is an additional corroboration, not authority to replace the reservation.
        if (entry.digests().stream().noneMatch(snapshot.exclusions()::contains)) {
            if (!context.equals(reports.publicationContext(reportId, sequence, revision))) {
                throw new BestieJournal.JournalException(
                        "reconciliation-required", "Report context disagrees with reservation");
            }
        }
        return new Publication(sequence, entry.transactionId(), entry.digests(), context);
    }

    @JsonModel
    public record Publication(long sequence, String transaction, List<String> digests, ReportService.Context context) {
        public Publication {
            digests = List.copyOf(digests);
        }
    }

    /** Only a report PUT plus its controller-issued reservation proves a run/publication binding.
     * Retains opaque references after content expiry/purge. Never scans outcome artifact strings.
     */
    public List<String> forRun(final String runId) {
        PrivateArtifacts.identifier(runId);
        final var snapshot = journal.snapshot();
        return snapshot.entries().stream()
                .filter(e -> e.operation() == BestieJournal.Operation.PUT
                        && e.kind().equals("run-report-budget")
                        && e.entityId().equals(runId))
                .map(e -> mapper.fromBytes(
                        ReportRunBudget.Charge.class,
                        journal.readBlob(e.digests().getFirst())))
                .filter(c -> c.context().runId().equals(runId))
                .map(ReportRunBudget.Charge::reportId)
                .filter(Objects::nonNull)
                .distinct()
                .filter(id -> snapshot.entries().stream()
                        .anyMatch(e -> e.operation() == BestieJournal.Operation.PUT
                                && e.kind().equals("report")
                                && e.entityId().equals(id)))
                .toList();
    }
}
