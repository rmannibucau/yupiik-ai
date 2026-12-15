/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import io.yupiik.ia.agent.bestie.task.TaskDefinition.Reports.Stylesheet;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.swing.text.MutableAttributeSet;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;

/**
 * Reconstructs a static document from JDK HTML 3.2 parser events, never from raw markup.
 * This is not HTML5 parsing or browser-equivalent error recovery: unsupported elements and
 * attributes are discarded, and CSS is a small closed grammar, not general CSS sanitization.
 * Security relies on the fixed output vocabulary, escaped text/attributes, normalized raster
 * images and controller-owned CSP, not on the parser understanding active or foreign content.
 */
public final class StaticReportSanitizer {
    private static final String DOCUMENT_CSP = "default-src 'none'; script-src 'none'; style-src 'unsafe-inline'; "
            + "img-src data:; connect-src 'none'; frame-src 'none'; object-src 'none'; "
            + "base-uri 'none'; form-action 'none'";
    public static final String CSP = "sandbox; " + DOCUMENT_CSP;
    private static final String CSP_META_PREFIX =
            "<!doctype html><html><head><meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"";
    private static final String DOCUMENT_HEAD = CSP_META_PREFIX + escape(DOCUMENT_CSP) + "\">";
    private static final String LEGACY_HEAD = CSP_META_PREFIX + escape(CSP) + "\"></head><body>";
    private static final Set<String> ELEMENTS = Set.of(
            "div",
            "span",
            "p",
            "h1",
            "h2",
            "h3",
            "h4",
            "h5",
            "h6",
            "pre",
            "code",
            "details",
            "summary",
            "blockquote",
            "ul",
            "ol",
            "li",
            "dl",
            "dt",
            "dd",
            "table",
            "caption",
            "tr",
            "th",
            "td",
            "strong",
            "em",
            "b",
            "i",
            "small",
            "br",
            "hr",
            "a",
            "img");
    private static final Set<String> VOID = Set.of("img", "br", "hr");
    private static final Set<String> DISCLOSURE = Set.of("details", "summary");
    private static final Pattern LEADING_DISCLOSURE =
            Pattern.compile("\\s*<details(?=[\\s/>])", Pattern.CASE_INSENSITIVE);
    private static final Set<String> HIDDEN = Set.of("script", "style", "title", "textarea");
    private static final Pattern FRAGMENT = Pattern.compile("#[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Pattern GITHUB_PULL = Pattern.compile(
            "https://github\\.com/[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}/pull/[1-9][0-9]{0,18}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Pattern SPAN = Pattern.compile("(?:[1-9]|[1-9][0-9])");
    private static final Pattern SECRET =
            Pattern.compile("(?i)(-----BEGIN [A-Z ]*PRIVATE KEY-----|(?:bearer|basic)\\s+[A-Za-z0-9+/_.=-]{8,}|"
                    + "(?:api[_-]?key|password|secret|token)\\s*[=:]\\s*[^\\s<\"']{4,}|"
                    + "(?:sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{16,}|AKIA[A-Z0-9]{16}))");
    private static final Pattern COLOR = Pattern.compile(
            "(?:#[0-9a-f]{3}|#[0-9a-f]{6}|black|white|red|green|blue|gray|silver|maroon|purple|lime|olive|yellow|navy|teal|aqua|orange|transparent)");
    private static final Pattern LENGTH = Pattern.compile("(?:0|[0-9]{1,3}(?:\\.[0-9]{1,2})?(?:px|em|rem|%))");
    private static final Pattern DECLARATIONS = Pattern.compile(";");
    private static final Pattern WORDS = Pattern.compile(" +");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    // Absolute ceiling even when the caller supplies a larger storage quota.
    private static final int MAX_INPUT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 262144;
    private static final long MAX_IMAGE_PIXELS = 1048576;
    private final SecretCheck secretCheck;

    public StaticReportSanitizer(final SecretCheck secretCheck) {
        this.secretCheck = Objects.requireNonNull(secretCheck);
    }
    /** Normalize the exact old sanitizer head for delivery without modifying the stored report. */
    public static String forDelivery(final byte[] storedHtml) {
        final var html = new String(storedHtml, StandardCharsets.UTF_8);
        return html.startsWith(LEGACY_HEAD)
                ? DOCUMENT_HEAD + "</head><body>" + html.substring(LEGACY_HEAD.length())
                : html;
    }

    public byte[] sanitize(final byte[] input, final int maxBytes) {
        return sanitize(input, maxBytes, Map.of());
    }

    public byte[] sanitize(final byte[] input, final int maxBytes, final Map<String, Stylesheet> stylesheets) {
        if (maxBytes < 1 || input.length > maxBytes || input.length > MAX_INPUT_BYTES) {
            throw rejected("report-too-large");
        }
        try {
            final var decoded = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(input))
                    .toString();
            checkSecrets(decoded);
            final var renderer = new Renderer(Math.min(maxBytes, MAX_INPUT_BYTES));
            final var markup = discardInstructions(decoded);
            // Swing ignores unknown opening tags before an HTML body has been established.
            try (final var reader =
                    new StringReader(LEADING_DISCLOSURE.matcher(markup).lookingAt() ? "<body>" + markup : markup)) {
                new ParserDelegator().parse(reader, renderer, true);
            }
            renderer.finish();
            final var sanitized = renderer.output.toString();
            checkSecrets(renderer.text.toString());
            checkSecrets(sanitized);
            final var result = (DOCUMENT_HEAD + renderer.resourceMetadata(stylesheets) + "</head><body>" + sanitized
                            + "</body></html>")
                    .getBytes(StandardCharsets.UTF_8);
            if (result.length > Math.min(maxBytes, MAX_INPUT_BYTES)) {
                throw rejected("report-too-large");
            }
            return result;
        } catch (final ParseAbort failure) {
            throw failure.rejection;
        } catch (final JournalException failure) {
            throw failure;
        } catch (final Exception failure) {
            // Parser/decoder exceptions may contain untrusted text or credentials.
            throw rejected("unsafe-report");
        }
    }

