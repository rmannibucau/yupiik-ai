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
package io.yupiik.ia.agent.core.shell.opendiff;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.handlebars.HandlebarsCompiler;
import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.core.configuration.OpendiffConfiguration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class OpendiffRendererTest {
    @Test
    void verifiesFusionHandlebarsEscapingContract() {
        final var template = new HandlebarsCompiler()
                .compile(new HandlebarsCompiler.CompilationContext(
                        new HandlebarsCompiler.Settings(), "{{value}}|{{{value}}}"));
        assertEquals(
                "&lt;b&gt;&amp;&quot;&#x27;&lt;/b&gt;|<b>&\"'</b>", template.render(Map.of("value", "<b>&\"'</b>")));
    }

    @Test
    void offlineSingleAndSplitLayoutsWithHighlightingAndSessionHeader() {
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var html = new OpendiffRenderer(new OpendiffConfiguration(null, null, null, null, null, 0), mapper)
                    .render("""
                            diff --git a/Test.java b/Test.java
                            --- a/Test.java
                            +++ b/Test.java
                            @@ -12,2 +12,2 @@
                            -int old = 1;
                            +int next = 2;
                             // unchanged
                            """, "feature/demo", List.of("new.txt"), " M Test.java", "session-42", "Fix demo");
            assertTrue(html.contains("<title>session-42 - Fix demo</title>"));
            assertTrue(html.contains("<strong>session-42 - Fix demo</strong>"));
            assertTrue(html.contains("1 files; +1 / -1"));
            assertTrue(html.contains("Branch: feature/demo"));
            assertTrue(html.contains("<li>new.txt</li>"));
            assertTrue(html.contains(" M Test.java</pre>"));
            assertTrue(html.contains("id=\"single\""));
            assertTrue(html.contains("id=\"split\" hidden"));
            assertTrue(html.contains("data-layout=\"single\""));
            assertTrue(html.contains("data-layout=\"split\""));
            assertTrue(html.contains("<table class=\"single\">"));
            assertTrue(html.contains("<table class=\"split\">"));
            assertTrue(
                    html.contains(
                            "<table class=\"split\"><colgroup><col class=\"gutter\"><col class=\"cell\"><col class=\"gutter\"><col class=\"cell\"></colgroup>"));
            assertTrue(html.contains("<td class=\"number\">12</td><td colspan=\"1\" class=\"code delete\">"));
            assertTrue(html.contains("<td class=\"number\">12</td>"));
            assertTrue(html.contains("<td class=\"number\">13</td>"));
            assertTrue(html.contains("<span class=\"token type\">int</span>"));
            assertTrue(html.contains("<span class=\"token comment\">// unchanged</span>"));
            assertFalse(html.contains("<script src="));
            assertFalse(html.contains("<link "));
            assertFalse(html.contains("<br"));
        }
    }

    @Test
    void escapesEveryUntrustedFieldAndMakesJsonSafeInScriptContext() {
        final var payload = "</script><img src=x onerror=alert(1)>&\"'{{sessionId}}\u2028\u2029";
        final var raw = "diff --git a/unsafe.txt b/unsafe.txt\n--- a/unsafe.txt\n+++ b/unsafe.txt\n@@ -0,0 +1 @@\n+"
                + payload + "\n";
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var renderer =
                    new OpendiffRenderer(new OpendiffConfiguration(null, null, null, null, null, 0), mapper);
            final var html = renderer.render(raw, payload, List.of(payload), payload, payload, payload);
            assertFalse(html.contains("<img"));
            assertFalse(html.contains(payload));
            assertTrue(html.contains("&lt;/script&gt;&lt;img"));
            assertTrue(html.contains("{{sessionId}}")); // Data is never recursively compiled.
            final var marker = "<script type=\"application/json\" id=\"diff-data\">";
            final var json = html.substring(
                    html.indexOf(marker) + marker.length(), html.indexOf("</script>", html.indexOf(marker)));
            assertFalse(json.contains("<"));
            assertFalse(json.contains(">"));
            assertFalse(json.contains("&"));
            assertFalse(json.contains("\u2028"));
            assertFalse(json.contains("\u2029"));
            assertTrue(json.contains("\\u003c/script\\u003e"));
            assertTrue(json.contains("\\u0026"));
            assertTrue(json.contains("\\u2028\\u2029"));
            final var parsed = mapper.fromString(Object.class, json);
            assertInstanceOf(Map.class, parsed);
            final var files = (List<?>) ((Map<?, ?>) parsed).get("files");
            final var lines = (List<?>) ((Map<?, ?>) files.getFirst()).get("lines");
            assertEquals(payload, ((Map<?, ?>) lines.getLast()).get("text"));
            final var hostilePath = renderer.render(
                    "diff --git a/<svg>.txt b/<svg>.txt\nBinary files differ\n", "", List.of(), "", "", "");
            assertTrue(hostilePath.contains("<h2>&lt;svg&gt;.txt</h2>"));
            assertFalse(hostilePath.contains("<svg>"));
        }
    }

    @Test
    void trustedCustomizationHasStructuredContextWithoutDoubleEscaping() {
        final var config = new OpendiffConfiguration(
                """
                {{sessionId}}|{{sessionTitle}}|{{branch}}|{{status}}|{{#each untracked}}{{this}}{{/each}}
                {{#each diff.files}}{{path}}:{{#each lines}}{{kind}}[{{oldNumber}},{{newNumber}}]{{text}};{{/each}}{{/each}}
                <style>{{{css}}}</style><script>{{{script}}}</script>{{{topHtml}}}{{{singleHtml}}}{{{splitHtml}}}{{{bottomHtml}}}
                """, "body{color:red}", "window.custom=true;", "<aside>top</aside>", "<footer>bottom</footer>", 1000);
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var html = new OpendiffRenderer(config, mapper)
                    .render("""
                    diff --git a/a.txt b/a.txt
                    --- a/a.txt
                    +++ b/a.txt
                    @@ -1 +2 @@
                    -<old>
                    +<new>
                    """, "<branch>", List.of("<file>"), "<status>", "<id>", "<title>");
            assertTrue(html.contains("&lt;id&gt;|&lt;title&gt;|&lt;branch&gt;|&lt;status&gt;|&lt;file&gt;"));
            assertTrue(html.contains("a.txt:meta"));
            assertTrue(html.contains("delete[1,]&lt;old&gt;;"));
            assertTrue(html.contains("add[,2]&lt;new&gt;;"));
            assertTrue(html.contains(
                    "<style>body{color:red}</style><script>window.custom=true;</script><aside>top</aside>"));
            assertTrue(html.contains("<pre>-&lt;old&gt;</pre>"));
            assertTrue(html.contains("class=\"code add\"><pre>&lt;new&gt;</pre>"));
            assertTrue(html.contains("<footer>bottom</footer>"));
            assertFalse(html.contains("&amp;lt;old"));
        }
    }

    @Test
    void unknownLanguagesLongLinesAndNoNewlineMarkersHaveReadablePlainFallback() {
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var renderer =
                    new OpendiffRenderer(new OpendiffConfiguration(null, null, null, null, null, 0), mapper);
            final var html = renderer.render(
                    "diff --git a/x.unknown b/x.unknown\n@@ -1 +1 @@\n-<old>\n\\ No newline at end of file\n+<new>\n\\ No newline at end of file\n",
                    "",
                    List.of(),
                    "",
                    "",
                    "");
            assertTrue(
                    html.contains("<pre>-&lt;old&gt;<span class=\"marker\">\\ No newline at end of file</span></pre>"));
            assertTrue(html.contains("<pre>&lt;new&gt;<span class=\"marker\">"));
            assertFalse(html.contains("<span class=\"token"));
            final var longLine = "<" + "x".repeat(10_001);
            final var large =
                    renderer.render("diff --git a/a.java b/a.java\n@@ -0,0 +1 @@\n+" + longLine, "", null, "", "", "");
            assertTrue(large.contains("<pre>+&lt;" + "x".repeat(10_001) + "</pre>"));
        }
    }

    @Test
    void emptyInputAndUtf8ByteLimit() {
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            final var renderer =
                    new OpendiffRenderer(new OpendiffConfiguration(null, null, null, null, null, 4), mapper);
            assertTrue(renderer.render(null, null, null, null, null, null).contains("No tracked changes."));
            assertDoesNotThrow(() -> renderer.render("1234", "", List.of(), "", "", ""));
            assertDoesNotThrow(() -> renderer.render("\u00e9\u00e9", "", List.of(), "", "", ""));
            assertThrows(IllegalArgumentException.class, () -> renderer.render("12345", "", List.of(), "", "", ""));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> renderer.render("\u00e9\u00e9\u00e9", "", List.of(), "", "", ""));
        }
    }
}
