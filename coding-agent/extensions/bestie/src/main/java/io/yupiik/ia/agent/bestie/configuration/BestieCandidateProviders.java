/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.Beans;
import io.yupiik.fusion.framework.api.container.Contexts;
import io.yupiik.fusion.framework.api.container.DefaultInstance;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.Listeners;
import io.yupiik.fusion.framework.api.container.RuntimeContainerImpl;
import io.yupiik.fusion.framework.api.container.context.ApplicationFusionContext;
import io.yupiik.ia.agent.core.YcaCoreModule;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderListConfiguration;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Optional;

/** Bind the candidate's provider catalog with the same defaults and encodings as bootstrap. */
final class BestieCandidateProviders {
    private BestieCandidateProviders() {
        // utility
    }

    static ProviderListConfiguration bind(final ConfigurationSource source) {
        final var rootBinding = new YcaCoreModule()
                .beans()
                .filter(bean -> CodingAgentConfiguration.class.equals(bean.type()))
                .findFirst()
                .orElseThrow();
        try (final var container = new CandidateBindingContainer(source, rootBinding);
                final var bound = container.lookup(CodingAgentConfiguration.class)) {
            return bound.instance().provider();
        }
    }

    private static final class CandidateBindingContainer extends RuntimeContainerImpl {
        private final Configuration configuration;

        private CandidateBindingContainer(final ConfigurationSource source, final FusionBean<?> rootBinding) {
            super(new Beans(), new Contexts(), new Listeners());
            getBeans().doRegister(rootBinding);
            getContexts().doRegister(new ApplicationFusionContext());
            configuration =
                    key -> key.startsWith("yca.provider.") ? Optional.ofNullable(source.get(key)) : Optional.empty();
        }

        // The generated binding takes Configuration, but Fusion's default Configuration bean always adds
        // JVM, environment and secret sources. Adapt only the candidate source at this binding boundary.
        @Override
        @SuppressWarnings("unchecked")
        public <T> Instance<T> lookup(final Type type) {
            if (type == Configuration.class) {
                return (Instance<T>) new DefaultInstance<>(null, this, configuration, List.of());
            }
            return super.lookup(type);
        }
    }
}
