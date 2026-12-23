/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.execution.BudgetDenialHistory;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.management.BestieDefinitions;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Optional;

/** Explicit distribution wiring. No bean discovery side effects, runtime activation or coordinator/learner imports. */
public final class BestieUiComposition {
    private BestieUiComposition() {}

    /** The controller owns admission and run receipts. Wrap, do not duplicate, the provided file services.
     * A wrapper may expose RUN/PREVIEW only for currently admitted task definitions. A preview is model-free.
     * Configuration persistence alone must never activate automations. Surface stale/live configuration separately.
     * Every request must recheck current owner authority, policy, consent and persisted idempotency.
     */
    public interface Coordinator {
        BestieManagement.Port tasks(BestieManagement.Port definitions);

        BestieManagement.Port automations(BestieManagement.Port definitions);

        BestieManagement.Port runs();
    }

    /** Implement in the learner's adapter after its API is stable; imports/review/forget are model-free.
     * Only explicit LEARN may assess with a paid provider, using the existing bounded learning service.
     * Expose provenance/disclosure/qualification/stale/protected/tombstone status as data, never executable markup.
     */
    public interface Knowledge extends BestieManagement.Port {}

    /** Safe production inspection without coordinator/learner authority. The parent owns services and transport
     * authentication, and installs BestieManagementEndpoints behind BestieWebSecurity and the shared dispatcher.
     * No mutation, provider call, listener start, recovery or scheduler activation is performed here.
     */
    public static BestieManagement readOnly(
            final JsonMapper mapper,
            final BestieJournal journal,
            final BestieConfigurationService configuration,
            final BestieDefinitions definitions,
            final BestieRuns runs,
            final InboxService inbox,
            final ReportService reports,
            final ReportHttpService viewer,
            final DiagnosticService diagnostics,
            final BestieActivity activity) {
        // Legacy scanner is intentionally not invoked. Keep existing parent call sites source-compatible.
        return readOnly(
                mapper,
                journal,
                configuration,
                definitions,
                runs,
                inbox,
                reports,
                viewer,
                diagnostics,
                new BestieActivityObservations(
                                () -> journal.inspect(BestieJournal.Inspection::snapshot),
                                inbox,
                                Clock.systemUTC(),
                                runs::inspectActivity,
                                BestieActivityObservations.Inventory::unknown,
                                () -> {
                                    final var resolved = configuration.resolve();
                                    final var retention = resolved.settings().retention();
                                    return new BestieActivityObservations.Retention(
                                            resolved.snapshot().revision(),
                                            retention == null ? "P7D" : retention.maxAge(),
                                            resolved.settings().monitoring() == null
                                                            || resolved.settings()
                                                                            .monitoring()
                                                                            .refreshInterval()
                                                                    == null
                                                    ? "PT2S"
                                                    : resolved.settings()
                                                            .monitoring()
                                                            .refreshInterval());
                                })
                        .observeJournalStorage(journal::storageUsage));
    }

    /** Parent-supplied model-free work/accounting snapshots. No filesystem inventory is performed by this path.
     * Physical storage remains unknown unless supplied by an existing bounded accounting service.
     */
    public static BestieManagement readOnly(
            final JsonMapper mapper,
            final BestieJournal journal,
            final BestieConfigurationService configuration,
            final BestieDefinitions definitions,
            final BestieRuns runs,
            final InboxService inbox,
            final ReportService reports,
            final ReportHttpService viewer,
            final DiagnosticService diagnostics,
            final BestieActivityObservations activity) {
        final var services = new BestieServicePages(mapper, journal);
        final var pages = new LinkedHashMap<String, BestieManagement.Port>();
        pages.put("tasks", services.definitions(definitions, "tasks"));
        pages.put("automations", services.definitions(definitions, "automations"));
        pages.put("runs", new BestiePendingRunRetention(journal, mapper, services.runs(runs), diagnostics));
        pages.put("settings", services.readOnly(services.configuration(configuration, "settings")));
        pages.put("inbox", services.readOnly(services.inbox(inbox)));
        // Unsupported adapters stay unavailable, never prevent safe inspection of other pages
        // or invent empty stores, operational viewers, or publication authority.
        if (reports != null && viewer != null) {
            pages.put("reports", services.readOnly(services.reports(reports, viewer)));
        }
        if (diagnostics != null) {
            pages.put("diagnostics", services.readOnly(services.diagnostics(diagnostics)));
        }
        pages.put(
                "activity",
                new BestieActivityPage(
                        services.activity(activity), pages.get("runs"), new BudgetDenialHistory(journal, mapper)));
        return new BestieManagement(pages);
    }

