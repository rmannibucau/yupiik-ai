/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.lang.reflect.ParameterizedType;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/** Model-free fixture: only generated codecs and the core configuration factory are registered. */
public final class BestieConfigurationTestSupport implements AutoCloseable {
    private final RuntimeContainer container;
    private final Instance<JsonMapper> mapper;
    private final BestieRuntimeConfiguration runtime;
    private final Map<Path, BestieJournal> journals = new ConcurrentHashMap<>();

    public static BestieJwtConfiguration statefulJwt() {
        final var defaults = new BestieJwtConfiguration();
        return new BestieJwtConfiguration(
                defaults.issuer(),
                defaults.algorithm(),
                defaults.accessLifetime(),
                defaults.refreshLifetime(),
                false,
                "");
    }

    public BestieConfigurationTestSupport() {
        this(Map.of());
    }

    public BestieConfigurationTestSupport(final Map<String, String> values) {
        container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> bean.type() == CodingAgentConfiguration.class
                                || (bean.type() instanceof ParameterizedType type
                                        && type.getRawType() == JsonCodec.class)
                                || bean.type() == JsonMapper.class
                                || bean.type() == Configuration.class
                                || bean.type() == RuntimeContainer.class
                                || bean.type() == EventSender.class
                                || bean instanceof ProvidedInstanceBean<?>;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .register(
                        new ProvidedInstanceBean<>(
                                DefaultScoped.class,
                                Configuration.class,
                                () -> key -> Optional.ofNullable(values.get(key))) {
                            @Override
                            public int priority() {
                                return 2000;
                            }
                        })
                .start();
        try {
            // Use the core factory: cross-module runtime factories do not retain nested defaults.
            try (final var configuration = container.lookup(CodingAgentConfiguration.class)) {
                final var core = configuration.instance();
                runtime = new BestieRuntimeConfiguration(core.storageHome(), core.memory(), core.skills());
            }
            mapper = container.lookup(JsonMapper.class);
        } catch (final RuntimeException | Error failure) {
            container.close();
            throw failure;
        }
    }

    public ProviderManager providers() {
        try (final var configuration = container.lookup(CodingAgentConfiguration.class)) {
            return new ProviderManager(configuration.instance(), mapper.instance());
        }
    }

    /** Services borrow this fixture's mapper and must not outlive it; constraints belong to the service. */
    public BestieConfigurationService service(final BestieProductProfile profile) {
        final var journal =
                journals.computeIfAbsent(profile.home(), home -> new BestieJournal(home.resolve("state/journal")));
        return new BestieConfigurationService(profile, mapper.instance(), runtime, journal);
    }

    /** The mapper is borrowed and remains owned by this fixture. */
    public JsonMapper mapper() {
        return mapper.instance();
    }

    @Override
    public void close() {
        try {
            mapper.close();
        } finally {
            container.close();
        }
    }
}