    private static String discardInstructions(final String source) {
        // Unlike HTML5 bogus-comment handling, the JDK can expose <?...> as text. Conservatively
        // blank these sequences through the first '>' (or EOF), even inside other input constructs.
        // Spaces cannot join previously separated tokens into markup; no preprocessed input is emitted.
        final var result = new StringBuilder(source.length());
        var instruction = false;
        for (var i = 0; i < source.length(); i++) {
            final var c = source.charAt(i);
            if (c == '<' && i + 1 < source.length() && source.charAt(i + 1) == '?') {
                instruction = true;
            }
            result.append(instruction ? ' ' : c);
            if (c == '>') {
                instruction = false;
            }
        }
        return result.toString();
    }

    private final class Renderer extends HTMLEditorKit.ParserCallback {
        private final int limit;
        private final StringBuilder output = new StringBuilder();
        private final StringBuilder text = new StringBuilder();
        private final Deque<String> stack = new ArrayDeque<>();
        private final Map<String, String> resources = new LinkedHashMap<>();
        private boolean omittedResources;
        private int nodes;
        private int images;
        private int hidden;

        private Renderer(final int limit) {
            this.limit = limit;
        }

        @Override
        public void handleStartTag(final HTML.Tag tag, final MutableAttributeSet attributes, final int position) {
            event(() -> start(tag.toString(), attributes));
        }

        @Override
        public void handleSimpleTag(final HTML.Tag tag, final MutableAttributeSet attributes, final int position) {
            event(() -> {
                final var name = tag.toString();
                // Swing emits both sides of these HTML5 elements as simple-tag events.
                if (DISCLOSURE.contains(name)) {
                    if ("true".equals(attributes.getAttribute(HTML.Attribute.ENDTAG))) {
                        open(name, attributes, false);
                        close(name);
                    } else if (name.equals("details") || "details".equals(stack.peek())) {
                        start(name, attributes);
                    } else {
                        open(name, attributes, false);
                    }
                } else {
                    open(name, attributes, VOID.contains(name));
                }
            });
        }

