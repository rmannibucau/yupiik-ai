/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.core.shell;

import io.yupiik.ia.agent.core.agent.AgentEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Display-only ordering guard. Invocation markers supersede unversioned legacy lifecycle markers.
 * At most 128 sessions and 4096 versioned actors per session are admitted per display generation.
 * Disposed sessions retain only a tombstone. Admission fails closed at capacity, including new
 * sessions' events, rather than forgetting ordering and allowing stale events to render again.
 * Saturation is reported once; admitted sessions' conversation streams remain live at the actor bound.
 */
public final class SubagentLifecycle {
    // Fail closed on admission rather than evicting tombstones: eviction would let a delayed
    // running/legacy marker resurrect a completed actor. Existing actors can always finish.
    private static final int MAX_SESSIONS = 128;
    private static final int MAX_ACTORS_PER_SESSION = 4096;
    private static final Logger LOGGER = Logger.getLogger(SubagentLifecycle.class.getName());

    private final Map<String, Session> sessions = new HashMap<>();
    private long generation;
    private boolean sessionCapacityReported;

    public synchronized long generation() {
        return generation;
    }

    /** Starts a new display generation. Previously captured event deliveries are no longer valid. */
    public synchronized void reset() {
        generation++;
        sessions.clear();
        sessionCapacityReported = false;
    }

    /** Releases actor tuples but retains a small tombstone so late deliveries cannot reopen the session. */
    public synchronized void disposeSession(final String sessionId) {
        final var session = session(sessionId);
        if (session != null) {
            session.disposed = true;
            session.latest.clear();
        }
    }

    public synchronized boolean accept(final AgentEvent event) {
        return accept(event, generation);
    }

    public synchronized boolean accept(final AgentEvent event, final long expectedGeneration) {
        if (expectedGeneration != generation) {
            return false;
        }
        final var session = session(event.sessionId());
        if (session == null || session.disposed) {
            return false;
        }
        if (!(event instanceof AgentEvent.SubagentInvocationChanged)
                && !(event instanceof AgentEvent.SubagentStarted)
                && !(event instanceof AgentEvent.SubagentCompleted)) {
            return true;
        }
        final var previous = session.latest.get(event.subagentId());
        if (previous == null && session.latest.size() >= MAX_ACTORS_PER_SESSION) {
            if (!session.capacityReported) {
                session.capacityReported = true;
                LOGGER.warning("Subagent display ordering capacity reached (4096 actors per session); "
                        + "new actor lifecycle markers are suppressed until the display owner resets. "
                        + "Conversation streams and known actors remain live.");
            }
            return false;
        }
        if (event instanceof AgentEvent.SubagentInvocationChanged changed) {
            final var phase = phase(changed.state());
            if (previous != null
                    && (changed.invocation() < previous.invocation()
                            || (changed.invocation() == previous.invocation() && phase <= previous.phase()))) {
                return false;
            }
            session.latest.put(event.subagentId(), new Ordering(changed.invocation(), phase));
        } else if (previous != null) {
            return false;
        }
        return true;
    }

    private Session session(final String id) {
        final var known = sessions.get(id);
        if (known != null) {
            return known;
        }
        if (sessions.size() >= MAX_SESSIONS) {
            if (!sessionCapacityReported) {
                sessionCapacityReported = true;
                LOGGER.warning("Subagent display ordering capacity reached (128 sessions); "
                        + "new session events are suppressed until the display owner resets. "
                        + "Known sessions remain live. Rebind displays when their session owner changes.");
            }
            return null;
        }
        final var created = new Session();
        sessions.put(id, created);
        return created;
    }

    private static int phase(final String state) {
        return switch (state) {
            case "running" -> 0;
            case "continuing" -> 1;
            case "budget_exhausted" -> 2;
            default -> 3;
        };
    }

    private static final class Session {
        private final Map<String, Ordering> latest = new HashMap<>();
        private boolean disposed;
        private boolean capacityReported;
    }

    private record Ordering(long invocation, int phase) {}
}
