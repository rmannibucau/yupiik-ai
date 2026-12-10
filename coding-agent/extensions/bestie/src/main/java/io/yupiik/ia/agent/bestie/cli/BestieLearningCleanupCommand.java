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
import java.io.IOException;
import java.io.UncheckedIOException;

@DefaultScoped
@Command(
        name = {"bestie", "learning", "cleanup"},
        description = "Delete abandoned private learning staging through controlled purge, without models or consent.")
public class BestieLearningCleanupCommand implements Runnable {
    private final BestieLearningLifecycle learning;
    private final JsonMapper mapper;
    private final Stdout stdout;

    public BestieLearningCleanupCommand(
            final Conf options, final BestieLearningLifecycle learning, final JsonMapper mapper, final Stdout stdout) {
        this.learning = learning;
        this.mapper = mapper;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        try {
            stdout.stream().println(mapper.toString(learning.cleanupStaging()));
        } catch (final IOException failure) {
            throw new UncheckedIOException("Learning staging cleanup unavailable", failure);
        }
    }

    @RootConfiguration("bestie.learning.cleanup")
    public record Conf() {}
}
