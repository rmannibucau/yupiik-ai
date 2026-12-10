/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.learning.ExistingProviderLearner;
import io.yupiik.ia.agent.bestie.learning.LearningRouteQualification;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Home-scoped composition; no consent, source import, scheduler or provider construction on lookup. */
@DefaultScoped
public class BestieLearningProducer {
    @Bean
    @ApplicationScoped
    public BestieLearningSchedule schedule(final BestieConfigurationService configuration) {
        return new BestieLearningSchedule(() -> {
            final var resolved = configuration.resolve();
            return BestieLearningSchedule.configured(
                    resolved.snapshot().revision(), resolved.settings().learning());
        });
    }

    @Bean
    @ApplicationScoped
    public BestieLearningSettings settings(
            final BestieConfigurationService configuration,
            final CodingAgentConfiguration runtime,
            final JsonMapper mapper,
            final Clock clock) {
        return new BestieLearningSettings(configuration, runtime.provider(), mapper, clock);
    }

    @Bean
    @ApplicationScoped
    public BestieLearningAuthority authority(
            final KnowledgeRecords records, final Clock clock, final BestieLearningSettings settings) {
        return new BestieLearningAuthority(records, clock, settings::authorization);
    }

    @Bean
    @ApplicationScoped
    public BestieLearningLifecycle lifecycle(
            final KnowledgeRecords records,
            final LearningSources sources,
            final BestieKnowledgeService knowledge,
            final JsonMapper mapper,
            final Clock clock,
            final BestieProductProfile profile,
            final BestieLearningAuthority authority,
            final BestieLearningSettings settings,
            final BestieActivityOwners owners,
            final RuntimeContainer container) {
        return new BestieLearningLifecycle(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                profile.home().resolve("state/learner.lock"),
                authority,
                owners.learner((request, dispatch) -> {
                    // Resolve the borrowed shared client ONLY after live eligibility and learner admission.
                    // Unsupported settings must fail before lookup, including an unconfigured provider.
                    final var review = settings.review();
                    final var authorization = review.authorization();
                    if (authorization == null
                            || authority.get() == null
                            || !authorization.destination().equals(request.destination())
                            || !Objects.equals(authorization.requestPolicy(), request.accountingPolicy())) {
                        throw new IllegalStateException(review.reason());
                    }
                    final var transportReason = ExistingProviderLearner.transportRejectionReason();
                    if (transportReason != null) {
                        throw new IllegalStateException(transportReason);
                    }
                    // No default qualifier. An ambiguous registry also fails closed, never fallback.
                    try (final var qualifiers = request.accountingPolicy() == null
                            ? container.lookups(LearningRouteQualification.class, List::copyOf)
                            : null) {
                        if (request.accountingPolicy() == null
                                && qualifiers.instance().size() != 1) {
                            throw new IllegalStateException(ExistingProviderLearner.dispatchRejectionReason());
                        }
                        final var reference = review.settings().modelRef();
                        final var separator = reference.indexOf('/');
                        final var selection = new ChatSettings(
                                reference.substring(1, separator), reference.substring(separator + 1), null, null);
                        try (final var borrowed = container.lookup(ChatClient.class)) {
                            return new ExistingProviderLearner(
                                            borrowed.instance(),
                                            selection,
                                            request.destination(),
                                            mapper,
                                            request.accountingPolicy() == null
                                                    ? qualifiers
                                                            .instance()
                                                            .getFirst()
                                                            .instance()
                                                    : null,
                                            clock)
                                    .extract(request, dispatch);
                        }
                    }
                }),
                () -> BestieLearningLifecycle.Idle.UNKNOWN,
                Duration.ofMinutes(15),
                () -> {
                    final var review = settings.review();
                    if (review.authorization() == null) {
                        return review.reason();
                    }
                    if (review.authorization().requestPolicy() != null) {
                        return review.reason();
                    }
                    final var transportReason = ExistingProviderLearner.transportRejectionReason();
                    if (transportReason != null) {
                        return transportReason;
                    }
                    try (final var qualifiers = container.lookups(LearningRouteQualification.class, List::copyOf)) {
                        return qualifiers.instance().size() == 1
                                ? "runtime-qualification-required-at-exact-wire"
                                : ExistingProviderLearner.dispatchRejectionReason();
                    }
                });
    }
}
