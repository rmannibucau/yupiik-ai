/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Trusted owner/controller boundary. Callers hold exclusive controller home ownership and authenticate
 * the owner before invoking; never expose this as a worker tool or accept a worker-selected host path.
 * The existing worker intentionally cannot publish reports. No model, scheduler or listener is activated.
 */
public final class ReportController {
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final ReportRunBudget budget;
    private final ReportService reports;

    public ReportController(
            final BestieJournal journal,
            final JsonMapper mapper,
            final ReportRunBudget budget,
            final ReportService reports) {
        this.journal = Objects.requireNonNull(journal);
        this.mapper = Objects.requireNonNull(mapper);
        this.budget = Objects.requireNonNull(budget);
        this.reports = Objects.requireNonNull(reports);
    }

    /** Explicit private-owner bytes, not a filename, URI, worker artifact string or success claim. */
    public ReportService.Reference publishOwned(
            final BestieManagement.Owner owner,
            final String transactionId,
            final long expectedRevision,
            final String runId,
            final long generation,
            final String title,
            final String summary,
            final Duration shorterRetention,
            final byte[] ownedBytes) {
        Objects.requireNonNull(owner, "Authenticated private owner is required");
        final var context = budget.context(runId, generation);
        final var loaded = new CoordinatorRecords(journal, mapper).read();
        final var taskRetention =
                loaded.state().runs().get(runId).spec().task().reports().retention();
        final var retention =
                shorterRetention == null && taskRetention != null ? Duration.parse(taskRetention) : shorterRetention;
        return reports.publish(transactionId, expectedRevision, context, title, summary, retention, ownedBytes);
    }

    /** Shared metadata source for authenticated management; no second report inventory. */
    public List<ReportService.Reference> list(final BestieManagement.Owner owner) {
        Objects.requireNonNull(owner, "Authenticated private owner is required");
        return reports.list();
    }

    /** For the explicit run-to-inbox delivery adapter, not outcome artifact strings. */
    public List<String> inboxReferences(final String runId) {
        return budget.references(runId);
    }
}
