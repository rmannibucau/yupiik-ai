/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.acp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.lifecycle.Stop;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

// Only the library redirection boundary touches process stdout. Output assertions
// use explicitly injected streams, never a capture installed with System.setOut.
@ResourceLock(Resources.SYSTEM_OUT)
class AcpStdioTest {
    private final ByteArrayOutputStream protocol = new ByteArrayOutputStream();
    private final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
    private final Stdout stdout = new Stdout(new PrintStream(protocol, true, StandardCharsets.UTF_8));
    private final Stderr stderr = new Stderr(new PrintStream(diagnostics, true, StandardCharsets.UTF_8));

    @Test
    void protocolComesFromInjectionAndLibrariesAreRedirectedUntilShutdown() {
        final var previous = System.out;
        final var stdio = new AcpStdio(Optional.of(new Args(List.of("acp"))), stdout, stderr);
        try {
            reserve(stdio);
            assertSame(stdout.stream(), stdio.protocolOutput());
            assertSame(stderr.stream(), System.out, "library writes must avoid protocol stdout");
            stdio.protocolOutput().println("protocol");
            stderr.stream().println("diagnostic");
            reserve(stdio); // a second event must not recapture the redirected global stream
            assertSame(stdout.stream(), stdio.protocolOutput());
            assertEquals("protocol" + System.lineSeparator(), protocol.toString(StandardCharsets.UTF_8));
            assertEquals("diagnostic" + System.lineSeparator(), diagnostics.toString(StandardCharsets.UTF_8));
        } finally {
            stdio.restore(new Stop());
        }
        assertSame(previous, System.out);
        assertThrows(IllegalStateException.class, stdio::protocolOutput);
        stdio.restore(new Stop()); // idempotent; borrowed destinations must remain writable
        stdout.stream().print("still open");
        stderr.stream().print("still open");
        assertEquals("protocol" + System.lineSeparator() + "still open", protocol.toString(StandardCharsets.UTF_8));
        assertEquals(
                "diagnostic" + System.lineSeparator() + "still open", diagnostics.toString(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @MethodSource("nonAcpArguments")
    void otherCommandsDoNotRedirect(final Optional<Args> args) {
        final var previous = System.out;
        final var stdio = new AcpStdio(args, stdout, stderr);
        reserve(stdio);
        assertSame(previous, System.out);
        assertThrows(IllegalStateException.class, stdio::protocolOutput);
        stdio.restore(new Stop());
        assertSame(previous, System.out);
    }

    @Test
    void restoreYieldsToAnotherStreamOwner() {
        final var previous = System.out;
        final var stdio = new AcpStdio(Optional.of(new Args(List.of("acp"))), stdout, stderr);
        try (final var replacement = new PrintStream(new ByteArrayOutputStream())) {
            reserve(stdio);
            System.setOut(replacement); // simulate another boundary taking ownership, not an output capture
            stdio.restore(new Stop());
            assertSame(replacement, System.out);
            stdio.restore(new Stop());
            assertSame(replacement, System.out);
        } finally {
            stdio.restore(new Stop());
            System.setOut(previous);
        }
    }

    private static void reserve(final AcpStdio stdio) {
        stdio.reserve(new ConfigurationRegistration(Configuration.of(Map.of()), ignored -> {}));
    }

    private static Stream<Optional<Args>> nonAcpArguments() {
        return Stream.of(
                Optional.empty(),
                Optional.of(new Args(List.of())),
                Optional.of(new Args(List.of("cli", "acp"))),
                Optional.of(new Args(List.of("acp-other"))));
    }
}
