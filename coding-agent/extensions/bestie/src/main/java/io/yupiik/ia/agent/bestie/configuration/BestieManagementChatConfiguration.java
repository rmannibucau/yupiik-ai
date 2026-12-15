/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.isExactModelRef;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Chat policy and exact route from the trusted Bestie document. Does not resolve or open a provider. */
public record BestieManagementChatConfiguration(Enabled enabled, String modelRef) {
    private static final String PATH = "bestie.management.chat";

    public enum Enabled {
        AUTO,
        ENABLED,
        DISABLED
    }

    public BestieManagementChatConfiguration {
        Objects.requireNonNull(enabled, "enabled");
        if (modelRef != null && !isExactModelRef(modelRef)) {
            throw new IllegalArgumentException(PATH + ".modelRef must be an exact $provider/model reference");
        }
    }

    /** Reads the {@code bestie} section, not the document root. An absent model reference does not select a default. */
    public static BestieManagementChatConfiguration from(final Map<String, Object> bestie) {
        final var management = section(bestie, "management", Set.of("chat"), "bestie.management");
        final var chat = section(management, "chat", Set.of("enabled", "modelRef"), PATH);
        final var enabled =
                switch (chat.getOrDefault("enabled", "AUTO")) {
                    case Boolean value -> value ? Enabled.ENABLED : Enabled.DISABLED;
                    case String value when value.equals("AUTO") -> Enabled.AUTO;
                    case null, default ->
                        throw new IllegalArgumentException(PATH + ".enabled must be \"AUTO\" or a boolean");
                };
        final var modelRef = chat.get("modelRef");
        if (chat.containsKey("modelRef") && !(modelRef instanceof String)) {
            throw new IllegalArgumentException(PATH + ".modelRef must be a string");
        }
        return new BestieManagementChatConfiguration(enabled, (String) modelRef);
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

    private static Map<String, Object> section(
            final Map<String, Object> parent, final String key, final Set<String> keys, final String path) {
        if (!parent.containsKey(key)) {
            return Map.of();
        }
        if (!(parent.get(key) instanceof Map<?, ?> value) || !keys.containsAll(value.keySet())) {
            throw new IllegalArgumentException(path + " must be an object with supported settings");
        }
        return object(value);
    }
}
