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
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.IOException;
import java.io.UncheckedIOException;

/** Explicit one-batch request to an already running trusted controller; never activates a service. */
@DefaultScoped
@Command(
        name = {"bestie", "learn"},
        description = "Run one explicitly authorized, idle, bounded learning batch; never start a loop.")
public class BestieLearningTickCommand implements Runnable {
    private final Stdout stdout;
    private final ServiceControlClient learning;
    private final JsonMapper mapper;

    public BestieLearningTickCommand(
            final Conf options, final ServiceControlClient learning, final JsonMapper mapper, final Stdout stdout) {
        this.stdout = stdout;
        this.learning = learning;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        try {
            stdout.stream().println(mapper.toString(learning.learn()));
        } catch (final IOException failure) {
            throw new UncheckedIOException(
                    "Learning batch unconfirmed: an authenticated running controller is required; do not"
                            + " retry blindly",
                    failure);
        }
    }

    @RootConfiguration("bestie.learn")
    public record Conf() {}
}