        private void start(final String name, final MutableAttributeSet attributes) {
            if (stack.size() >= 64) {
                throw rejected("report-structure-too-large");
            }
            stack.push(name);
            if (HIDDEN.contains(name)) {
                hidden++;
            }
            open(name, attributes, true);
        }

        @Override
        public void handleEndTag(final HTML.Tag tag, final int position) {
            event(() -> close(tag.toString()));
        }

        @Override
        public void handleText(final char[] data, final int position) {
            event(() -> {
                if (data.length > limit - text.length()) {
                    throw rejected("report-too-large");
                }
                text.append(data);
                if (hidden == 0) {
                    escaped(new String(data));
                }
            });
        }

        @Override
        public void handleComment(final char[] data, final int position) {
            event(() -> checkSecrets(new String(data)));
        }

        @Override
        public void handleError(final String message, final int position) {
            // Ordinary malformed HTML is tolerated. Internal parser failures must not publish a prefix.
            if (message.startsWith("exception")) {
                throw new ParseAbort(rejected("unsafe-report"));
            }
        }

        private void event(final Runnable action) {
            try {
                if (++nodes > 50000) {
                    throw rejected("report-structure-too-large");
                }
                action.run();
            } catch (final JournalException failure) {
                throw new ParseAbort(failure);
            } catch (final RuntimeException failure) {
                throw new ParseAbort(rejected("unsafe-report"));
            }
        }

        private void open(final String name, final MutableAttributeSet attributes, final boolean render) {
            if (attributes.getAttributeCount() > 16 || (name.equals("img") && ++images > 16)) {
                throw rejected("report-structure-too-large");
            }
            final var names = attributes.getAttributeNames();
            while (names.hasMoreElements()) {
                final var value = attributes.getAttribute(names.nextElement());
                if (value instanceof String string) {
                    checkSecrets(string);
                }
                switch (name) {
                    case "link" -> {
                        final var rel = value(attributes, HTML.Attribute.REL);
                        if (rel != null
                                && WHITESPACE
                                        .splitAsStream(rel.toLowerCase(Locale.ROOT))
                                        .anyMatch("stylesheet"::equals)) {
                            final var href = value(attributes, HTML.Attribute.HREF);
                            resource("Stylesheet", ReportStylesheets.validUrl(href) ? href : "");
                        } else if (value(attributes, HTML.Attribute.HREF) != null) {
                            resource("External resource hint", "");
                        }
                    }
                    case "script" -> resource("Script", "");
                    case "style" -> resource("Embedded stylesheet", "");
                    case "frame", "iframe", "object", "embed", "audio", "video", "source" ->
                        resource("Embedded content", "");
                    default -> {}
                }
            }
            if (!render || hidden != 0 || !ELEMENTS.contains(name)) {
                return;
            }
            if (DISCLOSURE.contains(name)) {
                // Always closed by default, with no supplied attributes or event handlers.
                append("<" + name + ">");
                return;
            }
            final var src = name.equals("img") ? rasterOrNull(attributes) : null;
            if (name.equals("img") && src == null) {
                if (value(attributes, HTML.Attribute.SRC) != null) {
                    resource("Unsupported image", "");
                }
                return;
            }
            append("<" + name);
            attribute("id", matching(attributes, HTML.Attribute.ID, IDENTIFIER));
            final var classes = value(attributes, HTML.Attribute.CLASS);
            if (classes != null && classes.length() <= 256) {
                final var safeClasses = WHITESPACE
                        .splitAsStream(classes.strip())
                        .filter(token -> IDENTIFIER.matcher(token).matches())
                        .limit(8)
                        .collect(java.util.stream.Collectors.joining(" "));
                if (!safeClasses.isEmpty()) {
                    attribute("class", safeClasses);
                }
            }
            final var inline = value(attributes, HTML.Attribute.STYLE);
            if (inline != null && inline.toLowerCase(Locale.ROOT).contains("url(")) {
                resource("Inline CSS resource", "");
            }
            attribute("style", css(inline));
            if (name.equals("a")) {
                final var pull = matching(attributes, HTML.Attribute.HREF, GITHUB_PULL);
                if (pull == null || pull.contains("/./") || pull.contains("/../")) {
                    attribute("href", matching(attributes, HTML.Attribute.HREF, FRAGMENT));
                } else {
                    attribute("href", pull);
                    attribute("target", "_blank");
                    attribute("rel", "noopener noreferrer");
                }
            } else if (name.equals("td") || name.equals("th")) {
                attribute("colspan", matching(attributes, HTML.Attribute.COLSPAN, SPAN));
                attribute("rowspan", matching(attributes, HTML.Attribute.ROWSPAN, SPAN));
            } else if (name.equals("img")) {
                attribute("src", src);
                final var alt = value(attributes, HTML.Attribute.ALT);
                if (alt != null && alt.length() <= 1024) {
                    attribute("alt", alt);
                }
            }
            append(">");
        }

