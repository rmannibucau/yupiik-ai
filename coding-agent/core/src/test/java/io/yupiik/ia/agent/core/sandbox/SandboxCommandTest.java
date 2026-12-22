/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class SandboxCommandTest {
    @Test
    void failedCleanupCannotBecomeASuccessReceiptOnRepeatedClose() {
        final var failure = new IllegalStateException("cleanup failed");
        final var command = new SandboxCommand(new CompletedProcess(), () -> {
            throw failure;
        });
        assertSame(failure, assertThrows(IllegalStateException.class, command::close));
        assertSame(failure, assertThrows(IllegalStateException.class, command::close));
        assertFalse(LinuxSandbox.completedOfflineEffects(command));
    }

    @Test
    void completedProcessCleanupPreservesOutputForItsOwner() throws Exception {
        final var cleanup = new AtomicInteger();
        final var process = new CompletedProcess();
        try (final var output = process.getInputStream()) {
            final var command = new SandboxCommand(process, cleanup::incrementAndGet);
            command.close();
            command.close();
            assertEquals("remaining output", new String(output.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals(1, cleanup.get());
        }
    }

    @Test
    @Timeout(10)
    void forcedStopDoesNotClosePipesBeforeScopeTeardown() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sleep")));
        final var leader = new ProcessBuilder("/bin/sleep", "60").start();
        final var cleanup = new AtomicInteger();
        final var process = new CompletedProcess() {
            @Override
            public ProcessHandle toHandle() {
                return leader.toHandle();
            }

            @Override
            public int waitFor() throws InterruptedException {
                return leader.waitFor();
            }

            @Override
            public int exitValue() {
                return leader.exitValue();
            }

            @Override
            public void destroy() {
                throw new AssertionError("closing a pipe can block behind its reader");
            }
        };
        try {
            assertTrue(process.isAlive());
            final var command = new SandboxCommand(process, cleanup::incrementAndGet);
            command.close();
            assertFalse(leader.isAlive());
            assertEquals(1, cleanup.get());
        } finally {
            leader.toHandle().destroyForcibly();
            leader.waitFor(5, TimeUnit.SECONDS);
            process.getInputStream().close();
        }
    }

    /** Models the JDK behavior where destroying a completed process closes unread buffered output. */
    private static class CompletedProcess extends Process {
        private final InputStream output =
                new BufferedInputStream(new ByteArrayInputStream("remaining output".getBytes(StandardCharsets.UTF_8)));

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return output;
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() throws InterruptedException {
            return 0;
        }

        @Override
        public int exitValue() {
            return 0;
        }

        @Override
        public Stream<ProcessHandle> descendants() {
            return Stream.empty();
        }

        @Override
        public void destroy() {
            try {
                output.close();
            } catch (final java.io.IOException error) {
                throw new IllegalStateException(error);
            }
        }
    }
}
