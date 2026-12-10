/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.observability;

import io.yupiik.fusion.framework.api.event.Emitter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class TestBestieEmitter implements Emitter {
    public static final Emitter DISCARD = new Emitter() {
        @Override
        public <T> void emit(final T event) {}
    };
    private final List<Object> events = new CopyOnWriteArrayList<>();

    @Override
    public <T> void emit(final T event) {
        events.add(event);
    }

    public List<Object> events() {
        return List.copyOf(events);
    }
}
