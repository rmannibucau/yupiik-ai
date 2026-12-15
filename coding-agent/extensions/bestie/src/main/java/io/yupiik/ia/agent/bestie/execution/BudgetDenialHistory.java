/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Bounded, read-only projection of controller denials, independent of remaining accounting. */
public record BudgetDenialHistory(BestieJournal journal, JsonMapper mapper) {
    private static final String KIND = "run-budget-denial";
    private static final int LIMIT = 20;

    public void record(final String transaction, final Receipt receipt) {
        final var bytes = mapper.toBytes(receipt);
        for (int attempt = 0; attempt < 4; attempt++) {
            final var snapshot = journal.snapshot();
            if (snapshot.entries().stream()
                    .anyMatch(entry -> transaction.equals(entry.transactionId())
                            || privacyFence(entry) && receipt.runId().equals(entry.entityId()))) {
                return;
            }
            try {
                journal.commit(transaction, snapshot.revision(), KIND, receipt.runId(), bytes);
                return;
            } catch (final BestieJournal.JournalException failure) {
                if (!"stale-revision".equals(failure.code())) {
                    throw failure;
                }
            }
        }
    }

    public Observation recent() {
        try {
            return new Observation("last-recorded", journal.inspect(inspection -> read(inspection, null)));
        } catch (final RuntimeException unavailable) {
            return new Observation("unavailable", List.of());
        }
    }

    public List<Receipt> read(final BestieJournal.Inspection inspection, final String runId) {
        final var snapshot = inspection.snapshot();
        final var fenced = new HashSet<String>();
        for (final var entry : snapshot.entries()) {
            if (privacyFence(entry)) {
                fenced.add(entry.entityId());
            }
        }
        final var result = new ArrayList<Receipt>();
        for (final var entry : snapshot.entries().reversed()) {
            if (entry.operation() != BestieJournal.Operation.PUT
                    || !KIND.equals(entry.kind())
                    || (runId != null && !runId.equals(entry.entityId()))
                    || fenced.contains(entry.entityId())
                    || snapshot.exclusions().contains(entry.digests().getFirst())) {
                continue;
            }
            final var receipt = mapper.fromBytes(
                    Receipt.class, inspection.readBlob(entry.digests().getFirst()));
            if (!entry.entityId().equals(receipt.runId())) {
                throw new IllegalStateException("Budget denial identity mismatch");
            }
            result.add(receipt);
            if (result.size() == LIMIT) {
                break;
            }
        }
        return List.copyOf(result);
    }

    private static boolean privacyFence(final BestieJournal.Entry entry) {
        return entry.operation() == BestieJournal.Operation.PUT && "run-privacy-fence".equals(entry.kind());
    }

    public record Observation(String status, List<Receipt> receipts) {}

    @JsonModel
    public record Receipt(
            String runId,
            String taskId,
            long generation,
            String observedAt,
            String limit,
            Long used,
            Long cap,
            Long requested,
            String currency) {}
}
