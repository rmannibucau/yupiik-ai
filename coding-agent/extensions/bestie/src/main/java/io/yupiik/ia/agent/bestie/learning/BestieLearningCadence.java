/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;

/** Durable opportunity reservation, not spending permission or a second scheduler. */
public final class BestieLearningCadence {
    private static final String KIND = "learning-cadence";
    private final KnowledgeRecords records;
    private final Clock clock;
    private final Duration interval;

    public BestieLearningCadence(final KnowledgeRecords records, final Clock clock, final Duration interval) {
        require(
                interval != null
                        && interval.compareTo(Duration.ofMinutes(1)) >= 0
                        && interval.compareTo(Duration.ofDays(1)) <= 0,
                "Learning interval must be 60..86400 seconds");
        this.records = records;
        this.clock = clock;
        this.interval = interval;
    }

    /**
     * Reserve before batch work. Failure/crash consumes the opportunity; restart never catches up.
     * Explicit work bypasses cadence only and cannot shorten an already reserved opportunity.
     * A concurrent journal writer loses this opportunity rather than being silently retried.
     */
    public Admission reserve(final boolean scheduled) {
        final var view = records.readView(Set.of(KIND));
        final var prior = view.entries(KIND).reversed().stream()
                .filter(entry -> entry.entityId().equals("current"))
                .findFirst()
                .map(entry -> view.read(entry, State.class))
                .orElse(null);
        final var now = clock.millis();
        if (scheduled && prior != null && now < prior.nextEligibleEpochMilli()) {
            return Admission.NOT_DUE;
        }
        final var observed = prior == null ? now : Math.max(now, prior.observedAtEpochMilli());
        final var next = Math.max(
                prior == null ? Long.MIN_VALUE : prior.nextEligibleEpochMilli(),
                Math.addExact(observed, interval.toMillis()));
        try {
            records.commit(
                    KnowledgeRecords.transaction(),
                    view.snapshot().revision(),
                    KIND,
                    "current",
                    new State(1, observed, next));
            return Admission.RESERVED;
        } catch (final BestieJournal.JournalException conflict) {
            if ("stale-revision".equals(conflict.code())) {
                return Admission.CONFLICT;
            }
            throw conflict;
        }
    }

    public enum Admission {
        RESERVED,
        NOT_DUE,
        CONFLICT
    }

    @JsonModel
    public record State(int version, long observedAtEpochMilli, long nextEligibleEpochMilli) {
        public State {
            require(version == 1, "Unsupported learning cadence state");
            require(nextEligibleEpochMilli > observedAtEpochMilli, "Invalid learning cadence deadline");
        }
    }
}
