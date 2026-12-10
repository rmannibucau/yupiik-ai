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
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.management.BestieActivity;
import io.yupiik.ia.agent.bestie.management.BestieDefinitions;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;

/** Adapts existing controller-owned services; never owns their lifetime or activates work. */
public final class BestieServicePages {
    private final JsonMapper mapper;
    private final BestieJournal journal;

    public BestieServicePages(final JsonMapper mapper, final BestieJournal journal) {
        this.mapper = mapper;
        this.journal = journal;
    }

    /** Persisted observations are not a live coordinator connection or evidence of termination. */
    public BestieManagement.Port runs(final BestieRuns service) {
        return port(
                (owner, target) -> {
                    final var snapshot = service.snapshot();
                    final var revision = Long.toString(snapshot.revision());
                    final var rows = snapshot.runs().stream()
                            .filter(run -> target.isEmpty() || target.equals(run.id()))
                            .limit(1000)
                            .map(run -> new BestieManagement.Row(
                                    run.id(),
                                    revision,
                                    run.taskId() == null ? run.id() : run.taskId(),
                                    data(run),
                                    List.of()))
                            .toList();
                    return new BestieManagement.View(
                            "runs",
                            revision,
                            snapshot.recorded() ? "last-recorded" : "unavailable",
                            "Last committed observations only (maximum 1000). No controller liveness or worker"
                                    + " termination evidence. Missing state is unknown, not idle. Runtime actions require"
                                    + " the authenticated coordinator owner.",
                            rows,
                            List.of());
                },
                (owner, command) -> {
                    throw new BestieManagement.UnavailableException();
                });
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
                        snapshot.automations().stream()
                                .filter(automation -> target.isEmpty() || target.equals(automation.id()))
                                .forEach(automation -> rows.add(new BestieManagement.Row(
                                        automation.id(),
                                        automation.revision(),
                                        automation.id(),
                                        data(automation),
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
                                    data(item),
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
                    final var rows = service.list().stream()
                            .filter(item -> target.isEmpty() || item.reportId().equals(target))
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
        return port(
                (owner, run) -> {
                    final var rows = run.isEmpty()
                            ? List.<BestieManagement.Row>of()
                            : service.list(run, 1000).stream()
                                    .map(event -> new BestieManagement.Row(
                                            event.eventId(),
                                            Long.toString(event.createdAt()),
                                            event.reasonCode(),
                                            data(event),
                                            List.of(BestieManagement.Action.PURGE)))
                                    .toList();
                    return view(
                            "diagnostics",
                            "Select a run identity to inspect sanitized events (maximum 1000). This is not a raw host"
                                    + " log or learning evidence.",
                            rows,
                            List.of());
                },
                (owner, command) -> {
                    if (command.action() != BestieManagement.Action.PURGE) {
                        throw new IllegalArgumentException("Unsupported diagnostic action");
                    }
                    service.purge(command.requestId(), revision(command), command.target());
                    return done("Controlled diagnostic body purged; independent safety receipts remain.");
                });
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
                        final var bestie = object(snapshot.effective().getOrDefault("bestie", Map.of()));
                        object(bestie.getOrDefault(page, Map.of())).forEach((id, definition) -> {
                            if (target.isEmpty() || target.equals(id)) {
                                rows.add(new BestieManagement.Row(
                                        id,
                                        page.equals("tasks")
                                                ? catalog.tasks().get(id).revision()
                                                : catalog.automations().get(id).revision(),
                                        id,
                                        object(definition),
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
                            List.of(BestieManagement.Action.SAVE));
                },
                (owner, command) -> {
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
        try {
            return service.importOverlay(requestId, expectedRevision, candidate);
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
