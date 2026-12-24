/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A single contention budget for local exclusion, provisioning and file acquisition. */
public final class StorageLocks {
    private static final Logger LOGGER = Logger.getLogger(StorageLocks.class.getName());
    private final BooleanSupplier executionPending;
    private final long started = System.nanoTime();
    private final long deadline;
    private long acquired;

    public StorageLocks() {
        this(null);
    }

    StorageLocks(final BooleanSupplier executionPending) {
        this.executionPending = executionPending;
        deadline = started + TimeUnit.SECONDS.toNanos(5);
    }

    StorageLocks nested() {
        return new StorageLocks(executionPending, deadline);
    }

    private StorageLocks(final BooleanSupplier executionPending, final long deadline) {
        this.executionPending = executionPending;
        this.deadline = deadline;
    }

    public void released(final String resource) {
        if (acquired != 0 && LOGGER.isLoggable(Level.FINE)) {
            LOGGER.log(Level.FINE, "{0} waitMicros={1} holdMicros={2}", new Object[] {
                resource,
                TimeUnit.NANOSECONDS.toMicros(acquired - started),
                TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - acquired)
            });
        }
    }

    public void acquire(final ReentrantLock local) throws FileLockInterruptionException {
        try {
            if (executionPending != null && (executionPending.getAsBoolean() || local.hasQueuedThreads())) {
                throw busy();
            }
            if (!local.tryLock(executionPending != null ? 0 : deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                throw busy();
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new FileLockInterruptionException();
        }
    }

    // Blocking POSIX waits are process-owned: a gate waiter and an independent writer in the
    // same controller can make Linux reject a worker's journal read with EDEADLK. Park in Java
    // instead, keeping one channel and never retrying the protected operation itself.
    public FileLock acquire(final FileChannel channel, final boolean shared) throws IOException {
        long delay = TimeUnit.MILLISECONDS.toNanos(1);
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new FileLockInterruptionException();
            }
            final var lock = channel.tryLock(0, Long.MAX_VALUE, shared);
            if (lock != null) {
                acquired = System.nanoTime();
                return lock;
            }
            final var remaining = deadline - System.nanoTime();
            if (executionPending != null || remaining <= 0) {
                throw busy();
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(delay, remaining));
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new FileLockInterruptionException();
            }
            delay = Math.min(delay * 2, TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    private BestieJournal.JournalException busy() {
        return new BestieJournal.JournalException("busy", "Storage lock busy");
    }
}
