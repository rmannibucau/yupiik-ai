/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.event;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.Listeners;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class EventSender {
    private final Emitter delegate;
    private final ConcurrentHashMap<Class<?>, Boolean> listenerPresence = new ConcurrentHashMap<>();

    public EventSender(final Emitter bus) {
        // Fusion's lazy subclass passes null; calls on it delegate to the injected instance.
        this.delegate = bus;
    }

    public <T> void emit(final T event) {
        if (hasListeners(event.getClass())) {
            delegate.emit(event);
        }
    }

    /**
     * Checks the container's startup listener registrations for the exact event type, its direct interfaces,
     * and its superclasses.
     * For an emitter without an accessible registry, returns true so callers do not skip emission.
     */
    public boolean hasListeners(final Class<?> eventType) {
        if (!(delegate instanceof RuntimeContainer container)) {
            return true;
        }
        return listenerPresence.computeIfAbsent(eventType, type -> resolvesListener(container.getListeners(), type));
    }

    private static boolean resolvesListener(final Listeners listeners, final Class<?> eventType) {
        if (listeners.hasDirectListener(eventType)) {
            return true;
        }
        for (final var itf : eventType.getInterfaces()) {
            if (listeners.hasDirectListener(itf)) {
                return true;
            }
        }
        for (var type = eventType.getSuperclass(); type != null; type = type.getSuperclass()) {
            if (listeners.hasDirectListener(type)) {
                return true;
            }
        }
        return false;
    }
}
