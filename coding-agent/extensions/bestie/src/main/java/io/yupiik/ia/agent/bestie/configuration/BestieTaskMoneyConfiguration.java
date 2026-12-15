/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Map;

/** Trusted reviewed price bounds; this is neither token/framing qualification nor spending consent. */
@JsonModel
public record BestieTaskMoneyConfiguration(
        @Property(documentation = "Three-letter currency code for these prices and limits, such as USD.")
        String currency,

        @Property(
                documentation =
                        "Maximum amount Bestie may reserve for one task run, in millionths of the selected currency. For USD, 1000000 means $1. This is not a provider billing cap.")
        Long maxRunMicros,

        @Property(
                documentation =
                        "Maximum amount Bestie may reserve across all task runs in one day, in millionths of the selected currency. This is not a provider billing cap.")
        Long maxDailyMicros,

        @Property(
                documentation =
                        "Reviewed prices, listed by exact model reference such as $provider/model. Without a matching, current price, Bestie cannot approve spending for that model.")
        Map<String, Price> routes) {
    public BestieTaskMoneyConfiguration {
        routes = routes == null ? Map.of() : Map.copyOf(routes);
        // Defaults are limits on an explicitly configured USD policy, not paid consent.
        if ("USD".equals(currency)) {
            maxRunMicros = maxRunMicros == null ? 10_000_000L : maxRunMicros;
            maxDailyMicros = maxDailyMicros == null ? 25_000_000L : maxDailyMicros;
        }
    }

    @JsonModel
    public record Price(
            @Property(
                    documentation =
                            "Fingerprint identifying the exact provider, account, and service address for which the price was reviewed.")
            String providerFingerprint,

            @Property(
                    documentation =
                            "Reviewed maximum cost of one token (a piece of text), including all charges, in millionths of the selected currency.")
            Long maximumMicrosPerToken,

            @Property(
                    documentation = "UTC date and time when the reviewed price expires, such as 2027-01-01T00:00:00Z.")
            String validUntil,

            @Property(
                    documentation =
                            "Your identifier for the price review. Use up to 64 letters, digits, hyphens, or underscores, starting with a letter or digit.")
            String qualification) {}
}
