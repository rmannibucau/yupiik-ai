/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.io.Stdout;

@DefaultScoped
@Command(
        name = {"bestie", "runs", "acknowledge-effects"},
        description =
                "After a completed drain, explicitly accept unknown effects for one exact failed attempt. Never replays it.")
public class BestieRunsAcknowledgeEffectsCommand implements Runnable {
    private final Conf options;
    private final BestieCoordinator coordinator;
    private final BestieManagement.Owner owner;
    private final JsonMapper mapper;
    private final Stdout stdout;

    public BestieRunsAcknowledgeEffectsCommand(
            final Conf options,
            final BestieCoordinator coordinator,
            final BestieManagement.Owner owner,
            final JsonMapper mapper,
            final Stdout stdout) {
        this.options = options;
        this.coordinator = coordinator;
        this.owner = owner;
        this.mapper = mapper;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        if (!options.acceptDuplicateEffects()) {
            throw new IllegalArgumentException("Inspect the exact run with bestie runs reconcile first. "
                    + "Prior effects may already have happened and a queued successor may run immediately once scheduling resumes. "
                    + "Explicitly accept that risk with --accept-duplicate-effects true.");
        }
        BestieRunsReconcileCommand.print(
                coordinator.acknowledgeUnknownEffects(
                        owner.id(), options.requestId(), options.run(), options.generation()),
                mapper,
                stdout);
    }

    @RootConfiguration("bestie.runs.acknowledge-effects")
    public record Conf(
            @Property(required = true, documentation = "Exact held run ID, not its queued successor.")
            String run,

            @Property(required = true, documentation = "Exact attempt generation.")
            long generation,

            @Property(
                    value = "request-id",
                    required = true,
                    documentation = "Stable ID for this owner decision; reuse only for this exact request.")
            String requestId,

            @Property(
                    value = "accept-duplicate-effects",
                    defaultValue = "false",
                    documentation =
                            "Accept possible duplicate external effects and immediate successor execution after scheduling resumes.")
            boolean acceptDuplicateEffects) {}
}
