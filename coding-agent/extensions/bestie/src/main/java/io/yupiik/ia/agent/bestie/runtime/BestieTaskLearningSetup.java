/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/** Authenticated learning.sources.tasks setup only. Selection confers eligibility, not paid-use consent. */
public final class BestieTaskLearningSetup implements BestieTaskSessions.SetupResolver {
    private final Supplier<BestieConfigurationService.Resolved> configuration;
    private final Path root;
    private final Clock clock;
    private final ConcurrentMap<String, Instant> revisionOrigins = new ConcurrentHashMap<>();

    public BestieTaskLearningSetup(
            final Supplier<BestieConfigurationService.Resolved> configuration, final Path root, final Clock clock) {
        this.configuration = Objects.requireNonNull(configuration);
        this.root = Objects.requireNonNull(root);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public Duration retentionAge() {
        final var retention = configuration.get().settings().retention();
        return retention == null ? Duration.ofDays(7) : Duration.parse(retention.maxAge());
    }

    @Override
    public LearningSources.Setup resolve(final RunSpec spec, final KnowledgePolicy.Destination destination) {
        final var resolved = configuration.get();
        final var learning = resolved.settings().learning();
        final var source = learning == null ? null : learning.sources().get("tasks");
        if (learning == null
                || !Boolean.TRUE.equals(learning.enabled())
                || source == null
                || !source.projects().contains(spec.task().project())
                || !source.sessions().isEmpty()) {
            return null;
        }
        try {
            if (source.path() == null
                    || !Path.of(source.path()).isAbsolute()
                    || !Path.of(source.path()).toRealPath().equals(root.toRealPath())
                    || !root.toRealPath().equals(root)) {
                return null;
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException("Task source root unavailable", failure);
        }
        final var policy = resolved.settings().dataPolicies().get(source.dataPolicy());
        if (policy == null || !policy.allowedModelRefs().contains(spec.task().modelRef())) {
            return null;
        }
        final var retention = resolved.settings().retention();
        final var age = retention == null ? Duration.ofDays(7) : Duration.parse(retention.maxAge());
        if (age.isNegative() || age.isZero()) {
            return null;
        }
        final var revision = resolved.snapshot().revision();
        // Rechecking a revision cannot slide its retention deadline forward with the clock.
        final var origin = revisionOrigins.computeIfAbsent(revision, ignored -> clock.instant());
        return new LearningSources.Setup(
                "tasks",
                revision,
                new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                        source.dataPolicy(),
                        revision,
                        List.of(destination),
                        true,
                        true,
                        origin.plus(age).toEpochMilli()))),
                true,
                false);
    }
}
