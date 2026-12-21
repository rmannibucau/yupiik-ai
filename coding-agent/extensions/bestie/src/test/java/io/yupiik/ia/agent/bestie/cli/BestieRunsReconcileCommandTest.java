/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator.RunRecovery;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieRunsReconcileCommandTest {
    @Test
    void reportsThePinnedPolicyAndSettlementWithoutClaimingEffectsAreResolved(@TempDir final Path directory) {
        try (final var artifacts = new ArtifactTestSupport(directory);
                final var streams = new TestStandardStreams()) {
            BestieRunsReconcileCommand.print(
                    new RunRecovery(
                            "run-id",
                            3,
                            "failed",
                            "effects-unconfirmed",
                            "released",
                            List.of(),
                            List.of(),
                            List.of(),
                            true,
                            "released-effects-unconfirmed"),
                    artifacts.mapper(),
                    streams.stdout());

            final var result = BestieConfigurationDocument.parse(artifacts.mapper(), streams.output());
            assertEquals(true, result.get("independentRuns"));
            assertEquals("released-effects-unconfirmed", result.get("settlement"));
            assertEquals("effects-unconfirmed", result.get("reason"));
            assertEquals("failed", result.get("runStatus"));
            assertTrue(result.get("warning").toString().contains("No work was replayed"));
        }
    }
}
