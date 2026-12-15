/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Objects;

/**
 * Content-free last-recorded tick metadata, never live backlog or admission authority.
 * Counts cover only the discovered, successfully chunked work and the actual prepare scan.
 * Uninspected chunks can already be assessed; they are NOT a pending-work count.
 * Staged and newly assessed counts are cumulative tick progress, not live staging debt.
 * Activity can decode KIND/ENTITY_ID from its existing coherent KnowledgeRecords read view.
 * Missing, excluded or unreadable records mean unknown, never zero or fallback to an older sample.
 * confirmedUnassessedChunks is a selection-time lower bound in inspected work, not the remaining
 * backlog after execution. savedResponseChunks and reconciliationRequiredChunks are subsets of it.
 * Global backlog and capacityBlocked must remain unknown: reaching the selection limit does not
 * prove the uninspected work needs assessment, and preparation failures do not prove capacity loss.
 * Journal changes (including the existing staging cleanup) conservatively stale revision evidence;
 * callers may still display the sample explicitly as last-recorded, never as current source state.
 */
@JsonModel
public record BestieLearningObservation(
        long sampledAtEpochMilli,
        long sampledRevision,
        long recordedRevision,
        long staleAfterEpochMilli,
        String authorizationRevision,
        String phase,
        int discoveredSources,
        int discoveryIssues,
        int chunkingFailures,
        int boundedChunks,
        int inspectedChunks,
        int assessedChunks,
        int confirmedUnassessedChunks,
        int savedResponseChunks,
        int reconciliationRequiredChunks,
        int selectionLimit,
        int selectedChunks,
        int uninspectedChunks,
        int stagedChunks,
        int newlyAssessedChunks,
        int dispatchedRequests,
        int preparationFailures,
        int stagingFailures,
        String capacityReason) {
    public static final String KIND = "learner-observation";
    public static final String ENTITY_ID = "last-tick";

    /** Even a non-stale sample does not prove that source bytes or current capacity are unchanged. */
    public boolean stale(final long now, final long currentRevision, final String currentAuthorizationRevision) {
        return now < sampledAtEpochMilli
                || now >= staleAfterEpochMilli
                || currentRevision != recordedRevision
                || !Objects.equals(authorizationRevision, currentAuthorizationRevision);
    }
}
