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
                                view.actions()));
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
                final var snapshot = coordinator.snapshot();
                final var rows = snapshot.runs().stream()
                        .filter(run -> target.isEmpty() || target.equals(run.id()))
                        .limit(1000)
                        .map(run -> new BestieManagement.Row(
                                run.id(),
                                Long.toString(run.generation()),
                                run.taskId() == null ? run.id() : run.taskId(),
                                data(run),
                                switch (run.status()) {
                                    case WAITING, BLOCKED ->
                                        List.of(BestieManagement.Action.CANCEL, BestieManagement.Action.RESUME);
                                    case QUEUED, PREPARING, RUNNING, FINISHING ->
                                        List.of(BestieManagement.Action.CANCEL);
                                    default -> List.of();
                                }))
                        .toList();
                return completedFuture(new BestieManagement.View(
                        "runs",
                        Long.toString(snapshot.revision()),
                        "observed",
                        "Committed coordinator observations; not proof of process termination. Reconciliation is"
                                + " unavailable: no explicit evidence-qualified management API is connected.",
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
                final var run =
                        switch (command.action()) {
                            case CANCEL ->
                                coordinator.cancel(owner.id(), command.requestId(), command.target(), generation);
                            case RESUME ->
                                coordinator.resume(owner.id(), command.requestId(), command.target(), generation);
                            default -> throw new BestieManagement.UnavailableException();
                        };
                return completedFuture(new BestieManagement.Result(
                        "recorded", "Control request recorded; cancellation is not termination proof.", data(run)));
            }
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> data(final Object value) {
        return (Map<String, Object>) mapper.fromString(Object.class, mapper.toString(value));
    }
}
