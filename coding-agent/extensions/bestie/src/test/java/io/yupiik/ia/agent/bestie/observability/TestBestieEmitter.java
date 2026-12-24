/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.observability;

import io.yupiik.ia.agent.core.event.EventSender;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class TestBestieEmitter extends EventSender {
    public static final EventSender DISCARD = new EventSender(TestBestieEmitter::discard);
    private final List<Object> events = new CopyOnWriteArrayList<>();

    public TestBestieEmitter() {
        super(TestBestieEmitter::discard);
    }

    private static <T> void discard(final T event) {}

    @Override
    public <T> void emit(final T event) {
        events.add(event);
    }

    @Override
    public boolean hasListeners(final Class<?> eventType) {
        return true;
    }

    public List<Object> events() {
        return List.copyOf(events);
    }
}
