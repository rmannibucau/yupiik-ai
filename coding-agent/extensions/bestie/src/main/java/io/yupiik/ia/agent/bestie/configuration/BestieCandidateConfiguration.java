/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.Beans;
import io.yupiik.fusion.framework.api.container.Contexts;
import io.yupiik.fusion.framework.api.container.DefaultInstance;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.Listeners;
import io.yupiik.fusion.framework.api.container.RuntimeContainerImpl;
import io.yupiik.fusion.framework.api.container.context.ApplicationFusionContext;
import io.yupiik.fusion.framework.api.container.context.DefaultFusionContext;
import java.lang.reflect.Type;
import java.util.List;

/** Runs a generated Fusion binding against a candidate, without JVM, environment or secret sources. */
final class BestieCandidateConfiguration extends RuntimeContainerImpl {
    private final Configuration configuration;

    private BestieCandidateConfiguration(final Configuration configuration, final FusionBean<?> binding) {
        super(new Beans(), new Contexts(), new Listeners());
        this.configuration = configuration;
        getBeans().doRegister(binding);
        getContexts().doRegister(new ApplicationFusionContext());
        getContexts().doRegister(new DefaultFusionContext());
    }

    static FusionBean<?> binding(final FusionModule module, final Class<?> type) {
        try (final var beans = module.beans()) {
            return beans.filter(bean -> type.equals(bean.type())).findFirst().orElseThrow();
        }
    }

    static <T> T bind(final Class<T> type, final FusionBean<?> binding, final Configuration configuration) {
        try (final var container = new BestieCandidateConfiguration(configuration, binding);
                final var bound = container.lookup(type)) {
            return bound.instance();
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Instance<T> lookup(final Type type) {
        if (type == Configuration.class) {
            return (Instance<T>) new DefaultInstance<>(null, this, configuration, List.of());
        }
        return super.lookup(type);
    }
}
