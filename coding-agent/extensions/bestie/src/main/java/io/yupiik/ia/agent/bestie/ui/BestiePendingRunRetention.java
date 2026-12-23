/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetention;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.ContentRetentions;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.SeparatedCommit;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.service.TaskRunCleanup.Selection;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/** Observes queued cleanup, not its authority to delete. Only opens evidence for visible candidates. */
final class BestiePendingRunRetention implements BestieManagement.Port {
    private static final String ADMISSION = "task-gc-admit";
    private static final String DELETION = "task-gc-delete";
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final BestieManagement.Port runs;
    private final DiagnosticService diagnostics;

    BestiePendingRunRetention(final BestieJournal journal, final JsonMapper mapper, final BestieManagement.Port runs) {
        this(journal, mapper, runs, null);
    }

    BestiePendingRunRetention(
            final BestieJournal journal,
            final JsonMapper mapper,
            final BestieManagement.Port runs,
            final DiagnosticService diagnostics) {
        this.journal = journal;
        this.mapper = mapper;
        this.runs = runs;
        this.diagnostics = diagnostics;
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner owner, final String target) {
        return runs.read(owner, target).thenApply(this::project).thenApply(view -> evidence(view, target));
    }

    // As with exception excerpts, never expand diagnostic bodies into lists or correlation searches.
    private BestieManagement.View evidence(final BestieManagement.View view, final String target) {
        if (diagnostics == null
                || target == null
                || target.isBlank()
                || view.rows().size() != 1) {
            return view;
        }
        final var row = view.rows().getFirst();
        if (!target.equals(row.id()) || !"worker-failed".equals(row.fields().get("reason"))) {
            return view;
        }
        try {
            final var fields = new LinkedHashMap<>(row.fields());
            fields.put(
                    "workerEvidence",
                    diagnostics.list(target, 16).stream()
                            .filter(event -> event.phase().startsWith("worker")
                                    || event.phase().startsWith("provider-"))
                            .map(event -> Instant.ofEpochMilli(event.createdAt()) + " " + event.phase() + " / "
                                    + event.reasonCode() + ": " + event.detail())
                            .toList());
            return withRows(
                    view,
                    List.of(new BestieManagement.Row(row.id(), row.revision(), row.title(), fields, row.actions())),
                    view.message());
        } catch (final RuntimeException unavailable) {
            return withRows(view, view.rows(), view.message() + " Worker diagnostics are unavailable.");
        }
    }

    @Override
    public CompletionStage<BestieManagement.View> latestRunForTask(
            final BestieManagement.Owner owner, final String taskId) {
        return runs.latestRunForTask(owner, taskId).thenApply(this::project);
    }

