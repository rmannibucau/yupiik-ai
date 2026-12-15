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

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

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

    /** Models the JDK behavior where destroying a completed process closes unread buffered output. */
    private static final class CompletedProcess extends Process {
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
        public int waitFor() {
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
