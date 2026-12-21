/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.Algorithm.RS256;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.Algorithm.RS384;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.Algorithm.RS512;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieJwtConfigurationTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @Test
    void defaultsWithoutMaterializingSettingsInTheDocument() {
        final var defaults = new BestieJwtConfiguration("bestie", RS256, Duration.ofHours(1), Duration.ofDays(7));
        final var resolved = service().resolve();
        assertEquals(defaults, new BestieJwtConfiguration());
        assertEquals(defaults, resolved.jwt());
        assertEquals(defaults, BestieWebConfiguration.jwt(Map.of("jwt", Map.of())));
        assertTrue(defaults.stateless());
        assertEquals("", defaults.privateKeyFile());
        assertFalse(resolved.effective().containsKey("bestie"));
    }

    @Test
    void mergesGlobalBaseAndOverlayByFieldPresence() throws Exception {
        final var keyFile = directory.resolve("signing.pem").toString();
        Files.writeString(directory.resolve("configuration.json"), """
                {"bestie":{"jwt":{"issuer":"urn:bestie:local","algorithm":"RS384","accessLifetime":"PT20M",
                "privateKeyFile":%s,"stateless":false}}}
                """.formatted(
                        support.mapper().toString(keyFile)));
        final var service = service();
        final var base = service.resolve();
        assertEquals(
                new BestieJwtConfiguration(
                        "urn:bestie:local", RS384, Duration.ofMinutes(20), Duration.ofDays(7), false, keyFile),
                base.jwt());
        final var overlay = """
                {"bestie":{"jwt":{"algorithm":"RS512","refreshLifetime":"P2D"}}}
                """;
        service.importOverlay(base.snapshot().revision(), overlay);
        final var resolved = service.resolve();
        assertEquals(
                new BestieJwtConfiguration(
                        "urn:bestie:local", RS512, Duration.ofMinutes(20), Duration.ofDays(2), false, keyFile),
                resolved.jwt());
        assertEquals(parse(support.mapper(), overlay), resolved.overlay());
        assertEquals(RS384, base.jwt().algorithm());

        service.importOverlay(resolved.snapshot().revision(), """
                {"bestie":{"jwt":{"stateless":true,"privateKeyFile":""}}}
                """);
        final var cleared = service.resolve().jwt();
        assertTrue(cleared.stateless());
        assertEquals("", cleared.privateKeyFile());
    }

    @Test
    void rejectsMalformedSettingsBeforeMergingAndDoesNotEchoInput() {
        final var merger = new BestieConfigurationMerger();
        for (final var section : List.of(
                "null", "[]", "true", "{\"other\":1}", "{\"issuer\":\"\"}", "{\"issuer\":\"confidential value\"}")) {
            assertInvalid(merger, section);
        }
        for (final var field : List.of("issuer", "algorithm", "accessLifetime", "refreshLifetime", "privateKeyFile")) {
            for (final var value : List.of("null", "42", "true")) {
                assertInvalid(merger, "{\"" + field + "\":" + value + '}');
            }
            for (final var value : List.of("null", "42", "\"false\"", "{}")) {
                assertInvalid(merger, "{\"stateless\":" + value + '}');
            }
            for (final var path : List.of("confidential value/key.pem", " ", "bad\\u0000path")) {
                assertInvalid(merger, "{\"privateKeyFile\":\"" + path + "\"}");
            }
        }
        for (final var algorithm : List.of("rs256", "HS256", "none", " RS512 ")) {
            assertInvalid(merger, "{\"algorithm\":\"" + algorithm + "\"}");
        }
        for (final var field : List.of("accessLifetime", "refreshLifetime")) {
            for (final var value : List.of(
                    "PT0S", "-PT1S", "PT0.5S", "P1M", "3600", "PT9223372036854775807S", "P9223372036854775807D")) {
                assertInvalid(merger, "{\"" + field + "\":\"" + value + "\"}");
            }
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> merger.merge(
                        document("{\"accessLifetime\":\"PT0S\"}"), document("{\"accessLifetime\":\"PT1H\"}")));
    }

    @Test
    void rejectsProjectAndPerListenerSettings() {
        final var merger = new BestieConfigurationMerger();
        assertThrows(IllegalArgumentException.class, () -> merger.admitForeground(Map.of(), document("{}")));
        for (final var json : List.of(
                "{\"bestie\":{\"projects\":{\"test\":{\"jwt\":{}}}}}",
                "{\"bestie\":{\"management\":{\"jwt\":{}}}}",
                "{\"bestie\":{\"reports\":{\"http\":{\"jwt\":{}}}}}",
                "{\"bestie.jwt\":{}}")) {
            assertThrows(
                    IllegalArgumentException.class, () -> merger.merge(Map.of(), parse(support.mapper(), json)), json);
        }
    }

    private void assertInvalid(final BestieConfigurationMerger merger, final String section) {
        final var error =
                assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), document(section)), section);
        assertTrue(
                error.getMessage().contains("bestie.jwt")
                        || "Configuration null values are not supported".equals(error.getMessage()),
                error::getMessage);
        assertFalse(error.getMessage().contains("confidential value"));
    }

    private Map<String, Object> document(final String section) {
        return parse(support.mapper(), "{\"bestie\":{\"jwt\":" + section + "}}");
    }

    private BestieConfigurationService service() {
        return support.service(new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("bestie"),
                directory.resolve("bestie/configuration.json")));
    }
}
