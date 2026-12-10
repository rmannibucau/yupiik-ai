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
package io.yupiik.ia.agent.github.support;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OwnedTestProcessTest {
    @TempDir
    Path temporary;

    @Test
    void successfulChildIsReapedBeforeLogDeletion() throws Exception {
        final var log = Files.createFile(temporary.resolve("success.log"));
        final var process = start("child");
        try (final var owned = new OwnedTestProcess(process, log)) {
            assertEquals(Long.toString(process.pid()), ready(process, owned));
            process.getOutputStream().close();
            assertTrue(owned.waitFor(Duration.ofSeconds(30)));
            assertEquals(0, process.exitValue());
            assertTrue(Files.exists(log));
            owned.discardLogOnClose();
        }
        assertFalse(process.isAlive());
        assertFalse(Files.exists(log));
    }

    @Test
    void hungChildAndObservedDescendantExitAndRetainFailureEvidence() throws Exception {
        final var log = Files.createFile(temporary.resolve("hung.log"));
        final var process = start("parent");
        final var primary = new AssertionError("operation failed");
        final var thrown = assertThrows(AssertionError.class, () -> {
            try (final var owned = new OwnedTestProcess(process, log)) {
                final var pid = Long.parseLong(ready(process, owned));
                assertTrue(ProcessHandle.of(pid).orElseThrow().isAlive());
                assertFalse(owned.waitFor(Duration.ZERO)); // Observe after the explicit readiness barrier.
                throw primary;
            }
        });
        // The parent prints the descendant PID only after the descendant's own readiness message.
        final var descendant = ProcessHandle.of(Long.parseLong(Files.readString(temporary.resolve("descendant.pid"))))
                .orElse(null);
        assertSame(primary, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        assertFalse(process.isAlive());
        assertTrue(descendant == null || !descendant.isAlive());
        assertTrue(Files.exists(log));
    }

    @Test
    void interruptionStillClosesObservedTreeAndRestoresInterrupt() throws Exception {
        final var log = Files.createFile(temporary.resolve("interrupted.log"));
        final var process = start("parent");
        try {
            final var interrupted = assertThrows(InterruptedException.class, () -> {
                try (final var owned = new OwnedTestProcess(process, log)) {
                    ready(process, owned);
                    Thread.currentThread().interrupt();
                    owned.waitFor(Duration.ofSeconds(30));
                }
            });
            assertEquals(0, interrupted.getSuppressed().length);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertFalse(process.isAlive());
        final var descendant = ProcessHandle.of(Long.parseLong(Files.readString(temporary.resolve("descendant.pid"))));
        assertTrue(descendant.isEmpty() || !descendant.orElseThrow().isAlive());
        assertTrue(Files.exists(log));
    }

    @Test
    void deletionFailureIsSuppressedOnPrimaryAndEvidenceRemains() throws Exception {
        final var log = Files.createDirectory(temporary.resolve("retained.log"));
        final var evidence = Files.writeString(log.resolve("evidence"), "retain");
        final var process = start("child");
        final var primary = new IOException("primary");
        final var thrown = assertThrows(IOException.class, () -> {
            try (final var owned = new OwnedTestProcess(process, log)) {
                ready(process, owned);
                assertFalse(owned.waitFor(Duration.ZERO));
                owned.discardLogOnClose(); // Exercise a deletion error while another failure is primary.
                throw primary;
            }
        });
        assertSame(primary, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertInstanceOf(IOException.class, thrown.getSuppressed()[0]);
        assertEquals("retain", Files.readString(evidence));
        assertFalse(process.isAlive());
    }

    @Test
    void missingReadinessClosesObservedTreeAndReaderAndRetainsPrimaryAndLog() throws Exception {
        final var log = Files.createFile(temporary.resolve("missing-readiness.log"));
        final var process = start("silent-parent");
        try (final var owned = new OwnedTestProcess(process, log)) {
            final var pidFile = temporary.resolve("descendant.pid");
            final var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!Files.exists(pidFile) || Files.size(pidFile) == 0) {
                assertTrue(System.nanoTime() < deadline, "Descendant did not report readiness");
                assertTrue(process.isAlive(), "Parent exited before descendant readiness");
                owned.waitFor(Duration.ofMillis(100));
            }
            final var descendant =
                    ProcessHandle.of(Long.parseLong(Files.readString(pidFile))).orElseThrow();
            assertTrue(descendant.isAlive());
            final var failure = assertThrows(TimeoutException.class, () -> ready(process, owned, Duration.ZERO));
            assertEquals("Test child did not report readiness", failure.getMessage());
            assertEquals(0, failure.getSuppressed().length);
            // ready returns/throws only after verifying that its reader executor terminated.
            assertFalse(process.isAlive());
            assertFalse(descendant.isAlive());
            assertTrue(Files.exists(log));
        }
    }

    private Process start(final String mode) throws IOException {
        return new ProcessBuilder(TestJava.javaCommand(
                        "-cp",
                        System.getProperty("java.class.path"),
                        Fixture.class.getName(),
                        mode,
                        temporary.resolve("descendant.pid").toString()))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    private static String ready(final Process process, final OwnedTestProcess owner) throws Exception {
        return ready(process, owner, Duration.ofSeconds(30));
    }

    /** Returns or throws only after the reader executor has terminated, or reports its failure to terminate. */
    private static String ready(final Process process, final OwnedTestProcess owner, final Duration timeout)
            throws Exception {
        // Bound startup generously, but never use a sleep or elapsed time as proof of readiness.
        final var executor = Executors.newVirtualThreadPerTaskExecutor();
        final var reading = executor.submit(() -> {
            try (final var reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                return reader.readLine();
            }
        });
        Throwable primary = null;
        boolean interrupted = false;
        try {
            final var deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                owner.waitFor(Duration.ZERO);
                final var remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new TimeoutException("Test child did not report readiness");
                }
                try {
                    final var line =
                            reading.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
                    if (line == null) {
                        throw new IOException("Test child closed stdout before readiness");
                    }
                    return line;
                } catch (final TimeoutException pending) {
                    // Observe the actual descendant tree again without extending the startup deadline.
                }
            }
        } catch (final Exception | Error failure) {
            primary = failure;
            interrupted = failure instanceof InterruptedException;
            try {
                owner.close(); // Observe and reap children while their parent is still available.
            } catch (final Exception | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        } finally {
            interrupted |= Thread.interrupted();
            executor.shutdownNow(); // Never use unbounded ExecutorService.close on a blocked reader.
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Exception cleanup = null;
            while (!executor.isTerminated()) {
                try {
                    if (!executor.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                        cleanup = new IOException("Readiness reader executor did not terminate");
                        break;
                    }
                } catch (final InterruptedException error) {
                    interrupted = true;
                }
            }
            if (executor.isTerminated()) {
                try {
                    reading.get(); // Completed: surface late read/close errors rather than swallowing them.
                } catch (final ExecutionException error) {
                    if (primary == null || primary.getCause() != error.getCause()) {
                        cleanup = error;
                    }
                } catch (final InterruptedException error) {
                    interrupted = true;
                    cleanup = error;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            if (cleanup != null) {
                if (primary != null) {
                    primary.addSuppressed(cleanup);
                } else {
                    throw cleanup;
                }
            }
        }
    }

    public static final class Fixture {
        public static void main(final String[] args) throws Exception {
            if ("parent".equals(args[0]) || "silent-parent".equals(args[0])) {
                final var child = new ProcessBuilder(TestJava.javaCommand(
                                "-cp", System.getProperty("java.class.path"), Fixture.class.getName(), "child"))
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
                try (final var owned = new OwnedTestProcess(
                        child, Files.createTempFile(Path.of(args[1]).getParent(), "owned-control-", ".log"))) {
                    assertFalse(owned.waitFor(Duration.ZERO));
                    final var pid = ready(child, owned);
                    Files.writeString(Path.of(args[1]), pid);
                    if (!"silent-parent".equals(args[0])) {
                        System.out.println(pid);
                        System.out.flush();
                    }
                    child.waitFor(); // Reap the descendant while the test cleans up the observed tree.
                    owned.discardLogOnClose();
                }
            } else {
                System.out.println(ProcessHandle.current().pid());
                System.out.flush();
                System.in.read(); // Hung until the test closes stdin or kills this child.
            }
        }
    }
}
