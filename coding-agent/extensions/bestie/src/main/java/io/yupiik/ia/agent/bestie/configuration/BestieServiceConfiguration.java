/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import java.nio.file.Path;
import java.time.Duration;

/** Trusted launcher settings only; deliberately not part of the owner document schema. */
public record BestieServiceConfiguration(
        Duration commandTimeout,
        Duration reapTimeout,
        int maxOutputBytes,
        Path runtimeDirectory,
        String busAddress,
        Path unitDirectory) {
    /** Source infrastructure must call this against its pre-overlay configuration view. */
    public static BestieServiceConfiguration resolve(final Configuration configuration) {
        return new BestieServiceConfiguration(
                Duration.parse(
                        configuration.get("yca.bestie.service.commandTimeout").orElse("PT15S")),
                Duration.parse(
                        configuration.get("yca.bestie.service.reapTimeout").orElse("PT1S")),
                Integer.parseInt(
                        configuration.get("yca.bestie.service.maxOutputBytes").orElse("65536")),
                configuration
                        .get("yca.bestie.service.runtimeDirectory")
                        .map(BestieServiceConfiguration::absolute)
                        .orElse(null),
                configuration.get("yca.bestie.service.busAddress").orElse(null),
                configuration
                        .get("yca.bestie.service.unitDirectory")
                        .map(BestieServiceConfiguration::absolute)
                        .orElse(null));
    }

    private static Path absolute(final String value) {
        final var path = Path.of(value);
        if (!path.isAbsolute()
                || !path.equals(path.normalize())
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Service configuration paths must be absolute and normalized");
        }
        return path;
    }

    /** Trusted location projection, separate from service settings and owner configuration. */
    public record Locations(Path userHome) {
        public static Locations resolve(final Configuration configuration) {
            return new Locations(configuration
                    .get("user.home")
                    .map(BestieServiceConfiguration::absolute)
                    .orElse(null));
        }

        public Path requiredUserHome() {
            if (userHome == null) {
                throw new IllegalArgumentException("Injected user.home is required for service commands");
            }
            return userHome;
        }
    }
}
