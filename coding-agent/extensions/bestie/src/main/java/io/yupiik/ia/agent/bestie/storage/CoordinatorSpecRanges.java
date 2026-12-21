/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import java.util.ArrayList;
import java.util.List;

/** A bounded JSON byte scanner, not a model decoder. Only /runs/<id>/spec objects are cut out. */
final class CoordinatorSpecRanges {
    private static final int MAX_DEPTH = 128;
    private static final byte[] RUNS = {'r', 'u', 'n', 's'};
    private static final byte[] SPEC = {'s', 'p', 'e', 'c'};

    private final byte[] bytes;
    private final List<Range> ranges = new ArrayList<>();
    private int pos;
    private boolean runs;

    private CoordinatorSpecRanges(final byte[] bytes) {
        this.bytes = bytes;
    }

    /** Null means no recognized snapshot; an empty list means compression without factoring. */
    static List<Range> scan(final byte[] bytes) {
        final var scanner = new CoordinatorSpecRanges(bytes);
        if (!scanner.value(Role.ROOT, 0) || !scanner.runs || scanner.next() != -1) {
            return null;
        }
        return scanner.ranges;
    }

    private boolean value(final Role role, final int depth) {
        final int first = next();
        final int start = pos;
        if (depth > MAX_DEPTH || first < 0) {
            return false;
        }
        if (first == '{') {
            if (role == Role.RUNS) {
                runs = true;
            }
            if (!object(role, depth)) {
                return false;
            }
            if (role == Role.SPEC && pos - start > CoordinatorBlobCodec.REFERENCE_BYTES) {
                if (ranges.size() >= CoordinatorBlobCodec.MAX_REFERENCES) {
                    return false;
                }
                ranges.add(new Range(start, pos - start));
            }
            return true;
        }
        if (first == '[') {
            pos++;
            if (take(']')) {
                return true;
            }
            do {
                if (!value(Role.OTHER, depth + 1)) {
                    return false;
                }
            } while (take(','));
            return take(']');
        }
        return switch (first) {
            case '"' -> string(null) >= 0;
            case 't' -> literal("true");
            case 'f' -> literal("false");
            case 'n' -> literal("null");
            default -> number();
        };
    }

    private boolean object(final Role role, final int depth) {
        pos++;
        if (take('}')) {
            return true;
        }
        do {
            final int key = string(
                    switch (role) {
                        case ROOT -> RUNS;
                        case RUN -> SPEC;
                        default -> null;
                    });
            if (key < 0 || !take(':')) {
                return false;
            }
            final var child =
                    switch (role) {
                        case ROOT -> key == 1 ? Role.RUNS : Role.OTHER;
                        case RUNS -> Role.RUN;
                        case RUN -> key == 1 ? Role.SPEC : Role.OTHER;
                        default -> Role.OTHER;
                    };
            if (!value(child, depth + 1)) {
                return false;
            }
        } while (take(','));
        return take('}');
    }

    // Return -1 for malformed, 1 for a matching key, 0 otherwise. Keys can use unicode escapes.
    private int string(final byte[] key) {
        if (!take('"')) {
            return -1;
        }
        boolean match = key != null;
        int offset = 0;
        while (pos < bytes.length) {
            int c = bytes[pos++] & 0xff;
            if (c == '"') {
                return match && offset == key.length ? 1 : 0;
            }
            if (c < 0x20) {
                return -1;
            }
            if (c == '\\') {
                if (pos == bytes.length) {
                    return -1;
                }
                c = bytes[pos++];
                if (c == 'u') {
                    if (bytes.length - pos < 4) {
                        return -1;
                    }
                    c = 0;
                    for (int i = 0; i < 4; i++) {
                        final int digit = Character.digit(bytes[pos++], 16);
                        if (digit < 0) {
                            return -1;
                        }
                        c = (c << 4) | digit;
                    }
                } else if (c == '"' || c == '\\' || c == '/' || c == 'b' || c == 'f' || c == 'n' || c == 'r'
                        || c == 't') {
                    match = false; // None of these escapes decodes to a letter in a target key.
                } else {
                    return -1;
                }
            }
            match = match && offset < key.length && c == key[offset];
            offset++;
        }
        return -1;
    }

    private boolean literal(final String literal) {
        for (int i = 0; i < literal.length(); i++) {
            if (!consume(literal.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean number() {
        consume('-');
        if (!consume('0') && !digits()) {
            return false;
        }
        if (consume('.') && !digits()) {
            return false;
        }
        if (consume('e') || consume('E')) {
            if (!consume('+')) {
                consume('-');
            }
            return digits();
        }
        return true;
    }

    private boolean digits() {
        final int start = pos;
        while (pos < bytes.length && bytes[pos] >= '0' && bytes[pos] <= '9') {
            pos++;
        }
        return pos > start;
    }

    private boolean take(final int c) {
        return next() == c && consume(c);
    }

    private boolean consume(final int c) {
        if (pos < bytes.length && bytes[pos] == c) {
            pos++;
            return true;
        }
        return false;
    }

    private int next() {
        while (pos < bytes.length) {
            final int c = bytes[pos] & 0xff;
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                return c;
            }
            pos++;
        }
        return -1;
    }

    record Range(int offset, int length) {}

    private enum Role {
        ROOT,
        RUNS,
        RUN,
        SPEC,
        OTHER
    }
}
