/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.ia.agent.bestie.BestieModule;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Strict JSON shape checks before Fusion's string-based conversion of the two web policies. */
final class BestieWebConfiguration {
    private static final String JWT = "bestie.jwt";
    private static final String MANAGEMENT = "bestie.management";
    private static final String CHAT = MANAGEMENT + ".chat";
    private static final Set<String> JWT_STRINGS =
            Set.of("issuer", "algorithm", "accessLifetime", "refreshLifetime", "privateKeyFile");
    private static final Set<String> JWT_KEYS =
            Set.of("issuer", "algorithm", "accessLifetime", "refreshLifetime", "privateKeyFile", "stateless");
    private static final FusionBean<?> JWT_BINDING =
            BestieCandidateConfiguration.binding(new BestieModule(), BestieConfigurationDeclarations.Jwt.class);
    private static final FusionBean<?> CHAT_BINDING =
            BestieCandidateConfiguration.binding(new BestieModule(), BestieManagementChatConfiguration.class);

    private BestieWebConfiguration() {
        // utility
    }

    static BestieJwtConfiguration jwt(final Map<String, Object> bestie) {
        final var values = new LinkedHashMap<String, String>();
        section(bestie, "jwt", JWT, JWT_KEYS).forEach((key, value) -> {
            final var path = JWT + '.' + key;
            if (JWT_STRINGS.contains(key)) {
                values.put(path, string(path, value));
            } else if (value instanceof Boolean flag) {
                values.put(path, flag.toString());
            } else {
                throw new IllegalArgumentException(path + " must be a boolean");
            }
        });
        return BestieJwtConfiguration.bind(BestieCandidateConfiguration.bind(
                BestieConfigurationDeclarations.Jwt.class, JWT_BINDING, Configuration.of(values)));
    }

    static BestieManagementChatConfiguration chat(final Map<String, Object> bestie) {
        final var management = section(bestie, "management", MANAGEMENT, Set.of("chat"));
        final var values = new LinkedHashMap<String, String>();
        section(management, "chat", CHAT, Set.of("enabled", "modelRef")).forEach((key, value) -> {
            final var path = CHAT + '.' + key;
            if ("modelRef".equals(key)) {
                values.put(path, string(path, value));
            } else if (value instanceof Boolean flag) {
                values.put(path, flag.toString());
            } else if ("AUTO".equals(value)) {
                values.put(path, "AUTO");
            } else {
                throw new IllegalArgumentException(path + " must be \"AUTO\" or a boolean");
            }
        });
        return BestieCandidateConfiguration.bind(
                BestieManagementChatConfiguration.class, CHAT_BINDING, Configuration.of(values));
    }

    private static Map<String, Object> section(
            final Map<String, Object> parent, final String key, final String path, final Set<String> keys) {
        if (!parent.containsKey(key)) {
            return Map.of();
        }
        if (!(parent.get(key) instanceof Map<?, ?> value) || !keys.containsAll(value.keySet())) {
            throw new IllegalArgumentException(path + " must be an object with supported settings");
        }
        return object(value);
    }

    private static String string(final String path, final Object value) {
        if (value instanceof String text) {
            return text;
        }
        throw new IllegalArgumentException(path + " must be a string");
    }
}
