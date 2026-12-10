/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class TurnToolResourcesTest {
    @Test
    void closesAdmissionNotThePersistentSandboxAndRequiresActualBodyExit() {
        final var resources = new TurnToolResources();
        assertFalse(resources.drained());
        final var execution = resources.beginExecution();
        final var worker = resources.enter();
        assertThrows(IllegalStateException.class, resources::beginExecution);
        resources.close();
        assertThrows(IllegalStateException.class, resources::enter);
        assertFalse(resources.drained(), "A completed/cancelled future is not body-exit evidence");
        execution.close();
        assertFalse(resources.drained());
        worker.close();
        worker.close();
        assertTrue(resources.drained());
        final var next = new TurnToolResources();
        try (final var ignored = next.beginExecution()) {
            assertNotNull(ignored);
            assertFalse(next.drained());
        }
        next.close();
        assertTrue(next.drained(), "Next turn does not reuse a terminal scope");
    }

    @Test
    void closeRequestWithoutPositiveReceiptIsDebt() {
        final var resources = new TurnToolResources();
        final var closed = new AtomicBoolean();
        final var terminated = new AtomicBoolean();
        resources.own(new TurnToolResources.Resource() {
            @Override
            public boolean terminated() {
                return terminated.get();
            }

            @Override
            public void close() {
                closed.set(true);
            }
        });
        resources.close();
        assertTrue(closed.get());
        assertFalse(resources.drained());
        terminated.set(true);
        assertTrue(resources.drained());
    }

    @Test
    void repeatedPositiveRetirementStopsConsultingOrClosingCompletedResources() {
        final var resources = new TurnToolResources();
        for (var i = 0; i < 100; i++) {
            final var terminated = new AtomicBoolean();
            final var retired = new AtomicBoolean();
            final var resource = new TurnToolResources.Resource() {
                @Override
                public boolean terminated() {
                    assertFalse(retired.get(), "Retired resources must no longer be retained or polled");
                    return terminated.get();
                }

                @Override
                public void close() {
                    fail("A positively retired resource must not be closed again");
                }
            };
            resources.own(resource);
            resources.retire(resource);
            assertFalse(resources.drained());
            terminated.set(true);
            resources.retire(resource);
            retired.set(true);
        }
        resources.close();
        assertTrue(resources.drained());
    }

    @Test
    void completionDuringCloseCannotEraseAnInFlightCloseFailure() throws Exception {
        for (var i = 0; i < 25; i++) {
            final var resources = new TurnToolResources();
            final var entered = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var terminated = new AtomicBoolean();
            final var resource = new TurnToolResources.Resource() {
                @Override
                public boolean terminated() {
                    return terminated.get();
                }

                @Override
                public void close() {
                    entered.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    throw new IllegalStateException("cleanup failed after completion receipt");
                }
            };
            resources.own(resource);
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var closing = executor.submit(resources::close);
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    terminated.set(true);
                    resources.retire(resource);
                    assertFalse(resources.drained());
                } finally {
                    release.countDown();
                }
                closing.get(5, TimeUnit.SECONDS);
            }
            resources.retire(resource);
            assertFalse(resources.drained(), "A later positive receipt cannot erase failed-close debt");
        }
    }

    @Test
    void cancelledFutureDoesNotRetireAStillExecutingBody() throws Exception {
        for (var i = 0; i < 25; i++) {
            final var resources = new TurnToolResources();
            final var entered = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var exited = new CountDownLatch(1);
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var worker = executor.submit(() -> {
                    entered.countDown();
                    try {
                        while (release.getCount() != 0) {
                            try {
                                release.await();
                            } catch (final InterruptedException ignored) {
                                // Simulate a body which cannot finish merely because its Future was cancelled.
                            }
                        }
                    } finally {
                        exited.countDown();
                    }
                });
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    resources.own(new TurnToolResources.Resource() {
                        @Override
                        public boolean terminated() {
                            return exited.getCount() == 0;
                        }

                        @Override
                        public void close() {
                            worker.cancel(true);
                        }
                    });
                    resources.close();
                    assertTrue(worker.isCancelled());
                    assertTrue(worker.isDone());
                    assertFalse(resources.drained());
                } finally {
                    release.countDown();
                }
                assertTrue(exited.await(5, TimeUnit.SECONDS));
                assertTrue(resources.drained());
            }
        }
    }

    @Test
    void failedCloseCannotBeLaunderedByLaterReceiptAndOtherResourcesStillClose() {
        final var resources = new TurnToolResources();
        final var otherClosed = new AtomicBoolean();
        resources.own(new TurnToolResources.Resource() {
            @Override
            public boolean terminated() {
                return true;
            }

            @Override
            public void close() {
                throw new IllegalStateException("unconfirmed cleanup");
            }
        });
        resources.own(new TurnToolResources.Resource() {
            @Override
            public boolean terminated() {
                return otherClosed.get();
            }

            @Override
            public void close() {
                otherClosed.set(true);
            }
        });
        resources.close();
        resources.close();
        assertTrue(otherClosed.get());
        assertFalse(resources.drained());
    }
}
