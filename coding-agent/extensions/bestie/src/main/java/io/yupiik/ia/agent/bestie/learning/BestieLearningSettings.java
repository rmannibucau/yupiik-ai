/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.configuration.BestieLearningLimitsConfiguration.RESERVED_INPUT_TOKENS;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningPublication;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningRequestPolicy;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderListConfiguration;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** Live typed eligibility, not consent. Reads the runtime's immutable config, never a provider/client. */
public final class BestieLearningSettings {
    private final BestieConfigurationService configuration;
    private final ProviderListConfiguration providers;
    private final JsonMapper mapper;
    private final Clock clock;

    public BestieLearningSettings(
            final BestieConfigurationService configuration,
            final ProviderListConfiguration providers,
            final JsonMapper mapper,
            final Clock clock) {
        this.configuration = Objects.requireNonNull(configuration);
        this.providers = Objects.requireNonNull(providers);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
    }

    public Review review() {
        final var resolved = configuration.resolve();
        return review(resolved.settings(), resolved.snapshot().revision(), () -> providers, mapper, clock);
    }

    /** Configuration-only admission checks shared by the runtime and unsaved editor candidates. */
    public static Review review(
            final BestieConfiguration settings,
            final String revision,
            final Supplier<ProviderListConfiguration> providerConfiguration,
            final JsonMapper mapper,
            final Clock clock) {
        final var learning = settings.learning();
        final var reason = unsupportedReason(learning);
        if (reason != null) {
            return new Review(revision, learning, reason, null, null);
        }
        final var reference = learning.modelRef();
        final var separator = reference.indexOf('/');
        final var providerId = reference.substring(1, separator);
        final var model = reference.substring(separator + 1);
        final var providers = providerConfiguration.get();
        final var catalog =
                providers.providers() == null || providers.providers().isEmpty()
                        ? List.of(providers.asSingleProvider())
                        : providers.providers();
        final var matches =
                catalog.stream().filter(p -> providerId.equals(p.id())).toList();
        if (matches.size() != 1) {
            return new Review(
                    revision, learning, "unsupported-capability: exact configured provider required", null, null);
        }
        final var provider = matches.getFirst();
        final var fingerprint = fingerprint(provider, mapper);
        final var configuredPolicy = learning.requestPolicy();
        if (configuredPolicy != null && configuredPolicy.costBudgetDisabled()) {
            return new Review(
                    revision, learning, "Set providerOverrides to disable the cost budget", null, fingerprint);
        }
        final var costBypass = !settings.enforcesCostBudget(providerId)
                && (configuredPolicy == null
                        || configuredPolicy.mode() == BestieLearningRequestPolicy.Mode.PAID_REQUEST_BUDGET);
        final var limits = learning.limits();
        final var routeReason = unsupportedProvider(provider, limits.maxOutputTokens());
        if (routeReason != null) {
            return new Review(revision, learning, routeReason, null, fingerprint);
        }
        if (costBypass || configuredPolicy != null) {
            try {
                final var policy = !costBypass
                        ? configuredPolicy
                        : configuredPolicy == null
                                ? BestieLearningRequestPolicy.costBypass(provider, model)
                                : configuredPolicy.withoutCostBudget();
                policy.checkRoute(provider, model);
                policy.checkTime(clock.instant());
                if (costBypass && provider.timeoutSeconds() > policy.maxBatchSeconds()) {
                    return new Review(
                            revision, learning, "Provider timeout exceeds learning batch deadline", null, fingerprint);
                }
                if (!costBypass
                        && (limits.maxDailyMicros() == null
                                || limits.maxDailyMicros() < policy.requestReservationMicros())) {
                    return new Review(
                            revision,
                            learning,
                            "Explicit daily monetary reservation ceiling required",
                            null,
                            fingerprint);
                }
                final var authorization = new BestieLearningService.Authorization(
                        revision + ":" + fingerprint,
                        true,
                        learning.publication() == BestieLearningPublication.review
                                ? BestieKnowledgeService.Mode.REVIEW
                                : BestieKnowledgeService.Mode.AUTOMATIC,
                        BestieWorkerSessionFactory.knowledgeDestination(providerId, fingerprint, model),
                        Math.toIntExact(limits.maxDailyAttempts()),
                        costBypass
                                ? Math.min(limits.maxDailyInputTokens(), limits.maxDailyOutputTokens())
                                : Long.MAX_VALUE,
                        costBypass ? 0 : limits.maxDailyMicros(),
                        0,
                        Math.toIntExact(limits.maxAttempts()),
                        Math.toIntExact(limits.maxOutputTokens()),
                        policy,
                        0);
                return new Review(
                        revision,
                        learning,
                        costBypass
                                ? "eligible-not-consent: tokens UNQUALIFIED; cost budget disabled"
                                : "eligible-not-consent: tokens UNQUALIFIED; paid reservations are not a server charge cap",
                        authorization,
                        fingerprint);
            } catch (final IllegalArgumentException | ArithmeticException invalid) {
                return new Review(
                        revision,
                        learning,
                        "unsupported-capability: request accounting route/price/limits",
                        null,
                        fingerprint);
            }
        }
        if (limits.maxDailyMicros() == null || limits.priceUpperBound() == null) {
            return new Review(
                    revision,
                    learning,
                    "explicit monetary ceiling and qualified price upper bound required",
                    null,
                    fingerprint);
        }
        final var price = limits.priceUpperBound();
        if (!reference.equals(price.modelRef())
                || !fingerprint.equals(price.providerFingerprint())
                || !"USD".equals(price.currency())
                || price.maximumMicrosPerToken() == null
                || price.maximumMicrosPerToken() < 0
                || price.validUntil() == null
                || !Instant.parse(price.validUntil()).isAfter(clock.instant())) {
            return new Review(
                    revision,
                    learning,
                    "price upper bound expired or does not qualify this exact route",
                    null,
                    fingerprint);
        }
        try {
            Math.multiplyExact(RESERVED_INPUT_TOKENS + limits.maxOutputTokens(), price.maximumMicrosPerToken());
            // The existing ledger charges total tokens. Use the smaller input/output daily ceiling:
            // this conservatively enforces BOTH independent configured caps, never their sum.
            final var authorization = new BestieLearningService.Authorization(
                    revision + ":" + fingerprint,
                    true,
                    learning.publication() == BestieLearningPublication.review
                            ? BestieKnowledgeService.Mode.REVIEW
                            : BestieKnowledgeService.Mode.AUTOMATIC,
                    BestieWorkerSessionFactory.knowledgeDestination(providerId, fingerprint, model),
                    Math.toIntExact(limits.maxDailyAttempts()),
                    Math.min(limits.maxDailyInputTokens(), limits.maxDailyOutputTokens()),
                    limits.maxDailyMicros(),
                    price.maximumMicrosPerToken(),
                    Math.toIntExact(limits.maxAttempts()),
                    Math.toIntExact(limits.maxOutputTokens()),
                    null,
                    0);
            return new Review(revision, learning, "eligible-not-consent", authorization, fingerprint);
        } catch (final ArithmeticException invalid) {
            return new Review(revision, learning, "unsupported-capability: learning limit overflow", null, fingerprint);
        }
    }

