/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieConfigurationDocumentTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @Test
    void snapshotsDefensivelyOwnNestedValuesAndRejectMutableNonJsonPayloads() {
        final var list = new ArrayList<>(List.of("original"));
        final var nested = new LinkedHashMap<String, Object>(Map.of("list", list));
        final var origins = new LinkedHashMap<>(Map.of("setting", "base"));
        final var snapshot =
                new BestieConfigurationService.Snapshot("base", "overlay", "revision", nested, origins, Map.of());
        list.clear();
        nested.clear();
        origins.clear();
        assertEquals(List.of("original"), snapshot.effective().get("list"));
        assertEquals("base", snapshot.origins().get("setting"));
        assertThrows(
                UnsupportedOperationException.class, () -> snapshot.effective().clear());
        assertThrows(IllegalArgumentException.class, () -> BestieConfigurationDocument.freeze(new AtomicInteger(1)));
        assertThrows(IllegalArgumentException.class, () -> BestieConfigurationDocument.freeze(new byte[] {1}));
        assertThrows(IllegalArgumentException.class, () -> BestieConfigurationDocument.freeze(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> BestieConfigurationDocument.freeze(Float.POSITIVE_INFINITY));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieConfigurationDocument.freeze(Map.of(1, "not a string key")));
    }

    @Test
    void inspectionShowsEnforcedIsolationWithoutRewritingOwnerFiles() throws Exception {
        final var base = directory.resolve("configuration.json");
        final var content = "{\"memory\":{\"automaticExtractionEnabled\":true},\"skills\":{\"exclusiveRoots\":false}}";
        Files.writeString(base, content);
        final var profile = new BestieProductProfile(
                directory, base, directory.resolve("bestie"), directory.resolve("bestie/configuration.json"));
        final var service = support.service(profile);
        final var snapshot = service.resolve().snapshot();
        assertEquals(
                false,
                BestieConfigurationDocument.object(snapshot.effective().get("memory"))
                        .get("automaticExtractionEnabled"));
        assertEquals(
                false,
                BestieConfigurationDocument.object(snapshot.effective().get("memory"))
                        .get("compactEnabled"));
        assertEquals(
                true,
                BestieConfigurationDocument.object(snapshot.effective().get("skills"))
                        .get("exclusiveRoots"));
        assertEquals("BESTIE constraint", snapshot.origins().get("memory.automaticExtractionEnabled"));
        assertEquals(content, Files.readString(base));
        assertFalse(Files.exists(profile.home()));
        assertFalse(snapshot.origins().containsKey(""));
        assertTrue(snapshot.effective().containsKey("storageHome"));
    }

    @Test
    void inheritsWrappedYcaProvidersWithoutEnablingParkedProviders() throws Exception {
        final var base = directory.resolve("configuration.json");
        Files.writeString(base, """
                {"$schema":"https://example.invalid/schema",
                 "x-disabled-providers":[{"id":"parked"}],
                 "yca":{"provider":{"providers":[{"id":"active","api":"CODEX","model":"m",
                    "dynamicHeaders":{"authorization":"Bearer {{codexAgentAssertion 'active'}}"}}]}}}
                """);
        final var profile = new BestieProductProfile(
                directory, base, directory.resolve("bestie"), directory.resolve("bestie/configuration.json"));
        final var effective = support.service(profile).resolve().effective();
        final var provider = BestieConfigurationDocument.object(effective.get("provider"));
        final var active = BestieConfigurationDocument.object(((List<?>) provider.get("providers")).getFirst());
        assertEquals("active", active.get("id"));
        assertEquals("CODEX", active.get("api"));
        assertEquals(Map.of("authorization", "Bearer {{codexAgentAssertion 'active'}}"), active.get("dynamicHeaders"));
        assertFalse(effective.containsKey("x-disabled-providers"));
        assertFalse(effective.containsKey("yca"));

        Files.writeString(base, """
                {"provider":{},"yca":{"provider":{}}}
                """);
        assertThrows(
                IllegalArgumentException.class, () -> support.service(profile).resolve());
    }

    @Test
    void usesBorrowedFusionMapperAndOwnsNestedValues() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var mapper = support.mapper();
            final var value = BestieConfigurationDocument.parse(
                    mapper, "{\"bestie\":{\"execution\":{\"foregroundTools\":[\"read\"]}},\"enabled\":false}");
            final var bestie = BestieConfigurationDocument.object(value.get("bestie"));
            final var execution = BestieConfigurationDocument.object(bestie.get("execution"));
            assertEquals(List.of("read"), execution.get("foregroundTools"));
            assertThrows(UnsupportedOperationException.class, () -> value.put("other", true));
            assertThrows(UnsupportedOperationException.class, () -> execution.put("foregroundTools", List.of()));
            assertEquals(value, BestieConfigurationDocument.parse(mapper, mapper.toString(value)));
            assertEquals(Map.of("stillOwned", true), mapper.fromString(Object.class, "{\"stillOwned\":true}"));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "[]",
                "null",
                "true",
                "{\"a\":null}",
                "{\"a\":1,\"a\":2}",
                "{\"a\":1,\"\\u0061\":2}",
                "{\"a\":{\"b\":1,\"b\":2}}",
                "{\"a\":[null]}",
                "{\"a\":1} {\"b\":2}"
            })
    void rejectsUnsafeDocumentsBeforeUsingTheirValues(final String text) {
        try (final var support = new ArtifactTestSupport(directory)) {
            assertThrows(RuntimeException.class, () -> BestieConfigurationDocument.parse(support.mapper(), text));
            assertEquals(Map.of(), BestieConfigurationDocument.parse(support.mapper(), "{}"));
        }
    }

    @Test
    void boundsDepthAndSizeWithoutClosingMapper() {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var nested = "{\"a\":".repeat(65) + "true" + "}".repeat(65);
            assertThrows(
                    IllegalArgumentException.class, () -> BestieConfigurationDocument.parse(support.mapper(), nested));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> BestieConfigurationDocument.parse(
                            support.mapper(), " ".repeat(BestieConfigurationDocument.MAX_BYTES + 1)));
            assertEquals(Map.of(), BestieConfigurationDocument.parse(support.mapper(), "{}"));
        }
    }
}
