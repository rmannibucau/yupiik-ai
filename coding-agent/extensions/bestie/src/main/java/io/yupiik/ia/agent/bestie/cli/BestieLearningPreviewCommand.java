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

/** Local-owner disclosure inspection; deliberately not an agent tool or a diagnostic log. */
@DefaultScoped
@Command(
        name = {"bestie", "learning", "preview"},
        description = "Print sensitive exact selected learning inputs locally, without models or consent grants. "
                + "A later tick must independently reselect and revalidate; this preview grants nothing.")
public class BestieLearningPreviewCommand implements Runnable {
    private final BestieLearningLifecycle learning;
    private final JsonMapper mapper;
    private final Stdout stdout;

    public BestieLearningPreviewCommand(
            final Conf options, final BestieLearningLifecycle learning, final JsonMapper mapper, final Stdout stdout) {
        this.learning = learning;
        this.mapper = mapper;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        stdout.stream().println(mapper.toString(learning.preview()));
    }

    @RootConfiguration("bestie.learning.preview")
    public record Conf() {}
}
