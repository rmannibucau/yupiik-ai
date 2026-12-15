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
package io.yupiik.ia.agent.core.agent;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * Per-session sub-agent admission budget: the root provider's effective override of
 * {@code yca.subagents.maxConcurrent}, shared by all in-flight descendants.
 *
 * <p>Owned by the session object (the per-session {@code AgentLoop}, created by
 * {@code SessionRuntimeFactory}) so it dies with the session: no registry-side map to clean up.
 * A single child holds one permit between {@link #tryAcquire()} (admission) and {@link #release()}
 * (child completion/cancellation). The companion per-provider {@code N-1} cap lives in
 * {@link SubagentRegistry} (it is global per instance, keyed by provider id).</p>
 */
public final class SubagentBudget {
    private final IntSupplier maxConcurrent;
    private final boolean unlimited;
    private final ReentrantLock lock = new ReentrantLock();
    private int active;

    /** Fixed standalone budget; nonpositive values retain the legacy unlimited behavior. */
    public SubagentBudget(final int maxConcurrent) {
        this.maxConcurrent = () -> Math.max(0, maxConcurrent);
        this.unlimited = maxConcurrent <= 0;
    }

    /**
     * Dynamic runtime budget shared by the root session and its descendants. The supplier resolves
     * the root session's active provider cap, falling back to the global cap. Nonpositive effective
     * caps disable new admissions; changes never reset existing reservations.
     */
    public SubagentBudget(final IntSupplier maxConcurrent) {
        this.maxConcurrent = Objects.requireNonNull(maxConcurrent);
        this.unlimited = false;
    }

    public int maxConcurrent() {
        return Math.max(0, maxConcurrent.getAsInt());
    }

    public boolean unlimited() {
        return unlimited;
    }

    /** Acquires one in-flight child permit (atomic). False when the session budget is exhausted. */
    public boolean tryAcquire() {
        if (unlimited) {
            return true;
        }
        lock.lock();
        try {
            if (active >= maxConcurrent()) {
                return false;
            }
            active++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Releases a reservation, including when the effective cap has since decreased. */
    public void release() {
        if (unlimited) {
            return;
        }
        lock.lock();
        try {
            if (active == 0) {
                throw new IllegalStateException("No sub-agent reservation to release");
            }
            active--;
        } finally {
            lock.unlock();
        }
    }

    /** Current number of permits still available (informational). */
    public int available() {
        if (unlimited) {
            return Integer.MAX_VALUE;
        }
        lock.lock();
        try {
            return Math.max(0, maxConcurrent() - active);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomic counter mirror of {@code available()} for refusal messages without semaphore coupling:
     * incremented on admit, decremented on release.
     */
    public static final class Counter {
        private final int max;
        private final AtomicInteger value = new AtomicInteger();

        public Counter(final int max) {
            this.max = max;
        }

        public int max() {
            return max;
        }

        /** Reserves one slot; returns false when already at {@code max} (no reservation taken). */
        public boolean tryReserve() {
            while (true) {
                final var current = value.get();
                if (current >= max) {
                    return false;
                }
                if (value.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }

        public void release() {
            value.decrementAndGet();
        }

        public int get() {
            return value.get();
        }
    }
}
