/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.memory;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Supplier;

/** Synchronous request to store a single fact. Listeners register a writer rather than writing during dispatch. */
public final class MemoryWriteEvent {
    private final String sessionId;
    private final String turnId;
    private final boolean global;
    private final Path workdir;
    private final String fact;
    private Supplier<String> writer;
    private boolean vetoed;

    public MemoryWriteEvent(final String sessionId, final boolean global, final Path workdir, final String fact) {
        this(sessionId, null, global, workdir, fact);
    }

    public MemoryWriteEvent(
            final String sessionId, final String turnId, final boolean global, final Path workdir, final String fact) {
        this.sessionId = sessionId;
        this.turnId = turnId;
        this.global = global;
        this.workdir = workdir;
        this.fact = Objects.requireNonNull(fact, "fact");
    }

    public String sessionId() {
        return sessionId;
    }

    public String turnId() {
        return turnId;
    }

    public boolean global() {
        return global;
    }

    public Path workdir() {
        return workdir;
    }

    public String fact() {
        return fact;
    }

    /** Claims this write. The supplier is invoked only after dispatch and only if nobody vetoed it. */
    public void handle(final Supplier<String> handler) {
        Objects.requireNonNull(handler, "handler");
        if (writer != null) {
            veto();
            throw new IllegalStateException("Memory write already has a handler");
        }
        writer = handler;
    }

    /** Suppresses both the registered writer and the default write, regardless of listener order. */
    public void veto() {
        vetoed = true;
    }

    String result() {
        if (vetoed) {
            return "";
        }
        return writer == null ? null : Objects.requireNonNull(writer.get(), "Memory writer returned no result");
    }
}
