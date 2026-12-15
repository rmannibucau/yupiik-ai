/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.management.BestieDefinitions;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReadOnlyManagementTest {
    private final BestieManagement.Owner owner = new BestieManagement.Owner("owner");

    @Test
    void managementPageIdsKeepTheirPublishedOrderAndRejectUnknownDestinations() {
        assertEquals(
                List.of(
                        "tasks",
                        "automations",
                        "runs",
                        "inbox",
                        "knowledge",
                        "settings",
                        "reports",
                        "diagnostics",
                        "activity",
                        "custom-tools",
                        "secrets",
                        "report-users",
                        "task-choices"),
                BestieManagement.PAGES);
        for (final var page : BestieManagement.Page.values()) {
            assertSame(page, BestieManagement.Page.fromId(page.id()));
        }
        assertThrows(IllegalArgumentException.class, () -> BestieManagement.Page.fromId("Tasks"));
        assertTrue(BestieManagement.allowed("Tasks").isEmpty());
        assertFalse(BestieManagement.allowed("automations").contains(BestieManagement.Action.RUN));
    }

    @Test
    void persistedRunsAreUnknownUntilRecordedAndNeverOfferRuntimeActions(@TempDir final Path home) {
        try (final var support = new UiTestSupport(home)) {
            final var pages = new BestieServicePages(support.mapper(), support.journal());
            final var runs = pages.runs(new BestieRuns(support.journal(), support.mapper()));
            final var absent = runs.read(owner, "").toCompletableFuture().join();
            assertEquals("unavailable", absent.status());
            assertEquals("0", absent.revision());
            assertTrue(absent.rows().isEmpty());
            assertTrue(support.journal().snapshot().entries().isEmpty());
            final var spec = new CoordinatorModels.RunSpec(
                    "task",
                    "task-revision",
                    "config",
                    null,
                    Map.of(),
                    Map.of("pin", "private-pin"),
                    List.of("private-workspace"),
                    "2026-11-26T00:00:00Z",
                    new RunBudgetLedger.Limits("2026-11-27T00:00:00Z", 1, 2, 1000, 1000, 10),
                    "agent-task",
                    "private-text");
            final var run = new CoordinatorModels.Run(
                    "run",
                    spec,
                    "manual",
                    "intent",
                    RunStatus.RECONCILIATION_REQUIRED,
                    7,
                    2,
                    true,
                    true,
                    null,
                    null,
                    0,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Map.of("checkpoint", "private-checkpoint"),
                    null);
            support.journal()
                    .commit(
                            "seed",
                            0,
                            "coordinator",
                            "runtime",
                            support.mapper()
                                    .toBytes(new CoordinatorModels.State(Map.of("run", run), Map.of(), Map.of())));
            final var before = support.journal().snapshot();
            final var observed = runs.read(owner, "run").toCompletableFuture().join();
            assertEquals("last-recorded", observed.status());
            assertEquals("1", observed.revision());
            assertEquals("1", observed.rows().getFirst().revision());
            assertEquals("task-revision", observed.rows().getFirst().fields().get("taskRevision"));
            assertEquals(
                    "reconciliation-required",
                    observed.rows().getFirst().fields().get("status"));
            assertEquals(true, observed.rows().getFirst().fields().get("claimsHeld"));
            assertTrue(observed.actions().isEmpty());
            assertTrue(observed.rows().getFirst().actions().isEmpty());
            assertFalse(observed.json().toString().contains("private-"));
            assertTrue(runs.read(owner, "missing")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .isEmpty());
            for (final var action : BestieManagement.allowed("runs")) {
                assertThrows(
                        BestieManagement.UnavailableException.class,
                        () -> runs.mutate(owner, command("runs", action, "run", "1")));
            }
            assertEquals(before, support.journal().snapshot());
            support.journal()
                    .commit(
                            "empty",
                            1,
                            "coordinator",
                            "runtime",
                            support.mapper().toBytes(new CoordinatorModels.State(Map.of(), Map.of(), Map.of())));
            final var empty = runs.read(owner, "").toCompletableFuture().join();
            assertEquals("last-recorded", empty.status());
            assertEquals("2", empty.revision());
            assertTrue(empty.rows().isEmpty());
            final var entry = support.journal().snapshot().entries().getLast();
            support.journal().purge("purge-state", 2, Set.copyOf(entry.digests()));
            assertEquals(
                    "revoked",
                    assertThrows(BestieJournal.JournalException.class, () -> runs.read(owner, ""))
                            .code());
        }
    }

    @Test
    void productionInspectionUsesRealServicesAndRejectsEveryMutation(@TempDir final Path home) throws Exception {
        final var base = home.resolve("configuration.json");
        final var original = """
            {"provider":{"apiKey":"owner-secret"},"bestie":{
              "tasks":{"task":{"name":"Task","prompt":"private-prompt",
                "workspace":{"path":"/private/workspace"}}},
              "automations":{"daily":{"enabled":false,
                "trigger":{"type":"daily","localTime":"09:00","timezone":"UTC"},
                "action":{"type":"reminder","text":"private-reminder"}}}}}
            """;
        Files.writeString(base, original);
        try (final var configuration = new BestieConfigurationTestSupport();
                final var support = new ArtifactTestSupport(home.resolve("artifacts"))) {
            final var config = configuration.service(new BestieProductProfile(
                    home, base, home.resolve("bestie"), home.resolve("bestie/configuration.json")));
            final var runs = new BestieRuns(support.journal(), support.mapper());
            final var definitions =
                    new BestieDefinitions(new ConfigurationCatalog(config, support.mapper()), support.clock());
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            inbox.put(
                    "seed-inbox",
                    0,
                    "item",
                    0,
                    new InboxService.Content("run", "Blocked", "blocked", true, List.of(), List.of()),
                    null);
            final var reports = support.reports(home.resolve("reports"), ArtifactTestSupport.budget());
            final var report = reports.publish(
                    "seed-report",
                    1,
                    new ReportService.Context("task", "run", "invocation", "attempt", "r1"),
                    "Unverified output",
                    "Summary",
                    null,
                    "<html><body>Untrusted report</body></html>".getBytes(StandardCharsets.UTF_8));
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(7),
                    10000,
                    100000);
            final var legacyScanCalls = new AtomicInteger();
            final var activity = new BestieActivity(home, support.clock(), () -> {
                legacyScanCalls.incrementAndGet();
                return runs.activity();
            });
            try (final var viewer = new ReportHttpService(
                    new ReportHttpService.Configuration(false, "127.0.0.1", 0, null, "http://127.0.0.1:8080"),
                    reports,
                    support.mapper(),
                    new ReportHttpService.OwnerAccess() {
                        @Override
                        public Response reject(final Request request, final String capability) {
                            throw new AssertionError("Inspection must not invoke viewer authentication");
                        }

                        @Override
                        public Response pair(final Request request) {
                            throw new AssertionError("Inspection must not pair a viewer");
                        }
                    },
                    new ReportHttpService.Viewer() {
                        @Override
                        public String emptyShell() {
                            throw new AssertionError("Inspection must not open the viewer");
                        }

                        @Override
                        public String contentSecurityPolicy() {
                            throw new AssertionError("Inspection must not serve viewer resources");
                        }
                    })) {
                final var management = BestieUiComposition.readOnly(
                        support.mapper(),
                        support.journal(),
                        config,
                        definitions,
                        runs,
                        inbox,
                        reports,
                        viewer,
                        diagnostics,
                        activity);
                final var before = support.journal().snapshot();
                for (final var page : BestieManagement.PAGES) {
                    final var view = management
                            .read(owner, page, "")
                            .toCompletableFuture()
                            .join();
                    assertTrue(view.actions().isEmpty(), page);
                    assertTrue(
                            view.rows().stream().allMatch(row -> row.actions().isEmpty()), page);
                    for (final var action : BestieManagement.allowed(page)) {
                        assertThrows(
                                BestieManagement.UnavailableException.class,
                                () -> management.mutate(owner, command(page, action, "item", view.revision())),
                                page);
                    }
                }
                final var task = management
                        .read(owner, "tasks", "task")
                        .toCompletableFuture()
                        .join();
                assertEquals("definitions-only", task.status());
                assertEquals(definitions.snapshot().revision(), task.revision());
                assertEquals(
                        definitions.snapshot().tasks().getFirst().revision(),
                        task.rows().getFirst().revision());
                assertFalse(task.json().toString().contains("private-"));
                assertFalse(task.json().toString().contains("/private/workspace"));
                assertTrue(management
                        .read(owner, "tasks", "missing")
                        .toCompletableFuture()
                        .join()
                        .rows()
                        .isEmpty());
                assertFalse(management
                        .read(owner, "settings", "")
                        .toCompletableFuture()
                        .join()
                        .json()
                        .toString()
                        .contains("owner-secret"));
                final var work = object(management
                        .read(owner, "activity", "")
                        .toCompletableFuture()
                        .join()
                        .rows()
                        .getFirst()
                        .fields()
                        .get("work"));
                assertNull(work.get("active"));
                assertEquals(0, legacyScanCalls.get());
                assertTrue(inbox.get("owner", "item").unread());
                final var reportView = management
                        .read(owner, "reports", report.reportId())
                        .toCompletableFuture()
                        .join();
                final var reportFields = reportView.rows().getFirst().fields();
                assertEquals("task", object(reportFields.get("context")).get("taskId"));
                assertNotNull(reportFields.get("expiresAt"));
                assertEquals(
                        "http-disabled", object(reportFields.get("location")).get("servingStatus"));
                assertNull(object(reportFields.get("location")).get("viewerUrl"));
                assertEquals(before, support.journal().snapshot());
                assertEquals(original, Files.readString(base));
                assertFalse(Files.exists(home.resolve("bestie/configuration.json")));
                assertFalse(viewer.ready());
                final var fallback = BestieUiComposition.compose(
                        support.mapper(),
                        support.journal(),
                        config,
                        inbox,
                        reports,
                        viewer,
                        diagnostics,
                        activity,
                        Optional.empty(),
                        Optional.empty());
                assertEquals(
                        "unavailable",
                        fallback.read(owner, "runs", "")
                                .toCompletableFuture()
                                .join()
                                .status());
                assertEquals(
                        "2",
                        fallback.read(owner, "runs", "")
                                .toCompletableFuture()
                                .join()
                                .revision());
            }
        }
    }

    private BestieManagement.Command command(
            final String page, final BestieManagement.Action action, final String target, final String revision) {
        return new BestieManagement.Command(page, action, target, revision, revision, "request", true, Map.of());
    }
}
