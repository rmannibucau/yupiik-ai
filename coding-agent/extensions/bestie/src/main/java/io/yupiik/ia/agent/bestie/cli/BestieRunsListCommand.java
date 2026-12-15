/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.core.io.Stdout;

@DefaultScoped
@Command(
        name = {"bestie", "runs", "list"},
        description = "Read last-committed runs without starting a controller or worker.")
public class BestieRunsListCommand implements Runnable {
    private final Stdout stdout;
    private final BestieRuns runs;
    private final JsonMapper mapper;

    public BestieRunsListCommand(
            final Conf options, final BestieRuns runs, final JsonMapper mapper, final Stdout stdout) {
        this.stdout = stdout;
        this.runs = runs;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        stdout.stream().println(mapper.toString(runs.snapshot()));
    }

    @RootConfiguration("bestie.runs.list")
    public record Conf() {}
}
