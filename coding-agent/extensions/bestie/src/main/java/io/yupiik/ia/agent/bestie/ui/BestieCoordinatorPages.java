/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieControllerCommand;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/** Management requests use the coordinator's durable caller-scoped receipts; never a frontend task runner. */
public final class BestieCoordinatorPages implements BestieUiComposition.Coordinator {
    private final BestieCoordinator coordinator;
    private final JsonMapper mapper;

    public BestieCoordinatorPages(final BestieCoordinator coordinator, final JsonMapper mapper) {
        this.coordinator = coordinator;
        this.mapper = mapper;
    }

    @Override
    public BestieManagement.Port tasks(final BestieManagement.Port definitions) {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return definitions
                        .read(owner, target)
                        .thenApply(view -> new BestieManagement.View(
                                view.page(),
                                view.revision(),
                                view.status(),
                                view.message(),
                                view.rows().stream()
                                        .map(row -> new BestieManagement.Row(
                                                row.id(),
                                                row.revision(),
                                                row.title(),
                                                row.fields(),
                                                "removed-by-overlay"
                                                                .equals(row.fields()
                                                                        .get("status"))
                                                        ? row.actions()
                                                        : java.util.stream.Stream.concat(
                                                                        row.actions().stream(),
                                                                        java.util.stream.Stream.of(
                                                                                BestieManagement.Action.RUN))
                                                                .distinct()
                                                                .toList()))
                                        .toList(),
                                view.actions(),
                                view.resolvedProjectIds()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                if (command.action() != BestieManagement.Action.RUN) {
                    return definitions.mutate(owner, command);
                }
                if (!Set.of("values").containsAll(command.input().keySet())) {
                    throw new IllegalArgumentException("Typed task values required");
                }
                final var inputs =
                        mapper.fromString(BestieControllerCommand.Inputs.class, mapper.toString(command.input()));
                final var run = coordinator.runNow(
                        owner.id(),
                        command.requestId(),
                        command.target(),
                        command.targetRevision(),
                        inputs.values() == null ? Map.of() : inputs.values());
                return completedFuture(new BestieManagement.Result(
                        "admitted", "Durable admission only; execution and delivery are separate.", data(run)));
            }
        };
    }

    @Override
    public BestieManagement.Port automations(final BestieManagement.Port definitions) {
        return definitions;
    }

    @Override
    public BestieManagement.Port runs() {
        return new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return runs(coordinator.recentRuns(target, 1000));
            }

            @Override
            public CompletionStage<BestieManagement.View> latestRunForTask(
                    final BestieManagement.Owner owner, final String taskId) {
                return runs(coordinator.latestRunForTask(taskId));
            }

            @Override
            public CompletionStage<BestieManagement.View> runsByLogCorrelation(
                    final BestieManagement.Owner owner, final String correlationId) {
                return runs(coordinator.runsByLogCorrelation(correlationId));
            }

