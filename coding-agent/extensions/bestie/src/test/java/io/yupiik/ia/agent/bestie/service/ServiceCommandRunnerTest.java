/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceCommandRunnerTest {
    @TempDir
    Path units;

    @Test
    void fixedArgvUsesTrustedExecutableAndPreservesExitCodeWithoutRetry() throws Exception {
        final var calls = new AtomicInteger();
        final var process = new FakeProcess("inactive\n", 3, false);
        final var runner = runner(
                (argv, environment) -> {
                    calls.incrementAndGet();
                    assertEquals(List.of("/usr/bin/systemctl", "--user", "is-active", "bestie.service"), argv);
                    assertEquals(Map.of("LANG", "C"), environment);
                    return process;
                },
                Duration.ofSeconds(1),
                64);
        assertEquals(
                new ServiceLifecycle.CommandResult(3, "inactive\n"),
                runner.run(List.of("systemctl", "--user", "is-active", "bestie.service")));
        assertEquals(1, calls.get());
        assertTrue(process.closed);
        assertFalse(process.destroyed);
    }

    @Test
    void onlyOwnedStagedUnitCanBeVerified() throws Exception {
        final var staged = Files.createDirectories(units.resolve(".bestie-service/verify-test"))
                .resolve("bestie.service");
        Files.writeString(staged, "fixture");
        final var calls = new AtomicInteger();
        final var runner = runner(
                (argv, environment) -> {
                    calls.incrementAndGet();
                    assertEquals(List.of("/usr/bin/systemd-analyze", "--user", "verify", staged.toString()), argv);
                    return new FakeProcess("", 0, false);
                },
                Duration.ofSeconds(1),
                64);
        runner.run(List.of("systemd-analyze", "--user", "verify", staged.toString()));
        assertThrows(
                IOException.class,
                () -> runner.run(List.of("systemd-analyze", "--user", "verify", "/tmp/evil.service")));
        Files.delete(staged);
        Files.createSymbolicLink(staged, Files.writeString(units.resolve("other"), "fixture"));
        assertThrows(
                IOException.class, () -> runner.run(List.of("systemd-analyze", "--user", "verify", staged.toString())));
        assertEquals(1, calls.get());
    }

    @Test
    void clientArgvAndEnvironmentInjectionNeverReachTransport() {
        final var runner = runner(
                (argv, environment) -> {
                    throw new AssertionError("forged command reached transport");
                },
                Duration.ofSeconds(1),
                64);
        for (final var argv : List.of(
                List.of("sh", "-c", "anything"),
                List.of("/usr/bin/systemctl", "--user", "start", "bestie.service"),
                List.of("systemctl", "--system", "start", "bestie.service"),
                List.of("systemctl", "--user", "start", "other.service"),
                List.of("systemctl", "--user", "start", "bestie.service", "--no-block"),
                List.of("systemctl", "--user", "start;evil", "bestie.service"))) {
            assertThrows(IOException.class, () -> runner.run(argv));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new ServiceCommandRunner(
                        units,
                        (argv, environment) -> null,
                        Map.of("LD_PRELOAD", "/tmp/evil"),
                        Duration.ofSeconds(1),
                        Duration.ofMillis(10),
                        64));
        assertThrows(
                IllegalArgumentException.class, () -> runner((argv, environment) -> null, Duration.ofMinutes(2), 64));
        assertThrows(
                IllegalArgumentException.class,
                () -> runner((argv, environment) -> null, Duration.ofSeconds(1), 1048577));
    }

    @Test
    void oversizeDestroysForcesWaitsAndCloses() {
        final var process = new FakeProcess("123456789", 0, false);
        assertThrows(
                IOException.class,
                () -> runner((argv, environment) -> process, Duration.ofSeconds(1), 8)
                        .run(List.of("systemctl", "--user", "daemon-reload")));
        assertCleaned(process);
    }

    @Test
    void timeoutDestroysForcesWaitsAndClosesWithoutSleeping() {
        final var process = new FakeProcess("", 0, true);
        final var failure = assertThrows(
                IOException.class,
                () -> runner((argv, environment) -> process, Duration.ofNanos(1), 8)
                        .run(List.of("systemctl", "--user", "daemon-reload")));
        assertTrue(failure.getMessage().contains("timed out"));
        assertCleaned(process);
    }

    @Test
    void callerCancellationRestoresInterruptAfterReaping() {
        final var process = new FakeProcess("", 0, true);
        Thread.currentThread().interrupt();
        try {
            assertThrows(
                    IOException.class,
                    () -> runner((argv, environment) -> process, Duration.ofSeconds(1), 8)
                            .run(List.of("systemctl", "--user", "daemon-reload")));
            assertTrue(Thread.currentThread().isInterrupted());
            assertCleaned(process);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void startFailureDoesNotRetry() {
        final var calls = new AtomicInteger();
        assertThrows(
                IOException.class,
                () -> runner(
                                (argv, environment) -> {
                                    calls.incrementAndGet();
                                    throw new IOException("fixture");
                                },
                                Duration.ofSeconds(1),
                                8)
                        .run(List.of("systemctl", "--user", "daemon-reload")));
        assertEquals(1, calls.get());
    }

    private void assertCleaned(final FakeProcess process) {
        assertTrue(process.destroyed);
        assertTrue(process.forced);
        assertEquals(2, process.waits);
        assertFalse(process.isAlive());
        assertTrue(process.closed);
    }

    private ServiceCommandRunner runner(
            final ServiceCommandRunner.Transport transport, final Duration timeout, final int limit) {
        return new ServiceCommandRunner(units, transport, Map.of("LANG", "C"), timeout, Duration.ofSeconds(1), limit);
    }

    private static final class FakeProcess extends Process {
        private final CountDownLatch release = new CountDownLatch(1);
        private final InputStream output;
        private final int exit;
        private final boolean blocked;
        private volatile boolean alive = true;
        private boolean destroyed;
        private boolean forced;
        private boolean closed;
        private int waits;

        private FakeProcess(final String text, final int exit, final boolean blocked) {
            this.exit = exit;
            this.blocked = blocked;
            this.output = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    if (blocked) {
                        try {
                            release.await();
                        } catch (final InterruptedException failure) {
                            Thread.currentThread().interrupt();
                            throw new IOException(failure);
                        }
                    }
                    return output.read();
                }

                @Override
                public void close() throws IOException {
                    closed = true;
                    output.close();
                }
            };
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() {
            alive = false;
            return exit;
        }

        @Override
        public boolean waitFor(final long timeout, final TimeUnit unit) {
            waits++;
            return !alive;
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException();
            }
            return exit;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public void destroy() {
            destroyed = true;
        }

        @Override
        public Process destroyForcibly() {
            forced = true;
            alive = false;
            release.countDown();
            return this;
        }
    }
}
