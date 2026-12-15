/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Joins existing read projections, not a second controller or a process/termination authority. */
public final class BestieActivityPage implements BestieManagement.Port {
    private static final List<String> FIELDS = List.of(
            "taskId",
            "status",
            "generation",
            "invocation",
            "claimsHeld",
            "cancelRequested",
            "admittedAt",
            "expiresAt",
            "nextEligible",
            "reason",
            "budgetDenial");
    private final BestieManagement.Port observations;
    private final BestieManagement.Port runs;
    private final io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory history;

    public BestieActivityPage(final BestieManagement.Port observations, final BestieManagement.Port runs) {
        this(observations, runs, null);
    }

    public BestieActivityPage(
            final BestieManagement.Port observations,
            final BestieManagement.Port runs,
            final io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory history) {
        this.observations = observations;
        this.runs = runs;
        this.history = history;
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner owner, final String target) {
        return observations.read(owner, target).thenCompose(view -> {
            final CompletionStage<BestieManagement.View> records;
            try {
                records = runs.read(owner, "");
            } catch (final RuntimeException unavailable) {
                return CompletableFuture.completedFuture(join(view, null));
            }
            return records.handle((work, failure) -> join(view, failure == null ? work : null));
        });
    }

    private BestieManagement.View join(final BestieManagement.View view, final BestieManagement.View work) {
        final var denials = history == null ? null : history.recent();
        final var rows = view.rows().stream()
                .map(row -> {
                    if (!row.id().equals("activity")) {
                        return row;
                    }
                    final var fields = new LinkedHashMap<>(row.fields());
                    if (denials != null) {
                        fields.put("budgetDenialsStatus", denials.status());
                        fields.put("budgetDenials", denials.receipts());
                    }
                    fields.put("runRecordsStatus", work == null ? "unavailable" : work.status());
                    fields.put("runRecordsRevision", work == null ? null : work.revision());
                    fields.put(
                            "runRecords",
                            work == null
                                    ? List.of()
                                    : work.rows().stream()
                                            .limit(1000)
                                            .map(run -> {
                                                final var record = new LinkedHashMap<String, Object>();
                                                record.put("runId", run.id());
                                                record.put("ownerCorrelation", BestieEvents.id(run.id()));
                                                record.put("targetRevision", run.revision());
                                                record.put("quality", "last-recorded");
                                                record.put("observedAt", null);
                                                record.put("heartbeatAt", null);
                                                record.put("route", null);
                                                record.put("limits", null);
                                                FIELDS.forEach(key -> record.put(
                                                        key, run.fields().get(key)));
                                                return record;
                                            })
                                            .toList());
                    return new BestieManagement.Row(row.id(), row.revision(), row.title(), fields, List.of());
                })
                .toList();
        return new BestieManagement.View(
                view.page(),
                view.revision(),
                view.status(),
                view.message()
                        + " Run records are separately revisioned, bounded committed observations, not live workers."
                        + " Waiting retains claims but is not an active worker slot. Inspect Runs for current"
                        + " owner-checked controls.",
                rows,
                List.of());
    }

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner owner, final BestieManagement.Command command) {
        return observations.mutate(owner, command);
    }
}
