/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BestieGuidedConfigurationTest {
    private static final List<String> PROVIDER_MODEL = List.of("provider", "providers", "local", "model");
    private static final List<String> DEFAULT_PROVIDER = List.of("provider", "defaultProvider");
    private static final List<String> LEARNING_ROUTE = List.of("bestie", "learning", "modelRef");

    @Test
    void choicesAreExactAndNamedProviderEditsOnlyTouchTheSelectedLayer() {
        final Map<String, Object> redacted = Map.of(
                "model", Map.of("fast", "local/owner/fast-v2", "ambient", "$ambient/outside", "masked", "<redacted>"),
                "provider",
                        Map.of(
                                "providers",
                                List.of(Map.of(
                                        "id",
                                        "local",
                                        "model",
                                        "initial",
                                        "apiKey",
                                        "<redacted>",
                                        "models",
                                        List.of(Map.of("model", "substring"))))));
        final var fields = BestieGuidedConfiguration.fields(redacted, Map.of(), redacted);
        assertEquals(List.of("local"), options(fields, DEFAULT_PROVIDER));
        assertEquals(List.of("initial", "owner/fast-v2"), options(fields, PROVIDER_MODEL));
        assertEquals(List.of("$local/initial", "$local/owner/fast-v2"), options(fields, LEARNING_ROUTE));
        assertTrue((boolean) field(fields, PROVIDER_MODEL).get("baseEditable"));
        assertFalse((boolean) field(fields, PROVIDER_MODEL).get("overlayEditable"));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieGuidedConfiguration.parseEdit(operation("overlay", PROVIDER_MODEL, "initial"), fields));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieGuidedConfiguration.parseEdit(operation("base", PROVIDER_MODEL, "substring"), fields));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieGuidedConfiguration.parseEdit(
                        operation("base", List.of("provider", "providers", "local", "apiKey"), "not-a-choice"),
                        fields));

        final var other = Map.of("id", "other", "apiKey", "other-key");
        final var headers = Map.of("Authorization", "private");
        final var original = Map.of("id", "local", "model", "initial", "headers", headers);
        final Map<String, Object> source = Map.of("provider", Map.of("providers", List.of(other, original)));
        final var edit =
                BestieGuidedConfiguration.parseEdit(operation("base", PROVIDER_MODEL, "owner/fast-v2"), fields);
        final var changed = (Map<?, ?>) edit.apply(source).get("provider");
        final var providers = (List<?>) changed.get("providers");
        assertSame(other, providers.getFirst());
        final var updated = (Map<?, ?>) providers.getLast();
        assertEquals("owner/fast-v2", updated.get("model"));
        assertSame(headers, updated.get("headers"));
        assertEquals("initial", original.get("model"));
        assertThrows(IllegalArgumentException.class, () -> edit.apply(Map.of()));

        final var unset = BestieGuidedConfiguration.parseEdit(
                Map.of("layer", "base", "op", "unset", "path", PROVIDER_MODEL), fields);
        assertEquals(
                Map.of("provider", Map.of("providers", List.of(other, Map.of("id", "local", "headers", headers)))),
                unset.apply(source));
    }

    @Test
    void dataPolicyEditingRequiresAnExistingSourceAndPreservesItsPrivatePath() {
        final var path = List.of("bestie", "learning", "sources", "existing", "dataPolicy");
        final Map<String, Object> redacted = Map.of(
                "bestie",
                Map.of(
                        "dataPolicies", Map.of("first", Map.of(), "second", Map.of()),
                        "learning",
                                Map.of(
                                        "sources",
                                        Map.of("existing", Map.of("path", "<redacted>", "dataPolicy", "first")))));
        final var fields = BestieGuidedConfiguration.fields(redacted, Map.of(), redacted);
        assertEquals(List.of("first", "second"), options(fields, path));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieGuidedConfiguration.parseEdit(operation("overlay", path, "second"), fields));
        final var edit = BestieGuidedConfiguration.parseEdit(operation("base", path, "second"), fields);
        assertEquals(
                Map.of(
                        "bestie",
                        Map.of(
                                "learning",
                                Map.of(
                                        "sources",
                                        Map.of("existing", Map.of("path", "private-path", "dataPolicy", "second"))))),
                edit.apply(Map.of(
                        "bestie",
                        Map.of(
                                "learning",
                                Map.of(
                                        "sources",
                                        Map.of("existing", Map.of("path", "private-path", "dataPolicy", "first")))))));
    }

    @Test
    void learningLimitsUseDecimalStringsButPersistAsLongs() {
        final var path = List.of("bestie", "learning", "limits", "maxInputTokens");
        final var longMax = Long.toString(Long.MAX_VALUE);
        final Map<String, Object> effective = limits(Long.MAX_VALUE);
        final var fields = BestieGuidedConfiguration.fields(Map.of(), Map.of(), effective);
        final var field = field(fields, path);
        assertEquals("integer", field.get("kind"));
        assertEquals(Map.of("state", "value", "value", longMax), field.get("effective"));
        final var edit = BestieGuidedConfiguration.parseEdit(operation("overlay", path, longMax), fields);
        assertEquals(effective, edit.apply(Map.of()));
        for (final var invalid : List.of("5999", "9223372036854775808", "6000.0", " 6000", 6000L)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> BestieGuidedConfiguration.parseEdit(operation("overlay", path, invalid), fields));
        }
        assertTrue(fields.stream()
                .noneMatch(it -> List.of(DEFAULT_PROVIDER, LEARNING_ROUTE).contains(it.get("path"))));
    }

    @Test
    void setupAllowsOnlyLiteralSupportedProviderDefinitions() {
        final var path = List.of("provider", "providers", "new");
        final var edit = BestieGuidedConfiguration.parseSetup(
                newProvider(path, "https://example.invalid/v1", "AUTO"), Map.of(), List.of());
        assertEquals(
                Map.of(
                        "provider",
                        Map.of(
                                "providers",
                                List.of(Map.of(
                                        "id",
                                        "new",
                                        "model",
                                        "exact",
                                        "baseUrl",
                                        "https://example.invalid/v1",
                                        "api",
                                        "AUTO",
                                        "apiKey",
                                        "",
                                        "maxConcurrent",
                                        1)))),
                edit.apply(Map.of()));
        for (final var endpoint : List.of(
                "http://example.invalid/v1",
                "file:///private",
                "https://user@example.invalid",
                "https://example.invalid/v1?query=value",
                "https://example.invalid/v1#fragment",
                "https://opencode.ai/inference/openai/v1",
                "https://example.invalid/codex")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> BestieGuidedConfiguration.parseSetup(
                            newProvider(path, endpoint, "AUTO"), Map.of(), List.of()));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieGuidedConfiguration.parseSetup(
                        newProvider(path, "https://example.invalid/v1", "unknown"), Map.of(), List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieGuidedConfiguration.parseSetup(
                        newProvider(path, "https://example.invalid/v1", "AUTO"),
                        Map.of("provider", Map.of("model", "legacy")),
                        List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieGuidedConfiguration.parseSetup(
                        Map.of(
                                "op",
                                "create",
                                "layer",
                                "overlay",
                                "path",
                                path,
                                "value",
                                Map.of(
                                        "model",
                                        "exact",
                                        "baseUrl",
                                        "https://example.invalid/v1",
                                        "apiFlavor",
                                        "AUTO",
                                        "headers",
                                        Map.of())),
                        Map.of(),
                        List.of()));
    }

    private Map<String, Object> newProvider(final List<String> path, final String endpoint, final String apiFlavor) {
        return Map.of(
                "op",
                "create",
                "layer",
                "overlay",
                "path",
                path,
                "value",
                Map.of("model", "exact", "baseUrl", endpoint, "apiFlavor", apiFlavor));
    }

    private Map<String, Object> limits(final Object value) {
        return Map.of("bestie", Map.of("learning", Map.of("limits", Map.of("maxInputTokens", value))));
    }

    private Map<String, Object> field(final List<Map<String, Object>> fields, final List<String> path) {
        return fields.stream()
                .filter(it -> path.equals(it.get("path")))
                .findFirst()
                .orElseThrow();
    }

    private List<Object> options(final List<Map<String, Object>> fields, final List<String> path) {
        return ((List<?>) field(fields, path).get("choices"))
                .stream()
                        .map(it -> ((Map<?, ?>) it).get("value"))
                        .map(Object.class::cast)
                        .toList();
    }

    private Map<String, Object> operation(final String layer, final List<String> path, final Object value) {
        return Map.of("layer", layer, "path", path, "op", "set", "value", value);
    }
}
