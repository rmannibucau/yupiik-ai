/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieHttpsConfigurationTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @Test
    void defaultsDoNotChangeLegacyFingerprintInputs() throws Exception {
        final var base = """
                {"bestie":{"execution":{"foregroundMode":"PLAN"}}}
                """;
        Files.writeString(directory.resolve("configuration.json"), base);
        final var resolved = service().resolve();
        assertEquals(
                new BestieHttpsConfiguration(10, 65_536),
                resolved.settings().execution().https());
        // The owner runtime pin consumes this raw execution map, not the typed defaults.
        final var legacy = parse(support.mapper(), base);
        assertEquals(legacy.get("bestie"), resolved.effective().get("bestie"));

        final var typed = parse(support.mapper(), support.mapper().toString(resolved.settings()));
        assertFalse(object(typed.get("execution")).containsKey("https"));
    }

    @Test
    void resolvesAndMergesPartialOverridesWithoutMaterializingDefaults() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), """
                {"bestie":{"execution":{"https":{"maxTimeoutSeconds":30}}}}
                """);
        final var service = service();
        final var base = service.resolve();
        assertEquals(
                new BestieHttpsConfiguration(30, 65_536),
                base.settings().execution().https());
        assertEquals(
                document("{\"maxTimeoutSeconds\":30}").get("bestie"),
                base.effective().get("bestie"));
        final var overlay = """
                {"bestie":{"execution":{"https":{"maxResponseBytes":131072}}}}
                """;
        service.importOverlay(base.snapshot().revision(), overlay);
        final var resolved = service.resolve();
        assertEquals(
                new BestieHttpsConfiguration(30, 131_072),
                resolved.settings().execution().https());
        assertEquals(parse(support.mapper(), overlay), resolved.overlay());
        final var mapper = support.mapper();
        assertEquals(
                resolved.settings(),
                mapper.fromString(BestieConfiguration.class, mapper.toString(resolved.settings())));
    }

    @Test
    void validatesPositivityOnTheEffectiveConfiguration() throws Exception {
        final var base = directory.resolve("configuration.json");
        final var overlay = directory.resolve("bestie/configuration.json");
        Files.createDirectories(overlay.getParent());
        Files.writeString(overlay, """
                {"bestie":{"execution":{"https":{"maxTimeoutSeconds":30}}}}
                """);
        Files.writeString(base, """
                {"bestie":{"execution":{"https":{"maxTimeoutSeconds":0,"maxResponseBytes":131072}}}}
                """);
        final var service = service();
        assertEquals(
                new BestieHttpsConfiguration(30, 131_072),
                service.resolve().settings().execution().https());

        Files.delete(overlay);
        assertThrows(IllegalArgumentException.class, service::resolve);
        Files.writeString(base, """
                {"bestie":{"execution":{"https":{"maxResponseBytes":-1}}}}
                """);
        assertThrows(IllegalArgumentException.class, service::resolve);
    }

    @Test
    void rejectsMalformedAndProjectSuppliedLimits() {
        final var merger = new BestieConfigurationMerger();
        for (final var section : List.of("[]", "null", "{\"other\":1}")) {
            assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), document(section)), section);
        }
        for (final var key : List.of("maxTimeoutSeconds", "maxResponseBytes")) {
            for (final var value : List.of("1.5", "2147483648", "\"1\"", "true", "null")) {
                final var section = "{\"" + key + "\":" + value + '}';
                assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), document(section)), section);
            }
        }
        final var minimum = document("{\"maxTimeoutSeconds\":1,\"maxResponseBytes\":1}");
        assertEquals(minimum, merger.merge(Map.of(), minimum));
        final var raised = document("{\"maxTimeoutSeconds\":30,\"maxResponseBytes\":131072}");
        assertThrows(IllegalArgumentException.class, () -> merger.admitForeground(Map.of(), raised));
    }

    private Map<String, Object> document(final String section) {
        return parse(support.mapper(), "{\"bestie\":{\"execution\":{\"https\":" + section + "}}}");
    }

    private BestieConfigurationService service() {
        return support.service(new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("bestie"),
                directory.resolve("bestie/configuration.json")));
    }
}
