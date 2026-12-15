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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SubagentBudgetTest {
    @Test
    void loweringDisablingAndRaisingNeverResetReservations() {
        final var cap = new AtomicInteger(3);
        final var budget = new SubagentBudget(cap::get);
        assertFalse(budget.unlimited());
        for (int i = 0; i < 3; i++) {
            assertTrue(budget.tryAcquire());
        }
        cap.set(1);
        assertEquals(0, budget.available());
        assertFalse(budget.tryAcquire());
        budget.release();
        budget.release();
        assertFalse(budget.tryAcquire(), "the remaining reservation fills the new cap");
        cap.set(0);
        budget.release();
        assertFalse(budget.tryAcquire());
        assertEquals(0, budget.available());
        cap.set(4);
        assertEquals(4, budget.available());
        for (int i = 0; i < 4; i++) {
            assertTrue(budget.tryAcquire());
        }
        assertFalse(budget.tryAcquire());
        for (int i = 0; i < 4; i++) {
            budget.release();
        }
        assertThrows(IllegalStateException.class, budget::release);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1, 7})
    void simultaneousAdmissionsRespectTheLiveCap(final int initialCap) throws Exception {
        final var cap = new AtomicInteger(initialCap);
        final var budget = new SubagentBudget(cap::get);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (final var limit : new int[] {initialCap, 9, 0, 2}) {
                cap.set(limit);
                final var ready = new CountDownLatch(32);
                final var start = new CountDownLatch(1);
                final var futures = new ArrayList<Future<Boolean>>();
                for (int i = 0; i < 32; i++) {
                    futures.add(executor.submit(() -> {
                        ready.countDown();
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        return budget.tryAcquire();
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                int admitted = 0;
                for (final var future : futures) {
                    if (future.get(5, TimeUnit.SECONDS)) {
                        admitted++;
                    }
                }
                assertEquals(Math.max(0, limit), admitted);
                assertEquals(0, budget.available());
                for (int i = 0; i < admitted; i++) {
                    budget.release();
                }
                assertEquals(Math.max(0, limit), budget.available());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void standaloneNonpositiveBudgetRetainsUnlimitedCompatibility(final int cap) {
        final var budget = new SubagentBudget(cap);
        assertTrue(budget.unlimited());
        assertTrue(budget.tryAcquire());
        budget.release();
        assertEquals(Integer.MAX_VALUE, budget.available());
    }
}