    public static BestieManagement compose(
            final JsonMapper mapper,
            final BestieJournal journal,
            final BestieConfigurationService configuration,
            final InboxService inbox,
            final ReportService reports,
            final ReportHttpService viewer,
            final DiagnosticService diagnostics,
            final BestieActivity activity,
            final Optional<Coordinator> coordinator,
            final Optional<Knowledge> knowledge) {
        final var services = new BestieServicePages(mapper, journal);
        final var pages = new LinkedHashMap<String, BestieManagement.Port>();
        final var tasks = services.configuration(configuration, "tasks");
        final var automations = services.configuration(configuration, "automations");
        pages.put("tasks", coordinator.map(value -> value.tasks(tasks)).orElse(tasks));
        pages.put(
                "automations",
                coordinator.map(value -> value.automations(automations)).orElse(automations));
        pages.put(
                "runs",
                new BestiePendingRunRetention(
                        journal,
                        mapper,
                        coordinator
                                .map(Coordinator::runs)
                                .orElseGet(() -> services.runs(new BestieRuns(journal, mapper))),
                        diagnostics));
        knowledge.ifPresent(value -> pages.put("knowledge", value));
        pages.put("settings", services.configuration(configuration, "settings"));
        pages.put("inbox", services.inbox(inbox));
        pages.put("reports", services.reports(reports, viewer));
        pages.put("diagnostics", services.diagnostics(diagnostics));
        pages.put(
                "activity",
                new BestieActivityPage(
                        services.activity(activity), pages.get("runs"), new BudgetDenialHistory(journal, mapper)));
        return new BestieManagement(pages);
    }

    /** Authenticated owner management with shared durable mutation services. Neither construction nor
     * reading starts a controller iteration; only explicit admission/control actions reach its API.
     * Report publication and learning are independent authorities and are not fabricated here.
     */
    public static BestieManagement managed(
            final JsonMapper mapper,
            final BestieJournal journal,
            final BestieConfigurationService configuration,
            final InboxService inbox,
            final DiagnosticService diagnostics,
            final BestieActivityObservations activity,
            final Coordinator coordinator) {
        return managed(mapper, journal, configuration, inbox, diagnostics, activity, coordinator, null);
    }

    public static BestieManagement managed(
            final JsonMapper mapper,
            final BestieJournal journal,
            final BestieConfigurationService configuration,
            final InboxService inbox,
            final DiagnosticService diagnostics,
            final BestieActivityObservations activity,
            final Coordinator coordinator,
            final BestieManagement.Port reports) {
        return managed(mapper, journal, configuration, inbox, diagnostics, activity, coordinator, reports, null);
    }

    public static BestieManagement managed(
            final JsonMapper mapper,
            final BestieJournal journal,
            final BestieConfigurationService configuration,
            final InboxService inbox,
            final DiagnosticService diagnostics,
            final BestieActivityObservations activity,
            final Coordinator coordinator,
            final BestieManagement.Port reports,
            final Knowledge knowledge) {
        final var services = new BestieServicePages(mapper, journal);
        final var pages = new LinkedHashMap<String, BestieManagement.Port>();
        pages.put("tasks", coordinator.tasks(services.configuration(configuration, "tasks")));
        pages.put("automations", coordinator.automations(services.configuration(configuration, "automations")));
        pages.put("runs", new BestiePendingRunRetention(journal, mapper, coordinator.runs(), diagnostics));
        if (knowledge != null) {
            pages.put("knowledge", knowledge);
        }
        if (reports != null) {
            pages.put("reports", reports);
        }
        pages.put("settings", services.configuration(configuration, "settings"));
        pages.put("inbox", services.inbox(inbox));
        pages.put("diagnostics", services.diagnostics(diagnostics));
        pages.put(
                "activity",
                new BestieActivityPage(
                        services.activity(activity), pages.get("runs"), new BudgetDenialHistory(journal, mapper)));
        return new BestieManagement(pages);
    }
}
