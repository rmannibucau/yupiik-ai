/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class OpendiffConfigurationTest {
    @Test
    void compactConstructorSuppliesAllDefaults() {
        final var config = new OpendiffConfiguration(null, null, null, null, null, 0);
        assertEquals(10485760, config.maxDiffBytes());
        assertTrue(config.template().contains("{{{singleHtml}}}"));
        assertTrue(config.template().contains("{{{splitHtml}}}"));
        assertTrue(config.template().contains("{{{diffJson}}}"));
        assertTrue(config.template().contains("{{sessionId}} - {{sessionTitle}}"));
        assertTrue(config.css().contains("table-layout:fixed"));
        assertTrue(config.css().contains("col.gutter{width:4em}"));
        assertTrue(config.css().contains("border-spacing:0"));
        assertTrue(config.css().contains("white-space:pre-wrap;overflow-wrap:anywhere"));
        assertTrue(config.css().contains("td{padding:0"));
        assertTrue(config.css().contains(".token.keyword"));
        assertTrue(config.script().contains("data-layout"));
        assertEquals("", config.topHtml());
        assertEquals("", config.bottomHtml());
    }

    @Test
    void explicitValuesIncludingEmptyStringsArePreserved() {
        final var config = new OpendiffConfiguration("template", "", "script", "top", "bottom", 12);
        assertEquals("template", config.template());
        assertEquals("", config.css());
        assertEquals("script", config.script());
        assertEquals("top", config.topHtml());
        assertEquals("bottom", config.bottomHtml());
        assertEquals(12, config.maxDiffBytes());
        Assertions.assertThrows(
                IllegalArgumentException.class, () -> new OpendiffConfiguration(null, null, null, null, null, -1));
    }
}
