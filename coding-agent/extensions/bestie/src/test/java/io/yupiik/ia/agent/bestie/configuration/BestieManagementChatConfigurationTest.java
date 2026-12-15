/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieManagementChatConfiguration.Enabled.AUTO;
import static io.yupiik.ia.agent.bestie.configuration.BestieManagementChatConfiguration.Enabled.DISABLED;
import static io.yupiik.ia.agent.bestie.configuration.BestieManagementChatConfiguration.Enabled.ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BestieManagementChatConfigurationTest {
    @Test
    void mergesExplicitBooleansAndExactRouteByPresence() {
        final var base = document("{\"enabled\":true,\"modelRef\":\"$Local.V2/team/Model:Tag\"}");
        final var merger = new BestieConfigurationMerger();
        final var off = merger.merge(base, document("{\"enabled\":false}"));
        final var bestie = object(off.get("bestie"));
        assertEquals(
                new BestieManagementChatConfiguration(DISABLED, "$Local.V2/team/Model:Tag"),
                BestieManagementChatConfiguration.from(bestie));
        assertEquals(false, object(object(bestie.get("management")).get("chat")).get("enabled"));
        assertEquals(ENABLED, chat(merger.merge(base, document("{}"))).enabled());
        assertEquals(
                AUTO,
                chat(merger.merge(base, document("{\"enabled\":\"AUTO\"}"))).enabled());
        assertEquals(
                "$other/new-model",
                chat(merger.merge(base, document("{\"modelRef\":\"$other/new-model\"}")))
                        .modelRef());
        assertEquals(AUTO, BestieManagementChatConfiguration.from(Map.of()).enabled());
    }

    @Test
    void requiresAccessAndCompleteRouteBeforeCheckingReadiness() {
        final var auto = new BestieManagementChatConfiguration(AUTO, "$local/model");
        final var enabled = new BestieManagementChatConfiguration(ENABLED, "$local/model");
        final var disabled = new BestieManagementChatConfiguration(DISABLED, "$local/model");
        assertFalse(auto.ready(false, true, () -> fail("unauthenticated")));
        assertFalse(auto.ready(true, false, () -> fail("not admin")));
        assertFalse(enabled.ready(false, false, () -> fail("unauthenticated")));
        assertFalse(disabled.ready(true, true, () -> fail("disabled")));
        assertFalse(
                new BestieManagementChatConfiguration(ENABLED, null).ready(true, true, () -> fail("missing route")));
        assertTrue(auto.ready(true, true, () -> true));
        assertTrue(enabled.ready(true, false, () -> true));
        assertFalse(auto.ready(true, true, () -> false));
        assertFalse(auto.ready(true, true, () -> {
            throw new IllegalStateException("not ready");
        }));
    }

    @Test
    void rejectsMalformedSettingsWithoutEchoingInput() {
        final var merger = new BestieConfigurationMerger();
        for (final var invalid : List.of(
                "false",
                "null",
                "{\"enabled\":\"true\"}",
                "{\"enabled\":\"auto\"}",
                "{\"enabled\":null}",
                "{\"provider\":\"local\",\"model\":\"model\"}",
                "{\"modelRef\":false}",
                "{\"modelRef\":null}",
                "{\"modelRef\":\"\"}",
                "{\"modelRef\":\"local/model\"}",
                "{\"modelRef\":\"$local/\"}",
                "{\"modelRef\":\"$*/model\"}",
                "{\"modelRef\":\"$local/sensitive input\"}",
                "{\"unexpected\":true}")) {
            final var error = assertThrows(
                    IllegalArgumentException.class, () -> merger.merge(Map.of(), document(invalid)), invalid);
            assertFalse(error.getMessage().contains("sensitive input"));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> merger.merge(Map.of(), Map.of("bestie", Map.of("management", false))));
    }

    private Map<String, Object> document(final String chat) {
        try (final var mapper = new JsonMapperImpl(List.of(), key -> Optional.empty())) {
            return BestieConfigurationDocument.parse(mapper, "{\"bestie\":{\"management\":{\"chat\":" + chat + "}}}");
        }
    }

    private BestieManagementChatConfiguration chat(final Map<String, Object> document) {
        return BestieManagementChatConfiguration.from(object(document.get("bestie")));
    }
}
