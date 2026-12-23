/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.tui;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import java.util.LinkedHashMap;
import java.util.Map;

/** Render-thread-only provider feedback for a tab, with independent waits for concurrent callers. */
final class ProviderWaits {
    record Wait(AgentEvent.Pause.Kind kind, String message, String child, long startedAt, long durationMs) {
        String label(final long now) {
            final var elapsed = Math.max(0, now - startedAt);
            final var seconds =
                    durationMs > 0 ? Math.ceilDiv(Math.max(0, durationMs - elapsed), 1000L) : elapsed / 1000;
            return (child == null ? "" : child + ": ") + message + " (" + seconds
                    + (durationMs > 0 ? "s remaining)" : "s elapsed)");
        }
    }

    record Limit(String message, long shownAt) {}

    // Null key is the parent. Insertion order gives a stable choice among waiting children.
    private final Map<String, Wait> waits = new LinkedHashMap<>();
    private Limit limit;

    void accept(final AgentEvent.Pause pause, final long now) {
        switch (pause.kind()) {
            case CLEAR -> clear(pause.subagentId());
            case LIMIT -> limit = new Limit(pause.message(), now);
            case ADMISSION, RESPONSE, RETRY, THROTTLE ->
                waits.put(
                        pause.subagentId(),
                        new Wait(
                                pause.kind(),
                                pause.message(),
                                pause.subagentId() != null
                                                && pause.subagentName() != null
                                                && !pause.subagentName().isBlank()
                                        ? pause.subagentName()
                                        : pause.subagentId(),
                                now,
                                pause.durationMs()));
        }
    }

    Wait visible() {
        final var main = waitFor(null);
        return main != null
                ? main
                : waits.isEmpty() ? null : waits.values().iterator().next();
    }

    Wait waitFor(final String childId) {
        return waits.get(childId);
    }

    Limit limit() {
        return limit;
    }

    void firstOutput(final String childId) {
        final var wait = waitFor(childId);
        if (wait != null && wait.kind() == AgentEvent.Pause.Kind.RESPONSE) {
            clear(childId);
        }
    }

    void clear(final String childId) {
        waits.remove(childId);
    }

    void clearWaits() {
        waits.clear();
    }

    void reset() {
        clearWaits();
        limit = null;
    }
}
