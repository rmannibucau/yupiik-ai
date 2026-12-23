/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Observation;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.util.List;

/** Shared read-only run inspection. Does not acquire ownership, attach workers or evaluate schedules. */
@ApplicationScoped
public class BestieRuns {
    private final CoordinatorRecords records;

    /** Fusion's lazy subclass delegates operations to the fully injected service instance. */
    protected BestieRuns() {
        this.records = null;
    }

    public BestieRuns(final BestieJournal journal, final JsonMapper mapper) {
        this.records = new CoordinatorRecords(journal, mapper);
    }

    public Observation recentRuns(final String target, final int limit) {
        return records.observeRuns(target, limit);
    }

    public Observation latestRunForTask(final String taskId) {
        return records.latestRunForTask(taskId);
    }

    public Observation runsByLogCorrelation(final String correlationId) {
        return records.runsByLogCorrelation(correlationId);
    }

    public Observation snapshot() {
        return records.observe();
    }

    public Observation inspectRuns() {
        return records.inspectRuns();
    }

    /** Counts are last-recorded, never heartbeat/readiness evidence. No commit timestamp is available. */
    public BestieActivity.Work activity() {
        final var snapshot = snapshot();
        return counts(
                snapshot.recorded(),
                snapshot.runs().stream().map(run -> run.status()).toList());
    }

    /** Activity cannot repair interrupted journals or complete pending deletion merely by observing work. */
    public BestieActivity.Work inspectActivity() {
        final var statuses = records.inspectStatuses();
        return counts(statuses.recorded(), statuses.values());
    }

    private BestieActivity.Work counts(final boolean recorded, final List<RunStatus> statuses) {
        if (!recorded) {
            return BestieActivity.Work.unavailable();
        }
        return new BestieActivity.Work(
                "last-recorded",
                null,
                statuses.stream().filter(RunStatus::active).count(),
                statuses.stream().filter(status -> status == RunStatus.QUEUED).count(),
                statuses.stream().filter(status -> status == RunStatus.WAITING).count(),
                statuses.stream().filter(status -> status == RunStatus.BLOCKED).count(),
                statuses.stream()
                        .filter(status -> status == RunStatus.RECONCILIATION_REQUIRED)
                        .count());
    }
}
