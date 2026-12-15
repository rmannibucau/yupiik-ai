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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/**
 * Guards the terminal wiring behind the prompt: the producer must always hand
 * jline the <em>system</em> terminal ({@link TerminalBuilder#builder()}{@code
 * .system(true)}) so the real tty is put in raw mode and jline's rendering
 * reaches it directly - a terminal built from custom streams would paint on a
 * pty slave instead and the completed text would never show up on the prompt
 * row (the history {@code aea42d9} regression).
 */
@ResourceLock(Resources.SYSTEM_OUT)
@ResourceLock(Resources.SYSTEM_ERR)
class JLineProducerTest {
    @Test
    void untouchedRuntimeKeepsTheSystemTerminal() throws Exception {
        try (final var terminal = new JLineProducer().terminal()) {
            assertNotNull(terminal, "a terminal must always be produced");
            assertNotNull(terminal.getSize(), "a size must always be exposed");
            assertSystemTerminal(terminal);
        }
    }

    private static void assertSystemTerminal(final Terminal terminal) {
        // a system terminal is either the real one (PosixSysTerminal / NativeSysTerminal)
        // or the dumb fallback when no tty is attached (headless tests, piped stdout):
        // both are fine - what must never come back is the streams-based pty slave
        final var name = terminal.getClass().getName();
        assertFalse(
                name.contains("PtyTerminal"),
                "the hijacked runtime must not produce a streams-based pty terminal, got " + name);
        // a headless build has no tty and legitimately yields a dumb terminal (0x0):
        // only the class must be asserted here, the size comes from the real tty
        assertNotNull(terminal.getSize(), "a size must always be exposed");
    }
}
