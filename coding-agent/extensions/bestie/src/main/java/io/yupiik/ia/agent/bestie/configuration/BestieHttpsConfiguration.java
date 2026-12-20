/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Global limits for controller-owned HTTPS reads. Neither limit grants network access. */
@JsonModel
public record BestieHttpsConfiguration(
        @Property(
                defaultValue = "10",
                documentation = "Maximum duration in seconds of a controller HTTPS read."
                        + " Use a positive whole number. Defaults to 10 seconds.")
        Integer maxTimeoutSeconds,

        @Property(
                defaultValue = "65536",
                documentation = "Maximum response bytes for a controller HTTPS read."
                        + " Use a positive whole number. Defaults to 65536 bytes.")
        Integer maxResponseBytes) {
    private static final int DEFAULT_TIMEOUT_SECONDS = 10;
    private static final int DEFAULT_RESPONSE_BYTES = 65_536;
    public static final BestieHttpsConfiguration DEFAULT =
            new BestieHttpsConfiguration(DEFAULT_TIMEOUT_SECONDS, DEFAULT_RESPONSE_BYTES);

    public BestieHttpsConfiguration {
        maxTimeoutSeconds = maxTimeoutSeconds == null ? DEFAULT_TIMEOUT_SECONDS : maxTimeoutSeconds;
        maxResponseBytes = maxResponseBytes == null ? DEFAULT_RESPONSE_BYTES : maxResponseBytes;
        requirePositive("maxTimeoutSeconds", maxTimeoutSeconds);
        requirePositive("maxResponseBytes", maxResponseBytes);
    }

    private static void requirePositive(final String key, final int value) {
        if (value < 1) {
            throw new IllegalArgumentException("bestie.execution.https." + key + " must be a positive integer");
        }
    }
}
