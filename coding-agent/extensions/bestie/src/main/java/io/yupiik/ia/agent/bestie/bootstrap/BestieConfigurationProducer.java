/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;

/** Immutable product values derived from the normal configuration lifecycle and typed core binding. */
@DefaultScoped
public class BestieConfigurationProducer {
    @Bean
    @DefaultScoped
    public BestieProductProfile profile(
            final Configuration configuration, final BestieRuntimeConstraintConfigurationSource constraints) {
        // Resolving Configuration completes its registration event before exposing the captured profile.
        return constraints.profile();
    }

    @Bean
    @DefaultScoped
    public BestieRuntimeConfiguration runtime(final CodingAgentConfiguration configuration) {
        return new BestieRuntimeConfiguration(
                configuration.storageHome(), configuration.memory(), configuration.skills());
    }
}
