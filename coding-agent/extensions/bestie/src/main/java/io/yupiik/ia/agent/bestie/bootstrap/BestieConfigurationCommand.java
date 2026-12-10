/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.List;
import java.util.Map;

/** This is configuration inspection, not a fabricated coordinator/application status command. */
@DefaultScoped
@Command(
        name = {"bestie", "configuration"},
        description =
                "Inspect validated, redacted Bestie bootstrap configuration. Does not start a coordinator or model.")
public class BestieConfigurationCommand implements Runnable {
    private final Stdout stdout;
    private final BestieConfigurationService service;
    private final JsonMapper mapper;

    public BestieConfigurationCommand(
            final Conf conf, final BestieConfigurationService service, final Stdout stdout, final JsonMapper mapper) {
        this.mapper = mapper;
        this.stdout = stdout;
        this.service = service;
    }

    @io.yupiik.fusion.framework.build.api.configuration.RootConfiguration("bestie.configuration")
    public record Conf() {}

    @Override
    public void run() {
        final var snapshot = service.resolve().snapshot();
        stdout.stream()
                .println(mapper.toString(Map.of(
                        "product",
                        "Bestie",
                        "runtimeIntegrated",
                        false,
                        "fullSchemaImplemented",
                        false,
                        "missingCapabilities",
                        List.of(
                                "fullScopeRuntime",
                                "independentProductionRouteQualification",
                                "joinedReleaseQualification"),
                        "baseHash",
                        snapshot.baseHash(),
                        "overlayHash",
                        snapshot.overlayHash(),
                        "revision",
                        snapshot.revision(),
                        "effective",
                        snapshot.effective(),
                        "origins",
                        snapshot.origins(),
                        "constraints",
                        snapshot.constraints())));
    }
}
