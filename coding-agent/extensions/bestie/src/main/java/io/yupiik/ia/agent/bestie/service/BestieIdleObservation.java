/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Conservative synchronous observation used only by an explicitly running controller.
 * No age or unlocked-file heuristic turns unconfirmed termination into idleness.
 */
public final class BestieIdleObservation implements Supplier<BestieLearningLifecycle.Idle> {
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final Supplier<CoordinatorModels.Snapshot> coordinator;

    public BestieIdleObservation(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Supplier<CoordinatorModels.Snapshot> coordinator) {
        this.journal = journal;
        this.mapper = mapper;
        this.coordinator = coordinator;
    }

    @Override
    public BestieLearningLifecycle.Idle get() {
        try {
            final var work = coordinator.get();
            if (work == null || work.closed()) {
                return BestieLearningLifecycle.Idle.UNKNOWN;
            }
            if (work.runs().stream().anyMatch(run -> !run.status().terminal())) {
                return BestieLearningLifecycle.Idle.BUSY;
            }
            final var state = journal.snapshot();
            final var latest = new HashMap<String, BestieJournal.Entry>();
            state.entries().stream()
                    .filter(entry -> entry.kind().equals("foreground"))
                    .forEach(entry -> latest.put(entry.entityId(), entry));
            for (final var entry : latest.values()) {
                if (entry.digests().size() != 1
                        || state.exclusions().contains(entry.digests().getFirst())) {
                    return BestieLearningLifecycle.Idle.UNKNOWN;
                }
                final var value = mapper.fromString(
                        Object.class,
                        new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8));
                if (!(value instanceof Map<?, ?> record) || !(record.get("state") instanceof String status)) {
                    return BestieLearningLifecycle.Idle.UNKNOWN;
                }
                switch (status) {
                    case "idle", "closed" -> {}
                    case "active" -> {
                        return BestieLearningLifecycle.Idle.BUSY;
                    }
                    default -> {
                        return BestieLearningLifecycle.Idle.UNKNOWN;
                    }
                }
            }
            return BestieLearningLifecycle.Idle.IDLE;
        } catch (final RuntimeException unavailable) {
            return BestieLearningLifecycle.Idle.UNKNOWN;
        }
    }
}
