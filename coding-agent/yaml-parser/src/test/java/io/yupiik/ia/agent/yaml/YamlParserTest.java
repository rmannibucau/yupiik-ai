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
package io.yupiik.ia.agent.yaml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class YamlParserTest {
    @Test
    void retainsNonStringToolsInFlowSequence() {
        final var parsed = parse("""
                tools: [read, 'null', 42, true, null, [nested], {name: wrong},
                        !tag unsupported, 'grep, # quoted', false, write] # comment
                model: {provider: local, name: "default", reasoningEffort: high}
                """);
        assertEquals(
                Arrays.asList(
                        "read",
                        "null",
                        new BigDecimal("42"),
                        true,
                        null,
                        List.of("nested"),
                        Map.of("name", "wrong"),
                        null,
                        "grep, # quoted",
                        false,
                        "write"),
                parsed.get("tools"));
        assertEquals(Map.of("provider", "local", "name", "default", "reasoningEffort", "high"), parsed.get("model"));
    }

    @Test
    void retainsNonStringToolsInBlockSequence() {
        final var parsed = parse("""
                tools:
                  - read
                  - 1.5
                  - false
                  -
                  - name: wrong
                    enabled: true
                  - !tag unsupported: value
                  - "unterminated
                  - write
                description: >-
                  first
                  second
                model:
                  prompt: |-
                    line one
                    line two
                  name: local
                """);
        assertEquals(
                Arrays.asList(
                        "read",
                        new BigDecimal("1.5"),
                        false,
                        null,
                        Map.of("name", "wrong", "enabled", true),
                        null,
                        null,
                        "write"),
                parsed.get("tools"));
        assertEquals("first second", parsed.get("description"));
        assertEquals(Map.of("prompt", "line one\nline two", "name", "local"), parsed.get("model"));
    }

    @Test
    void retainsMalformedFlowItemsWithoutTurningThemIntoToolNames() {
        assertEquals(
                Arrays.asList("read", null, null, "write"),
                parse("tools: [read, 'bad'junk, |, write]").get("tools"));
    }

    @Test
    void rejectsMalformedStructureAndBoundsNesting() {
        assertNull(parse("tools: [read, {name: wrong]"));
        assertNull(parse("model:\n  name: local\n provider: local"));
        assertNull(parse("name: 'unterminated"));
        assertNull(parse("tools: " + "[".repeat(64) + "]".repeat(64)));
        assertNull(parse("[read, write]"));
    }

    @Test
    void rejectsDuplicateKeysAndMissingFlowItems() {
        assertNull(parse("tools:\n\"tools\": [read]"));
        assertNull(parse("{tools: null, 'tools': [read]}"));
        assertNull(parse("tools: [read,,write]"));
        assertEquals(List.of("read"), parse("tools: [read,]").get("tools"));
    }

    @Test
    void rejectsUnconsumedScalarContent() {
        assertNull(parse("description: 'done'\n  tools: []"));
        assertNull(parse("description: done\n  tools: []"));
        assertNull(parse("description: |2\n  done\n tools: []"));
        assertNull(parse("description: !tag done\n  tools: []"));
        assertNull(parse("{description: 'done'\n  junk}"));
        assertEquals(
                Map.of("description", "done", "tools", List.of()),
                parse("description: 'done'\n  # comment\ntools: []"));
    }

    @Test
    void boundsHeaderSizeWithoutAFrontmatterCaller() {
        final var comment = "#".repeat(256 * 1024);
        assertEquals(Map.of(), YamlParser.parseMapping(List.of(comment)));
        assertNull(YamlParser.parseMapping(List.of(comment, "")));
        assertEquals(Map.of(), parse("#\n".repeat(4096)));
        assertNull(parse("#\n".repeat(4097)));
    }

    @Test
    void readsFlowRootAndUrls() {
        assertEquals(
                Map.of("name", "reviewer", "tools", List.of("host:read", "https://example.test/a#b")),
                parse("{name: reviewer, tools: [host:read, https://example.test/a#b]} # comment"));
    }

    private Map<String, Object> parse(final String yaml) {
        return YamlParser.parseMapping(yaml.lines().toList());
    }
}
