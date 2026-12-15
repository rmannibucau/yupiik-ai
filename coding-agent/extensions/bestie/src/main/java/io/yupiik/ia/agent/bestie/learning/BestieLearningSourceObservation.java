/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Bounded last-recorded evidence, not live source state, backlog, retention or admission authority.
 * Each item describes one observed source chunk (assessmentKey), not completion of the whole source.
 * contentRevision is the existing chunk generation digest of actually observed eligible record digests,
 * NOT a current filesystem check or a digest of every byte in the session.
 * Null revision/key means discovery did not obtain those facts; revisionUnknownReason explains why.
 * omittedItems counts only known omitted observation items, not missing sources or global work.
 * Read ONLY the newest entity entry in a coherent KnowledgeRecords view. Missing, excluded or corrupt
 * newest evidence means unknown; never fall back to older evidence. Even non-stale evidence is only
 * last-recorded. Publication is usable only by a fresh compatible future pin, never an active prompt.
 */
@JsonModel
public record BestieLearningSourceObservation(
        long sampledAtEpochMilli,
        long sampledRevision,
        long recordedAtEpochMilli,
        long recordedRevision,
        long staleAfterEpochMilli,
        String authorizationRevision,
        List<Item> items,
        Integer omittedItems) {
    public static final String KIND = "learner-source-observation";
    public static final String ENTITY_ID = "last-tick";
    public static final int MAX_ITEMS = 32;
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> STATES = Set.of(
            "unknown",
            "waiting-for-stable-source",
            "queued",
            "staged",
            "assessing",
            "assessed-no-change",
            "published-for-next-snapshot");
    private static final Set<String> REASONS = Set.of(
            "discovery-incomplete",
            "stable-grace-not-met",
            "not-selected-or-uninspected",
            "selected-chunk-not-retained",
            "private-request-frozen-not-retained",
            "dispatch-accounted",
            "durable-empty-assessment",
            "durable-canonical-no-change",
            "canonical-review-required",
            "fresh-compatible-future-pin-only",
            "reconciliation-required",
            "saved-response-awaiting-publication",
            "preparation-blocked",
            "staging-blocked",
            "execution-blocked-or-failed",
            "pre-extract-check-failed",
            "extraction-failed",
            "post-response-check-failed",
            "response-validation-failed",
            "response-persistence-failed",
            "publication-failed",
            "settlement-failed",
            "daily-allowance-exhausted");

    public BestieLearningSourceObservation {
        items = List.copyOf(items);
        require(items.size() <= MAX_ITEMS && (omittedItems == null || omittedItems >= 0), "Invalid observation bounds");
    }

    public boolean stale(final long now, final long currentRevision, final String currentAuthorizationRevision) {
        return now < sampledAtEpochMilli
                || now >= staleAfterEpochMilli
                || currentRevision != recordedRevision
                || !Objects.equals(authorizationRevision, currentAuthorizationRevision);
    }

    @JsonModel
    public record Item(
            String sourceId,
            String contentRevision,
            String revisionUnknownReason,
            String assessmentKey,
            String state,
            String reason,
            long lastObservedProgressAtEpochMilli) {
        public Item {
            require(sourceId != null && DIGEST.matcher(sourceId).matches(), "Unsafe source reference");
            require(contentRevision == null || DIGEST.matcher(contentRevision).matches(), "Unsafe revision reference");
            require(assessmentKey == null || DIGEST.matcher(assessmentKey).matches(), "Unsafe assessment reference");
            require(
                    contentRevision == null
                            ? "stable-read-unavailable".equals(revisionUnknownReason)
                            : revisionUnknownReason == null,
                    "Missing revision qualification");
            require(
                    STATES.contains(state)
                            && (REASONS.contains(reason) || ExistingProviderLearner.isFailureReason(reason)),
                    "Invalid observation transition");
        }
    }
}
