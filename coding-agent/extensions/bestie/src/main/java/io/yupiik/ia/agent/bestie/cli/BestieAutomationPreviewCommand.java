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
import io.yupiik.ia.agent.bestie.management.BestieDefinitions;
import io.yupiik.ia.agent.core.io.Stdout;
import java.time.Instant;

@DefaultScoped
@Command(
        name = {"bestie", "automation", "preview"},
        description = "Preview calendar occurrences without activating a schedule or admitting work.")
public class BestieAutomationPreviewCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieDefinitions definitions;
    private final JsonMapper mapper;

    public BestieAutomationPreviewCommand(
            final Conf options, final BestieDefinitions definitions, final JsonMapper mapper, final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.definitions = definitions;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        stdout.stream()
                .println(mapper.toString(definitions.preview(
                        options.id(),
                        options.after() == null ? null : Instant.parse(options.after()),
                        options.count())));
    }

    @RootConfiguration("bestie.automation.preview")
    public record Conf(
            @Property(value = "id", documentation = "Configured automation identifier.")
            String id,

            @Property(value = "after", documentation = "Exclusive ISO-8601 instant; defaults to now.")
            String after,

            @Property(value = "count", defaultValue = "5", documentation = "Number of occurrences, from 1 through 100.")
            int count) {}
}
