/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import io.yupiik.ia.agent.bestie.configuration.BestieTaskMoneyConfiguration;
import java.time.Clock;
import java.time.Instant;
import java.util.regex.Pattern;

/** Price selection from trusted owner configuration, never from worker arguments or model output. */
public final class BestieTaskSpending {
    /** The home-wide daily cash ceiling is live journal policy, not part of a run's price authority. */
    public static boolean sameRunPrice(
            final RunBudgetLedger.MonetaryLimits current, final RunBudgetLedger.MonetaryLimits retained) {
        return current != null
                && retained != null
                && current.currency().equals(retained.currency())
                && current.maxRunMicros() == retained.maxRunMicros()
                && current.maximumMicrosPerToken() == retained.maximumMicrosPerToken()
                && current.validUntil().equals(retained.validUntil())
                && current.qualification().equals(retained.qualification());
    }

    public static final String PIN = "bestie.task.monetary.v1";
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    private BestieTaskSpending() {}

    public static void validate(final BestieTaskMoneyConfiguration configuration) {
        require(
                configuration != null
                        && configuration.currency() != null
                        && CURRENCY.matcher(configuration.currency()).matches(),
                "Explicit monetary currency required");
        require(
                configuration.maxRunMicros() != null
                        && configuration.maxRunMicros() >= 0
                        && configuration.maxDailyMicros() != null
                        && configuration.maxDailyMicros() >= 0,
                "Finite nonnegative task monetary limits required");
        configuration.routes().forEach((route, price) -> {
            require(
                    route.startsWith("$") && route.indexOf('/') > 1 && !route.endsWith("/"),
                    "Exact price route required");
            require(
                    price != null
                            && price.providerFingerprint() != null
                            && DIGEST.matcher(price.providerFingerprint()).matches(),
                    "Price provider fingerprint required");
            require(
                    price.maximumMicrosPerToken() != null && price.maximumMicrosPerToken() >= 0,
                    "Finite nonnegative reviewed token price required");
            require(
                    price.qualification() != null
                            && ID.matcher(price.qualification()).matches(),
                    "Explicit price qualification identity required");
            require(price.validUntil() != null, "Price qualification expiry required");
            Instant.parse(price.validUntil());
        });
    }

    public static RunBudgetLedger.MonetaryLimits select(
            final BestieTaskMoneyConfiguration configuration,
            final String modelRef,
            final String providerFingerprint,
            final Clock clock) {
        validate(configuration);
        final var price = configuration.routes().get(modelRef);
        require(
                price != null && price.providerFingerprint().equals(providerFingerprint),
                "Reviewed price does not match the exact provider/account/endpoint route");
        require(clock.instant().isBefore(Instant.parse(price.validUntil())), "Price qualification expired");
        return new RunBudgetLedger.MonetaryLimits(
                configuration.currency(),
                configuration.maxRunMicros(),
                configuration.maxDailyMicros(),
                price.maximumMicrosPerToken(),
                price.validUntil(),
                price.qualification());
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
