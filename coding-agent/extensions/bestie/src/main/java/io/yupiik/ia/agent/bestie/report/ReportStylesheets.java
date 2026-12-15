/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import java.util.regex.Pattern;

/** Restricted local stylesheet copies, never fetched by Bestie or the browser. */
public final class ReportStylesheets {
    private static final Pattern URL = Pattern.compile(
            "https://[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+/(?:[A-Za-z0-9_@.+-]+/)*[A-Za-z0-9_@.+-]+\\.css");
    private static final Pattern RULE = Pattern.compile("([.#]?[A-Za-z][A-Za-z0-9_-]{0,63})\\s*\\{([^{}]*)}");

    private ReportStylesheets() {}

    public static boolean validUrl(final String url) {
        return url != null
                && url.length() <= 240
                && !url.contains("/../")
                && !url.contains("/./")
                && URL.matcher(url).matches();
    }

    public static String sanitize(final String source) {
        if (source == null || source.length() > 4096) {
            return null;
        }
        final var result = new StringBuilder();
        final var matcher = RULE.matcher(source);
        var cursor = 0;
        var rules = 0;
        while (matcher.find()) {
            if (++rules > 32 || !source.substring(cursor, matcher.start()).isBlank()) {
                return null;
            }
            final var selector = matcher.group(1);
            if (selector.charAt(0) != '.'
                    && selector.charAt(0) != '#'
                    && !StaticReportSanitizer.supportsElement(selector)) {
                return null;
            }
            final var declarations =
                    matcher.group(2).replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
            // Every nonempty declaration must survive the same closed grammar as inline styles.
            for (final var declaration : declarations.split(";")) {
                if (!declaration.isBlank() && !validDeclaration(declaration)) {
                    return null;
                }
            }
            final var css = StaticReportSanitizer.css(declarations);
            if (css == null || css.isEmpty()) {
                return null;
            }
            result.append(selector).append('{').append(css).append('}');
            cursor = matcher.end();
        }
        return rules > 0 && source.substring(cursor).isBlank() ? result.toString() : null;
    }

    private static boolean validDeclaration(final String declaration) {
        final var css = StaticReportSanitizer.css(declaration);
        return css != null && !css.isEmpty();
    }
}
