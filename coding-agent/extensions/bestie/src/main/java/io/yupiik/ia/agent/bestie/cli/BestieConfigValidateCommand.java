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
import io.yupiik.ia.agent.bestie.bootstrap.BestieMergedConfiguration;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieLoadedConfigurationValidation;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.wiring.ProviderManager;

@DefaultScoped
@Command(
        name = {"bestie", "config", "validate"},
        description =
                "Check this invocation's loaded settings, model routes and directory permissions without calling a model.")
public class BestieConfigValidateCommand implements Runnable {
    private final BestieMergedConfiguration merged;
    private final JsonMapper mapper;
    private final BestieProductProfile profile;
    private final ProviderManager providers;
    private final Stdout stdout;

    public BestieConfigValidateCommand(
            final Conf options,
            final BestieMergedConfiguration merged,
            final JsonMapper mapper,
            final BestieProductProfile profile,
            final ProviderManager providers,
            final Stdout stdout) {
        this.merged = merged;
        this.mapper = mapper;
        this.profile = profile;
        this.providers = providers;
        this.stdout = stdout;
    }

    @RootConfiguration("bestie.config.validate")
    public record Conf() {}

    @Override
    public void run() {
        final var issues =
                new BestieLoadedConfigurationValidation().validate(merged.loadedDocument(), mapper, profile, providers);
        if (!issues.isEmpty()) {
            issues.forEach(issue -> stdout.stream().println("- " + issue));
            throw new IllegalStateException("Bestie configuration validation failed (" + issues.size() + " issues)");
        }
        stdout.stream()
                .println(
                        "Bestie configuration is valid (local checks only; provider connectivity and authentication not tested).");
    }
}
