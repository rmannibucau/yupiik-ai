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
package io.yupiik.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.llm.client.model.LlmResponse;
import io.yupiik.llm.client.spi.Dialect;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LlmRequestObserverTest {
    @Test
    void contendedAdmissionReportsElapsedBeforeDispatchWithoutChangingPermitOwnership() {
        final var first = new CompletableFuture<LlmResponse>();
        final var dispatches = new AtomicInteger();
        final var elapsed = new AtomicLong(-1);
        final var measured = new AtomicInteger();
        final var dialect = (Dialect) Proxy.newProxyInstance(
                Dialect.class.getClassLoader(), new Class<?>[] {Dialect.class}, (proxy, method, arguments) -> {
                    if ("name".equals(method.getName())) {
                        return "test";
                    }
                    if (dispatches.incrementAndGet() == 1) {
                        return first;
                    }
                    assertTrue(elapsed.get() >= 0, "Admission is measured before the admitted dispatch");
                    return CompletableFuture.failedFuture(new IOException("second"));
                });
        final var observer = new LlmRequestObserver() {
            @Override
            public void onAttempt() {}

            @Override
            public void onWait(final WaitKind kind, final long durationNanos) {
                assertEquals(WaitKind.ADMISSION, kind);
                elapsed.set(durationNanos);
                measured.incrementAndGet();
                throw new IllegalStateException("observation cannot veto dispatch");
            }

            @Override
            public void accept(final PauseEvent event) {}
        };
        final var resilience = new LlmClientResilienceWrapper(
                new LlmResilienceConfig(1, 0, 0, 1, false, true, 300_000, 0, 900_000, 3_600_000, 300_000), null);
        final var client = new DialectLlmClient(dialect, resilience);
        final var held = client.chat(null, () -> false, observer).toCompletableFuture();
        final var queued = client.chat(null, () -> false, observer).toCompletableFuture();
        assertFalse(queued.isDone());
        first.completeExceptionally(new IOException("first"));
        assertThrows(CompletionException.class, held::join);
        assertThrows(CompletionException.class, queued::join);
        assertEquals(2, dispatches.get());
        assertEquals(1, measured.get());
    }

    @Test
    void bufferedAndStreamingAttemptsAreCountedAfterAdmissionAndCannotBeVetoed() {
        for (final var streaming : new boolean[] {false, true}) {
            final var dispatches = new AtomicInteger();
            final var attempts = new AtomicInteger();
            final var failure = new IOException("not retryable");
            final var dialect = (Dialect) Proxy.newProxyInstance(
                    Dialect.class.getClassLoader(), new Class<?>[] {Dialect.class}, (proxy, method, arguments) -> {
                        if ("name".equals(method.getName())) {
                            return "test";
                        }
                        dispatches.incrementAndGet();
                        assertEquals(1, attempts.get(), "observation must precede the dialect dispatch");
                        return CompletableFuture.failedFuture(failure);
                    });
            final var listener = new LlmRequestObserver() {
                @Override
                public void onAttempt() {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("observer failure");
                }

                @Override
                public void accept(final PauseEvent pause) {}
            };
            {
                final var resilience = new LlmClientResilienceWrapper(
                        new LlmResilienceConfig(1, 0, 0, 1, false, true, 300_000, 0, 900_000, 3_600_000, 300_000),
                        null);
                final var client = new DialectLlmClient(dialect, resilience);
                final var error = assertThrows(CompletionException.class, () -> {
                    if (streaming) {
                        client.stream(null, () -> false, listener)
                                .toCompletableFuture()
                                .join();
                    } else {
                        client.chat(null, () -> false, listener)
                                .toCompletableFuture()
                                .join();
                    }
                });
                assertSame(failure, error.getCause());
                assertEquals(1, attempts.get());
                assertEquals(1, dispatches.get());
            }
        }
    }

    @Test
    void cancelledAdmissionDoesNotCountAnAttempt() {
        final var attempts = new AtomicInteger();
        final var listener = new LlmRequestObserver() {
            @Override
            public void onAttempt() {
                attempts.incrementAndGet();
            }

            @Override
            public void accept(final PauseEvent pause) {}
        };
        {
            final var resilience = new LlmClientResilienceWrapper(
                    new LlmResilienceConfig(1, 0, 0, 1, false, true, 300_000, 0, 900_000, 3_600_000, 300_000), null);
            assertThrows(
                    CompletionException.class,
                    () -> new DialectLlmClient(null, resilience)
                            .chat(null, () -> true, listener)
                            .toCompletableFuture()
                            .join());
            assertEquals(0, attempts.get());
        }
    }
}
