/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.event.EventSender;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieTaskLearningSetupTest {
    @TempDir
    Path temporary;

    @Test
    void retentionDoesNotSlideOnRevalidationOrAfterObservingAnotherRevision() throws Exception {
        try (final var fixture = new Fixture()) {
            final var first = fixture.resolver.resolve(fixture.spec, fixture.destination);
            assertNotNull(first);
            assertEquals(
                    fixture.clock.instant().plus(Duration.ofDays(1)),
                    first.policy().retainUntil());
            fixture.clock.now = fixture.clock.now.plus(Duration.ofHours(1));
            assertEquals(first, fixture.resolver.resolve(fixture.spec, fixture.destination));
            fixture.revision.set("2");
            final var second = fixture.resolver.resolve(fixture.spec, fixture.destination);
            assertEquals("2", second.authorizationRevision());
            assertEquals(
                    fixture.clock.instant().plus(Duration.ofDays(1)),
                    second.policy().retainUntil());
            fixture.revision.set("1");
            assertEquals(first, fixture.resolver.resolve(fixture.spec, fixture.destination));
            fixture.clock.now = first.policy().retainUntil();
            assertFalse(fixture.resolver
                    .resolve(fixture.spec, fixture.destination)
                    .policy()
                    .permits(fixture.destination, KnowledgePolicy.Use.LEARN, fixture.clock.instant()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "project", "model", "sessions", "root", "retention"})
    void onlyExplicitMatchingTaskSetupIsEligible(final String mutation) throws Exception {
        try (final var fixture = new Fixture()) {
            assertNotNull(fixture.resolver.resolve(fixture.spec, fixture.destination));
            switch (mutation) {
                case "disabled" -> fixture.enabled = false;
                case "project" -> fixture.project = "other";
                case "model" -> fixture.model = "$other/model";
                case "sessions" -> fixture.sessions = List.of("old-session");
                case "root" -> fixture.path = fixture.root.getParent();
                case "retention" -> fixture.age = "PT0S";
                default -> throw new IllegalArgumentException(mutation);
            }
            assertNull(fixture.resolver.resolve(fixture.spec, fixture.destination));
        }
    }

    private final class Fixture implements AutoCloseable {
        private final RuntimeContainer container;
        private final JsonMapper mapper;
        private final Path root;
        private final MutableClock clock = new MutableClock();
        private final AtomicReference<String> revision = new AtomicReference<>("1");
        private final KnowledgePolicy.Destination destination = new KnowledgePolicy.Destination("test", "exact");
        private final RunSpec spec;
        private final BestieTaskLearningSetup resolver;
        private boolean enabled = true;
        private String project = "project";
        private String model = "$p/m";
        private List<String> sessions = List.of();
        private Path path;
        private String age = "P1D";

        private Fixture() throws Exception {
            container = ConfiguringContainer.of()
                    .register(new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            return (runtime, bean) -> bean.type()
                                            .getTypeName()
                                            .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                    || bean.type() == JsonMapper.class
                                    || bean.type() == Configuration.class
                                    || bean.type() == RuntimeContainer.class
                                    || bean.type() == EventSender.class;
                        }

                        @Override
                        public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                            return (runtime, listener) -> false;
                        }
                    })
                    .start();
            mapper = container.lookup(JsonMapper.class).instance();
            root = temporary.toRealPath();
            path = root;
            final var task = mapper.fromString(TaskDefinition.class, "{\"project\":\"project\",\"modelRef\":\"$p/m\"}");
            spec = new RunSpec(
                    "task",
                    "1",
                    "1",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of(),
                    clock.instant().toString(),
                    null,
                    "agent-task",
                    "");
            resolver = new BestieTaskLearningSetup(this::configuration, root, clock);
        }

        private BestieConfigurationService.Resolved configuration() {
            final var settings = mapper.fromString(
                    BestieConfiguration.class,
                    mapper.toString(Map.of(
                            "learning",
                                    Map.of(
                                            "enabled",
                                            enabled,
                                            "sources",
                                            Map.of(
                                                    "tasks",
                                                    Map.of(
                                                            "path",
                                                            path.toString(),
                                                            "projects",
                                                            List.of(project),
                                                            "sessions",
                                                            sessions,
                                                            "dataPolicy",
                                                            "owner"))),
                            "dataPolicies", Map.of("owner", Map.of("allowedModelRefs", List.of(model))),
                            "retention", Map.of("maxAge", age))));
            return new BestieConfigurationService.Resolved(
                    Map.of(),
                    Map.of(),
                    new BestieConfigurationService.Snapshot("", "", revision.get(), Map.of(), Map.of(), Map.of()),
                    null,
                    settings);
        }

        @Override
        public void close() {
            container.close();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-28T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
