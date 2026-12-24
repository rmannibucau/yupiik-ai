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

/** Synchronous request for the contents of one memory scope. */
public final class MemoryReadEvent {
    private final String sessionId;
    private final boolean global;
    private final Path workdir;
    private String response;
    private boolean vetoed;

    public MemoryReadEvent(final String sessionId, final boolean global, final Path workdir) {
        this.sessionId = sessionId;
        this.global = global;
        this.workdir = workdir;
    }

    public String sessionId() {
        return sessionId;
    }

    public boolean global() {
        return global;
    }

    /** The project root, or null for a global read. */
    public Path workdir() {
        return workdir;
    }

    /** Supplies content in place of the default read; an empty response still replaces it. */
    public void respond(final String content) {
        response = Objects.requireNonNull(content, "content");
    }

    /** Suppresses both the response and the default read, regardless of listener order. */
    public void veto() {
        vetoed = true;
    }

    String response() {
        return vetoed ? "" : response;
    }
}
