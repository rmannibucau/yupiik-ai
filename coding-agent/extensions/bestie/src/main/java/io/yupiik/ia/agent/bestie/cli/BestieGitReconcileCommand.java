/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.git.BestieGitService;
import io.yupiik.ia.agent.core.io.Stdout;

/** Local trusted owner only; never supplied to worker/task command routing. */
@DefaultScoped
@Command(
        name = {"bestie", "git", "reconcile"},
        description = "Observe one existing Git publication read-only; never retry writes or release"
                + " resource/worker debt.")
public class BestieGitReconcileCommand implements Runnable {
    private final Conf options;
    private final CoordinatorRecords coordinator;
    private final BestieGitService git;
    private final JsonMapper mapper;
    private final Stdout stdout;

    public BestieGitReconcileCommand(
            final Conf options,
            final CoordinatorRecords coordinator,
            final BestieGitService git,
            final JsonMapper mapper,
            final Stdout stdout) {
        this.options = options;
        this.coordinator = coordinator;
        this.git = git;
        this.mapper = mapper;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        stdout.stream().println(mapper.toString(git.reconcile(coordinator, options.run(), options.operation())));
    }

    @RootConfiguration("bestie.git.reconcile")
    public record Conf(
            @Property(documentation = "Exact existing logical run identity; no new run is admitted.")
            String run,

            @Property(documentation = "Exact durable publication operation identity; never a retry identity.")
            String operation) {}
}
