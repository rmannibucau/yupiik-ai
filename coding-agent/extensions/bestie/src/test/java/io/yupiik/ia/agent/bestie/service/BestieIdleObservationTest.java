/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieIdleObservationTest {
    @Test
    void foregroundActivityAndUncertaintyAreReobservedWithoutChangingTheJournal(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var observation = new BestieIdleObservation(
                    support.journal(),
                    support.mapper(),
                    () -> new CoordinatorModels.Snapshot(0, List.of(), List.of(), false));
            assertEquals(BestieLearningLifecycle.Idle.IDLE, observation.get());
            record(support, "active", "turn-active");
            assertEquals(BestieLearningLifecycle.Idle.BUSY, observation.get());
            record(support, "uncertain", "turn-uncertain");
            assertEquals(BestieLearningLifecycle.Idle.UNKNOWN, observation.get());
            record(support, "closed", "turn-closed");
            final var revision = support.journal().snapshot().revision();
            assertEquals(BestieLearningLifecycle.Idle.IDLE, observation.get());
            assertEquals(revision, support.journal().snapshot().revision());
        }
    }

    @Test
    void unavailableOrClosedControllerNeverEstablishesIdle(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            assertEquals(
                    BestieLearningLifecycle.Idle.UNKNOWN,
                    new BestieIdleObservation(
                                    support.journal(),
                                    support.mapper(),
                                    () -> new CoordinatorModels.Snapshot(0, List.of(), List.of(), true))
                            .get());
            assertEquals(
                    BestieLearningLifecycle.Idle.UNKNOWN,
                    new BestieIdleObservation(support.journal(), support.mapper(), () -> {
                                throw new IllegalStateException("observation unavailable");
                            })
                            .get());
            support.journal()
                    .commit(
                            "malformed",
                            support.journal().snapshot().revision(),
                            "foreground",
                            "other",
                            "{}".getBytes(StandardCharsets.UTF_8));
            assertEquals(
                    BestieLearningLifecycle.Idle.UNKNOWN,
                    new BestieIdleObservation(
                                    support.journal(),
                                    support.mapper(),
                                    () -> new CoordinatorModels.Snapshot(0, List.of(), List.of(), false))
                            .get());
        }
    }

    private void record(final ArtifactTestSupport support, final String state, final String transaction) {
        support.journal()
                .commit(
                        transaction,
                        support.journal().snapshot().revision(),
                        "foreground",
                        "session",
                        ("{\"generation\":1,\"state\":\"" + state + "\"}").getBytes(StandardCharsets.UTF_8));
    }
}
