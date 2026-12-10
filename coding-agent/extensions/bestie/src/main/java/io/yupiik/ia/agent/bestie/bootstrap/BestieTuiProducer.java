/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.cli.BestieTuiFrontend;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundProjects;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieTuiContribution;
import io.yupiik.ia.agent.tui.TuiCommand;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Full-screen publisher; foreground authorities are borrowed only after explicit human input. */
@DefaultScoped
public class BestieTuiProducer {
    @Bean
    @DefaultScoped
    public BestieTuiFrontend bestieTuiFrontend(
            final RuntimeContainer container,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final ExecutorService executor,
            final TuiCommand screen,
            final JsonMapper mapper,
            final BestieConfigurationService configuration) {
        return new BestieTuiFrontend(
                () -> {
                    final var foreground = container.lookup(BestieForegroundFrontend.class);
                    try {
                        final var authority = container.lookup(BestieForegroundCommand.EntryAuthority.class);
                        return new BestieTuiFrontend.Runtime(foreground.instance(), authority.instance(), () -> {
                            try {
                                authority.close();
                            } finally {
                                foreground.close();
                            }
                        });
                    } catch (final RuntimeException | Error failure) {
                        foreground.close();
                        throw failure;
                    }
                },
                () -> {
                    final var resolved = configuration.resolve();
                    return resolved.settings().foreground() == null
                            ? Optional.empty()
                            : Optional.of(BestieForegroundProjects.catalog(resolved));
                },
                screen,
                new BestieTuiContribution(
                        management,
                        () -> owner,
                        executor,
                        mapper,
                        (delay, action) -> CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS, executor)
                                .execute(action),
                        configuration));
    }
}
