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

/** Bounded code metadata and allowlisted diagnostics, never exception messages or filenames. */
public final class TurnFailureExcerpt {
    private static final String APP_PREFIX = "io.yupiik.ia.";
    private static final String IDENTIFIER = "[A-Za-z_$][A-Za-z0-9_$]*";
    private static final String CLASS_NAME = IDENTIFIER + "(?:\\." + IDENTIFIER + ")*";
    private static final String CAUSED_BY = "Caused by: ";
    private static final String LOCK_ACQUISITION = "Lock acquisition: ";
    private static final String AT = "    at ";
    private static final Pattern TYPE = Pattern.compile(CLASS_NAME);
    private static final Pattern FRAME = Pattern.compile(
            AT + Pattern.quote(APP_PREFIX) + CLASS_NAME + "\\.(?:" + IDENTIFIER + "|<init>|<clinit>)(?::[0-9]+)?");

    private TurnFailureExcerpt() {
        // utility
    }

    /** A storage extension can report a fixed diagnostic without exposing its provider exception. */
    public interface LockAcquisitionFailure {
        LockReason lockReason();
    }

    public enum LockReason {
        INTERRUPTED,
        CHANNEL_CLOSED,
        JVM_OVERLAP,
        OS_DEADLOCK,
        OS_LOCKS_UNAVAILABLE,
        OS_PERMISSION_DENIED,
        UNSUPPORTED,
        IO_ERROR
    }

    public static List<String> capture(final RuntimeException failure) {
        final var lines = new ArrayList<String>();
        final var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable current = failure;
        boolean reportedLock = false;
        for (int depth = 0; depth <= 2 && current != null && seen.add(current); depth++) {
            final var header =
                    (depth == 0 ? "" : CAUSED_BY) + current.getClass().getName();
            if (!matches(header, depth == 0 ? 0 : CAUSED_BY.length(), TYPE)) {
                break;
            }
            lines.add(header);
            final var reason =
                    !reportedLock && current instanceof LockAcquisitionFailure lock ? lock.lockReason() : null;
            if (reason != null) {
                lines.add(LOCK_ACQUISITION + reason.name());
                reportedLock = true;
            }
            final var stack = current.getStackTrace();
            int lastHelper = 0;
            if (reason != null) {
                // Keep the acquisition site and public operation, not the intervening wrappers.
                // This leaves room for the first application caller outside the lock owner.
                while (lastHelper + 1 < stack.length
                        && stack[0].getClassName().equals(stack[lastHelper + 1].getClassName())) {
                    lastHelper++;
                }
            }
            int remaining = depth == 0 ? 3 : 1;
            for (int index = 0; index < stack.length; index++) {
                if (reason != null && (depth == 0 ? index > 0 && index < lastHelper : index <= lastHelper)) {
                    continue;
                }
                final var frame = stack[index];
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
        if (lines == null || lines.isEmpty() || lines.size() > 9 || !matches(lines.getFirst(), 0, TYPE)) {
            return null;
        }
        int causes = 0;
        int framesRemaining = 3;
        boolean atHeader = true;
        boolean reportedLock = false;
        for (int i = 1; i < lines.size(); i++) {
            final var line = lines.get(i);
            if (line != null && line.startsWith(CAUSED_BY)) {
                if (++causes > 2 || !matches(line, CAUSED_BY.length(), TYPE)) {
                    return null;
                }
                framesRemaining = 1;
                atHeader = true;
            } else {
                if (line != null && line.startsWith(LOCK_ACQUISITION)) {
                    if (!atHeader || reportedLock || !validLockReason(line)) {
                        return null;
                    }
                    reportedLock = true;
                } else if (--framesRemaining < 0 || !matches(line, 0, FRAME)) {
                    return null;
                }
                atHeader = false;
            }
        }
        return List.copyOf(lines);
    }

    private static boolean validLockReason(final String line) {
        if (line.length() > 240) {
            return false;
        }
        try {
            LockReason.valueOf(line.substring(LOCK_ACQUISITION.length()));
            return true;
        } catch (final IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean matches(final String line, final int start, final Pattern pattern) {
        return line != null
                && line.length() <= 240
                && pattern.matcher(line).region(start, line.length()).matches();
    }
}
