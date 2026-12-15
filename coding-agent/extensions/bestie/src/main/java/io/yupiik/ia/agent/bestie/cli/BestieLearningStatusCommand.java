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
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.core.io.Stdout;

@DefaultScoped
@Command(
        name = {"bestie", "learning", "status"},
        description = "Read learning authority and charged usage without contacting a model or dispatching work.")
public class BestieLearningStatusCommand implements Runnable {
    private final Stdout stdout;
    private final BestieLearningLifecycle learning;
    private final JsonMapper mapper;

    public BestieLearningStatusCommand(
            final Conf options, final BestieLearningLifecycle learning, final JsonMapper mapper, final Stdout stdout) {
        this.stdout = stdout;
        this.learning = learning;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        stdout.stream().println(mapper.toString(learning.status()));
    }

    @RootConfiguration("bestie.learning.status")
    public record Conf() {}
}