        private String rasterOrNull(final MutableAttributeSet attributes) {
            final var src = value(attributes, HTML.Attribute.SRC);
            return src == null ? null : raster(src);
        }

        private void resource(final String kind, final String url) {
            final var label = url.isEmpty() ? kind : kind + ": " + url;
            if (resources.containsKey(label)) {
                return;
            }
            if (resources.size() >= 32) {
                omittedResources = true;
                return;
            }
            resources.put(label, url);
        }

        private String resourceMetadata(final Map<String, Stylesheet> stylesheets) {
            final var tags = new StringBuilder();
            resources.forEach((label, url) -> {
                final var copy = url.isEmpty() ? null : stylesheets.get(url);
                final var css = copy == null ? null : ReportStylesheets.sanitize(copy.css());
                tags.append("<meta name=\"bestie-report-resource\" content=\"")
                        .append(escape(label))
                        .append('"');
                if (css != null) {
                    checkSecrets(css);
                    tags.append(" data-css=\"").append(escape(css)).append('"');
                    if (Boolean.TRUE.equals(copy.auto())) {
                        tags.append(" data-auto=\"true\"");
                    }
                }
                tags.append('>');
            });
            if (omittedResources) {
                tags.append("<meta name=\"bestie-report-resource\" content=\"Additional resources omitted\">");
            }
            return tags.toString();
        }

        private void close(final String name) {
            if (!stack.contains(name)) {
                return;
            }
            String current;
            do {
                current = stack.pop();
                if (hidden == 0 && ELEMENTS.contains(current) && !VOID.contains(current)) {
                    append("</" + current + ">");
                }
                if (HIDDEN.contains(current)) {
                    hidden--;
                }
            } while (!current.equals(name));
        }

        private void finish() {
            while (!stack.isEmpty()) {
                close(stack.peek());
            }
        }

        private void attribute(final String name, final String value) {
            if (value != null && !value.isEmpty()) {
                append(" " + name + "=\"");
                escaped(value);
                append("\"");
            }
        }

        private void escaped(final String value) {
            for (var i = 0; i < value.length(); i++) {
                final var c = value.charAt(i);
                switch (c) {
                    case '&' -> append("&amp;");
                    case '<' -> append("&lt;");
                    case '>' -> append("&gt;");
                    case '"' -> append("&quot;");
                    case '\'' -> append("&#39;");
                    default -> {
                        if (output.length() >= limit) {
                            throw rejected("report-too-large");
                        }
                        output.append(c);
                    }
                }
            }
        }

        private void append(final String value) {
            if (value.length() > limit - output.length()) {
                throw rejected("report-too-large");
            }
            output.append(value);
        }
    }

    // Parser catches Exception from callbacks and can otherwise return a successful-looking prefix.
    // A private, stackless control signal escapes that recovery; only sanitize translates it back.
    private static final class ParseAbort extends Error {
        private final JournalException rejection;

