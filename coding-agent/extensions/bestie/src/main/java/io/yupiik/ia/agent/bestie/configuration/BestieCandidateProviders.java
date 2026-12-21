/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.ia.agent.core.YcaCoreModule;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderListConfiguration;
import java.util.Optional;

/** Bind the candidate's provider catalog with the same defaults and encodings as bootstrap. */
final class BestieCandidateProviders {
    private static final FusionBean<?> BINDING =
            BestieCandidateConfiguration.binding(new YcaCoreModule(), CodingAgentConfiguration.class);

    private BestieCandidateProviders() {
        // utility
    }

    static ProviderListConfiguration bind(final ConfigurationSource source) {
        return BestieCandidateConfiguration.bind(
                        CodingAgentConfiguration.class,
                        BINDING,
                        key -> key.startsWith("yca.provider.")
                                ? Optional.ofNullable(source.get(key))
                                : Optional.empty())
                .provider();
    }
}
