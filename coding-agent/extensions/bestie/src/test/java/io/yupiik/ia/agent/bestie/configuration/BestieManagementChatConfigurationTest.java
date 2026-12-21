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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieManagementChatConfigurationTest {
    @Test
    void resolvesLivePolicyWithoutMutatingPriorSnapshots(@TempDir final Path directory) throws Exception {
        try (final var support = new BestieConfigurationTestSupport()) {
            final var home = directory.resolve("bestie");
            final var overlay = home.resolve("configuration.json");
            final var service = support.service(
                    new BestieProductProfile(directory, directory.resolve("configuration.json"), home, overlay));
            final var initial = service.resolve();
            assertEquals(AUTO, initial.managementChat().enabled());
            assertNull(initial.managementChat().modelRef());
            assertFalse(initial.effective().containsKey("bestie"));

            service.importOverlay(initial.snapshot().revision(), """
                    {"bestie":{"management":{"chat":{"enabled":true,"modelRef":"$local/model"}}}}
                    """);
            final var enabled = service.resolve();
            assertEquals(new BestieManagementChatConfiguration(ENABLED, "$local/model"), enabled.managementChat());

            Files.writeString(overlay, """
                    {"bestie":{"management":{"chat":{"enabled":"false"}}}}
                    """);
            assertThrows(IllegalArgumentException.class, service::resolve);
            Files.writeString(overlay, """
                    {"bestie":{"management":{"chat":{"enabled":false}}}}
                    """);
            assertEquals(
                    new BestieManagementChatConfiguration(DISABLED, null),
                    service.resolve().managementChat());
            assertEquals(ENABLED, enabled.managementChat().enabled());
            assertEquals(AUTO, initial.managementChat().enabled());
        }
    }

    @Test
    void mergesExplicitBooleansAndExactRouteByPresence() {
        final var base = document("{\"enabled\":true,\"modelRef\":\"$Local.V2/team/Model:Tag\"}");
        final var merger = new BestieConfigurationMerger();
        final var off = merger.merge(base, document("{\"enabled\":false}"));
        final var bestie = object(off.get("bestie"));
        assertEquals(
                new BestieManagementChatConfiguration(DISABLED, "$Local.V2/team/Model:Tag"),
                BestieWebConfiguration.chat(bestie));
        assertEquals(false, object(object(bestie.get("management")).get("chat")).get("enabled"));
        assertEquals(ENABLED, chat(merger.merge(base, document("{}"))).enabled());
        assertEquals(
                AUTO,
                chat(merger.merge(base, document("{\"enabled\":\"AUTO\"}"))).enabled());
        assertEquals(
                "$other/new-model",
                chat(merger.merge(base, document("{\"modelRef\":\"$other/new-model\"}")))
                        .modelRef());
        assertEquals(AUTO, BestieWebConfiguration.chat(Map.of()).enabled());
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
                "{\"enabled\":\"ENABLED\"}",
                "{\"enabled\":\"DISABLED\"}",
                "{\"enabled\":1}",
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
        assertThrows(
                IllegalArgumentException.class,
                () -> merger.merge(document("{\"enabled\":\"false\"}"), document("{\"enabled\":true}")));
    }

    private Map<String, Object> document(final String chat) {
        try (final var mapper = new JsonMapperImpl(List.of(), key -> Optional.empty())) {
            return BestieConfigurationDocument.parse(mapper, "{\"bestie\":{\"management\":{\"chat\":" + chat + "}}}");
        }
    }

    private BestieManagementChatConfiguration chat(final Map<String, Object> document) {
        return BestieWebConfiguration.chat(object(document.get("bestie")));
    }
}