        private ParseAbort(final JournalException rejection) {
            super(null, null, false, false);
            this.rejection = rejection;
        }
    }

    private static String value(final MutableAttributeSet attributes, final HTML.Attribute name) {
        final var value = attributes.getAttribute(name);
        return value instanceof String string ? string : null;
    }

    private static String matching(
            final MutableAttributeSet attributes, final HTML.Attribute name, final Pattern pattern) {
        final var value = value(attributes, name);
        return value != null && pattern.matcher(value).matches() ? value : null;
    }

    static boolean supportsElement(final String name) {
        return ELEMENTS.contains(name);
    }

    /** Model-facing syntax for the Bestie report controller, not an authorization decision. */
    public static String reportGuidance() {
        return "Supported HTML elements: " + String.join(", ", new TreeSet<>(ELEMENTS)) + ". "
                + "Use <details><summary>Label</summary><p>Content</p></details> for a closed-by-default disclosure. "
                + "Put summary first and directly inside details; attributes (including open) are stripped from both. "
                + "Use id and class tokens starting with an ASCII letter, then letters, digits, _ or - (up to 64 characters). "
                + "Links support #id or an exact https://github.com/OWNER/REPOSITORY/pull/NUMBER URL without query or fragment. "
                + "The controller sets target and rel on PR links. Table cells support colspan and rowspan (1-99). "
                + "Images accept only bounded base64 data:image/png or data:image/jpeg with optional alt text; no remote images. "
                + "Inline style supports literal color, background-color, border-color, font-family, font-size, font-style, "
                + "font-weight, text-align, text-decoration, white-space, word-wrap, border-width, border-style, "
                + "border-radius, border-collapse, border-spacing, display, flex-wrap, gap, width, min-width, max-width, "
                + "margin, padding and their individual sides. Use nonnegative lengths (0, px, em, rem or %), "
                + "hex or basic named colors and generic font families (serif, sans-serif, monospace). "
                + "No CSS functions, variables, URLs, background shorthand, positioning or grid. "
                + "An exact task-configured HTTPS stylesheet link can identify an owner-supplied local CSS copy; "
                + "it is never fetched. Otherwise use inline styles only. "
                + "Do not include credentials, scripts, event handlers, forms, frames, SVG, MathML or remote resources.";
    }

    static String css(final String source) {
        if (source == null || source.length() > 4096) {
            return null;
        }
        final var declarations = DECLARATIONS.split(source, -1);
        if (declarations.length > 64) {
            return null;
        }
        final var result = new StringBuilder();
        for (final var declaration : declarations) {
            if (declaration.chars().anyMatch(c -> c < 32 || c > 126)) {
                continue;
            }
            final var colon = declaration.indexOf(':');
            if (colon < 1) {
                continue;
            }
            final var property = declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            final var value = declaration.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
            // No comments, escapes, functions, variables, !important, quoted strings or URLs can
            // match any branch. Only these property names and validated literal tokens are emitted.
            final var allowed =
                    switch (property) {
                        case "color", "background-color", "border-color" ->
                            COLOR.matcher(value).matches();
                        case "font-family" ->
                            Set.of("serif", "sans-serif", "monospace").contains(value);
                        case "font-size", "border-width" -> lengths(value, 1);
                        case "padding", "margin", "border-radius" -> lengths(value, 4);
                        case "border-spacing" -> lengths(value, 2);
                        case "margin-left", "margin-right", "margin-top", "margin-bottom", "gap" -> lengths(value, 1);
                        case "padding-left", "padding-right", "padding-top", "padding-bottom" -> lengths(value, 1);
                        case "font-style" ->
                            Set.of("normal", "italic", "oblique").contains(value);
                        case "font-weight" ->
                            Set.of("normal", "bold", "100", "200", "300", "400", "500", "600", "700", "800", "900")
                                    .contains(value);
                        case "text-align" ->
                            Set.of("left", "right", "center", "justify").contains(value);
                        case "text-decoration" ->
                            Set.of("none", "underline", "overline", "line-through")
                                    .contains(value);
                        case "white-space" ->
                            Set.of("normal", "pre", "pre-wrap", "pre-line", "nowrap")
                                    .contains(value);
                        case "word-wrap" -> Set.of("normal", "break-word").contains(value);
                        case "border-style" ->
                            Set.of("none", "solid", "dashed", "dotted", "double")
                                    .contains(value);
                        case "border-collapse" -> Set.of("collapse", "separate").contains(value);
                        case "display" ->
                            Set.of("block", "inline-block", "flex").contains(value);
                        case "flex-wrap" -> Set.of("nowrap", "wrap").contains(value);
                        case "width", "max-width", "min-width" -> lengths(value, 1);
                        default -> false;
                    };
            if (allowed) {
                if (!result.isEmpty()) {
                    result.append(';');
                }
                result.append(property).append(':').append(value);
            }
        }
        return result.toString();
    }

