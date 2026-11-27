/*
 * Copyright (c) 2026 - present - Yupiik SAS - https://www.yupiik.com
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.fusion.a2a.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class A2AThreadsTest {
    @Test
    void constructionDoesNotAllocateAnExecutor() {
        final var threads = new A2AThreads();
        assertNull(threads.executor());
        threads.close(); // Also safe for an uninitialized instance.
    }

    @Test
    void discoveredBeanInitializesAndContainerDestroysItsExecutor() throws Exception {
        final ExecutorService first;
        try (final var container = container();
                final var threads = container.lookup(A2AThreads.class)) {
            first = threads.instance().executor();
            assertFalse(first.isShutdown());
            assertTrue(first.submit(() -> Thread.currentThread().isVirtual()).get(5, TimeUnit.SECONDS));
            threads.instance().async(() -> {}).toCompletableFuture().get(5, TimeUnit.SECONDS);
            try (final var other = container();
                    final var otherThreads = other.lookup(A2AThreads.class)) {
                assertNotSame(first, otherThreads.instance().executor());
            }
            assertFalse(first.isShutdown(), "Another container must not own this executor");
        }
        assertTrue(first.isShutdown());
        assertTrue(first.isTerminated());
    }

    private RuntimeContainer container() {
        return ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (container, bean) -> bean.type() == A2AThreads.class;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (container, listener) -> false;
                    }
                })
                .start();
    }
}
