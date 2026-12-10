/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.cli.prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.wiring.HackStdIo;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class RawPromptOutputTest {
    @Test
    void rawSinksKeepTheExplicitStreamIdentity() {
        final var first = new ByteArrayOutputStream();
        final var second = new ByteArrayOutputStream();
        final var errors = new ByteArrayOutputStream();
        try (final var out1 = new PrintStream(first, true, StandardCharsets.UTF_8);
                final var out2 = new PrintStream(second, true, StandardCharsets.UTF_8);
                final var err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            final var sink1 = PromptOutput.raw(new Stdout(out1), new Stderr(err));
            final var sink2 = PromptOutput.raw(new Stdout(out2), new Stderr(err));
            sink1.print("first");
            sink2.print("second");
            sink1.print("-again");
            sink2.printErr("diagnostic");
            assertFalse(sink1.active());
            assertEquals("first-again", first.toString(StandardCharsets.UTF_8));
            assertEquals("second", second.toString(StandardCharsets.UTF_8));
            assertEquals("diagnostic", errors.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void bypassesHijackedStreamsWithoutInstallingAnyGlobalWrapper() throws Exception {
        final var output = new ByteArrayOutputStream();
        final var errors = new ByteArrayOutputStream();
        final var routed = new ByteArrayOutputStream();
        try (final var out = new PrintStream(output, true, StandardCharsets.UTF_8);
                final var err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            // Construct the runtime's wrapper without installing it on System streams.
            final var constructor = HackStdIo.HijackedPrintStream.class.getDeclaredConstructor(
                    PrintStream.class, OutputStream.class, boolean.class, Charset.class);
            constructor.setAccessible(true);
            try (final var hijackedOut = constructor.newInstance(out, routed, true, StandardCharsets.UTF_8);
                    final var hijackedErr = constructor.newInstance(err, routed, true, StandardCharsets.UTF_8)) {
                final var sink = PromptOutput.raw(new Stdout(hijackedOut), new Stderr(hijackedErr));
                sink.print("answer");
                sink.printErr("error");
                assertEquals("answer", output.toString(StandardCharsets.UTF_8));
                assertEquals("error", errors.toString(StandardCharsets.UTF_8));
                assertEquals("", routed.toString(StandardCharsets.UTF_8));
            }
        }
    }
}
