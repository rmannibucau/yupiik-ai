/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieTaskEdit;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Catalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Observation;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunView;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.management.BestieDefinitions;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition.Trigger;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskFailure;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Adapts existing controller-owned services; never owns their lifetime or activates work. */
public final class BestieServicePages {
    private final JsonMapper mapper;
    private final BestieJournal journal;
    private final Clock clock;
    private final ScheduleCalculator calculator = new ScheduleCalculator();

    public BestieServicePages(final JsonMapper mapper, final BestieJournal journal) {
        this(mapper, journal, Clock.systemUTC());
    }

    public BestieServicePages(final JsonMapper mapper, final BestieJournal journal, final Clock clock) {
        this.mapper = mapper;
        this.journal = journal;
        this.clock = clock;
    }

    /** Persisted observations are not a live coordinator connection or evidence of termination. */
    public BestieManagement.Port runs(final BestieRuns service) {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return completedFuture(runView(service.recentRuns(target, 1000)));
            }

            @Override
            public CompletionStage<BestieManagement.View> latestRunForTask(
                    final BestieManagement.Owner owner, final String taskId) {
                return completedFuture(runView(service.latestRunForTask(taskId)));
            }

            @Override
            public CompletionStage<BestieManagement.View> runsByLogCorrelation(
                    final BestieManagement.Owner owner, final String correlationId) {
                return completedFuture(runView(service.runsByLogCorrelation(correlationId)));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                throw new BestieManagement.UnavailableException();
            }
        };
    }

    private BestieManagement.View runView(final Observation snapshot) {
        final var revision = Long.toString(snapshot.revision());
        final var rows = snapshot.runs().stream()
                .map(run -> new BestieManagement.Row(
                        run.id(),
                        revision,
                        run.taskId() == null ? run.id() : run.taskId(),
                        runFields(run, data(run)),
                        List.of()))
                .toList();
        return new BestieManagement.View(
                "runs",
                revision,
                snapshot.recorded() ? "last-recorded" : "unavailable",
                "Last committed observations only. Recent lists show at most 1000 runs. No controller liveness or worker"
                        + " termination evidence. Missing state is unknown, not idle. Runtime actions require"
                        + " the authenticated coordinator owner.",
                rows,
                List.of());
    }

    private static Map<String, Object> taskFields(
            final Map<String, Object> effective,
            final Map<String, Object> raw,
            final TaskDefinition task,
            final Catalog catalog,
            final String taskId) {
        final var fields = new LinkedHashMap<>(BestieTaskEdit.project(effective, raw));
        fields.put("workspaceMode", task.workspace() == null ? "managed" : "reusable");
        fields.put("projectAliases", catalog.membership().aliases(task.project()));
        fields.put("projectMembershipUncertain", catalog.membership().unresolved(task.project()));
        fields.put("permitsIndependentRuns", catalog.permitsIndependentRuns(taskId, task));
        fields.put(
                "independentRunsIneligibilityReasons",
                task.independentRunsIneligibilityReasons(catalog.privateProject(taskId, task)));
        return fields;
    }

    /** Uses the shared safe DTOs, not raw task prompts, inputs, workspace paths or bindings. */
    public BestieManagement.Port definitions(final BestieDefinitions service, final String page) {
        if (!List.of("tasks", "automations").contains(page)) {
            throw new IllegalArgumentException("Not definitions");
        }
        return port(
                (owner, target) -> {
                    final var snapshot = service.snapshot();
                    final var rows = new ArrayList<BestieManagement.Row>();
                    if (page.equals("tasks")) {
                        snapshot.tasks().stream()
                                .filter(task -> target.isEmpty() || target.equals(task.id()))
                                .forEach(task -> rows.add(new BestieManagement.Row(
                                        task.id(),
                                        task.revision(),
                                        task.name() == null ? task.id() : task.name(),
                                        data(task),
                                        List.of())));
                    } else {
                        final var schedules = scheduleFields();
                        final var sampledAt = clock.instant();
                        snapshot.automations().stream()
                                .filter(automation -> target.isEmpty() || target.equals(automation.id()))
                                .forEach(automation -> rows.add(new BestieManagement.Row(
                                        automation.id(),
                                        automation.revision(),
                                        automation.id(),
                                        automationFields(
                                                data(automation),
                                                schedules,
                                                automation.id(),
                                                automation.revision(),
                                                automation.enabled(),
                                                automation.triggerDetails(),
                                                sampledAt,
                                                snapshot.tasks().stream()
                                                        .filter(task ->
                                                                task.id().equals(automation.task()))
                                                        .anyMatch(BestieDefinitions.Task::permitsIndependentRuns)),
                                        List.of())));
                    }

                    return new BestieManagement.View(
                            page,
                            snapshot.revision(),
                            "definitions-only",
                            "Read-only definitions (maximum 1000). Not admission, activation or live runtime state."
                                    + " Total configured: "
                                    + (page.equals("tasks") ? snapshot.totalTasks() : snapshot.totalAutomations()),
                            rows,
                            List.of());
                },
                (owner, command) -> {
                    throw new BestieManagement.UnavailableException();
                });
    }

    private Map<String, Map<String, Object>> scheduleFields() {
        final var records = new CoordinatorRecords(journal, mapper);
        final CoordinatorRecords.Loaded loaded;
        try {
            loaded = records.inspect();
        } catch (final BestieJournal.JournalException unavailable) {
            return Map.of();
        }
        final var blockers = records.scheduledBlockers(loaded);
        final var result = new LinkedHashMap<String, Map<String, Object>>();
        loaded.state().schedules().forEach((id, schedule) -> {
            final var fields = new LinkedHashMap<>(data(schedule));
            fields.put("status", "last-recorded");
            fields.put(
                    "blockedBy",
                    blockers.getOrDefault(id, List.of()).stream()
                            .map(this::data)
                            .toList());
            result.put(id, fields);
        });
        return result;
    }

    private Map<String, Object> automationFields(
            final Map<String, Object> definition,
            final Map<String, Map<String, Object>> schedules,
            final String id,
            final String revision,
            final boolean enabled,
            final Trigger trigger,
            final Instant sampledAt,
            final boolean independentRuns) {
        final var fields = new LinkedHashMap<>(definition);
        final var schedule = schedules.get(id);
        final var matches = schedule != null && revision.equals(schedule.get("revision"));
        fields.put("taskPermitsIndependentRuns", independentRuns);
        if (trigger != null) {
            fields.put("triggerDetails", data(trigger));
        }
        fields.put("scheduleForecast", forecast(id, revision, enabled, trigger, matches ? schedule : null, sampledAt));
        fields.put(
                "scheduleObservation",
                schedule == null
                        ? Map.of("status", "unavailable")
                        : matches ? schedule : Map.of("status", "revision-mismatch"));
        return fields;
    }

    private Map<String, String> forecast(
            final String id,
            final String revision,
            final boolean enabled,
            final Trigger trigger,
            final Map<String, Object> schedule,
            final Instant sampledAt) {
        if (!enabled) {
            return Map.of("status", "disabled");
        }
        if (schedule == null
                || trigger == null
                || !(schedule.get("activatedAt") instanceof String activatedAt)
                || !(schedule.get("evaluatedThrough") instanceof String evaluatedThrough)) {
            return Map.of("status", "unavailable");
        }
        try {
            final var activation = Instant.parse(activatedAt);
            final var highWater = Instant.parse(evaluatedThrough);
            if (highWater.isBefore(activation)) {
                return Map.of("status", "unavailable");
            }
            // Skip past work without evaluating it, and respect the committed boundary on clock rollback.
            final var after = sampledAt.isBefore(highWater) ? highWater : sampledAt;
            final var next = calculator.preview(id, revision, trigger, activation, after, 1);
            return next.isEmpty()
                    ? Map.of("status", "no-upcoming")
                    : Map.of(
                            "status",
                            "calculated",
                            "nextInstant",
                            next.getFirst().instant());
        } catch (final DateTimeException | IllegalArgumentException | ArithmeticException invalid) {
            return Map.of("status", "unavailable");
        }
    }

    /** Strip action advertisements AND reject forged commands; hiding buttons alone is not enforcement. */
    public BestieManagement.Port readOnly(final BestieManagement.Port service) {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return service.read(owner, target)
                        .thenApply(view -> new BestieManagement.View(
                                view.page(),
                                view.revision(),
                                view.status(),
                                "Read-only inspection; mutations unavailable. " + view.message(),
                                view.rows().stream()
                                        .map(row -> new BestieManagement.Row(
                                                row.id(), row.revision(), row.title(), row.fields(), List.of()))
                                        .toList(),
                                List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                throw new BestieManagement.UnavailableException();
            }
        };
    }

    public BestieManagement.Port inbox(final InboxService service) {
        return port(
                (owner, target) -> {
                    final var rows = service.list(owner.id(), false, false).stream()
                            .filter(item -> target.isEmpty() || item.id().equals(target))
                            .map(item -> new BestieManagement.Row(
                                    item.id(),
                                    Long.toString(item.contentRevision()),
                                    item.content().summary(),
                                    withFailure(data(item), item.content().failure()),
                                    List.of(BestieManagement.Action.ACKNOWLEDGE, BestieManagement.Action.PURGE)))
                            .toList();
                    return view(
                            "inbox",
                            "Reading does not acknowledge. Mark presented revision read explicitly; attention/outcome"
                                    + " remain unchanged.",
                            rows,
                            List.of());
                },
                (owner, command) -> {
                    if (command.action() == BestieManagement.Action.ACKNOWLEDGE) {
                        service.acknowledge(
                                command.requestId(),
                                revision(command),
                                owner.id(),
                                command.target(),
                                Long.parseLong(command.targetRevision()));
                    } else if (command.action() == BestieManagement.Action.PURGE) {
                        service.purge(command.requestId(), revision(command), command.target());
                    } else {
                        throw new IllegalArgumentException("Unsupported inbox action");
                    }
                    return done("Attention marker/content updated; no execution or retry was requested.");
                });
    }

    public BestieManagement.Port reports(final ReportService service, final ReportHttpService viewer) {
        return port(
                (owner, target) -> {
                    final var rows = service.listByRunStart(target).stream()
                            .map(item -> {
                                final var fields = new LinkedHashMap<>(data(item));
                                fields.put("format", "sanitized-static-html-restricted-css-raster");
                                fields.put(
                                        "location",
                                        data(
                                                viewer == null
                                                        ? new ReportHttpService.Location(
                                                                item.reportId(), null, "offline", true)
                                                        : viewer.location(item.reportId())));
                                return new BestieManagement.Row(
                                        item.reportId(),
                                        Long.toString(item.publishedAt()),
                                        item.title() == null ? "Unavailable report" : item.title(),
                                        fields,
                                        List.of());
                            })
                            .toList();
                    return view(
                            "reports",
                            "Unverified task output, grouped by context.taskId/runId. Viewer requires separate"
                                    + " pairing. Expiry is enforced on access; saved external copies are outside deletion"
                                    + " guarantees.",
                            rows,
                            List.of());
                },
                (owner, command) -> {
                    // Unbound legacy composition is inspection-only. Mutation requires the explicit owner adapter.
                    throw new BestieManagement.UnavailableException();
                });
    }

    public BestieManagement.Port diagnostics(final DiagnosticService service) {
        final var runs = new BestieRuns(journal, mapper);
        return port(
                (owner, run) -> {
                    final var rows = new ArrayList<BestieManagement.Row>();
                    if (!run.isEmpty()) {
                        final var snapshot = runs.recentRuns(run, 1);
                        snapshot.runs().stream()
                                .filter(item -> item.failure() != null)
                                .forEach(item -> rows.add(new BestieManagement.Row(
                                        item.id(),
                                        Long.toString(snapshot.revision()),
                                        "Recorded failure cause",
                                        withFailure(
                                                Map.of(
                                                        "runId",
                                                        item.id(),
                                                        "phase",
                                                        item.failure().phase(),
                                                        "outcome",
                                                        item.status().toJsonString(),
                                                        "definitionRevision",
                                                        item.taskRevision()),
                                                item.failure()),
                                        List.of())));
                    }
                    var message =
                            "Select a run identity to inspect sanitized events (maximum 1000). This is not a raw host"
                                    + " log or learning evidence.";
                    if (!run.isEmpty()) {
                        try {
                            service.list(run, 1000 - rows.size()).stream()
                                    .map(event -> new BestieManagement.Row(
                                            event.eventId(),
                                            Long.toString(event.createdAt()),
                                            event.reasonCode(),
                                            data(event),
                                            List.of(BestieManagement.Action.PURGE)))
                                    .forEach(rows::add);
                        } catch (final BestieJournal.JournalException unavailable) {
                            if (rows.isEmpty()) {
                                throw unavailable;
                            }
                            message =
                                    "Stored diagnostic events are unavailable; showing the committed run's failure cause.";
                        }
                    }

                    return view("diagnostics", message, rows, List.of());
                },
                (owner, command) -> {
                    if (command.action() != BestieManagement.Action.PURGE) {
                        throw new IllegalArgumentException("Unsupported diagnostic action");
                    }
                    service.purge(command.requestId(), revision(command), command.target());
                    return done("Controlled diagnostic body purged; independent safety receipts remain.");
                });
    }

    static Map<String, Object> runFields(final RunView run, final Map<String, Object> fields) {
        final var result = new LinkedHashMap<>(withFailure(fields, run.failure()));
        result.put("logCorrelationId", BestieEvents.id(run.id()));
        return result;
    }

    static Map<String, Object> withFailure(final Map<String, Object> fields, final TaskFailure failure) {
        if (failure == null) {
            return fields;
        }
        final var result = new LinkedHashMap<>(fields);
        result.put(
                "failureCause", Map.of("code", failure.name(), "phase", failure.phase(), "detail", failure.detail()));
        return result;
    }

    /** Journal references are logical observations, not physical disk usage or report readiness. */
    public BestieManagement.Port activity(final BestieActivityObservations service) {
        return port(
                (owner, target) -> {
                    final var snapshot = service.snapshot(owner);
                    final var revision = snapshot.get("committedRevision");
                    return new BestieManagement.View(
                            "activity",
                            revision == null ? "unavailable" : revision.toString(),
                            "partial",
                            "Model-free, non-atomic observations. Journal counts are records, not live work, report"
                                    + " readiness or physical bytes. Storage accounting keeps its original as-of time;"
                                    + " missing measurements, cleanup eligibility and free space are unknown. Active"
                                    + " knowledge, reusable workspaces and required safety receipts may be exempt from"
                                    + " routine history retention. Physical inventory is bounded; no cleanup is"
                                    + " requested.",
                            List.of(new BestieManagement.Row(
                                    "activity",
                                    revision == null ? "unavailable" : revision.toString(),
                                    "Activity and storage monitoring",
                                    snapshot,
                                    List.of())),
                            List.of());
                },
                (owner, command) -> {
                    throw new BestieManagement.UnavailableException();
                });
    }

    public BestieManagement.Port activity(final BestieActivity service) {
        return port(
                (owner, target) -> view(
                        "activity",
                        "Bounded observations; unknown counts are not zero. Refresh does not start paid work.",
                        List.of(new BestieManagement.Row(
                                "activity",
                                "sample",
                                "Activity and storage monitoring",
                                data(service.snapshot()),
                                List.of())),
                        List.of()),
                (owner, command) -> {
                    throw new IllegalArgumentException("Activity is read-only");
                });
    }

    /** Configuration changes affect a new runtime/session, not live controller state. */
    public BestieManagement.Port configuration(final BestieConfigurationService service, final String page) {
        if (!List.of("tasks", "automations", "settings").contains(page)) {
            throw new IllegalArgumentException("Not configuration");
        }
        return port(
                (owner, target) -> {
                    final var resolved = service.resolve();
                    final var snapshot = resolved.snapshot();
                    final var rows = new ArrayList<BestieManagement.Row>();
                    List<String> resolvedProjectIds = null;
                    if (page.equals("settings")) {
                        rows.add(new BestieManagement.Row(
                                "settings",
                                snapshot.revision(),
                                "Effective redacted settings",
                                Map.of(
                                        "effective",
                                        snapshot.effective(),
                                        "origins",
                                        snapshot.origins(),
                                        "constraints",
                                        snapshot.constraints()),
                                List.of()));
                    } else {
                        // The coordinator admits a definition hash, not the configuration-file revision.
                        // Keep the enclosing view revision for configuration CAS; row revisions identify
                        // the executable definition for RUN. Reuse the catalog's canonical hashing.
                        final var catalog = new ConfigurationCatalog(service, mapper).get();
                        if (!catalog.revision().equals(snapshot.revision())) {
                            throw new BestieJournal.JournalException("stale-revision", "Configuration changed");
                        }
                        final var taskPage = page.equals("tasks");
                        if (taskPage && target.isEmpty()) {
                            resolvedProjectIds = catalog.membership().resolvedProjectIds();
                        }
                        final var schedules = taskPage ? Map.<String, Map<String, Object>>of() : scheduleFields();
                        final var sampledAt = clock.instant();
                        final var effective = taskPage ? resolved.effective() : snapshot.effective();
                        final var bestie = object(effective.getOrDefault("bestie", Map.of()));
                        object(bestie.getOrDefault(page, Map.of())).forEach((id, definition) -> {
                            if (target.isEmpty() || target.equals(id)) {
                                final var automation = catalog.automations().get(id);
                                rows.add(new BestieManagement.Row(
                                        id,
                                        page.equals("tasks")
                                                ? catalog.tasks().get(id).revision()
                                                : catalog.automations().get(id).revision(),
                                        id,
                                        taskPage
                                                ? taskFields(
                                                        effective,
                                                        object(definition),
                                                        catalog.tasks().get(id).definition(),
                                                        catalog,
                                                        id)
                                                : automationFields(
                                                        object(definition),
                                                        schedules,
                                                        id,
                                                        automation.revision(),
                                                        Boolean.TRUE.equals(automation
                                                                .definition()
                                                                .enabled()),
                                                        BestieDefinitions.validatedTrigger(
                                                                automation
                                                                        .definition()
                                                                        .trigger(),
                                                                calculator),
                                                        sampledAt,
                                                        catalog.tasks().entrySet().stream()
                                                                .filter(task -> task.getKey()
                                                                        .equals(catalog.automations()
                                                                                .get(id)
                                                                                .definition()
                                                                                .action()
                                                                                .task()))
                                                                .anyMatch(task -> catalog.permitsIndependentRuns(
                                                                        task.getKey(),
                                                                        task.getValue()
                                                                                .definition()))),
                                        List.of(
                                                BestieManagement.Action.SAVE,
                                                BestieManagement.Action.DELETE,
                                                BestieManagement.Action.RESET)));
                            }
                        });
                        final var overlayBestie = object(resolved.overlay().getOrDefault("bestie", Map.of()));
                        final var inheritance = object(overlayBestie.getOrDefault("inheritance", Map.of()));
                        final var removed = (List<?>) inheritance.getOrDefault(
                                page.equals("tasks") ? "removeTaskIds" : "removeAutomationIds", List.of());
                        removed.forEach(value -> {
                            final var id = (String) value;
                            if (target.isEmpty() || target.equals(id)) {
                                rows.add(new BestieManagement.Row(
                                        id,
                                        snapshot.revision(),
                                        id + " (removed by overlay)",
                                        Map.of(
                                                "status",
                                                "removed-by-overlay",
                                                "reset",
                                                "Restore inherited definition, if any"),
                                        List.of(BestieManagement.Action.RESET)));
                            }
                        });
                    }
                    return new BestieManagement.View(
                            page,
                            snapshot.revision(),
                            "available",
                            page.equals("settings")
                                    ? "SAVE input: {overlay: {...}} replaces the complete partial overlay, not the"
                                            + " redacted effective document. Never copy redaction placeholders."
                                            + " Reload/new runtime required; no activation."
                                    : "SAVE input: {definition: {...}}. Definitions replace completely. Include"
                                            + " reusable workspace policy explicitly; reusable folders are not cleaned."
                                            + " No run or schedule is activated here. Runtime actions require a"
                                            + " coordinator adapter.",
                            rows,
                            List.of(BestieManagement.Action.SAVE),
                            resolvedProjectIds);
                },
                (owner, command) -> {
                    if (page.equals("automations")
                            && command.action() == BestieManagement.Action.SAVE
                            && command.input().equals(Map.of("pauseOnly", true))) {
                        if (!command.consent() || command.target().isEmpty()) {
                            throw new SecurityException("Explicit automation pause consent required");
                        }
                        final var saved = configurationWrite(() -> service.pauseAutomation(
                                command.requestId(), command.expectedRevision(), command.target()));
                        return new BestieManagement.Result(
                                "applied", "Automation definition paused.", Map.of("revision", saved.revision()));
                    }
                    if (command.action() == BestieManagement.Action.SAVE
                            && command.input().containsKey("preserveHidden")) {
                        final var key = page.equals("settings") ? "overlay" : "definition";
                        if (!command.input().keySet().equals(Set.of(key, "preserveHidden"))
                                || !Boolean.TRUE.equals(command.input().get("preserveHidden"))) {
                            throw new IllegalArgumentException("Protected edit requires an editor draft");
                        }
                        final var draft = object(command.input().get(key));
                        final var saved = configurationWrite(() -> {
                            if (page.equals("tasks")) {
                                rejectRedaction(draft);
                                return service.editTask(
                                        command.requestId(), command.expectedRevision(), command.target(), draft);
                            }
                            return service.saveManagementDraft(
                                    command.requestId(), command.expectedRevision(), page, command.target(), draft);
                        });
                        return new BestieManagement.Result(
                                "applied",
                                "Draft saved. No run or activation requested.",
                                Map.of("revision", saved.revision()));
                    }
                    rejectRedaction(command.input());
                    if (page.equals("settings")) {
                        if (command.action() != BestieManagement.Action.SAVE
                                || !command.input().keySet().equals(Set.of("overlay"))) {
                            throw new IllegalArgumentException("Complete partial overlay required");
                        }
                        importOverlay(
                                service,
                                command.requestId(),
                                command.expectedRevision(),
                                mapper.toString(object(command.input().get("overlay"))));
                    } else {
                        final var resolved = service.resolve();
                        // The full configuration expectedRevision is the edit fence. targetRevision is
                        // the definition hash used by admission; it is not a configuration revision.
                        if (command.target().isEmpty()) {
                            throw new IllegalArgumentException("Definition identity required");
                        }
                        final var overlay = new LinkedHashMap<>(resolved.overlay());
                        final var bestie = new LinkedHashMap<>(object(overlay.getOrDefault("bestie", Map.of())));
                        final var definitions = new LinkedHashMap<>(object(bestie.getOrDefault(page, Map.of())));
                        final var inheritance =
                                new LinkedHashMap<>(object(bestie.getOrDefault("inheritance", Map.of())));
                        final var removalKey = page.equals("tasks") ? "removeTaskIds" : "removeAutomationIds";
                        final var removed =
                                new ArrayList<Object>((List<?>) inheritance.getOrDefault(removalKey, List.of()));
                        final var alreadyRemoved = removed.remove(command.target());
                        switch (command.action()) {
                            case SAVE -> {
                                if (!command.input().keySet().equals(Set.of("definition"))) {
                                    throw new IllegalArgumentException("Definition required");
                                }
                                definitions.put(
                                        command.target(), object(command.input().get("definition")));
                            }
                            case DELETE -> {
                                final var effective =
                                        object(object(resolved.effective().getOrDefault("bestie", Map.of()))
                                                .getOrDefault(page, Map.of()));
                                if (!effective.containsKey(command.target())
                                        && !(alreadyRemoved && definitions.containsKey(command.target()))) {
                                    throw new IllegalArgumentException("Unknown definition");
                                }
                                // Keep a definition to make removal valid for both inherited and overlay-only entries.
                                if (effective.containsKey(command.target())) {
                                    definitions.put(command.target(), effective.get(command.target()));
                                }
                                removed.add(command.target());
                            }
                            case RESET -> definitions.remove(command.target());
                            default -> throw new IllegalArgumentException("Unsupported configuration action");
                        }
                        inheritance.put(removalKey, removed);
                        bestie.put("inheritance", inheritance);
                        bestie.put(page, definitions);
                        overlay.put("bestie", bestie);
                        if (page.equals("tasks") && command.action() == BestieManagement.Action.DELETE) {
                            configurationWrite(() -> service.deleteTask(
                                    command.requestId(),
                                    command.expectedRevision(),
                                    mapper.toString(overlay),
                                    command.target()));
                            return done("Task removed. Cleanup queued for its runs; active or protected data is held.");
                        }
                        final var saved = importOverlay(
                                service, command.requestId(), command.expectedRevision(), mapper.toString(overlay));
                        if (page.equals("tasks") && command.action() == BestieManagement.Action.SAVE) {
                            return new BestieManagement.Result(
                                    "applied",
                                    "Configuration saved. Existing runtime/session unchanged; no paid action or activation.",
                                    Map.of("revision", saved.revision()));
                        }
                    }
                    return done(
                            "Configuration saved. Existing runtime/session unchanged; no paid action or activation.");
                });
    }

    private BestieConfigurationService.Snapshot importOverlay(
            final BestieConfigurationService service,
            final String requestId,
            final String expectedRevision,
            final String candidate) {
        return configurationWrite(() -> service.importOverlay(requestId, expectedRevision, candidate));
    }

    private BestieConfigurationService.Snapshot configurationWrite(
            final Supplier<BestieConfigurationService.Snapshot> write) {
        try {
            return write.get();
        } catch (final IllegalStateException failure) {
            // The existing file service predates typed conflict errors. Translate only its known
            // pre-commit conflicts; never label an I/O/unknown commit outcome as a safe rejection.
            if ("Stale Bestie configuration revision".equals(failure.getMessage())
                    || "Configuration changed during save".equals(failure.getMessage())) {
                throw new BestieJournal.JournalException("stale-revision", "Configuration changed");
            }
            throw failure;
        }
    }

    private void rejectRedaction(final Object value) {
        if ("<redacted>".equals(value)) {
            throw new IllegalArgumentException("Redacted settings are not editable values");
        }
        if (value instanceof Map<?, ?> map) {
            map.values().forEach(this::rejectRedaction);
        }
        if (value instanceof List<?> list) {
            list.forEach(this::rejectRedaction);
        }
    }

    private Map<String, Object> data(final Object value) {
        return object(mapper.fromString(Object.class, mapper.toString(value)));
    }

    private long revision(final BestieManagement.Command command) {
        return Long.parseLong(command.expectedRevision());
    }

    private BestieManagement.View view(
            final String page,
            final String message,
            final List<BestieManagement.Row> rows,
            final List<BestieManagement.Action> actions) {
        return new BestieManagement.View(
                page, Long.toString(journal.snapshot().revision()), "available", message, rows, actions);
    }

    private BestieManagement.Result done(final String message) {
        return new BestieManagement.Result("applied", message, Map.of());
    }

    private BestieManagement.Port port(
            final BiFunction<BestieManagement.Owner, String, BestieManagement.View> read,
            final BiFunction<BestieManagement.Owner, BestieManagement.Command, BestieManagement.Result> mutate) {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return completedFuture(read.apply(owner, target));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                return completedFuture(mutate.apply(owner, command));
            }
        };
    }
}
