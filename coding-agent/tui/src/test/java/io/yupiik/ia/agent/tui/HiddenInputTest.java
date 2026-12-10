/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import static org.junit.jupiter.api.Assertions.*;

import dev.tamboui.tui.event.Event;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.KeyModifiers;
import dev.tamboui.tui.event.PasteEvent;
import dev.tamboui.tui.event.ResizeEvent;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class HiddenInputTest {
    @Test
    void releaseHookRunsOnceBeforeConsumersForEveryCompletionPath() {
        for (var mode = 0; mode < 3; mode++) {
            final var released = new AtomicInteger();
            try (final var input = new HiddenInput(released::incrementAndGet)) {
                final var releaseSeenByConsumer = new AtomicInteger();
                input.result().whenComplete((value, failure) -> releaseSeenByConsumer.set(released.get()));
                if (mode == 0) {
                    input.accept(KeyEvent.ofKey(KeyCode.ENTER));
                    final var copy = input.result().join().orElseThrow();
                    Arrays.fill(copy, '\0');
                } else if (mode == 1) {
                    input.close();
                } else {
                    input.result().cancel(false);
                }
                input.close();
                assertEquals(1, released.get());
                assertEquals(1, releaseSeenByConsumer.get());
            }
        }
    }

    @Test
    void enterTransfersIndependentCopyAndErasesBeforeCompletion() throws Exception {
        try (final var input = new HiddenInput(() -> {})) {
            final var storage = storage(input);
            input.accept(KeyEvent.ofChar('s'));
            input.accept(KeyEvent.ofChar('x'));
            input.accept(KeyEvent.ofKey(KeyCode.BACKSPACE));
            assertEquals('\0', storage[1]);
            input.accept(KeyEvent.ofChar('e'));
            final var erasedBeforeCompletion = new AtomicBoolean();
            input.result().thenRun(() -> erasedBeforeCompletion.set(Arrays.equals(new char[4096], storage)));
            input.accept(KeyEvent.ofKey(KeyCode.ENTER));
            assertTrue(erasedBeforeCompletion.get());
            final var copy = input.result().join().orElseThrow();
            assertArrayEquals(new char[] {'s', 'e'}, copy);
            assertNotSame(storage, copy);
            Arrays.fill(copy, '\0');
            assertArrayEquals(new char[4096], storage);
        }
    }

    @Test
    void cancellationEofCloseAndFutureCancellationErase() throws Exception {
        for (final var event : new Event[] {
            KeyEvent.ofKey(KeyCode.ESCAPE),
            KeyEvent.ofChar('c', KeyModifiers.CTRL),
            KeyEvent.ofChar('d', KeyModifiers.CTRL)
        }) {
            try (final var input = new HiddenInput(() -> {})) {
                input.accept(KeyEvent.ofChar('s'));
                final var storage = storage(input);
                input.accept(event);
                assertTrue(input.result().join().isEmpty());
                assertArrayEquals(new char[4096], storage);
            }
        }
        final var input = new HiddenInput(() -> {});
        final var storage = storage(input);
        input.accept(KeyEvent.ofChar('s'));
        final var erasedBeforeCancellation = new AtomicBoolean();
        input.result()
                .whenComplete((value, failure) -> erasedBeforeCancellation.set(Arrays.equals(new char[4096], storage)));
        input.result().cancel(false);
        assertTrue(erasedBeforeCancellation.get());
        assertArrayEquals(new char[4096], storage);
        input.close();
        assertTrue(input.result().isCancelled());
        try (final var closed = new HiddenInput(() -> {})) {
            final var closedStorage = storage(closed);
            closed.accept(KeyEvent.ofChar('s'));
            closed.close();
            assertTrue(closed.result().join().isEmpty());
            assertArrayEquals(new char[4096], closedStorage);
        }
    }

    @Test
    void cancellationAndAcceptanceCannotLeaveATransferredCopyOrInternalBufferLive() throws Exception {
        try (final var input = new HiddenInput(() -> {});
                final var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            input.accept(KeyEvent.ofChar('s'));
            final var start = new CountDownLatch(1);
            final var accept = workers.submit(() -> {
                start.await();
                input.accept(KeyEvent.ofKey(KeyCode.ENTER));
                return null;
            });
            final var cancel = workers.submit(() -> {
                start.await();
                input.result().cancel(false);
                return null;
            });
            start.countDown();
            accept.get();
            cancel.get();
            assertArrayEquals(new char[4096], storage(input));
            if (!input.result().isCancelled()) {
                final var copy = input.result().join().orElseThrow();
                assertArrayEquals(new char[] {'s'}, copy);
                Arrays.fill(copy, '\0');
            }
        }
    }

    @Test
    void controlsAndAllPasteAreRejectedWithoutRetention() throws Exception {
        for (final var event : new Event[] {
            new PasteEvent("private-value"),
            new PasteEvent("private\nvalue"),
            new PasteEvent("x".repeat(4097)),
            KeyEvent.ofChar('\0'),
            KeyEvent.ofChar('\u007f'),
            KeyEvent.ofChar('\u001b'),
            KeyEvent.ofKey(KeyCode.TAB),
            KeyEvent.ofChar('v', KeyModifiers.CTRL),
            KeyEvent.ofChar('s', KeyModifiers.ALT)
        }) {
            try (final var input = new HiddenInput(() -> {})) {
                input.accept(KeyEvent.ofChar('s'));
                input.accept(event);
                assertTrue(input.result().join().isEmpty());
                assertArrayEquals(new char[4096], storage(input));
            }
        }
    }

    @Test
    void capacityBoundaryFailsClosedAndResizeDoesNotRetainExtraCopies() throws Exception {
        try (final var input = new HiddenInput(() -> {})) {
            for (var i = 0; i < 4096; i++) {
                input.accept(KeyEvent.ofChar('s'));
            }
            input.accept(new ResizeEvent(20, 5));
            assertFalse(input.result().isDone());
            input.accept(KeyEvent.ofChar('x'));
            assertTrue(input.result().join().isEmpty());
            assertArrayEquals(new char[4096], storage(input));
        }
        try (final var input = new HiddenInput(() -> {})) {
            for (var i = 0; i < 4096; i++) {
                input.accept(KeyEvent.ofChar('s'));
            }
            input.accept(KeyEvent.ofKey(KeyCode.ENTER));
            final var copy = input.result().join().orElseThrow();
            assertEquals(4096, copy.length);
            Arrays.fill(copy, '\0');
            assertArrayEquals(new char[4096], storage(input));
        }
    }

    private static char[] storage(final HiddenInput input) throws Exception {
        final var field = HiddenInput.class.getDeclaredField("characters");
        field.setAccessible(true);
        return (char[]) field.get(input);
    }
}
