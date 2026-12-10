/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.tui.prompt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.cli.prompt.PromptInterruptException;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.terminal.Attributes;
import org.jline.terminal.Size;
import org.jline.terminal.impl.LineDisciplineTerminal;
import org.jline.terminal.spi.SystemStream;
import org.junit.jupiter.api.Test;

/** In-memory line-discipline tests, NOT physical system-terminal qualification. */
class JLineHiddenInputTest {
    @Test
    void maskedReadDoesNotEchoOrContaminateTheSharedEditor() throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var terminal = new HarnessTerminal(bytes)) {
            final var shared = LineReaderBuilder.builder().terminal(terminal).build();
            shared.getHistory().add("existing-history");
            shared.getBuffer().write("existing-buffer");
            final var prompt = prompt(shared, bytes);
            terminal.input = "hidden-fixture\\!value\025hidden-fixture\\!value\r";
            assertTrue(prompt.hiddenInputAvailable());
            final var result = prompt.readHidden("Password: ").orElseThrow();
            assertArrayEquals("hidden-fixture\\!value".toCharArray(), result);
            Arrays.fill(result, '\0');
            assertEquals("existing-buffer", shared.getBuffer().toString());
            assertEquals(1, shared.getHistory().size());
            assertFalse(bytes.toString(StandardCharsets.UTF_8).contains("hidden-fixture"));
            assertFalse(prompt.externalOutput().active());
            // Ctrl-Y must not retrieve the secret killed with Ctrl-U above.
            terminal.input = "\031\r";
            assertEquals(Optional.of(""), prompt.readLine("> "));
            assertFalse(bytes.toString(StandardCharsets.UTF_8).contains("hidden-fixture"));
        }
    }

    @Test
    void interruptEofAndLengthFailureReleaseTheReadLifecycle() throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var terminal = new HarnessTerminal(bytes)) {
            final var prompt =
                    prompt(LineReaderBuilder.builder().terminal(terminal).build(), bytes);
            terminal.input = "partial-secret\003";
            final var interrupt = assertThrows(PromptInterruptException.class, () -> prompt.readHidden("Password: "));
            assertFalse(interrupt.toString().contains("partial-secret"));
            assertFalse(prompt.externalOutput().active());
            terminal.input = "\004";
            assertEquals(Optional.empty(), prompt.readHidden("Password: "));
            terminal.input = "x".repeat(4097) + "\r";
            assertThrows(IOException.class, () -> prompt.readHidden("Password: "));
            assertFalse(prompt.externalOutput().active());
            terminal.input = "okay\r";
            assertArrayEquals(
                    "okay".toCharArray(), prompt.readHidden("Password: ").orElseThrow());
            assertFalse(bytes.toString(StandardCharsets.UTF_8).contains("partial-secret"));
        }
    }

    @Test
    void secretReadExcludesNestedAndConcurrentOrdinaryAndHiddenReads() throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var terminal = new HarnessTerminal(bytes);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var prompt =
                    prompt(LineReaderBuilder.builder().terminal(terminal).build(), bytes);
            terminal.beforeFeed = () -> {
                assertThrows(IOException.class, () -> prompt.readHidden("nested"));
                assertThrows(IOException.class, () -> prompt.readLine("nested"));
                assertFalse(prompt.pollInterrupt());
                try {
                    executor.submit(() -> {
                                assertThrows(IOException.class, () -> prompt.readHidden("concurrent"));
                                assertThrows(IOException.class, () -> prompt.readLine("concurrent"));
                                assertFalse(prompt.pollInterrupt());
                            })
                            .get();
                } catch (final Exception e) {
                    throw new AssertionError(e);
                }
                assertTrue(prompt.externalOutput().active());
            };
            terminal.input = "private\r";
            assertArrayEquals(
                    "private".toCharArray(), prompt.readHidden("Password: ").orElseThrow());
            assertFalse(prompt.externalOutput().active());
        }
    }

    @Test
    void nonSystemTerminalIsRejectedWithoutReading() throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var terminal = new LineDisciplineTerminal("fixture", "xterm", bytes, StandardCharsets.UTF_8)) {
            final var prompt =
                    prompt(LineReaderBuilder.builder().terminal(terminal).build(), bytes);
            assertFalse(prompt.hiddenInputAvailable());
            assertThrows(IOException.class, () -> prompt.readHidden("Password: "));
            assertEquals("", bytes.toString(StandardCharsets.UTF_8));
        }
    }

    private JLinePromptImpl prompt(final LineReader reader, final ByteArrayOutputStream bytes) {
        final var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        return new JLinePromptImpl(reader, new Stdout(stream), new Stderr(stream), false);
    }

    /** Claims a system stream only to exercise the guarded branch in memory. */
    private static final class HarnessTerminal extends LineDisciplineTerminal {
        private String input;
        private Runnable beforeFeed = () -> {};
        private final ExecutorService feeder = Executors.newVirtualThreadPerTaskExecutor();

        private HarnessTerminal(final ByteArrayOutputStream bytes) throws IOException {
            super("hidden-input-fixture", "xterm", bytes, StandardCharsets.UTF_8);
            setSize(new Size(80, 24));
        }

        @Override
        public SystemStream getSystemStream() {
            return SystemStream.Input;
        }

        @Override
        public Attributes enterRawMode() {
            final var original = super.enterRawMode();
            assertFalse(echo(), "the line discipline must disable echo before accepting secret bytes");
            beforeFeed.run();
            final var bytes = input.getBytes(StandardCharsets.UTF_8);
            feeder.submit(() -> {
                processInputBytes(bytes);
                return null;
            });
            return original;
        }

        @Override
        protected void doClose() throws IOException {
            try {
                super.doClose();
            } finally {
                feeder.close();
            }
        }
    }
}
