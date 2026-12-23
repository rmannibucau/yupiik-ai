/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Automation;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Catalog;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordinatorScheduleWarningTest {
    private static final Instant ACTIVATION = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant DUE = ACTIVATION.plusSeconds(60);

    @TempDir
    private Path root;

    @Test
    void catalogWarningExplainsDeferralWithoutExposingConfigurationExceptions() {
        try (final var support = new ArtifactTestSupport(root);
                final var coordinator = coordinator(support, () -> {
                    throw new IllegalStateException("private catalog path: " + root);
                });
                final var warnings = new CoordinatorWarningCapture()) {
            support.clock().set(DUE.toEpochMilli());
            final var wakes = new ArrayList<Instant>();
            coordinator.tick(wakes::add);

            assertTrue(wakes.contains(DUE.plusSeconds(60)));
            final var warning = warnings.only("SCHEDULE_CATALOG_UNAVAILABLE");
            assertTrue(warning.contains("scheduled admissions deferred"));
            assertTrue(warning.contains("check the current Bestie configuration"));
            assertFalse(warning.contains("private catalog path"));
            assertFalse(warning.contains(root.toString()));
        }
    }

    @Test
    void scheduleWarningsKeepOtherAutomationsRunningAndDoNotRepeatAnUnchangedAdmissionDenial() {
        final var invalidId = "a-private-invalid-trigger";
        final var pendingId = "b-private-pending-task";
        final var revision = "private-revision";
        final var badInstant = "private-invalid-instant";
        final var missingTask = "private-missing-task";
        try (final var support = new ArtifactTestSupport(root)) {
            final var catalog = new Catalog(
                    "config",
                    Map.of(),
                    Map.of(
                            invalidId,
                            automation(support, revision, badInstant, "\"type\":\"reminder\",\"text\":\"unused\""),
                            pendingId,
                            automation(
                                    support,
                                    revision,
                                    DUE.toString(),
                                    "\"type\":\"agent-task\",\"task\":\"" + missingTask + "\""),
                            "z-reminder",
                            automation(
                                    support,
                                    revision,
                                    DUE.toString(),
                                    "\"type\":\"reminder\",\"text\":\"still running\"")));
            support.clock().set(DUE.toEpochMilli());
            try (final var coordinator = coordinator(support, () -> catalog)) {
                final String occurrence;
                try (final var warnings = new CoordinatorWarningCapture()) {
                    coordinator.tick(ignored -> {});
                    final var pending = coordinator.snapshot().schedules().stream()
                            .filter(schedule -> pendingId.equals(schedule.id()))
                            .findFirst()
                            .orElseThrow();
                    assertEquals(AdmissionRejection.Reason.INVALID_TASK, pending.pendingReason());
                    occurrence = pending.pendingOccurrence();
                    assertNotNull(occurrence);
                    assertTrue(coordinator.list().stream()
                            .anyMatch(run -> "z-reminder".equals(run.taskId()) && run.status() == RunStatus.SUCCEEDED));

                    final var evaluation = warnings.only("SCHEDULE_EVALUATION_UNAVAILABLE");
                    assertTrue(evaluation.contains("automation=" + BestieCoordinator.hash(invalidId)));
                    assertTrue(evaluation.contains("check the automation trigger"));
                    final var admission = warnings.only("SCHEDULE_ADMISSION_DEFERRED");
                    assertTrue(admission.contains("automation=" + BestieCoordinator.hash(pendingId)));
                    assertTrue(admission.contains("revision=" + BestieCoordinator.hash(revision)));
                    assertTrue(admission.contains("occurrence=" + BestieCoordinator.hash(occurrence)));
                    assertTrue(admission.contains("code=invalid-task; Review the task definition"));
                    for (final var value :
                            List.of(invalidId, pendingId, revision, badInstant, missingTask, occurrence)) {
                        assertFalse(evaluation.contains(value));
                        assertFalse(admission.contains(value));
                    }
                    coordinator.tick(ignored -> {});
                    warnings.only("SCHEDULE_ADMISSION_DEFERRED");
                }
            }
        }
    }

    private Automation automation(
            final ArtifactTestSupport support, final String revision, final String instant, final String action) {
        return new Automation(
                revision, ACTIVATION.toString(), support.mapper().fromString(AutomationDefinition.class, """
                {"enabled":true,"trigger":{"type":"once","instant":"%s"},"action":{%s}}
                """.formatted(
                                instant, action)));
    }

    private BestieCoordinator coordinator(final ArtifactTestSupport support, final Supplier<Catalog> catalog) {
        return new BestieCoordinator(
                support.journal(),
                support.mapper(),
                support.clock(),
                catalog,
                new AdmissionAuthority() {
                    @Override
                    public Pin authorize(
                            final Catalog definitions,
                            final String taskId,
                            final TaskDefinition task,
                            final Map<String, TaskDefinition.Value> inputs) {
                        throw new AssertionError("These schedules must not authorize task work");
                    }

                    @Override
                    public void revalidate(final CoordinatorModels.RunSpec spec) {
                        throw new AssertionError("These schedules must not dispatch task work");
                    }
                },
                WorkerLauncher.create(
                        root.resolve("control"),
                        support.mapper(),
                        () -> {
                            throw new AssertionError("These schedules must not launch workers");
                        },
                        TestBestieEmitter.DISCARD),
                new ResultSanitizer(new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                1,
                4,
                null,
                TestBestieEmitter.DISCARD);
    }
}
