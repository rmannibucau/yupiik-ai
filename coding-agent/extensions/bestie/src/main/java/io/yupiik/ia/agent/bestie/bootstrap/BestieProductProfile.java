/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import java.nio.file.Path;

/** Immutable bootstrap locations, captured before any Bestie storage override is applied. */
public record BestieProductProfile(Path baseHome, Path baseConfiguration, Path home, Path overlay) {
    public BestieProductProfile {
        baseHome = baseHome.toAbsolutePath().normalize();
        baseConfiguration = baseConfiguration.toAbsolutePath().normalize();
        home = home.toAbsolutePath().normalize();
        overlay = overlay.toAbsolutePath().normalize();
        if (home.equals(baseHome) || overlay.equals(baseConfiguration)) {
            throw new IllegalArgumentException("Bestie home/configuration must be separate from ordinary YCA");
        }
    }

    public static BestieProductProfile resolve(final Configuration configuration) {
        final var userHome = configuration.get("user.home").orElse(".");
        final var base = path(
                configuration
                        .get("yca.storageHome")
                        .or(() -> configuration.get("yca.storage.home"))
                        .orElse("~/.yupiik/coding-agent"),
                userHome);
        final var baseConfiguration = configuration
                .get("yca.configuration.json")
                .map(value -> path(value, userHome))
                .orElseGet(() -> base.resolve("configuration.json"));
        final var home = configuration
                .get("yca.bestie.home")
                .map(value -> path(value, userHome))
                .orElseGet(() -> base.resolve("bestie"));
        return new BestieProductProfile(base, baseConfiguration, home, home.resolve("configuration.json"));
    }

    private static Path path(final String value, final String userHome) {
        return Path.of(value.startsWith("~/") ? userHome + value.substring(1) : value)
                .toAbsolutePath()
                .normalize();
    }
}
