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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Test-only ownership of a direct child and descendants observed while waiting.
 * This is not kernel containment: descendants which escape between observations are not covered.
 * Use try-with-resources to retain a primary failure and suppress cleanup failures on it.
 */
public final class OwnedTestProcess implements AutoCloseable {
    private final Process process;
    private final Path log;
    private final Map<Long, Observed> descendants = new LinkedHashMap<>();
    private boolean discardLog;

    public OwnedTestProcess(final Process process, final Path log) {
        this.process = process;
        this.log = log;
    }

    /** Polling observes identities without extending the caller's original operation deadline. */
    public boolean waitFor(final Duration timeout) throws IOException, InterruptedException {
        final var deadline = System.nanoTime() + timeout.toNanos();
        do {
            observe();
            final var remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return !process.isAlive();
            }
            try {
                if (process.waitFor(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)) {
                    return true;
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        } while (true);
    }

    private void observe() throws IOException {
        try (final var handles = process.descendants()) {
            for (final var handle : handles.toList()) {
                final var start = handle.info().startInstant();
                if (start.isPresent()) {
                    // A newly observed descendant can reuse a PID only after its old owner has exited.
                    descendants.put(handle.pid(), new Observed(handle, start.orElseThrow()));
                } else if (handle.isAlive()) {
                    throw new IOException("Cannot establish descendant identity: " + handle.pid());
                }
            }
        }
    }

    /** Request log deletion only after a successful operation; cleanup failure always retains it. */
    public void discardLogOnClose() {
        discardLog = true;
    }

    @Override
    public void close() throws IOException {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean interrupted = Thread.interrupted();
        IOException failure = null;
        try {
            try {
                observe();
            } catch (final IOException error) {
                failure = error;
            }
            // Keep the parent alive while its observed children exit, allowing it to reap them.
            for (final var child : descendants.values()) {
                if (child.matches()) {
                    child.handle().destroyForcibly();
                }
            }
            for (final var child : descendants.values()) {
                while (!child.exited()) {
                    try {
                        child.handle().onExit().get(remaining(deadline), TimeUnit.NANOSECONDS);
                    } catch (final InterruptedException error) {
                        interrupted = true;
                    } catch (final ExecutionException | TimeoutException error) {
                        final var cleanup = new IOException(
                                "Observed descendant did not exit: "
                                        + child.handle().pid(),
                                error);
                        if (failure == null) {
                            failure = cleanup;
                        } else {
                            failure.addSuppressed(cleanup);
                        }
                        break;
                    }
                }
            }
            process.destroyForcibly();
            boolean reaped = false;
            while (!reaped) {
                try {
                    reaped = process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS);
                    if (!reaped) {
                        final var cleanup = new IOException("Direct test child did not exit: " + process.pid());
                        if (failure == null) {
                            failure = cleanup;
                        } else {
                            failure.addSuppressed(cleanup);
                        }
                        break;
                    }
                } catch (final InterruptedException error) {
                    interrupted = true;
                }
            }
            if (failure != null) {
                throw failure; // Keep the log as failure evidence, even if the direct child exited.
            }
            if (discardLog) {
                Files.delete(log);
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static long remaining(final long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    private record Observed(ProcessHandle handle, Instant start) {
        private boolean exited() {
            return !handle.isAlive()
                    || handle.info()
                            .startInstant()
                            .filter(value -> !start.equals(value))
                            .isPresent();
        }

        private boolean matches() {
            return handle.isAlive()
                    && handle.info().startInstant().filter(start::equals).isPresent();
        }
    }
}
