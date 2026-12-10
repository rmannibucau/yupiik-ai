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
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.io.Stdout;

@DefaultScoped
@Command(
        name = {"bestie", "activity"},
        description = "Read bounded Activity and storage monitoring without model calls or work dispatch.")
public class BestieActivityCommand implements Runnable {
    private final Stdout stdout;
    private final BestieManagement management;
    private final BestieManagement.Owner owner;
    private final JsonMapper mapper;

    public BestieActivityCommand(
            final Conf configuration,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final Stdout stdout,
            final JsonMapper mapper) {
        this.stdout = stdout;
        this.management = management;
        this.owner = owner;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        stdout.stream()
                .println(mapper.toString(management
                        .read(owner, "activity", "")
                        .toCompletableFuture()
                        .join()
                        .json()));
    }

    @RootConfiguration("bestie.activity")
    public record Conf() {}
}
