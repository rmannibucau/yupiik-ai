/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.cli.CliVerbosity;
import io.yupiik.ia.agent.core.cli.MarkdownColorizer;
import io.yupiik.ia.agent.core.cli.Symbols;
import io.yupiik.ia.agent.core.cli.ToolPresenter;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class ExplicitFrontendStreamsTest {
    @TempDir
    Path workdir;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentFrontendsKeepTheirBorrowedStreams(final boolean ansi, final JsonMapper mapper) throws Exception {
        final var firstOut = new ByteArrayOutputStream();
        final var firstErr = new ByteArrayOutputStream();
        final var secondOut = new ByteArrayOutputStream();
        final var secondErr = new ByteArrayOutputStream();
        try (final var out1 = new PrintStream(firstOut, true, StandardCharsets.UTF_8);
                final var err1 = new PrintStream(firstErr, true, StandardCharsets.UTF_8);
                final var out2 = new PrintStream(secondOut, true, StandardCharsets.UTF_8);
                final var err2 = new PrintStream(secondErr, true, StandardCharsets.UTF_8)) {
            final var first = frontend(ansi, mapper, new Stdout(out1), new Stderr(err1));
            final var second = frontend(ansi, mapper, new Stdout(out2), new Stderr(err2));
            final var barrier = new CyclicBarrier(2);
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var worker1 = executor.submit(() -> render(first, "first", barrier));
                final var worker2 = executor.submit(() -> render(second, "second", barrier));
                worker1.get(10, TimeUnit.SECONDS);
                worker2.get(10, TimeUnit.SECONDS);
            }
            // End-of-turn cleanup must not close borrowed streams.
            out1.print("after-first-out");
            err1.print("after-first-err");
            out2.print("after-second-out");
            err2.print("after-second-err");
            assertChannel(firstOut, "first-answer", "after-first-out", "second", "thought");
            assertChannel(firstErr, "first-thought", "after-first-err", "second", "answer");
            assertChannel(secondOut, "second-answer", "after-second-out", "first", "thought");
            assertChannel(secondErr, "second-thought", "after-second-err", "first", "answer");
        }
    }

    private ShellFrontend frontend(
            final boolean ansi, final JsonMapper mapper, final Stdout stdout, final Stderr stderr) {
        final var presenter = new ToolPresenter(mapper);
        return ansi
                ? new AnsiShellFrontend(
                        new MarkdownColorizer(false),
                        null,
                        new Symbols(true),
                        presenter,
                        CliVerbosity.COMPACT,
                        false,
                        true,
                        ToolOutputVisibility.HIDDEN,
                        stdout,
                        stderr)
                : new RunShellFrontend(true, ToolOutputVisibility.HIDDEN, presenter, stdout, stderr);
    }

    private void render(final ShellFrontend frontend, final String name, final CyclicBarrier barrier) {
        frontend.beginTurn();
        try {
            for (int i = 0; i < 100; i++) {
                barrier.await(5, TimeUnit.SECONDS);
                frontend.onEvent(new AgentEvent.ThinkingDelta(name + "-thought\n", name, workdir));
                frontend.onEvent(new AgentEvent.TextDelta(name + "-answer\n", name, workdir));
            }
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        } finally {
            frontend.endTurn();
        }
    }

    private void assertChannel(
            final ByteArrayOutputStream bytes,
            final String expected,
            final String after,
            final String other,
            final String wrongChannel) {
        final var text = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains(expected), text);
        assertTrue(text.endsWith(after), text);
        assertFalse(text.contains(other), text);
        assertFalse(text.contains(wrongChannel), text);
    }
}
