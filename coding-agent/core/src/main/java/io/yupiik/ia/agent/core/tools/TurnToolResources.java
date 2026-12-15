/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One explicit turn's local tool lifetime, independent of the persistent sandbox.
 * Closing fences admission and drains registered resources, but never guesses closure from a Future.
 * Callers must separately prove sandbox/provider/descendant termination.
 */
public final class TurnToolResources implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();
    private final List<Resource> resources = new ArrayList<>();
    private final Set<Resource> failedResources = Collections.newSetFromMap(new IdentityHashMap<>());
    private int active;
    private boolean closed;
    private boolean closing;
    private boolean started;

    /** A turn capability can start one execution only, including after cancellation or failure. */
    public Lease beginExecution() {
        lock.lock();
        try {
            requireOpen();
            if (started) {
                throw new IllegalStateException("Tool turn execution cannot be replayed");
            }
            started = true;
            active++;
            return new Lease();
        } finally {
            lock.unlock();
        }
    }

    /** Admit before dispatch; close the lease only when the tool body has actually returned. */
    public Lease enter() {
        lock.lock();
        try {
            requireOpen();
            active++;
            return new Lease();
        } finally {
            lock.unlock();
        }
    }

    /** Register before use; a resource must provide an independent positive local drain receipt. */
    public void own(final Resource resource) {
        Objects.requireNonNull(resource, "resource");
        lock.lock();
        try {
            requireOpen();
            resources.add(resource);
        } finally {
            lock.unlock();
        }
    }

    /** Retire only a positively terminated resource; cancellation is never a receipt. */
    public void retire(final Resource resource) {
        lock.lock();
        try {
            if (!closing && positivelyTerminated(resource)) {
                resources.removeIf(candidate -> candidate == resource);
            }
        } finally {
            lock.unlock();
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Tool turn is closed");
        }
    }

    @Override
    public void close() {
        final List<Resource> retained;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            closing = true;
            retained = List.copyOf(resources);
        } finally {
            lock.unlock();
        }
        try {
            for (final var resource : retained) {
                try {
                    resource.close();
                } catch (final RuntimeException | Error failure) {
                    lock.lock();
                    try {
                        failedResources.add(resource);
                    } finally {
                        lock.unlock();
                    }
                }
            }
        } finally {
            lock.lock();
            try {
                closing = false;
                retireTerminated();
            } finally {
                lock.unlock();
            }
        }
    }

    /** False while open, executing, failed to close, or missing any registered receipt. */
    public boolean drained() {
        lock.lock();
        try {
            if (!closed || closing) {
                return false;
            }
            retireTerminated();
            return active == 0 && failedResources.isEmpty() && resources.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    private void retireTerminated() {
        resources.removeIf(this::positivelyTerminated);
    }

    private boolean positivelyTerminated(final Resource resource) {
        if (failedResources.contains(resource)) {
            return false;
        }
        try {
            return resource.terminated();
        } catch (final RuntimeException | Error unknown) {
            return false;
        }
    }

    public interface Resource extends AutoCloseable {
        boolean terminated();

        @Override
        void close();
    }

    public final class Lease implements AutoCloseable {
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease() {}

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                lock.lock();
                try {
                    active--;
                } finally {
                    lock.unlock();
                }
            }
        }
    }
}
