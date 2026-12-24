/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.event.Emitter;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class EventSenderTest {
    @Test
    void sharesOneDiscoveredSenderPerContainer() {
        try (final var container = ConfiguringContainer.of()
                        .register(new FusionModule() {
                            @Override
                            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                return (runtime, bean) ->
                                        bean.type() == EventSender.class || bean.type() == Emitter.class;
                            }

                            @Override
                            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                return (runtime, listener) -> false;
                            }
                        })
                        .start();
                final var first = container.lookup(EventSender.class);
                final var second = container.lookup(EventSender.class)) {
            assertSame(first.instance(), second.instance());
            assertFalse(first.instance().hasListeners(ChildEvent.class));
        }
    }

    @Test
    void skipsDispatchAndCachesBothAnswers() {
        final var received = new ArrayList<Object>();
        try (final var container = containerWithListener(ChildEvent.class, received)) {
            final var calls = new ArrayList<String>();
            final var sender = new EventSender((RuntimeContainer) Proxy.newProxyInstance(
                    RuntimeContainer.class.getClassLoader(),
                    new Class<?>[] {RuntimeContainer.class},
                    (proxy, method, args) -> {
                        calls.add(method.getName());
                        return method.invoke(container, args);
                    }));
            sender.emit("absent");
            sender.emit("also absent");
            sender.emit(new ChildEvent());
            sender.emit(new ChildEvent());
            assertEquals(List.of("getListeners", "getListeners", "emit", "emit"), calls);
            assertEquals(2, received.size());
        }
    }

    @Test
    void dispatchesForSuperclassListeners() {
        final var received = new ArrayList<Object>();
        try (final var container = containerWithListener(ParentEvent.class, received)) {
            final var sender = new EventSender(container);
            final var event = new ChildEvent();
            assertTrue(sender.hasListeners(ParentEvent.class));
            assertTrue(sender.hasListeners(ChildEvent.class));
            assertFalse(sender.hasListeners(String.class));
            assertTrue(received.isEmpty());

            sender.emit(event);
            assertEquals(List.of(event), received);
        }
    }

    @Test
    void detectsDirectInterfaceListenersWithoutCheckingSuperclassInterfaces() {
        final var received = new ArrayList<Object>();
        try (final var container = containerWithListener(Event.class, received)) {
            final var sender = new EventSender(container);
            final var event = new ParentEvent();
            assertTrue(sender.hasListeners(ParentEvent.class));
            assertFalse(sender.hasListeners(ChildEvent.class));
            sender.emit(new ChildEvent());
            sender.emit(event);
            assertEquals(List.of(event), received);
        }
    }

    @Test
    void isolatesListenerPresenceBetweenContainers() {
        try (final var withoutListener =
                        ConfiguringContainer.of().disableAutoDiscovery(true).start();
                final var withListener = containerWithListener(ChildEvent.class, new ArrayList<>())) {
            final var first = new EventSender(withoutListener);
            final var second = new EventSender(withListener);
            assertFalse(first.hasListeners(ChildEvent.class));
            assertTrue(second.hasListeners(ChildEvent.class));
            assertFalse(first.hasListeners(ChildEvent.class));
        }
    }

    @Test
    void forwardsToAnEmitterWithoutAListenerRegistry() {
        final var received = new ArrayList<Object>();
        final var sender = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                received.add(event);
            }
        });
        final var event = new ChildEvent();
        assertTrue(sender.hasListeners(ChildEvent.class));
        sender.emit(event);
        assertEquals(List.of(event), received);
    }

    private static RuntimeContainer containerWithListener(final Type type, final List<Object> received) {
        return ConfiguringContainer.of()
                .disableAutoDiscovery(true)
                .register(new FusionListener<Object>() {
                    @Override
                    public Type eventType() {
                        return type;
                    }

                    @Override
                    public void onEvent(final RuntimeContainer container, final Object event) {
                        received.add(event);
                    }
                })
                .start();
    }

    private interface Event {}

    private static class ParentEvent implements Event {}

    private static class ChildEvent extends ParentEvent {}
}
