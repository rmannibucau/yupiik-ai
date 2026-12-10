/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

@JsonModel
public record BestieLearningLimitsConfiguration(
        @Property(defaultValue = "16L", documentation = "Maximum provider attempts per learning batch, from 1 to 32.")
        Long maxAttempts,

        @Property(
                documentation =
                        "Required input-token ceiling per request, with no default. It must be at least 6,000 in"
                                + " the default mode. Request-count modes require Long.MAX_VALUE to mark input"
                                + " tokens as unqualified, not as a guaranteed limit. A provider cost override"
                                + " does not qualify the input-token ceiling.")
        Long maxInputTokens,

        @Property(
                defaultValue = "4096L",
                documentation =
                        "Requested output-token limit per request, defaulting to 4,096. Must fit the provider. In"
                                + " request-count modes this is a request to the provider, not a guaranteed limit.")
        Long maxOutputTokens,

        @Property(documentation = "Maximum learning provider attempts per UTC day. Required; no default.")
        Long maxDailyAttempts,

        @Property(
                documentation =
                        "Required daily input-token ceiling, with no default. The default mode caps total tokens"
                                + " at the lower of the daily input and output limits. Request-count modes require"
                                + " Long.MAX_VALUE to mark this limit as unqualified. With only a provider cost"
                                + " override, a finite daily token allowance reserves 6,000 plus the requested"
                                + " output limit per attempt; this estimate is not a provider token cap.")
        Long maxDailyInputTokens,

        @Property(
                documentation =
                        "Required daily output-token ceiling, with no default. The default mode caps total tokens"
                                + " at the lower of the daily input and output limits. Request-count modes require"
                                + " Long.MAX_VALUE to mark this limit as unqualified.")
        Long maxDailyOutputTokens,

        @Property(
                documentation = "Custom learning duration limit. Unset by default; leave it unset because the"
                        + " current learning runtime does not support this override.")
        String maxDuration,

        @Property(
                documentation = "Custom source scan limit in bytes. Unset by default; leave it unset because"
                        + " the runtime uses a fixed scan limit.")
        Long maxScanBytes,

        @Property(
                documentation = "Custom source scan time limit. Unset by default; leave it unset because the"
                        + " current learning runtime does not support this override.")
        String maxScanDuration,

        @Property(
                documentation = "Required daily learning budget in millionths of a US dollar. No default."
                        + " Not required when the provider cost budget is disabled. Setting a budget does not approve"
                        + " spending or guarantee the provider's bill in count modes.")
        Long maxDailyMicros,

        @Property(
                documentation =
                        "Owner-reviewed upper price for the exact provider configuration and model, accounting for"
                                + " all billable tokens and fees. No default; required in the default token-limited"
                                + " mode and must be omitted in request-count modes. It does not authorize spending.")
        PriceUpperBound priceUpperBound) {
    public static final long DEFAULT_OUTPUT_TOKENS = 4096L;
    public static final int RESERVED_INPUT_TOKENS = 6000;

    public BestieLearningLimitsConfiguration {
        maxAttempts = maxAttempts == null ? 16L : maxAttempts;
        maxOutputTokens = maxOutputTokens == null ? DEFAULT_OUTPUT_TOKENS : maxOutputTokens;
    }

    @JsonModel
    public record PriceUpperBound(
            @Property(documentation = "Exact model reference covered by this price, in the form $provider/model.")
            String modelRef,

            @Property(
                    documentation =
                            "Fingerprint identifying the exact provider, account, and service address for which you reviewed the price.")
            String providerFingerprint,

            @Property(documentation = "Currency of this reviewed price. Enter USD.")
            String currency,

            @Property(
                    documentation =
                            "Reviewed maximum cost of one token (a piece of text), in millionths of a US dollar, including all billable tokens and fees.")
            Long maximumMicrosPerToken,

            @Property(
                    documentation = "UTC date and time when the reviewed price expires, such as 2027-01-01T00:00:00Z.")
            String validUntil) {}
}
