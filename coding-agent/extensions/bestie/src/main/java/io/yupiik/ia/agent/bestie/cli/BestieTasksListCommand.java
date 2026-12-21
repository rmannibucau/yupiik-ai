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
import io.yupiik.ia.agent.bestie.management.BestieDefinitions;
import io.yupiik.ia.agent.core.io.Stdout;

@DefaultScoped
@Command(
        name = {"bestie", "tasks", "list"},
        description = "List bounded task and automation definitions and task execution policies without" + " dispatch.")
public class BestieTasksListCommand implements Runnable {
    private final Stdout stdout;
    private final BestieDefinitions definitions;
    private final JsonMapper mapper;

    public BestieTasksListCommand(
            final Conf options, final BestieDefinitions definitions, final JsonMapper mapper, final Stdout stdout) {
        this.stdout = stdout;
        this.definitions = definitions;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        stdout.stream().println(mapper.toString(definitions.snapshot()));
    }

    @RootConfiguration("bestie.tasks.list")
    public record Conf() {}
}
