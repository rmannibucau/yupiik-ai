/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.Map;

@DefaultScoped
@Command(
        name = {"bestie", "runs", "reconcile"},
        description =
                "Inspect an exact held run or release verified claims after a completed drain. Never retries work.")
public class BestieRunsReconcileCommand implements Runnable {
    private final Conf options;
    private final BestieCoordinator coordinator;
    private final JsonMapper mapper;
    private final Stdout stdout;

    public BestieRunsReconcileCommand(
            final Conf options, final BestieCoordinator coordinator, final JsonMapper mapper, final Stdout stdout) {
        this.options = options;
        this.coordinator = coordinator;
        this.mapper = mapper;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        final var result = coordinator.recoverFailedRun(options.run(), options.generation(), options.apply());
        stdout.stream()
                .println(mapper.toString(Map.of(
                        "runId",
                        result.runId(),
                        "generation",
                        result.generation(),
                        "status",
                        result.status(),
                        "blockers",
                        result.blockers())));
    }

    @RootConfiguration("bestie.runs.reconcile")
    public record Conf(
            @Property(required = true, documentation = "Exact existing run ID.")
            String run,

            @Property(required = true, documentation = "Exact attempt generation.")
            long generation,

            @Property(defaultValue = "false", documentation = "Release only if all checks pass; default is inspect.")
            boolean apply) {}
}
