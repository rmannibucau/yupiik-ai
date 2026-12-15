/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.observability;

import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import java.time.Instant;

/** Content-free, best-effort facts, never admission, accounting or workload-termination authority. */
public sealed interface BestieObservation {
    /** Retained admitted-plan metadata and actual authenticated control receipt time only.
     * IDs are SHA-256 correlations. Null heartbeat is unknown, never a stage-derived heartbeat.
     */
    record WorkerOwnerObserved(
            String runId,
            String workerId,
            long generation,
            int invocation,
            Instant observedAt,
            Instant heartbeatAt,
            RunStatus stage,
            boolean cancellationRequested,
            String provider,
            String model,
            Integer contextTokenLimit,
            Integer outputTokenLimit,
            Integer maxTurns)
            implements BestieObservation {}

    /** IDs are hashed before publication, not arbitrary task names, paths or worker text. */
    record RunChanged(
            String runId,
            String taskId,
            String workerId,
            long generation,
            int invocation,
            RunStatus previous,
            RunStatus status,
            boolean cancellationRequested)
            implements BestieObservation {}

    enum BudgetStage {
        RESERVED,
        SETTLED,
        UNCERTAIN
    }

    /** RESERVED/UNCERTAIN are envelopes, NOT consumption. Only SETTLED is qualified usage.
     * revision is the owner-observed journal revision after commit, not an accounting authority.
     * Repeated reads/replays emit nothing.
     */
    record BudgetChanged(
            String runId, String operationId, long revision, BudgetStage stage, long inputTokens, long outputTokens)
            implements BestieObservation {}

    /** A delivery attempt, not an acknowledgment or proof that a user read the result. */
    record DeliveryObserved(String runId, BestieRunDelivery.Status status) implements BestieObservation {}

    /** Authenticated resource-scope receipt only, NOT proof that the whole workload terminated. */
    record WorkerSessionClosed(String runId, String workerId, long generation, String sessionId)
            implements BestieObservation {}
}
