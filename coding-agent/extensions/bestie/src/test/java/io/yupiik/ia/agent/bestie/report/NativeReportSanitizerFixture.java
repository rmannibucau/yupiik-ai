/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.imageio.ImageIO;

/** Standalone test entry point, deliberately independent of JUnit and application bootstrap. */
public final class NativeReportSanitizerFixture {
    private final StaticReportSanitizer sanitizer = new StaticReportSanitizer(value -> !value.contains("owner-secret"));

    public static void main(final String[] args) throws Exception {
        final var fixture = new NativeReportSanitizerFixture();
        fixture.html();
        fixture.raster("png", BufferedImage.TYPE_INT_ARGB);
        fixture.raster("jpeg", BufferedImage.TYPE_INT_RGB);
        fixture.rejections();
        System.out.println(
                "PASS production-sanitizer: HTML32 tables/entities, hostile markup/CSS, PNG, JPEG, secrets, bounds");
    }

    private void html() {
        final var output = sanitize("<!doctype html><h1 id=top>A &amp; B &copy; &#169; &#x3c;</h1>"
                + "<p style='COLOR:red;font-weight:bold;position:fixed;background:url(https://outside.invalid)'>open"
                + "<table><tr><td colspan=2>Result</table><a href=&#35;top target=_blank>Top</a>");
        contains(output, "<h1 id=\"top\">A &amp; B \u00a9 \u00a9 &lt;</h1>");
        contains(output, "<table><tr><td colspan=\"2\">Result</td></tr></table>");
        contains(output, "<a href=\"#top\">Top</a>");
        contains(output, "style=\"color:red;font-weight:bold\"");
        contains(output, "sandbox; default-src &#39;none&#39;");
        absent(output, "position:", "url(", "outside.invalid", "target=");

        final var hostile = sanitize("<?xml-stylesheet href='https://outside.invalid'?>"
                + "<script>raw-script-sentinel</script><style>raw-style-sentinel</style>"
                + "<p onclick='raw-attribute-sentinel' title='raw-title-sentinel'>"
                + "&lt;script&gt;escaped&lt;/script&gt;</p>"
                + "<svg onload=bad><foreignObject>text</foreignObject></svg>"
                + "<iframe src='https://outside.invalid'></iframe><a href='javascript:bad'>link</a>"
                + "<p style='color:expression(bad);background-color:var(--bad);padding:-1px'>safe</p>"
                + "<img src='data:image/svg+xml,raw-svg-sentinel' onerror=bad>");
        contains(hostile, "&lt;script&gt;escaped&lt;/script&gt;");
        absent(
                hostile,
                "<?",
                "<script",
                "<style",
                "<svg",
                "<foreign",
                "<iframe",
                "<img",
                "onload=",
                "onclick=",
                "onerror=",
                "javascript:",
                "outside.invalid",
                "raw-script-sentinel",
                "raw-style-sentinel",
                "raw-attribute-sentinel",
                "raw-title-sentinel",
                "raw-svg-sentinel",
                "expression(",
                "var(",
                "padding:");
    }

    private void raster(final String format, final int type) throws Exception {
        final var image = new BufferedImage(2, 2, type);
        image.setRGB(0, 0, 0xffcc3300);
        final byte[] original;
        try (final var output = new ByteArrayOutputStream()) {
            require(ImageIO.write(image, format, output), "fixture image writer " + format);
            // Trailing untrusted bytes must not survive decode/re-encode.
            output.write("raw-raster-sentinel".getBytes(StandardCharsets.US_ASCII));
            original = output.toByteArray();
        } finally {
            image.flush();
        }
        final var prefix = "data:image/" + format + ";base64,";
        final var output = sanitize("<img alt='&#34;&gt;&lt;script&gt;' onerror=bad src='" + prefix
                + Base64.getEncoder().encodeToString(original) + "'>");
        contains(output, "<img src=\"" + prefix);
        contains(output, "alt=\"&quot;&gt;&lt;script&gt;\"");
        absent(output, "onerror", "<script");
        final var start = output.indexOf(prefix) + prefix.length();
        final var bytes = Base64.getDecoder().decode(output.substring(start, output.indexOf('"', start)));
        absent(new String(bytes, StandardCharsets.ISO_8859_1), "raw-raster-sentinel");
        try (final var input = new ByteArrayInputStream(bytes)) {
            final var decoded = ImageIO.read(input);
            require(decoded != null, "sanitized image reader " + format);
            try {
                require(decoded.getWidth() == 2 && decoded.getHeight() == 2, "sanitized dimensions " + format);
            } finally {
                decoded.flush();
            }
        }
        if (format.equals("jpeg")) {
            rejects(
                    "<img src='data:image/png;base64," + Base64.getEncoder().encodeToString(original) + "'>",
                    "invalid-report-image");
        }
    }

    private void rejections() {
        for (final var source : new String[] {
            "<script>owner-secret</script>", "<p>owner&#45;secret</p>",
            "<p>owner-<b>secret</b></p>", "<p title='owner&#45;secret'>safe</p>",
            "<p>Bear<b>er abcdefghijklmnop</b></p>"
        }) {
            rejects(source, "secret-bearing-content");
        }
        rejects("<img src='data:image/png;base64,aW52YWxpZA=='>", "invalid-report-image");
        rejects("<img src='data:image/jpeg;base64,aW52YWxpZA=='>", "invalid-report-image");
        rejects("<div>".repeat(65) + "content" + "</div>".repeat(65), "report-structure-too-large");
        try {
            sanitizer.sanitize(new byte[] {(byte) 0xff}, 1024);
            throw new AssertionError("invalid UTF-8 accepted");
        } catch (final JournalException expected) {
            require(expected.code().equals("unsafe-report"), "UTF-8 rejection code");
        }
    }

    private void rejects(final String source, final String code) {
        try {
            sanitize(source);
            throw new AssertionError("expected rejection: " + code);
        } catch (final JournalException expected) {
            require(expected.code().equals(code), "rejection code: " + code);
            require(expected.getCause() == null, "rejection cause must not leak input");
            require(
                    expected.getMessage().equals("Static report rejected; no content was published"),
                    "rejection message must not leak input");
        }
    }

    private String sanitize(final String source) {
        return new String(sanitizer.sanitize(source.getBytes(StandardCharsets.UTF_8), 1048576), StandardCharsets.UTF_8);
    }

    private static void contains(final String output, final String expected) {
        require(output.contains(expected), "missing expected static output: " + expected);
    }

    private static void absent(final String output, final String... forbidden) {
        for (final var value : forbidden) {
            require(!output.contains(value), "forbidden output: " + value);
        }
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
