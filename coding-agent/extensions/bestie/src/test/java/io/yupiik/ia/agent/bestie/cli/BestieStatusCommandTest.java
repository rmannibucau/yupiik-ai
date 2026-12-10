/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieStatusCommandTest {
    @Test
    void bothCliEntrypointsUseTheAuthenticatedManagementProjection(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory);
                final var output = new TestStandardStreams()) {
            final var owner = new BestieManagement.Owner("owner");
            final var reads = new AtomicInteger();
            final var view = new BestieManagement.View(
                    "activity",
                    "7",
                    "partial",
                    "Unknown is not idle",
                    List.of(new BestieManagement.Row(
                            "activity",
                            "7",
                            "Activity",
                            Map.of("sampledAt", "2026-11-29T00:00:00Z", "work", Map.of("status", "unavailable")),
                            List.of())),
                    List.of());
            final var management = new BestieManagement(Map.of("activity", new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner caller, final String target) {
                    assertEquals(owner, caller);
                    assertEquals("", target);
                    reads.incrementAndGet();
                    return completedFuture(view);
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner caller, final BestieManagement.Command command) {
                    fail("Inspection cannot mutate");
                    return null;
                }
            }));
            final var json = output.capture(new BestieStatusCommand(
                    new BestieStatusCommand.Conf(true), management, owner, output.stdout(), support.mapper()));
            assertEquals(support.mapper().toString(view.json()).strip(), json.strip());
            final var activity = output.capture(new BestieActivityCommand(
                    new BestieActivityCommand.Conf(), management, owner, output.stdout(), support.mapper()));
            assertEquals(json, activity);
            assertTrue(output.capture(new BestieStatusCommand(
                            new BestieStatusCommand.Conf(false), management, owner, output.stdout(), support.mapper()))
                    .contains("Unknown is not idle"));
            assertEquals(3, reads.get());
        }
    }
}
