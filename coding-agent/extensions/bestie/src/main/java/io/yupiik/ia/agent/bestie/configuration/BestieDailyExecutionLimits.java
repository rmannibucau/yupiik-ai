/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Explicit home-wide task ceilings; neither configuration nor pinning authorizes paid execution. */
@JsonModel
public record BestieDailyExecutionLimits(
        @Property(documentation = "Time zone that decides when the daily limits reset, such as UTC or Europe/Paris.")
        String timezone,

        @Property(documentation = "Positive maximum number of model requests all Bestie tasks may make in one day.")
        long maxRequests,

        @Property(documentation = "Positive daily limit on tokens (pieces of text) sent to models by all Bestie tasks.")
        long maxInputTokens,

        @Property(documentation = "Positive daily limit on tokens returned by models to all Bestie tasks.")
        long maxOutputTokens) {}
