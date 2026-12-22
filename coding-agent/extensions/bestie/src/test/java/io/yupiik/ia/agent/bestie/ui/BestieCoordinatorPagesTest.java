/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTool;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.question.UserFeedbackService;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.tools.ToolContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieCoordinatorPagesTest {
    @Test
    void configurationRowsAdmitWithCanonicalDefinitionRevisionAndNeverLaunchOnReadOrControl(@TempDir final Path home)
            throws Exception {
        Files.writeString(home.resolve("configuration.json"), """
            {"bestie":{"projects":{"project":{}},"executionPolicies":{"audit":{}},"tasks":{"audit":{
              "name":"Audit","agent":"auditor","project":"project","prompt":"Review",
              "executionPolicy":"audit","mode":"BUILD","modelRef":"model",
              "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                "maxRequests":8,"maxInputTokens":1000,"maxOutputTokens":1000,"maxToolCalls":8,
                "maxResultBytes":65536,"maxArtifactBytes":65536},
              "continuation":{"maxInvocations":3,"minDelay":"PT1M","defaultDelay":"PT2M"}
            }}}}
            """);
        try (final var support = new UiTestSupport(home);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var config = configurations.service(new BestieProductProfile(
                    home,
                    home.resolve("configuration.json"),
                    home.resolve("bestie"),
                    home.resolve("bestie/configuration.json")));
            final var catalog = new ConfigurationCatalog(config, support.mapper());
            final var authorizations = new AtomicInteger();
            final var authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog current,
                        final String taskId,
                        final TaskDefinition task,
                        final Map<String, TaskDefinition.Value> inputs) {
                    authorizations.incrementAndGet();
                    return new Pin(
                            new TaskValidationService.Bindings(
                                    Set.of("auditor"),
                                    Set.of("project"),
                                    Set.of("audit"),
                                    Set.of("model"),
                                    Set.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    "admission"),
                            Map.of(),
                            List.of());
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {
                    authorizations.incrementAndGet();
                }
            };
            try (final var workers = WorkerLauncher.create(
                            home.resolve("control"),
                            support.mapper(),
                            () -> {
                                throw new AssertionError("Management must not launch a worker");
                            },
                            TestBestieEmitter.DISCARD);
                    final var coordinator = new BestieCoordinator(
                            support.journal(),
                            support.mapper(),
                            support.clock(),
                            catalog,
                            authority,
                            workers,
                            new ResultSanitizer(
                                    new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                            1,
                            16,
                            null,
                            TestBestieEmitter.DISCARD)) {
                final var pages = new BestieCoordinatorPages(coordinator, support.mapper());
                final var tasks = pages.tasks(
                        new BestieServicePages(support.mapper(), support.journal()).configuration(config, "tasks"));
                final var owner = new BestieManagement.Owner("owner");
                final var management = new BestieManagement(Map.of("tasks", tasks, "runs", pages.runs()));
                final var taskTool = new BestieTaskTool(support.mapper(), () -> management, () -> owner);
                final var feedback = new UserFeedbackService();
                final var confirmations = new AtomicInteger();
                feedback.setGate(questions -> {
                    confirmations.incrementAndGet();
                    return Map.of(questions.getFirst().id(), "Confirm");
                });
                final var context = new ToolContext(
                        "session",
                        null,
                        null,
                        null,
                        feedback,
                        null,
                        null,
                        null,
                        null,
                        () -> false,
                        null,
                        () -> false,
                        home,
                        new DisabledSandbox(home));
                assertTrue(taskTool.execute(Map.of("operation", "read", "page", "tasks"), context)
                        .success());
                assertEquals(0, confirmations.get());
                final var view = tasks.read(owner, "").toCompletableFuture().join();
                final var row = view.rows().getFirst();
                assertEquals(catalog.get().tasks().get("audit").revision(), row.revision());
                assertNotEquals(view.revision(), row.revision());
                assertTrue(row.actions().contains(BestieManagement.Action.RUN));
                assertEquals(0, authorizations.get());
                assertEquals(0, support.journal().snapshot().revision());
                assertFalse(Files.exists(home.resolve("control")));

                final var run =
                        command("tasks", BestieManagement.Action.RUN, "audit", view.revision(), row.revision(), "run");
                final var requested = taskTool.execute(
                        Map.of(
                                "operation",
                                "run",
                                "page",
                                "tasks",
                                "target",
                                "audit",
                                "expected_revision",
                                view.revision(),
                                "target_revision",
                                row.revision(),
                                "request_id",
                                "run",
                                "input",
                                "{\"values\":{}}"),
                        context);
                assertTrue(requested.success(), requested.output());
                assertEquals(1, confirmations.get());
                final var admitted =
                        tasks.mutate(owner, run).toCompletableFuture().join();
                final var revision = support.journal().snapshot().revision();
                final var duplicate =
                        tasks.mutate(owner, run).toCompletableFuture().join();
                assertEquals(admitted.data(), duplicate.data());
                assertEquals(revision, support.journal().snapshot().revision());
                assertEquals(1, authorizations.get());
                assertEquals(1, coordinator.list().size());
                assertEquals(RunStatus.QUEUED, coordinator.list().getFirst().status());
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> tasks.mutate(
                                owner,
                                command(
                                        "tasks",
                                        BestieManagement.Action.RUN,
                                        "audit",
                                        view.revision(),
                                        "stale",
                                        "stale-run")));
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> tasks.mutate(
                                owner,
                                command(
                                        "tasks",
                                        BestieManagement.Action.RUN,
                                        "audit",
                                        view.revision(),
                                        "different",
                                        "run")));
                assertEquals(revision, support.journal().snapshot().revision());

                final var runs = pages.runs();
                final var observed = runs.read(owner, "").toCompletableFuture().join();
                final var queued = observed.rows().getFirst();
                assertFalse(queued.actions().contains(BestieManagement.Action.RECONCILE));
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> runs.mutate(
                                owner,
                                command(
                                        "runs",
                                        BestieManagement.Action.CANCEL,
                                        queued.id(),
                                        observed.revision(),
                                        "99",
                                        "stale-cancel")));
                final var cancel = command(
                        "runs",
                        BestieManagement.Action.CANCEL,
                        queued.id(),
                        observed.revision(),
                        queued.revision(),
                        "cancel");
                final var cancelled = taskTool.execute(
                        Map.of(
                                "operation",
                                "cancel",
                                "page",
                                "runs",
                                "target",
                                queued.id(),
                                "expected_revision",
                                observed.revision(),
                                "target_revision",
                                queued.revision(),
                                "request_id",
                                "cancel"),
                        context);
                assertTrue(cancelled.success(), cancelled.output());
                assertEquals(2, confirmations.get());
                runs.mutate(owner, cancel).toCompletableFuture().join();
                final var cancelledRevision = support.journal().snapshot().revision();
                runs.mutate(owner, cancel).toCompletableFuture().join();
                assertEquals(cancelledRevision, support.journal().snapshot().revision());
                assertEquals(RunStatus.CANCELLED, coordinator.list().getFirst().status());
                assertFalse(Files.exists(home.resolve("control")));

                final var removed = new BestieManagement.View(
                        "tasks",
                        "configuration",
                        "available",
                        "Removed",
                        List.of(new BestieManagement.Row(
                                "removed",
                                "configuration",
                                "Removed",
                                Map.of("status", "removed-by-overlay"),
                                List.of(BestieManagement.Action.RESET))),
                        List.of());
                final var removedPort = new BestieManagement.Port() {
                    @Override
                    public CompletionStage<BestieManagement.View> read(
                            final BestieManagement.Owner ignored, final String target) {
                        return CompletableFuture.completedFuture(removed);
                    }

                    @Override
                    public CompletionStage<BestieManagement.Result> mutate(
                            final BestieManagement.Owner ignored, final BestieManagement.Command ignoredCommand) {
                        throw new AssertionError("Read must not mutate");
                    }
                };
                assertEquals(
                        List.of(BestieManagement.Action.RESET),
                        pages.tasks(removedPort)
                                .read(owner, "")
                                .toCompletableFuture()
                                .join()
                                .rows()
                                .getFirst()
                                .actions());

                final var gate = coordinator.serviceGate();
                try (final var exclusion = gate.exclusive()) {
                    exclusion.verify();
                    gate.publish("drain-generation", true, "drain-request", false);
                }
                final var fencedRevision = support.journal().snapshot().revision();
                assertThrows(
                        ServiceAdmissionGate.AdmissionsFenced.class,
                        () -> tasks.mutate(
                                owner,
                                command(
                                        "tasks",
                                        BestieManagement.Action.RUN,
                                        "audit",
                                        view.revision(),
                                        row.revision(),
                                        "fenced-run")));
                assertEquals(fencedRevision, support.journal().snapshot().revision());
                assertEquals(1, authorizations.get());
                assertEquals(1, coordinator.list().size());
            }
        }
    }

    private BestieManagement.Command command(
            final String page,
            final BestieManagement.Action action,
            final String target,
            final String revision,
            final String targetRevision,
            final String requestId) {
        return new BestieManagement.Command(page, action, target, revision, targetRevision, requestId, true, Map.of());
    }
}
