/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieSettingsDocumentBoundaryTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"retention\":{\"unknown\":1}}",
                "{\"retention\":{\"inbox\":{\"unknown\":1}}}",
                "{\"monitoring\":{\"unknown\":1}}",
                "{\"knowledge\":{\"unknown\":1}}",
                "{\"reports\":{\"unknown\":1}}",
                "{\"reports\":{\"http\":{\"unknown\":1}}}",
                "{\"learning\":{\"limits\":{\"unknown\":1}}}",
                "{\"learning\":{\"sources\":{\"local\":{\"unknown\":1}}}}",
                "{\"dataPolicies\":{\"local\":{\"unknown\":1}}}",
                "{\"retention\":[]}",
                "{\"reports\":{\"http\":false}}"
            })
    void rejectsUnknownOrWronglyShapedFieldsBeforeTypedDecoding(final String json) {
        final var document =
                Map.<String, Object>of("bestie", BestieConfigurationDocument.parse(support.mapper(), json));
        assertThrows(IllegalArgumentException.class, () -> new BestieConfigurationMerger().merge(Map.of(), document));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"retention\":{}}",
                "{\"learning\":{\"sources\":{}}}",
                "{\"reports\":{\"http\":{\"enabled\":false}}}"
            })
    void presenceMergeDoesNotMaterializeDefaultsOrActivateOmittedFields(final String json) {
        final var settings = BestieConfigurationDocument.parse(support.mapper(), json);
        final var merged = new BestieConfigurationMerger().merge(Map.of(), Map.of("bestie", settings));
        assertEquals(settings, merged.get("bestie"));
    }
}
