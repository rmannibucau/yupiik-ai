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
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.Map;

@DefaultScoped
@Command(
        name = {"bestie", "config", "export"},
        description =
                "Export only the owner-authored editable overlay and expected revision. May contain literal overlay"
                        + " secrets: keep output private. Inherited/resolved secrets are not exported. Use"
                        + " revision-checked import for cooperating-writer safety; direct editors retain a check-to-rename"
                        + " race.")
public class BestieConfigExportCommand implements Runnable {
    private final Stdout stdout;
    private final BestieConfigurationService service;
    private final JsonMapper mapper;

    public BestieConfigExportCommand(
            final Conf options,
            final BestieConfigurationService service,
            final Stdout stdout,
            final JsonMapper mapper) {
        this.mapper = mapper;
        this.stdout = stdout;
        this.service = service;
    }

    @RootConfiguration("bestie.config.export")
    public record Conf() {}

    @Override
    public void run() {
        final var resolved = service.resolve();
        stdout.stream()
                .println(mapper.toString(Map.of(
                        "expectedRevision", resolved.snapshot().revision(),
                        "overlay", resolved.overlay(),
                        "inheritedAndOrigins",
                                Map.of(
                                        "effective",
                                        resolved.snapshot().effective(),
                                        "origins",
                                        resolved.snapshot().origins()),
                        "concurrency",
                                "Use config import with expected revision. Direct uncooperating"
                                        + " editors retain a check-to-rename race.")));
    }
}
