/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bot.gateway.launcher;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bot.gateway.ProviderServicesGateway;
import io.yupiik.ia.agent.core.configuration.ProviderBudgetConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.github.execution.RestrictedServicesGateway;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

/** An always-on allowlist, deliberately shipped only in the standalone launcher artifact. */
public final class IsolatedGatewayModule implements FusionModule {
    private static final Set<Type> BEANS = Set.of(
            Args.class,
            ArgsConfigSource.class,
            Configuration.class,
            EventSender.class,
            RuntimeContainer.class,
            GatewayApplication.class,
            GatewaySettings.class,
            ProviderBudgetConfiguration.class,
            ProviderServicesGateway.class,
            ProviderServicesGateway.Settings.class,
            RestrictedServicesGateway.class,
            RestrictedServicesGateway.Settings.class);
    private static final Set<Type> MODELS =
            Set.of(ProviderServicesGateway.Settings.class, RestrictedServicesGateway.Settings.class);

    private final FusionListener<Start> start = new FusionListener<>() {
        @Override
        public Type eventType() {
            return Start.class;
        }

        @Override
        public void onEvent(final RuntimeContainer container, final Start event) {
            try (final var application = container.lookup(GatewayApplication.class)) {
                application.instance().start();
            }
        }
    };

    @Override
    public Stream<FusionListener<?>> listeners() {
        return Stream.of(start);
    }

    @Override
    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
        // Reject CLI, HTTP server, provider and configuration-registration hooks, not just Start hooks.
        return (_, listener) -> listener == start;
    }

    @Override
    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
        return (_, bean) -> {
            final var type = bean.type();
            if (BEANS.contains(type)) {
                return true;
            }
            if (type instanceof Class<?> raw && JsonMapper.class.isAssignableFrom(raw)) {
                return true;
            }
            return type instanceof ParameterizedType parameterized
                    && parameterized.getRawType() == JsonCodec.class
                    && MODELS.contains(parameterized.getActualTypeArguments()[0]);
        };
    }
}