    private static boolean lengths(final String value, final int maximum) {
        final var words = WORDS.split(value, -1);
        if (words.length > maximum) {
            return false;
        }
        for (final var word : words) {
            if (!LENGTH.matcher(word).matches()) {
                return false;
            }
        }
        return true;
    }

    /** Decode bounded raster metadata before allocation, fully decode, then re-encode without original metadata. */
    private String raster(final String value) {
        final String media;
        if (value.startsWith("data:image/png;base64,")) {
            media = "png";
        } else if (value.startsWith("data:image/jpeg;base64,")) {
            media = "jpeg";
        } else {
            return null;
        }
        final var encoded = value.substring(value.indexOf(',') + 1);
        if (encoded.length() > (MAX_IMAGE_BYTES + 2) / 3 * 4) {
            throw rejected("report-image-too-large");
        }
        try {
            final var bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length > MAX_IMAGE_BYTES) {
                throw rejected("report-image-too-large");
            }
            try (final var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                final var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) {
                    throw rejected("invalid-report-image");
                }
                final var reader = readers.next();
                try {
                    if (!reader.getFormatName().equalsIgnoreCase(media)) {
                        throw rejected("invalid-report-image");
                    }
                    reader.setInput(input, true, true);
                    final var width = reader.getWidth(0);
                    final var height = reader.getHeight(0);
                    if (width < 1
                            || height < 1
                            || (long) width * height > MAX_IMAGE_PIXELS
                            || width > 4096
                            || height > 4096) {
                        throw rejected("report-image-too-large");
                    }
                    final var decoded = reader.read(0);
                    final var normalized = new BufferedImage(
                            width,
                            height,
                            media.equals("png") ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
                    final var graphics = normalized.createGraphics();
                    try {
                        graphics.drawImage(decoded, 0, 0, null);
                    } finally {
                        graphics.dispose();
                        decoded.flush();
                    }
                    try (final var output = new ByteArrayOutputStream()) {
                        if (!ImageIO.write(normalized, media, output) || output.size() > MAX_IMAGE_BYTES) {
                            throw rejected("report-image-too-large");
                        }
                        return "data:image/" + media + ";base64,"
                                + Base64.getEncoder().encodeToString(output.toByteArray());
                    } finally {
                        normalized.flush();
                    }
                } finally {
                    reader.dispose();
                }
            }
        } catch (final JournalException failure) {
            throw failure;
        } catch (final Exception failure) {
            throw rejected("invalid-report-image");
        }
    }

    public String metadata(final String value, final int maxCharacters) {
        if (value == null
                || value.length() > maxCharacters
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw rejected("invalid-report-metadata");
        }
        checkSecrets(value);
        return value;
    }

    public static String escape(final String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private void checkSecrets(final String value) {
        if (SECRET.matcher(value).find() || !secretCheck.safe(value)) {
            throw rejected("secret-bearing-content");
        }
    }

    private static JournalException rejected(final String code) {
        return new JournalException(code, "Static report rejected; no content was published");
    }

    @FunctionalInterface
    public interface SecretCheck {
        boolean safe(String content);
    }
}
