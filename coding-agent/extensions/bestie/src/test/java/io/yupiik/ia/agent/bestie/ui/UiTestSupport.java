/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.event.EventSender;
import java.lang.reflect.ParameterizedType;
import java.nio.file.Path;
import java.time.Clock;
import java.util.function.BiPredicate;

/** Minimal model-free service fixture, using public module discovery/lookup rather than generated class names. */
public final class UiTestSupport implements AutoCloseable {
    private final RuntimeContainer container;
    private final Instance<JsonMapper> mapper;
    private final BestieJournal journal;
    private final Clock clock = Clock.systemUTC();
    private final StaticReportSanitizer scanner = new StaticReportSanitizer(value -> !value.contains("owner-secret"));

    public UiTestSupport(final Path home) {
        RuntimeContainer started = null;
        Instance<JsonMapper> acquired = null;
        try {
            started = ConfiguringContainer.of()
                    .register(new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            return (runtime, bean) ->
                                    bean.type() instanceof Class<?> type && JsonCodec.class.isAssignableFrom(type)
                                            || bean.type() instanceof ParameterizedType parameterized
                                                    && parameterized.getRawType() == JsonCodec.class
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
                    .start();
            acquired = started.lookup(JsonMapper.class);
            journal = new BestieJournal(home.resolve("journal"));
            container = started;
            mapper = acquired;
        } catch (final RuntimeException | Error failure) {
            closeAfterFailure(failure, acquired, started);
            throw failure;
        }
    }

    private static void closeAfterFailure(final Throwable failure, final AutoCloseable... resources) {
        for (final var resource : resources) {
            if (resource != null) {
                try {
                    resource.close();
                } catch (final Exception | Error closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
    }

    public JsonMapper mapper() {
        return mapper.instance();
    }

    public BestieJournal journal() {
        return journal;
    }

    public Clock clock() {
        return clock;
    }

    public StaticReportSanitizer scanner() {
        return scanner;
    }

    @Override
    public void close() {
        try (container;
                mapper) {
            // Close dependent handles before their container, retaining suppressed close failures.
        }
    }
}
