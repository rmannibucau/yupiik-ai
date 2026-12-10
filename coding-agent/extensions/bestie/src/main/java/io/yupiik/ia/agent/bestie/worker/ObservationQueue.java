/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/** A fixed item bound, with fail-drop rather than lock waiting on event threads. */
public final class ObservationQueue<T> {
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<T> items = new ArrayDeque<>();
    private final LongAdder dropped = new LongAdder();

    public boolean offer(final T item) {
        if (!lock.tryLock()) {
            dropped.increment();
            return false;
        }
        try {
            if (items.size() == WorkerObservations.QUEUE_CAPACITY) {
                dropped.increment();
                return false;
            }
            items.addLast(item);
            return true;
        } finally {
            lock.unlock();
        }
    }

    public T poll() {
        if (!lock.tryLock()) {
            return null;
        }
        try {
            return items.pollFirst();
        } finally {
            lock.unlock();
        }
    }

    public long dropped() {
        return dropped.sum();
    }

    public void clear() {
        lock.lock();
        try {
            items.clear();
        } finally {
            lock.unlock();
        }
    }
}
