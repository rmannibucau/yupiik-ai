/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import dev.tamboui.tui.event.Event;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.PasteEvent;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/** Ephemeral, invisible input. Never exposes text to rendering or an ordinary editor. */
public final class HiddenInput implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();
    private final char[] characters = new char[4096];
    private final Runnable onFinish;
    private boolean finished;
    private final CompletableFuture<Optional<char[]>> result = new CompletableFuture<>() {
        @Override
        public boolean cancel(final boolean mayInterruptIfRunning) {
            lock.lock();
            try {
                finish();
                return super.cancel(mayInterruptIfRunning);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public boolean complete(final Optional<char[]> value) {
            lock.lock();
            try {
                finish();
                return super.complete(value);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public boolean completeExceptionally(final Throwable failure) {
            lock.lock();
            try {
                finish();
                return super.completeExceptionally(failure);
            } finally {
                lock.unlock();
            }
        }
    };
    private int length;

    public HiddenInput(final Runnable onFinish) {
        this.onFinish = Objects.requireNonNull(onFinish);
    }

    /** The recipient owns the transferred copy and must erase it. Cancellation erases this buffer. */
    public CompletableFuture<Optional<char[]>> result() {
        return result;
    }

    /** Consumes events without producing display text, history, clipboard data or diagnostics. */
    public void accept(final Event event) {
        accept(event, this::close);
    }

    void accept(final Event event, final Runnable onInvalidCharacter) {
        lock.lock();
        try {
            if (result.isDone()) {
                return;
            }
            if (event instanceof PasteEvent) {
                // A paste already owns an immutable String upstream. Do not copy or retain it here.
                close();
            } else if (event instanceof final KeyEvent key) {
                if (key.isKey(KeyCode.ESCAPE) || key.isCtrlC() || (key.hasCtrl() && key.isCharIgnoreCase('d'))) {
                    close();
                } else if (key.hasCtrl() || key.hasAlt()) {
                    close();
                } else if (key.isKey(KeyCode.BACKSPACE)) {
                    if (length > 0) {
                        final var removed = characters[--length];
                        characters[length] = '\0';
                        if (Character.isLowSurrogate(removed)
                                && length > 0
                                && Character.isHighSurrogate(characters[length - 1])) {
                            characters[--length] = '\0';
                        }
                    }
                } else if (key.isKey(KeyCode.ENTER)) {
                    final var copy = Arrays.copyOf(characters, length);
                    erase();
                    if (!result.complete(Optional.of(copy))) {
                        Arrays.fill(copy, '\0');
                    }
                } else if (key.code() == KeyCode.CHAR) {
                    final var cp = key.codePoint();
                    if (!Character.isValidCodePoint(cp)
                            || Character.isISOControl(cp)
                            || Character.getType(cp) == Character.FORMAT
                            || Character.getType(cp) == Character.LINE_SEPARATOR
                            || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR
                            || (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)
                            || length + Character.charCount(cp) > characters.length) {
                        onInvalidCharacter.run();
                    } else {
                        length += Character.toChars(cp, characters, length);
                    }
                } else if (key.isKey(KeyCode.TAB)) {
                    close();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            erase();
            result.complete(Optional.empty());
        } finally {
            lock.unlock();
        }
    }

    boolean hasInput() {
        lock.lock();
        try {
            return length != 0;
        } finally {
            lock.unlock();
        }
    }

    void erase() {
        lock.lock();
        try {
            Arrays.fill(characters, '\0');
            length = 0;
        } finally {
            lock.unlock();
        }
    }

    private void finish() {
        erase();
        if (!finished) {
            finished = true;
            onFinish.run();
        }
    }
}
