/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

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
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import java.lang.reflect.ParameterizedType;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.function.BiPredicate;

public final class ArtifactTestSupport implements AutoCloseable {
    private final RuntimeContainer container;
    private final TestStandardStreams streams = new TestStandardStreams();
    private final Instance<JsonMapper> mapper;
    private final BestieJournal journal;
    private final MutableClock clock = new MutableClock();
    private final StaticReportSanitizer scanner = new StaticReportSanitizer(value -> !value.contains("owner-secret"));

    public ArtifactTestSupport(final Path directory) {
        RuntimeContainer started = null;
        Instance<JsonMapper> acquired = null;
        try {
            started = ConfiguringContainer.of()
                    .register(streams, new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            // Discover real generated codecs, but never application services or configuration sources.
                            return (runtime, bean) -> bean.type() instanceof ParameterizedType type
                                            && type.getRawType() == JsonCodec.class
                                    || bean.type() == JsonMapper.class
                                    || bean.type() == Configuration.class
                                    || bean.type() == RuntimeContainer.class
                                    || bean.type() == EventSender.class
                                    || bean instanceof ProvidedInstanceBean<?>
                                            && (bean.type() == Stdout.class || bean.type() == Stderr.class);
                        }

                        @Override
                        public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                            // This fixture is serialization/local storage only, including during container shutdown.
                            return (runtime, listener) -> false;
                        }
                    })
                    .start();
            acquired = started.lookup(JsonMapper.class);
            journal = new BestieJournal(directory.resolve("journal"));
            container = started;
            mapper = acquired;
        } catch (final RuntimeException | Error failure) {
            closeAfterFailure(failure, acquired, started, streams);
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

    public RuntimeContainer container() {
        return container;
    }

    public TestStandardStreams streams() {
        return streams;
    }

    public BestieJournal journal() {
        return journal;
    }

    public MutableClock clock() {
        return clock;
    }

    public StaticReportSanitizer scanner() {
        return scanner;
    }

    public ReportService reports(final Path home, final ReportService.Budget budget) {
        return new ReportService(
                journal,
                mapper(),
                clock,
                scanner,
                new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                budget,
                home);
    }

    public static ReportService.Budget budget() {
        return new ReportService.Budget() {
            @Override
            public ReportService.Reservation reserve(
                    final ReportService.Context context, final long bytes, final int count) {
                return new ReportService.Reservation() {
                    @Override
                    public void committed(final String reportId, final long size) {}

                    @Override
                    public void close() {}
                };
            }

            @Override
            public void validate(final ReportService.Context context) {}
        };
    }

    @Override
    public void close() {
        try (streams;
                container;
                mapper) {
            // Close dependent handles before their container, retaining suppressed close failures.
        }
    }

    public static final class MutableClock extends Clock {
        private volatile Instant instant = Instant.ofEpochMilli(1000);

        public void set(final long epochMilli) {
            instant = Instant.ofEpochMilli(epochMilli);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
