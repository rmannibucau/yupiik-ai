/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.InteractiveLoginConfiguration;
import io.yupiik.ia.agent.core.wiring.StdIoControl;

/** Product startup is declarative; other listeners enforce their own typed startup policies. */
@ApplicationScoped
public class BestieStartup {
    public void start(
            @OnEvent @Order(Integer.MIN_VALUE + 1) final Start event,
            final Configuration configuration,
            final StdIoControl stdio,
            final CodingAgentConfiguration typed,
            final InteractiveLoginConfiguration login,
            final BestieProductProfile profile,
            final BestieScratch scratch) {
        // The configuration singleton is now complete; mapper-backed sources can be read safely.
        stdio.install(configuration);
        final var actual = new BestieRuntimeConfiguration(typed.storageHome(), typed.memory(), typed.skills());
        if (!actual.equals(actual.constrain(profile.home()))
                || typed.logging().auto()
                || typed.sessions().startupCleanup()
                || login.enabled()) {
            throw new IllegalStateException("Bestie runtime isolation constraints were overridden");
        }
        scratch.initialize();
    }
}
