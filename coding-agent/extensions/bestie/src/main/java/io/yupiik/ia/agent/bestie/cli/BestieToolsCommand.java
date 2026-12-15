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
import io.yupiik.ia.agent.bestie.ui.BestieCustomToolChoices;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.io.Stdout;

/** Safe name/description/trust-key discovery, never configuration or execution. */
@DefaultScoped
@Command(
        name = {"bestie", "tools"},
        description = "Discover policy-filtered custom tool names and exact owner trust keys without executing tools.")
public class BestieToolsCommand implements Runnable {
    private final Conf options;
    private final BestieManagement management;
    private final BestieManagement.Owner owner;
    private final Stdout stdout;
    private final JsonMapper mapper;

    public BestieToolsCommand(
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
        stdout.stream()
                .println(mapper.toString(management
                        .read(owner, BestieCustomToolChoices.PAGE, options.policy() == null ? "" : options.policy())
                        .toCompletableFuture()
                        .join()
                        .json()));
    }

    @RootConfiguration("bestie.tools")
    public record Conf(
            @Property(
                    documentation = "Exact owner execution policy identity. Omitted/unknown policies offer no choices.")
            String policy) {}
}