            private CompletionStage<BestieManagement.View> runs(
                    final io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Observation snapshot) {
                final var rows = snapshot.runs().stream()
                        .map(run -> new BestieManagement.Row(
                                run.id(),
                                Long.toString(run.generation()),
                                run.taskId() == null ? run.id() : run.taskId(),
                                BestieServicePages.runFields(run, runData(run)),
                                switch (run.status()) {
                                    case WAITING, BLOCKED ->
                                        List.of(BestieManagement.Action.CANCEL, BestieManagement.Action.RESUME);
                                    case QUEUED, PREPARING, RUNNING, FINISHING ->
                                        List.of(BestieManagement.Action.CANCEL);
                                    case RECONCILIATION_REQUIRED ->
                                        run.claimsHeld()
                                                ? run.cancelRequested()
                                                        ? List.of(
                                                                BestieManagement.Action.CHECK_RECOVERY,
                                                                BestieManagement.Action.RECONCILE,
                                                                BestieManagement.Action.ACKNOWLEDGE_UNKNOWN_EFFECTS)
                                                        : List.of(
                                                                BestieManagement.Action.CHECK_RECOVERY,
                                                                BestieManagement.Action.RECONCILE,
                                                                BestieManagement.Action.ACKNOWLEDGE_UNKNOWN_EFFECTS,
                                                                BestieManagement.Action.CANCEL)
                                                : List.of();
                                    case CANCELLATION_PENDING ->
                                        run.cancelRequested() ? List.of() : List.of(BestieManagement.Action.CANCEL);
                                    default -> List.of();
                                }))
                        .toList();
                return completedFuture(new BestieManagement.View(
                        "runs",
                        Long.toString(snapshot.revision()),
                        "observed",
                        "For a queued run, open the run holding its claims. Cancel active work or review held recovery on that exact run.",
                        rows,
                        List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                if (!command.input().isEmpty()) {
                    throw new IllegalArgumentException("Run control does not accept input");
                }
                final var generation = Long.parseLong(command.targetRevision());
                if (generation < 0) {
                    throw new IllegalArgumentException("Invalid run generation");
                }
                final var checking = command.action() == BestieManagement.Action.CHECK_RECOVERY;
                if (checking
                        || command.action() == BestieManagement.Action.RECONCILE
                        || command.action() == BestieManagement.Action.ACKNOWLEDGE_UNKNOWN_EFFECTS) {
                    final var recovery = coordinator.ownerRecovery(
                            checking
                                    ? BestieCoordinator.RecoveryAction.CHECK
                                    : command.action() == BestieManagement.Action.RECONCILE
                                            ? BestieCoordinator.RecoveryAction.RELEASE
                                            : BestieCoordinator.RecoveryAction.ACKNOWLEDGE,
                            owner.id(),
                            command.requestId(),
                            command.target(),
                            generation);
                    final var message =
                            switch (recovery.status()) {
                                case "released" ->
                                    checking
                                            ? "Claims were already released; this check changed nothing."
                                            : "Run closed as failed; claims released without replay. Service admission controls are unchanged.";
                                case "ready" ->
                                    "No blocking condition was reported at check time. Nothing was released; a separate recovery request rechecks the evidence.";
                                case "held" -> "Claims remain held.";
                                case "unknown" ->
                                    "Recovery result unknown. Check this run and generation again before taking action.";
                                case "blocked-by-claims" ->
                                    recovery.blockers().contains("claim-holders-truncated")
                                            ? "Blocked by claims. The holder list is incomplete; refresh the Runs view."
                                            : "Blocked by claims. Inspect the listed holders.";
                                default -> "No change.";
                            };
                    final var fields = new LinkedHashMap<String, Object>();
                    fields.put("runId", recovery.runId());
                    // A check must round-trip even generations outside JavaScript's safe integer range.
                    fields.put("generation", checking ? Long.toString(recovery.generation()) : recovery.generation());
                    fields.put("runStatus", recovery.runStatus());
                    fields.put("reason", recovery.reason());
                    fields.put("independentRuns", recovery.independentRuns());
                    fields.put("settlement", recovery.settlement());
                    fields.put("blockers", recovery.blockers());
                    fields.put("guidance", recovery.guidance());
                    if (!"unknown".equals(recovery.status())
                            && !(recovery.blockedBy().isEmpty()
                                    && recovery.blockers().contains("claim-holders-truncated"))) {
                        fields.put("blockedBy", claimHolderData(recovery.blockedBy()));
                    }
                    return completedFuture(new BestieManagement.Result(
                            !checking && "released".equals(recovery.status()) ? "recorded" : recovery.status(),
                            message,
                            fields));
                }
                final var run =
                        switch (command.action()) {
                            case CANCEL ->
                                coordinator.cancel(owner.id(), command.requestId(), command.target(), generation);
                            case RESUME ->
                                coordinator.resume(owner.id(), command.requestId(), command.target(), generation);
                            default -> throw new BestieManagement.UnavailableException();
                        };
                return completedFuture(new BestieManagement.Result(
                        "recorded", "Control request recorded; cancellation is not termination proof.", runData(run)));
            }

            private Map<String, Object> runData(final RunView run) {
                final var fields = new LinkedHashMap<>(data(run));
                fields.put("status", run.status().toJsonString());
                fields.put("blockedBy", claimHolderData(run.blockedBy()));
                return fields;
            }

            private List<Map<String, Object>> claimHolderData(
                    final List<io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.ClaimHolder> holders) {
                return holders.stream()
                        .<Map<String, Object>>map(holder -> {
                            final var fields = new LinkedHashMap<String, Object>();
                            fields.put("runId", holder.runId());
                            fields.put("generation", holder.generation());
                            fields.put("status", holder.status().toJsonString());
                            fields.put("reason", holder.reason());
                            return fields;
                        })
                        .toList();
            }
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> data(final Object value) {
        return (Map<String, Object>) mapper.fromString(Object.class, mapper.toString(value));
    }
}