    @Override
    public CompletionStage<BestieManagement.View> runsByLogCorrelation(
            final BestieManagement.Owner owner, final String correlationId) {
        return runs.runsByLogCorrelation(owner, correlationId).thenApply(this::project);
    }

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner owner, final BestieManagement.Command command) {
        return runs.mutate(owner, command);
    }

    private BestieManagement.View project(final BestieManagement.View view) {
        if (view.rows().isEmpty()) {
            return view;
        }
        try {
            return journal.inspect(inspection -> project(view, inspection));
        } catch (final RuntimeException unavailable) {
            // Optional evidence must not hide the recorded run or leak failed storage reads.
            return withRows(view, view.rows(), view.message() + " Pending retention status is unavailable.");
        }
    }

    private BestieManagement.View project(final BestieManagement.View view, final BestieJournal.Inspection inspection) {
        final var snapshot = inspection.snapshot();
        if (!view.revision().equals(Long.toString(snapshot.revision()))) {
            return withRows(view, view.rows(), view.message() + " Pending retention status changed; refresh Runs.");
        }

        final var pending = pending(snapshot, inspection);
        if (pending.isEmpty()) {
            return view;
        }
        final var visible = new HashSet<String>();
        view.rows().forEach(row -> visible.add(row.id()));
        final var selected = new HashMap<String, List<Trigger>>();
        for (final var trigger : pending.values()) {
            final var selection = mapper.fromBytes(Selection.class, bytes(inspection, trigger.selection()));
            if (selection.candidates().keySet().stream().noneMatch(visible::contains)
                    || trigger.result() != null
                            && !"applied"
                                    .equals(mapper.fromBytes(Map.class, bytes(inspection, trigger.result()))
                                            .get("status"))) {
                continue;
            }
            selection.candidates().forEach((id, value) -> {
                if (visible.contains(id)) {
                    selected.computeIfAbsent(id, ignored -> new ArrayList<>())
                            .add(new Trigger(trigger.result() != null, value));
                }
            });
        }
        if (selected.isEmpty()) {
            return view;
        }

        final var latest = snapshot.entries().reversed().stream()
                .filter(entry -> entry.operation() == BestieJournal.Operation.PUT && "coordinator".equals(entry.kind()))
                .findFirst()
                .orElseThrow();
        final var state = mapper.fromBytes(SeparatedCommit.class, bytes(inspection, latest));
        final var pendingOccurrences = new HashSet<String>();
        state.schedules().values().forEach(schedule -> {
            if (schedule.pendingOccurrence() != null) {
                pendingOccurrences.add(schedule.pendingOccurrence());
            }
        });
        final var pins = new HashSet<String>();
        state.runs().values().forEach(run -> pins.addAll(run.spec().pins().values()));
        final var deliveries = new HashMap<String, BestieJournal.Entry>();
        final var holds = new HashSet<String>();
        final var privacy = new HashSet<String>();
        final var retentions = new ArrayList<BestieJournal.Entry>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() == BestieJournal.Operation.PUT) {
                final var kind = entry.kind();
                if ("inbox-content".equals(kind)) {
                    deliveries.put(entry.entityId(), entry);
                }
                if (kind.contains("hold") || kind.contains("pin") || kind.contains("effect")) {
                    holds.add(entry.entityId());
                }
                if ("run-privacy-fence".equals(kind)) {
                    privacy.add(entry.entityId());
                }
                if ("run-retention".equals(kind)) {
                    retentions.add(entry);
                }
            }
        }
        final var now = Instant.now();
        final var deadlines = new HashMap<String, ContentRetention>();
        var deadlinesAvailable = true;
        if (selected.values().stream().flatMap(List::stream).anyMatch(trigger -> !trigger.deletion())) {
            try {
                for (final var entry : retentions) {
                    mapper.fromBytes(ContentRetentions.class, bytes(inspection, entry))
                            .runs()
                            .forEach((id, fence) -> {
                                if (selected.containsKey(id)) {
                                    deadlines.merge(
                                            id,
                                            fence,
                                            (a, b) -> new ContentRetention(
                                                    b.generation(),
                                                    b.terminalAt(),
                                                    Instant.parse(a.expiresAt()).isBefore(Instant.parse(b.expiresAt()))
                                                            ? a.expiresAt()
                                                            : b.expiresAt(),
                                                    a.redacted() || b.redacted()));
                                }
                            });
                }
            } catch (final RuntimeException unavailable) {
                deadlinesAvailable = false;
            }
        }
        final var observedDeadlines = deadlinesAvailable;
        final var accounting = new RunBudgetLedger(journal, Clock.systemUTC())
                .projectStates(snapshot, entry -> bytes(inspection, entry));
        return withRows(
                view,
                view.rows().stream()
                        .map(row -> {
                            final var id = row.id();
                            final var run = state.runs().get(id);
                            final var triggers = selected.get(id);
                            if (run == null || !id.equals(run.id()) || triggers == null) {
                                return row;
                            }
                            final var terminal = state.terminals().get(id);
                            final var deletion = triggers.stream()
                                    .anyMatch(trigger -> trigger.deletion()
                                            && run.spec().taskId().equals(trigger.value()));
                            // A preparation can list all prior terminal owners. Only maintenance evaluates the
                            // live
                            // admission-age ceiling; a queued check is not a claim that the owner has expired.
                            final var admission = terminal != null
                                    && triggers.stream()
                                            .anyMatch(trigger -> !trigger.deletion()
                                                    && Instant.parse(trigger.value())
                                                            .isAfter(Instant.parse(terminal.terminalAt())));
                            if (!deletion && !admission) {
                                return row;
                            }

                            final var reasons = new ArrayList<String>();
                            final var deadline = deadlines.get(id);
                            if (!deletion
                                    && observedDeadlines
                                    && deadline != null
                                    && deadline.redacted()
                                    && deadline.generation() == run.generation()
                                    && deadline.terminalAt().equals(terminal.terminalAt())) {
                                // Rollover cannot pass a durable redaction fence's recorded expiry, even after
                                // clock rollback.
                                final var terminalAt = Instant.parse(terminal.terminalAt());
                                final var admittedAge =
                                        Duration.between(terminalAt, Instant.parse(deadline.expiresAt()));
                                if (!new RetentionRules(admittedAge)
                                        .evaluate(
                                                RetentionRules.Category.ROUTINE_HISTORY,
                                                terminalAt,
                                                null,
                                                now,
                                                false,
                                                false)
                                        .eligible()) {
                                    reasons.add("recorded-expiry-pending");
                                }
                            }
                            if (!run.status().terminal()
                                    || terminal == null
                                    || terminal.generation() != run.generation()) {
                                reasons.add("terminal-transition-required");
                            }
                            if (run.claimsHeld()) {
                                reasons.add("claims-held");
                            }
                            if (!Integer.valueOf(2).equals(state.contentVersion())
                                    || !state.isolatedRuns().contains(id)) {
                                reasons.add("isolation-unverified");
                            }
                            if (pendingOccurrences.contains(run.intent())) {
                                reasons.add("schedule-occurrence-pending");
                            }
                            if (pins.contains(id)) {
                                reasons.add("pinned");
                            }
                            if (holds.contains(id)) {
                                reasons.add("retention-hold-recorded");
                            }
                            final var outcome = run.outcome();
                            if (outcome != null
                                    && (!outcome.artifacts().isEmpty()
                                            || !outcome.evidence().isEmpty()
                                            || outcome.checkpoint() != null)) {
                                reasons.add("outcome-references");
                            }
                            try {
                                final var usage = accounting.apply(id);
                                if (usage != null
                                        && usage.requests().values().stream().anyMatch(request -> !request.settled())) {
                                    reasons.add("accounting-unsettled");
                                }
                                if (!delivered(
                                        inspection,
                                        run,
                                        privacy.contains(id),
                                        deliveries.get(PrivateArtifacts.transactionKey("run-inbox", id)))) {
                                    reasons.add("delivery-unverified");
                                }
                            } catch (final RuntimeException unavailable) {
                                reasons.add("retention-evidence-unavailable");
                            }
                            if (!deletion
                                    && !observedDeadlines
                                    && !reasons.contains("retention-evidence-unavailable")) {
                                reasons.add("retention-evidence-unavailable");
                            }
                            final var fields = new LinkedHashMap<>(row.fields());
                            fields.put(
                                    "pendingRetention",
                                    Map.of(
                                            "trigger",
                                            deletion ? "task-deletion" : "same-task-admission",
                                            "holds",
                                            List.copyOf(reasons)));
                            return new BestieManagement.Row(id, row.revision(), row.title(), fields, row.actions());
                        })
                        .toList(),
                view.message());
    }

    private Map<String, Publication> pending(
            final BestieJournal.Snapshot snapshot, final BestieJournal.Inspection inspection) {
        final var confirmed = new HashMap<String, BestieJournal.Entry>();
        final var preparing = new HashMap<String, BestieJournal.Entry>();
        final var pending = new LinkedHashMap<String, Publication>();
        for (final var entry : snapshot.entries()) {
            if (entry.operation() != BestieJournal.Operation.PUT) {
                continue;
            }
            switch (entry.kind()) {
                case ADMISSION, DELETION -> preparing.put(entry.entityId(), entry);
                case "coordinator" -> {
                    final var trigger = preparing.remove(entry.transactionId());
                    if (trigger != null && ADMISSION.equals(trigger.kind())) {
                        pending.put(trigger.entityId(), new Publication(trigger, null));
                    }
                }
                case "config-intent" -> {
                    final var trigger = preparing.remove(entry.entityId());
                    if (trigger != null
                            && DELETION.equals(trigger.kind())
                            && Long.toString(trigger.sequence())
                                    .equals(String.valueOf(mapper.fromBytes(Map.class, bytes(inspection, entry))
                                            .get("cleanupSequence")))) {
                        confirmed.put(entry.entityId(), trigger);
                    }
                }
                case "config-result" -> {
                    final var trigger = confirmed.remove(entry.entityId());
                    if (trigger != null && DELETION.equals(trigger.kind())) {
                        preparing.remove(entry.entityId());
                        pending.put(trigger.entityId(), new Publication(trigger, entry));
                    }
                }
                case "task-gc-done" -> pending.remove(entry.entityId());
                default -> {}
            }
        }
        return pending;
    }

    private boolean delivered(
            final BestieJournal.Inspection inspection,
            final Run run,
            final boolean privacyFenced,
            final BestieJournal.Entry entry) {
        if (privacyFenced
                || entry == null
                || inspection.snapshot().exclusions().contains(entry.digests().getFirst())) {
            return false;
        }
        final var content = mapper.fromBytes(InboxService.Stored.class, bytes(inspection, entry))
                .content();
        // A matching receipt is necessary, not sufficient: maintenance also compares retained summary
        // text.
        return run.id().equals(content.runId()) && run.status().toJsonString().equals(content.outcome());
    }

    private byte[] bytes(final BestieJournal.Inspection inspection, final BestieJournal.Entry entry) {
        return inspection.readBlob(entry.digests().getFirst());
    }

    private BestieManagement.View withRows(
            final BestieManagement.View view, final List<BestieManagement.Row> rows, final String message) {
        return new BestieManagement.View(
                view.page(), view.revision(), view.status(), message, rows, view.actions(), view.resolvedProjectIds());
    }

    private record Publication(BestieJournal.Entry selection, BestieJournal.Entry result) {}

    private record Trigger(boolean deletion, String value) {}
}
