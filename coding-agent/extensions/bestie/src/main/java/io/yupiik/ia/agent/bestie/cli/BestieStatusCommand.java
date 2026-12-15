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
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieTuiContribution;
import io.yupiik.ia.agent.core.io.Stdout;

/** Status is the same authenticated projection as both UIs, never a controller activation. */
@DefaultScoped
@Command(
        name = {"bestie", "status"},
        description = "Inspect model-free Activity and storage; --json emits the management projection.")
public class BestieStatusCommand implements Runnable {
    private final Conf options;
    private final BestieManagement management;
    private final BestieManagement.Owner owner;
    private final Stdout stdout;
    private final JsonMapper mapper;

    public BestieStatusCommand(
            final Conf options,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final Stdout stdout,
            final JsonMapper mapper) {
        this.options = options;
        this.management = management;
        this.owner = owner;
        this.stdout = stdout;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        final var view =
                management.read(owner, "activity", "").toCompletableFuture().join();
        if (options.json()) {
            stdout.stream().println(mapper.toString(view.json()));
        } else {
            stdout.stream().println(BestieTuiContribution.escape(view.status() + ": " + view.message()));
            view.rows()
                    .forEach(row ->
                            stdout.stream().println(BestieTuiContribution.escape(mapper.toString(row.fields()))));
        }
    }

    @RootConfiguration("bestie.status")
    public record Conf(
            @Property(defaultValue = "false", documentation = "Emit the same JSON projection as web/TUI management.")
            boolean json) {}
}