    public BestieLearningService.Authorization authorization() {
        return review().authorization();
    }

    /** Same canonical typed provider digest used by foreground/worker disclosure destinations. */
    public static String fingerprint(final ProviderConfiguration provider, final JsonMapper mapper) {
        return BestieConfigurationFingerprint.digest(mapper, provider);
    }

    private static String unsupportedProvider(final ProviderConfiguration provider, final long outputTokens) {
        if (provider.baseUrl() == null
                || provider.baseUrl().isBlank()
                || provider.contextWindow() <= RESERVED_INPUT_TOKENS
                || provider.outputTokens() < 1
                || provider.timeoutSeconds() < 1) {
            return "unsupported-capability: explicit endpoint, context/output caps and timeout required";
        }
        if (outputTokens > provider.outputTokens() || outputTokens + RESERVED_INPUT_TOKENS > provider.contextWindow()) {
            return "unsupported-capability: requested learning output exceeds provider output or context capacity";
        }
        if (provider.providerSpecificOptions() != null
                && !provider.providerSpecificOptions().isBlank()) {
            return "unsupported-capability: ambient provider options";
        }
        return null;
    }

    private static String unsupportedReason(final BestieLearningConfiguration learning) {
        if (learning == null || !Boolean.TRUE.equals(learning.enabled())) {
            return "disabled";
        }
        if (learning.publication() == null || learning.publication() == BestieLearningPublication.off) {
            return "publication-off";
        }
        if (!learning.fallbackModelRefs().isEmpty()) {
            return "unsupported-capability: learning fallback routes";
        }
        if (learning.budgetTimezone() != null && !"UTC".equals(learning.budgetTimezone())) {
            return "unsupported-capability: learning budget timezone must be UTC";
        }
        final var model = learning.modelRef();
        if (model == null
                || !model.startsWith("$")
                || model.indexOf('/') <= 1
                || model.endsWith("/")
                || model.substring(model.indexOf('/') + 1).startsWith("$")) {
            return "unsupported-capability: exact $provider/literal-model required";
        }
        final var limits = learning.limits();
        if (limits == null
                || limits.maxAttempts() == null
                || limits.maxAttempts() < 1
                || limits.maxAttempts() > 32
                || limits.maxInputTokens() == null
                || (learning.requestPolicy() == null
                        ? limits.maxInputTokens() < RESERVED_INPUT_TOKENS
                        : limits.maxInputTokens() != Long.MAX_VALUE)
                || limits.maxOutputTokens() == null
                || limits.maxOutputTokens() < 1
                || limits.maxOutputTokens() > Integer.MAX_VALUE
                || limits.maxDailyAttempts() == null
                || limits.maxDailyAttempts() < 1
                || limits.maxDailyAttempts() > Integer.MAX_VALUE
                || limits.maxDailyInputTokens() == null
                || limits.maxDailyInputTokens() < 1
                || limits.maxDailyOutputTokens() == null
                || limits.maxDailyOutputTokens() < 1) {
            return "unsupported-capability: explicit finite learning limits required (input cap at least 6000)";
        }
        if (learning.requestPolicy() != null
                && (limits.maxDailyInputTokens() != Long.MAX_VALUE
                        || limits.maxDailyOutputTokens() != Long.MAX_VALUE
                        || limits.priceUpperBound() != null)) {
            return "unsupported-capability: count modes require UNQUALIFIED token ceilings (Long.MAX_VALUE), no token"
                    + " price";
        }
        // Discovery currently has fixed bounded scanning, not configurable tighter ceilings.
        if (limits.maxDuration() != null || limits.maxScanBytes() != null || limits.maxScanDuration() != null) {
            return "unsupported-capability: custom learning duration/scan ceilings";
        }
        return null;
    }

    @JsonModel
    public record Review(
            String settingsRevision,
            BestieLearningConfiguration settings,
            String reason,
            BestieLearningService.Authorization authorization,
            String providerFingerprint) {}
}
