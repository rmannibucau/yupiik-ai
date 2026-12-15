/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bot.gateway.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.Awaiter;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import java.lang.reflect.Type;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class GatewayDiscoveryTest {
    @Test
    void normalDiscoveryRetainsOnlyGatewayAwaiterAndRejectsUnrelatedStartup() {
        // Invalid check args fail closed without a gateway lookup or parser property mutation.
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, Args.class, () -> new Args(List.of("provider", "--check"))))
                        .register(new UnrelatedModule())
                        .start();
                final var awaiters = container.lookups(
                        Awaiter.class,
                        instances -> instances.stream().map(Instance::instance).toList())) {
            assertEquals(1, awaiters.instance().size());
            assertTrue(awaiters.instance().getFirst() instanceof GatewayApplication);
            assertThrows(RuntimeException.class, () -> container.lookup(Runnable.class));
        }
    }

    private static class UnrelatedModule implements FusionModule {
        @Override
        public Stream<FusionBean<?>> beans() {
            return Stream.of(new ProvidedInstanceBean<>(DefaultScoped.class, Runnable.class, () -> {
                throw new AssertionError("Unrelated bean was initialized");
            }));
        }

        @Override
        public Stream<FusionListener<?>> listeners() {
            return Stream.of(new FusionListener<Start>() {
                @Override
                public Type eventType() {
                    return Start.class;
                }

                @Override
                public void onEvent(final RuntimeContainer container, final Start event) {
                    throw new AssertionError("Unrelated startup listener ran");
                }
            });
        }
    }
}
