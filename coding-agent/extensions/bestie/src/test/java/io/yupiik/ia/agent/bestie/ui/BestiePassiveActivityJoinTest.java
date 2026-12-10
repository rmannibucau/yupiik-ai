/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.State;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestiePassiveActivityJoinTest {
    @TempDir
    private Path home;

    @Test
    void expiryCountersDoNotFenceDeleteOrAcknowledgeInboxContent() throws Exception {
        final var directory = home.resolve("state/journal");
        try (final var support = new ArtifactTestSupport(directory)) {
            support.clock().set(0);
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofSeconds(1));
            inbox.put(
                    "create",
                    0,
                    "item",
                    0,
                    new InboxService.Content("run", "private body", "completed", true, List.of(), List.of()),
                    null);
            support.clock().set(2000);
            final var before = Files.readAllBytes(directory.resolve("journal/journal.bin"));
            final var observation = observations(support, inbox);
            for (int i = 0; i < 2; i++) {
                final var fields = observation.snapshot(new BestieManagement.Owner("owner"));
                assertEquals(0, ((Number) ((Map<?, ?>) fields.get("inbox")).get("visibleItems")).intValue());
                assertArrayEquals(before, Files.readAllBytes(directory.resolve("journal/journal.bin")));
            }
            final var revision = support.journal()
                    .inspect(inspection -> inspection.snapshot().revision());
            assertEquals(1L, revision.longValue());
            inbox.list("owner", false, false);
            assertTrue(support.journal().snapshot().revision() > 1, "The regular owner API still fences expiry");
        }
    }

    @Test
    void workCountsAreFreshButCannotRepairAnInterruptedAppend() throws Exception {
        final var directory = home.resolve("state/journal");
        try (final var support = new ArtifactTestSupport(directory)) {
            support.journal()
                    .commit(
                            "state",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper()
                                    .toBytes(new State(
                                            Map.of(
                                                    "running",
                                                    run("running", RunStatus.RUNNING),
                                                    "waiting",
                                                    run("waiting", RunStatus.WAITING)),
                                            Map.of(),
                                            Map.of())));
            final var runs = new BestieRuns(support.journal(), support.mapper());
            assertEquals(1L, runs.inspectActivity().active());
            assertEquals(1L, runs.inspectActivity().waiting());
            assertNull(runs.inspectActivity().sampledAt());
            Files.write(directory.resolve("journal/journal.bin"), new byte[] {0, 1, 2}, StandardOpenOption.APPEND);
            final var before = Files.readAllBytes(directory.resolve("journal/journal.bin"));
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            final var fields = observations(support, inbox).snapshot(new BestieManagement.Owner("owner"));
            assertEquals("unavailable", ((Map<?, ?>) fields.get("work")).get("status"));
            assertArrayEquals(before, Files.readAllBytes(directory.resolve("journal/journal.bin")));
            support.journal().snapshot();
            assertTrue(
                    Files.size(directory.resolve("journal/journal.bin")) < before.length,
                    "Only an explicit writer recovery may repair the interrupted append");
        }
    }

    @Test
    void generatedManagementCombinesOwnerObservationsAndOwnerRetentionWithoutStartingWork() throws Exception {
        final var bestie = Files.createDirectory(home.resolve("bestie"));
        Files.setPosixFilePermissions(bestie, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(home.resolve("configuration.json"), "{}");
        Files.writeString(bestie.resolve("configuration.json"), "{}");
        final var args = List.of(
                "bestie",
                "management",
                "--storageHome",
                home.toString(),
                "--bestie-execution-tempRoot",
                home.resolve("scratch").toString());
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .start();
                final var owner = container.lookup(BestieManagement.Owner.class);
                final var management = container.lookup(BestieManagement.class)) {
            final var fields = management
                    .instance()
                    .read(owner.instance(), "activity", "")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .fields();
            final var owners = (Map<?, ?>) fields.get("owners");
            assertTrue(owners.containsKey("storageRetention"));
            assertTrue(owners.containsKey("records"));
            assertNull(((Map<?, ?>) owners.get("service")).get("ready"));
            assertFalse(Files.exists(bestie.resolve("sessions")));
            assertFalse(Files.exists(bestie.resolve("control")));
        }
    }

    private BestieActivityObservations observations(final ArtifactTestSupport support, final InboxService inbox) {
        final var runs = new BestieRuns(support.journal(), support.mapper());
        return new BestieActivityObservations(
                home,
                () -> support.journal().inspect(BestieJournal.Inspection::snapshot),
                inbox,
                support.clock(),
                runs::inspectActivity,
                BestieActivityObservations.Inventory::unknown,
                () -> new BestieActivityObservations.Retention("configuration", "P7D", "PT2S"));
    }

    private Run run(final String id, final RunStatus status) {
        final var spec = new RunSpec(
                "task",
                "revision",
                "configuration",
                null,
                Map.of(),
                Map.of(),
                List.of(),
                "2026-11-26T00:00:00Z",
                new RunBudgetLedger.Limits("2026-11-27T00:00:00Z", 1, 2, 1000, 1000, 10),
                "agent-task",
                null);
        return new Run(
                id, spec, "manual", "intent", status, 1, 1, true, false, null, null, 0, null, null, null, null, null,
                Map.of(), null);
    }
}
