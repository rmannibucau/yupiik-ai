/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.task.TaskDefinition.Reports.Stylesheet;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class StaticReportSanitizerTest {
    private final StaticReportSanitizer sanitizer = new StaticReportSanitizer(value -> !value.contains("owner-secret"));

    @Test
    void deduplicatesBlockedResourcesAndEmbedsOnlyValidatedLocalStylesheetCopies() {
        final var url = "https://cdn.example/theme.css";
        final var input = """
                <head><link rel="stylesheet" href="https://cdn.example/theme.css">
                <link rel="stylesheet" href="https://cdn.example/theme.css">
                <link rel="stylesheet" href="https://cdn.example/other.css?tracking=value">
                <script src="https://cdn.example/payload.js"></script></head>
                <body><p class="accent">Content</p><img src="https://cdn.example/photo.png"></body>
                """;
        final var html = new String(
                sanitizer.sanitize(
                        input.getBytes(StandardCharsets.UTF_8),
                        8192,
                        Map.of(url, new Stylesheet(".accent { color: red }", true))),
                StandardCharsets.UTF_8);
        assertEquals(1, html.split(url, -1).length - 1);
        assertTrue(html.contains("Stylesheet: " + url + "\" data-css=\".accent{color:red}\" data-auto=\"true\""));
        assertTrue(html.contains("<p class=\"accent\">Content</p>"));
        assertTrue(html.contains("content=\"Script\""));
        assertTrue(html.contains("content=\"Unsupported image\""));
        assertFalse(html.contains("<link"));
        assertFalse(html.contains("<style"));
        assertFalse(html.contains("tracking"));
        assertFalse(html.contains("payload.js"));
        assertFalse(html.contains("photo.png"));
        assertNull(ReportStylesheets.sanitize(".accent { color:red;background:url(https://evil.example/x) }"));
        assertNull(ReportStylesheets.sanitize("@import 'https://evil.example/x'; p{color:red}"));
        assertNull(ReportStylesheets.sanitize("p[data-secret]{color:red}"));
    }

    @Test
    void modelFacingDisclosureExampleSurvivesSanitization() {
        final var example = "<details><summary>Label</summary><p>Content</p></details>";
        assertTrue(StaticReportSanitizer.reportGuidance().contains(example));
        assertTrue(sanitize(example).contains(example));
    }

    @Test
    void preservesClosedManualStepsAcrossSanitization() {
        final var result = sanitize("""
                <details open name="group" ontoggle="blocked()">
                <summary onclick="blocked()">Étapes manuelles</summary>
                <pre><code>git status --short --branch</code></pre>
                </details><p>Visible après les étapes</p>
                """);
        final var block = "<details><summary>Étapes manuelles</summary>"
                + "<pre><code>git status --short --branch</code></pre></details><p>Visible après les étapes</p>";
        assertTrue(result.contains(block), result);
        assertTrue(sanitize(result).contains(block));
        assertFalse(result.contains("blocked()"));
    }

    @Test
    void preservesOnlyCanonicalGitHubPullRequestDestinationsWithAnIsolatedTarget() {
        final var result = sanitize("""
                <a href="https://github.com/acme/demo.repo/pull/42" target="_top" rel="opener" ping="https://other.test">PR</a>
                <a href="https://github.com.evil.test/acme/demo/pull/42">Host spoof</a>
                <a href="https://github.com/acme/../pull/42">Traversal</a>
                <a href="https://github.com/acme/demo/pull/42?next=1">Query</a>
                <a href="https://github.com/acme/demo/pull/42#fragment">Fragment</a>
                <a href="#details" target="_blank">Details</a>
                """);
        assertTrue(result.contains("<a href=\"https://github.com/acme/demo.repo/pull/42\""
                + " target=\"_blank\" rel=\"noopener noreferrer\">PR</a>"));
        assertTrue(result.contains("<a href=\"#details\">Details</a>"));
        for (final var rejected : new String[] {"evil.test", "../pull", "?next", "#fragment", "ping=", "_top"}) {
            assertFalse(result.contains(rejected), rejected);
        }
    }

    @ParameterizedTest
    @MethodSource("secrets")
    void rejectsSecretsEvenAcrossTagsAndEntitiesWithoutEchoingInput(final String markup) {
        final var error = assertThrows(JournalException.class, () -> sanitize(markup));
        assertFalse(error.getMessage().contains("owner-secret"));
        assertNull(error.getCause());
    }

    static Stream<String> secrets() {
        return Stream.of(
                "<html><script>owner-secret</script></html>",
                "<html><p>owner-<span>secret</span></p></html>",
                "<html><p>owner&#45;secret</p></html>",
                "<html><p>Bearer abcdefghijklmnop</p></html>",
                "<p>owner&#x2d;<b>sec</b>ret</p>",
                "<p>owner-<!-- comment -->secret</p>",
                "<p data-note='owner&#45;secret'>safe</p>",
                "<unknown title='owner&#x2d;secret'>safe</unknown>",
                "<p style='color:owner&#45;secret'>safe</p>",
                "<p>Bear<b>er abcdefghijklmnop</b></p>");
    }

    @ParameterizedTest
    @MethodSource("hostile")
    void neverPublishesActiveOrRemoteMarkup(final String markup) {
        final var result = sanitize(markup);
        for (final var forbidden : new String[] {
            "<script",
            "onload=",
            "<svg",
            "<math",
            "<form",
            "<iframe",
            "https://outside.test",
            "javascript:",
            "file:///etc/passwd",
            "background:url",
            "data:image/svg"
        }) {
            assertFalse(result.contains(forbidden), forbidden + " survived sanitization");
        }
        assertTrue(result.contains("Content-Security-Policy"));
    }

    static Stream<String> hostile() {
        return Stream.of(
                "<html><body onload=alert(1)>safe</html>",
                "<svg><script>alert(1)</script></svg>",
                "<math><mtext><table><mglyph><style><!--</style><img title=\"--><img src=x onerror=alert(1)>\">",
                "<form action=https://outside.test><input name=credential></form>",
                "<iframe srcdoc='<script>alert(1)</script>'></iframe>",
                "<meta http-equiv=refresh content='0;url=https://outside.test'>",
                "<a href=https://outside.test>click</a>",
                "<a href=javascript:alert(1)>click</a>",
                "<p style='background:url(https://outside.test);position:fixed;z-index:999'>safe</p>",
                "<img src='data:image/svg+xml,evil'>",
                "<!DOCTYPE html [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><p>&x;</p>",
                "<?xml-stylesheet href='https://outside.test'?><p>safe",
                "<?xml-stylesheet href='https://outside.test'",
                "<noscript><p title='</noscript><img src=https://outside.test onload=alert(1)>'>safe",
                "<svg><foreignObject><p onload=alert(1)>safe</p></foreignObject></svg>",
                "<math><annotation-xml encoding=text/html><script>alert(1)</script></annotation-xml></math>",
                "<template><iframe src=https://outside.test></iframe><p>safe</template>",
                "<base href=https://outside.test><a href=#top ping=https://outside.test>safe</a>",
                "<p style='color:r\\65 d;background-color:u\\72l(https://outside.test)'>safe",
                "<p style='color:expression(alert(1));background-color:var(--remote)'>safe",
                "<a href='&#106;avascript:alert(1)'>safe</a>",
                "<img srcset='https://outside.test 1x' src='data:image/svg+xml,evil'>",
                "<object data=https://outside.test><embed src=https://outside.test></object>",
                "<style>@import 'https://outside.test';p{color:red}</style><p>safe",
                "<!--><script>alert(1)</script>--><p>safe",
                "<table><tr><td><a href='java&#x09;script:alert(1)'>safe</table>");
    }

    @Test
    void preservesTolerantHtmlTablesFragmentLinksAndNarrowCss() {
        final var result = sanitize("<!doctype html><h1 id=top>A &amp; B</h1><p"
                + " style='color:red;font-weight:bold;position:fixed'>unclosed<table><tr><td"
                + " colspan=2>Result</table><a href=#top>Top</a>");
        assertTrue(result.contains("A &amp; B"));
        assertTrue(result.contains("Content-Security-Policy"));
        assertTrue(result.contains("default-src &#39;none&#39;"));
        assertFalse(result.contains("sandbox;"));
        assertTrue(result.contains("href=\"#top\""));
        assertTrue(result.contains("color:red"));
        assertTrue(result.contains("font-weight:bold"));
        assertFalse(result.contains("position:"));
        assertTrue(result.contains("<table>"));
    }

    @Test
    void normalizesOnlyTheLegacyReportHeadOnDelivery() {
        final var fresh = sanitize("<p>Résumé; sandbox; &amp; details</p>");
        final var legacy = fresh.replace("content=\"default-src", "content=\"sandbox; default-src");
        assertNotEquals(fresh, legacy);
        final var stored = legacy.getBytes(StandardCharsets.UTF_8);
        assertEquals(fresh, StaticReportSanitizer.forDelivery(stored));
        assertEquals(legacy, new String(stored, StandardCharsets.UTF_8));
        assertEquals(fresh, StaticReportSanitizer.forDelivery(fresh.getBytes(StandardCharsets.UTF_8)));

        final var differentPolicy = legacy.replace("script-src &#39;none&#39;", "script-src &#39;self&#39;");
        assertEquals(
                differentPolicy, StaticReportSanitizer.forDelivery(differentPolicy.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void utf8StructureAndSanitizedExpansionAreBounded() {
        assertThrows(JournalException.class, () -> sanitizer.sanitize(new byte[] {(byte) 0xff}, 1024));
        final var utf8 = ("<p>" + "\u00e9".repeat(500)).getBytes(StandardCharsets.UTF_8);
        assertThrows(JournalException.class, () -> sanitizer.sanitize(utf8, 700));
        assertThrows(JournalException.class, () -> sanitizer.sanitize("<html/>".getBytes(StandardCharsets.UTF_8), 7));
        assertThrows(JournalException.class, () -> sanitize("<div>".repeat(65) + "content" + "</div>".repeat(65)));
    }

    @Test
    void permitsOnlyFullyDecodedBoundedRasterDataAndReencodesIt() throws Exception {
        final var image = raster(2, 2);
        final var result = sanitize("<img alt=chart src='" + image + "'>");
        assertTrue(result.contains("data:image/png;base64,"));
        assertTrue(result.contains("alt=\"chart\""));
        assertFalse(sanitize("<img src='data:image/svg+xml;base64,PHN2Zz4='>").contains("<img"));
        assertThrows(JournalException.class, () -> sanitize("<img src='data:image/png;base64,aW52YWxpZA=='>"));
        assertThrows(JournalException.class, () -> sanitize("<img src='" + raster(2048, 2048) + "'>"));
        assertThrows(JournalException.class, () -> sanitize(("<img src='" + image + "'>").repeat(17)));
    }

    @Test
    void rendersOnlyEscapedTextAndFixedAttributesEvenWhenEntitiesResembleMarkup() throws Exception {
        final var result = sanitize("<h2 id='part_1' title=ignored class=ignored>"
                + "&lt;script&gt;not markup&lt;/script&gt; &amp; &#34;quoted&#34;</h2>"
                + "<a href='&#35;part_1' target=_blank download ping=remote>jump</a>"
                + "<table><tr><td colspan=99 rowspan=2 headers=remote>cell</table>"
                + "<img src='" + raster(1, 1)
                + "' alt='&#34;&gt;&lt;script&gt;payload&lt;/script&gt;&amp;' onerror=bad>");
        assertTrue(result.contains("<h2 id=\"part_1\" class=\"ignored\">"));
        assertTrue(result.contains("&lt;script&gt;not markup&lt;/script&gt; &amp; &quot;quoted&quot;"));
        assertTrue(result.contains("<a href=\"#part_1\">jump</a>"));
        assertTrue(result.contains("<td colspan=\"99\" rowspan=\"2\">cell</td>"));
        assertTrue(result.contains("alt=\"&quot;&gt;&lt;script&gt;payload&lt;/script&gt;&amp;\""));
        assertFalse(result.contains("<script"));
        assertFalse(result.contains("onerror"));
        assertFalse(result.contains("target="));
        assertFalse(result.contains("headers="));
    }

    @Test
    void preservesOnlyClosedCssTokensAndNormalizesCase() {
        final var result = sanitize("<p style='COLOR: #A0b1C2; background-color: WHITE; font-family:monospace;"
                + "font-size:12px;font-style:italic;font-weight:700;text-align:center;text-decoration:underline;"
                + "white-space:pre-wrap;word-wrap:break-word;border-color:#abc;border-style:solid;"
                + "border-width:1px;border-collapse:collapse;border-spacing:0 2px;"
                + "padding:1px 2em 3rem 4%;padding-left:0;position:fixed'>safe</p>");
        assertTrue(result.contains("style=\"color:#a0b1c2;background-color:white;font-family:monospace;"
                + "font-size:12px;font-style:italic;font-weight:700;text-align:center;text-decoration:underline;"
                + "white-space:pre-wrap;word-wrap:break-word;border-color:#abc;border-style:solid;"
                + "border-width:1px;border-collapse:collapse;border-spacing:0 2px;"
                + "padding:1px 2em 3rem 4%;padding-left:0\""));
        assertFalse(result.contains("position:"));
    }

    @ParameterizedTest
    @MethodSource("unsupportedStyles")
    void dropsUnrecognizedCssRatherThanTryingToRepairIt(final String style) {
        final var result = sanitize("<p style=\"" + style + "\">safe</p>");
        assertTrue(result.contains("<p>safe</p>"));
        assertFalse(result.contains("style=\""));
    }

    static Stream<String> unsupportedStyles() {
        return Stream.of(
                "display:none",
                "width:calc(100% - 1rem)",
                "gap:var(--space)",
                "color:url(data:text/html,evil)",
                "background-color:image-set(url(remote))",
                "color:rgb(0,0,0)",
                "color:var(--custom)",
                "font-size:calc(1px + 1em)",
                "color:r\\65 d",
                "c\\6flor:red",
                "color:r/**/ed",
                "color:red!important",
                "color:r&#59;background-image:url(remote)",
                "font-family:'serif'",
                "font-size:999999999999px",
                "padding:-1px",
                "padding:1px 2px 3px 4px 5px",
                "border-spacing:1px 2px 3px",
                "font-weight:bolder",
                "--color:red;color:inherit",
                "color:red\\00000a;background-image:url(remote)",
                "color:red\u0000",
                "color:blac\u212a",
                "color:red\nblue");
    }

    @Test
    void preservesStaticKpiCardsWithoutEnablingScripts() {
        final var result = sanitize("""
                <div style="display:flex;flex-wrap:wrap;gap:12px;max-width:100%">
                  <div style="display:inline-block;min-width:120px;border-radius:8px;margin:0 2px;
                background-color:#dcfce7;padding:12px" onclick="alert(1)">No action</div>
                </div><script>alert(1)</script>
                """.replace(";\n", ";"));
        assertTrue(result.contains("display:flex;flex-wrap:wrap;gap:12px;max-width:100%"));
        assertTrue(result.contains("min-width:120px;border-radius:8px;margin:0 2px"));
        assertTrue(result.contains("background-color:#dcfce7;padding:12px"));
        assertFalse(result.contains("onclick"));
        assertFalse(result.contains("<script"));
        assertTrue(result.contains("script-src &#39;none&#39;"));
    }

    @Test
    void dropsUnboundedStylesAndInvalidFragmentOrTableAttributes() {
        assertFalse(
                sanitize("<p style='" + "color:red;".repeat(65) + "'>safe</p>").contains("style=\""));
        assertFalse(
                sanitize("<p style='color:" + "r".repeat(4096) + "'>safe</p>").contains("style=\""));
        final var result = sanitize(
                "<a id='bad name' href='#bad name'>safe</a>" + "<table><tr><td colspan=100 rowspan=-1>cell</table>");
        assertFalse(result.contains("id="));
        assertFalse(result.contains("href="));
        assertFalse(result.contains("colspan="));
        assertFalse(result.contains("rowspan="));
    }

    @Test
    void boundsNodesAttributesSourceAndEscapedOutputAndNeverReturnsAPartialDocument() {
        assertThrows(JournalException.class, () -> sanitize("<br>".repeat(50001)));
        final var attributes = new StringBuilder("<p");
        for (var i = 0; i < 17; i++) {
            attributes.append(" data-").append(i).append("=x");
        }
        attributes.append(">safe</p>");
        assertThrows(JournalException.class, () -> sanitize(attributes.toString()));
        assertThrows(
                JournalException.class, () -> sanitizer.sanitize(new byte[8 * 1024 * 1024 + 1], Integer.MAX_VALUE));
        final var expansion = ("<p>" + "&".repeat(512) + "</p>").getBytes(StandardCharsets.UTF_8);
        assertThrows(JournalException.class, () -> sanitizer.sanitize(expansion, 1024));
        // The JDK parser catches Exception from callbacks; rejection must still escape its recovery.
        final var throwing = new StaticReportSanitizer(value -> {
            if (value.equals("decoded-attribute")) {
                throw new IllegalStateException("must-not-be-echoed");
            }
            return true;
        });
        final var error = assertThrows(
                JournalException.class,
                () -> throwing.sanitize(
                        "<p title='decoded&#45;attribute'>prefix</p>".getBytes(StandardCharsets.UTF_8), 4096));
        assertFalse(error.getMessage().contains("must-not-be-echoed"));
        assertNull(error.getCause());
    }

    @Test
    void unsupportedHtml5ContainersAreNotPromotedButTheirStaticContentRemains() {
        final var result = sanitize("<main><section><article><h1 id=top>Report</h1>"
                + "<table><thead><tr><th>Name</th></tr></thead><tbody><tr><td>Value</td></tr></tbody></table>"
                + "<a href=#top>Top</a></article></section></main>");
        assertTrue(result.contains("<h1 id=\"top\">Report</h1>"));
        assertTrue(result.contains("<table><tr><th>Name</th></tr><tr><td>Value</td></tr></table>"));
        assertTrue(result.contains("href=\"#top\""));
        assertFalse(result.contains("<main"));
        assertFalse(result.contains("<section"));
    }

    @Test
    void decodesJpegAndRejectsMismatchedTruncatedAndOversizedRasterPayloads() throws Exception {
        final var image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        try (final var output = new ByteArrayOutputStream()) {
            assertTrue(ImageIO.write(image, "jpeg", output));
            final var encoded = Base64.getEncoder().encodeToString(output.toByteArray());
            assertTrue(sanitize("<img src='data:image/jpeg;base64," + encoded + "'>")
                    .contains("src=\"data:image/jpeg;base64,"));
            assertThrows(JournalException.class, () -> sanitize("<img src='data:image/png;base64," + encoded + "'>"));
        } finally {
            image.flush();
        }
        assertThrows(
                JournalException.class, () -> sanitize("<img src='data:image/png;base64," + "A".repeat(349529) + "'>"));
        assertThrows(JournalException.class, () -> sanitize("<img src='data:image/png;base64,iVBORw0KGgo='>"));
        assertFalse(sanitize("<img src='data:image/gif;base64,R0lGODlhAQABAAAAACw='>")
                .contains("<img"));
        assertFalse(sanitize("<img src='https://remote.invalid/image.png'>").contains("<img"));
        assertFalse(sanitize("<img src='//remote.invalid/image.png'>").contains("<img"));
        assertTrue(sanitize("<img src='" + raster(1, 1) + "' alt='" + "a".repeat(1025) + "'>")
                .contains("<img src=\"data:image/png;base64,"));
        assertFalse(sanitize("<img src='" + raster(1, 1) + "' alt='" + "a".repeat(1025) + "'>")
                .contains("alt="));
    }

    @Test
    void preservesMetadataSecretAndControlChecks() {
        assertEquals("Report", sanitizer.metadata("Report", 6));
        assertThrows(JournalException.class, () -> sanitizer.metadata("Report", 5));
        assertThrows(JournalException.class, () -> sanitizer.metadata(null, 10));
        assertThrows(JournalException.class, () -> sanitizer.metadata("line\nline", 20));
        assertThrows(JournalException.class, () -> sanitizer.metadata("owner-secret", 20));
        assertThrows(JournalException.class, () -> sanitizer.metadata("token=abcd1234", 20));
    }

    private String raster(final int width, final int height) throws Exception {
        final var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        try (final var output = new ByteArrayOutputStream()) {
            assertTrue(ImageIO.write(image, "png", output));
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(output.toByteArray());
        } finally {
            image.flush();
        }
    }

    private String sanitize(final String input) {
        return new String(sanitizer.sanitize(input.getBytes(StandardCharsets.UTF_8), 1048576), StandardCharsets.UTF_8);
    }
}
