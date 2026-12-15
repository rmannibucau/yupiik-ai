/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Home-wide task ceilings; neither configuration nor pinning authorizes paid execution. */
@JsonModel
public record BestieDailyExecutionLimits(
        @Property(defaultValue = "\"UTC\"", documentation = "Time zone for the daily reset. Defaults to UTC.")
        String timezone,

        @Property(defaultValue = "480L", documentation = "Positive daily request limit. Defaults to 480.")
        Long maxRequests,

        @Property(
                defaultValue = "500000000L",
                documentation = "Positive daily input-token limit. Defaults to 500 million.")
        Long maxInputTokens,

        @Property(
                defaultValue = "10000000L",
                documentation = "Positive daily output-token limit. Defaults to 10 million.")
        Long maxOutputTokens) {
    public BestieDailyExecutionLimits {
        timezone = timezone == null ? "UTC" : timezone;
        maxRequests = maxRequests == null ? 480L : maxRequests;
        maxInputTokens = maxInputTokens == null ? 500_000_000L : maxInputTokens;
        maxOutputTokens = maxOutputTokens == null ? 10_000_000L : maxOutputTokens;
    }

    public BestieDailyExecutionLimits(final String timezone, final long requests, final long input, final long output) {
        this(timezone, Long.valueOf(requests), Long.valueOf(input), Long.valueOf(output));
    }
}
