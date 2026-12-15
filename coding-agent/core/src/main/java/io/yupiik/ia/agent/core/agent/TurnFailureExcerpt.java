/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.regex.Pattern;

/** Bounded code metadata, never exception messages, filenames, or arbitrary stack-trace text. */
public final class TurnFailureExcerpt {
    private static final String APP_PREFIX = "io.yupiik.ia.";
    private static final String IDENTIFIER = "[A-Za-z_$][A-Za-z0-9_$]*";
    private static final String CLASS_NAME = IDENTIFIER + "(?:\\." + IDENTIFIER + ")*";
    private static final String CAUSED_BY = "Caused by: ";
    private static final String AT = "    at ";
    private static final Pattern TYPE = Pattern.compile(CLASS_NAME);
    private static final Pattern FRAME = Pattern.compile(
            AT + Pattern.quote(APP_PREFIX) + CLASS_NAME + "\\.(?:" + IDENTIFIER + "|<init>|<clinit>)(?::[0-9]+)?");

    private TurnFailureExcerpt() {
        // utility
    }

    static List<String> capture(final RuntimeException failure) {
        final var lines = new ArrayList<String>();
        final var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable current = failure;
        for (int depth = 0; depth <= 2 && current != null && seen.add(current); depth++) {
            final var header =
                    (depth == 0 ? "" : CAUSED_BY) + current.getClass().getName();
            if (!matches(header, depth == 0 ? 0 : CAUSED_BY.length(), TYPE)) {
                break;
            }
            lines.add(header);
            int remaining = depth == 0 ? 3 : 1;
            for (final var frame : current.getStackTrace()) {
                final var line = AT
                        + frame.getClassName()
                        + '.'
                        + frame.getMethodName()
                        + (frame.getLineNumber() > 0 ? ":" + frame.getLineNumber() : "");
                if (matches(line, 0, FRAME)) {
                    lines.add(line);
                    if (--remaining == 0) {
                        break;
                    }
                }
            }
            current = depth < 2 ? current.getCause() : null;
        }
        return lines.isEmpty() ? null : List.copyOf(lines);
    }

    /** Recheck worker-supplied data before accepting it into a persisted outcome. */
    public static List<String> validated(final List<String> lines) {
        if (lines == null || lines.isEmpty() || lines.size() > 8 || !matches(lines.getFirst(), 0, TYPE)) {
            return null;
        }
        int causes = 0;
        int framesRemaining = 3;
        for (int i = 1; i < lines.size(); i++) {
            final var line = lines.get(i);
            if (line != null && line.startsWith(CAUSED_BY)) {
                if (++causes > 2 || !matches(line, CAUSED_BY.length(), TYPE)) {
                    return null;
                }
                framesRemaining = 1;
            } else if (--framesRemaining < 0 || !matches(line, 0, FRAME)) {
                return null;
            }
        }
        return List.copyOf(lines);
    }

    private static boolean matches(final String line, final int start, final Pattern pattern) {
        return line != null
                && line.length() <= 240
                && pattern.matcher(line).region(start, line.length()).matches();
    }
}
