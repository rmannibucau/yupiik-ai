/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.memory;

import io.yupiik.ia.agent.core.event.EventSender;
import java.nio.file.Path;

/** Synchronous veto point for automatic memory work, including close-time extraction. */
public final class MemoryBackgroundEvent {
    public enum Kind {
        EXTRACTION,
        COMPACTION
    }

    private final String sessionId;
    private final Path workdir;
    private final Kind kind;
    private boolean vetoed;

    private MemoryBackgroundEvent(final String sessionId, final Path workdir, final Kind kind) {
        this.sessionId = sessionId;
        this.workdir = workdir;
        this.kind = kind;
    }

    public String sessionId() {
        return sessionId;
    }

    public Path workdir() {
        return workdir;
    }

    public Kind kind() {
        return kind;
    }

    public void veto() {
        vetoed = true;
    }

    public static boolean isVetoed(
            final EventSender emitter, final String sessionId, final Path workdir, final Kind kind) {
        if (emitter == null || !emitter.hasListeners(MemoryBackgroundEvent.class)) {
            return false;
        }
        final var event = new MemoryBackgroundEvent(sessionId, workdir, kind);
        emitter.emit(event);
        return event.vetoed;
    }
}
