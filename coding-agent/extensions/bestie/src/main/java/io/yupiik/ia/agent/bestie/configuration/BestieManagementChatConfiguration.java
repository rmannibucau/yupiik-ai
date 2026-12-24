/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.isExactModelRef;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Chat policy and exact route from the trusted Bestie document. Does not resolve or open a provider. */
@RootConfiguration("bestie.management.chat")
public record BestieManagementChatConfiguration(
        @Property(
                defaultValue = "io.yupiik.ia.agent.bestie.configuration.BestieManagementChatConfiguration.Enabled.AUTO")
        Enabled enabled,

        @Property(documentation = "Exact $provider/model route for Bestie management chat.")
        String modelRef) {
    private static final String PATH = "bestie.management.chat";

    public enum Enabled {
        AUTO,
        ENABLED,
        DISABLED;

        public static Enabled fromConfigurationString(final String value) {
            return switch (value) {
                case "AUTO" -> AUTO;
                case "true" -> ENABLED;
                case "false" -> DISABLED;
                default -> throw new IllegalArgumentException(PATH + ".enabled must be \"AUTO\" or a boolean");
            };
        }
    }

    public BestieManagementChatConfiguration {
        Objects.requireNonNull(enabled, "enabled");
        if (modelRef != null && !isExactModelRef(modelRef)) {
            throw new IllegalArgumentException(PATH + ".modelRef must be an exact $provider/model reference");
        }
    }

    public boolean allows(final boolean authenticated, final boolean admin) {
        return authenticated && (enabled == Enabled.ENABLED || (enabled == Enabled.AUTO && admin));
    }

    /** Probes only for authorized callers with an explicit route. Probe failure means unavailable. */
    public boolean ready(final boolean authenticated, final boolean admin, final BooleanSupplier routeReady) {
        if (!allows(authenticated, admin) || modelRef == null || routeReady == null) {
            return false;
        }
        try {
            return routeReady.getAsBoolean();
        } catch (final RuntimeException unavailable) {
            return false;
        }
    }
}
