/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import java.util.ArrayDeque;

/** Complete RFC 8259 grammar validation before passing trusted schemas or process output to a mapper. */
public final class StrictJsonDocument {
    private static final int VALUE = 0;
    private static final int END = 1;
    private static final int OBJECT_FIRST = 2;
    private static final int OBJECT_KEY = 3;
    private static final int OBJECT_COLON = 4;
    private static final int OBJECT_COMMA = 5;
    private static final int ARRAY_FIRST = 6;
    private static final int ARRAY_VALUE = 7;
    private static final int ARRAY_COMMA = 8;
    private final String text;
    private final Runnable checkpoint;
    private int position;
    private int nextCheckpoint;

    private StrictJsonDocument(final String text, final Runnable checkpoint) {
        this.text = text;
        this.checkpoint = checkpoint;
    }

    /** Validates exactly one JSON value, checking the caller's execution budget periodically. */
    public static void validate(final String text, final Runnable checkpoint) {
        new StrictJsonDocument(text, checkpoint).validate();
    }

    private void validate() {
        final var states = new ArrayDeque<Integer>();
        states.push(END);
        states.push(VALUE);
        while (!states.isEmpty()) {
            whitespace();
            switch (states.pop()) {
                case END -> require(position == text.length());
                case VALUE -> value(states);
                case OBJECT_FIRST -> {
                    if (!take('}')) {
                        string();
                        states.push(OBJECT_COLON);
                    }
                }
                case OBJECT_KEY -> {
                    string();
                    states.push(OBJECT_COLON);
                }
                case OBJECT_COLON -> {
                    require(take(':'));
                    states.push(OBJECT_COMMA);
                    states.push(VALUE);
                }
                case OBJECT_COMMA -> {
                    if (!take('}')) {
                        require(take(','));
                        states.push(OBJECT_KEY);
                    }
                }
                case ARRAY_FIRST -> {
                    if (!take(']')) {
                        states.push(ARRAY_COMMA);
                        states.push(VALUE);
                    }
                }
                case ARRAY_VALUE -> {
                    states.push(ARRAY_COMMA);
                    states.push(VALUE);
                }
                case ARRAY_COMMA -> {
                    if (!take(']')) {
                        require(take(','));
                        states.push(ARRAY_VALUE);
                    }
                }
                default -> throw new IllegalArgumentException();
            }
        }
    }

    private void value(final ArrayDeque<Integer> states) {
        require(position < text.length());
        switch (text.charAt(position)) {
            case '{' -> {
                position++;
                states.push(OBJECT_FIRST);
            }
            case '[' -> {
                position++;
                states.push(ARRAY_FIRST);
            }
            case '"' -> string();
            case 't' -> literal("true");
            case 'f' -> literal("false");
            case 'n' -> literal("null");
            default -> number();
        }
    }

    private void string() {
        require(take('"'));
        while (position < text.length()) {
            checkpoint();
            final var ch = text.charAt(position++);
            if (ch == '"') {
                return;
            }
            require(ch >= 0x20);
            if (ch == '\\') {
                require(position < text.length());
                final var escape = text.charAt(position++);
                if (escape == 'u') {
                    for (int i = 0; i < 4; i++) {
                        require(position < text.length());
                        final var hex = text.charAt(position++);
                        require((hex >= '0' && hex <= '9') || (hex >= 'a' && hex <= 'f') || (hex >= 'A' && hex <= 'F'));
                    }
                } else {
                    require("\"\\/bfnrt".contains(String.valueOf(escape)));
                }
            }
        }
        throw new IllegalArgumentException();
    }

    private void number() {
        take('-');
        if (!take('0')) {
            require(position < text.length() && text.charAt(position) >= '1' && text.charAt(position) <= '9');
            digits();
        }
        if (take('.')) {
            require(digits());
        }
        if (take('e') || take('E')) {
            if (!take('+')) {
                take('-');
            }
            require(digits());
        }
    }

    private boolean digits() {
        final var start = position;
        while (position < text.length() && text.charAt(position) >= '0' && text.charAt(position) <= '9') {
            checkpoint();
            position++;
        }
        return start != position;
    }

    private void literal(final String literal) {
        require(text.startsWith(literal, position));
        position += literal.length();
    }

    private boolean take(final char ch) {
        if (position < text.length() && text.charAt(position) == ch) {
            position++;
            return true;
        }
        return false;
    }

    private void whitespace() {
        checkpoint();
        while (position < text.length()) {
            checkpoint();
            final var ch = text.charAt(position);
            if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') {
                return;
            }
            position++;
        }
    }

    private void checkpoint() {
        if (position >= nextCheckpoint) {
            checkpoint.run();
            nextCheckpoint = position + 1024;
        }
    }

    private void require(final boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
