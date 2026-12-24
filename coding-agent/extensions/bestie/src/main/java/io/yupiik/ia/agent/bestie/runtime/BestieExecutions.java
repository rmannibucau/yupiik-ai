/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.ia.agent.bestie.runtime.BestieChildSessions.ChildState;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessions.Session.ForegroundState;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessions.Session;
import io.yupiik.ia.agent.core.session.BeforeTurnEvent;
import io.yupiik.ia.agent.core.session.ProviderRouteEvent;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.session.TurnEvidenceEvent;
import io.yupiik.ia.agent.core.shell.RuntimeAdmissionEvent;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

/** Live Bestie session state, registered by its owner before any Core operation uses that session. */
@ApplicationScoped
public class BestieExecutions {
    private final ReentrantLock registration = new ReentrantLock();
    private final ConcurrentMap<String, ForegroundState> foreground = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Session> tasks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ChildState> children = new ConcurrentHashMap<>();

    public Registration registerForeground(final ForegroundState state) {
        final var sessionId = state.access().session();
        registration.lock();
        try {
            final var previous = foreground.get(sessionId);
            if (tasks.containsKey(sessionId)
                    || children.containsKey(sessionId)
                    || (previous != null && !state.supersedes(previous))) {
                throw new IllegalStateException("Bestie session is already registered");
            }
            // Replace the fenced state without letting Core see an unregistered session in between.
            foreground.put(sessionId, state);
        } finally {
            registration.unlock();
        }
        return () -> foreground.remove(sessionId, state);
    }

    public Registration registerTask(final Session state) {
        return register(tasks, state.access().session(), state);
    }

    public Registration registerChild(final ChildState state) {
        return register(children, state.access().session(), state);
    }

    public ForegroundState foreground(final String sessionId) {
        return sessionId == null ? null : foreground.get(sessionId);
    }

    public Session task(final String sessionId) {
        return sessionId == null ? null : tasks.get(sessionId);
    }

    public ChildState child(final String sessionId) {
        return sessionId == null ? null : children.get(sessionId);
    }

    public void admitRuntime(@OnEvent final RuntimeAdmissionEvent event) {
        final var foreground = foreground(event.sessionId());
        final var task = task(event.sessionId());
        if (foreground != null) {
            foreground.checkActive();
        } else if (task != null) {
            task.checkActive();
        }
    }

    public void beforeTurn(@OnEvent final BeforeTurnEvent event) {
        final var foreground = foreground(event.sessionId());
        final var task = task(event.sessionId());
        final var child = child(event.sessionId());
        if (foreground != null) {
            foreground.turn(event.sessionId(), event.turnId());
        } else if (task != null) {
            task.turn(event.sessionId(), event.turnId());
        } else if (child != null) {
            child.requireTurn(event.turnId());
        }
    }

    public void evidence(@OnEvent final TurnEvidenceEvent event) {
        final var foreground = foreground(event.sessionId());
        final var task = task(event.sessionId());
        if (foreground != null) {
            event.respond(foreground.turn(event.sessionId(), event.turnId()));
        } else if (task != null) {
            event.respond(task.turn(event.sessionId(), event.turnId()));
        }
        // Core sends child protocol entries directly to the attached History.
    }

    public void route(@OnEvent final ProviderRouteEvent event) {
        final var foreground = foreground(event.sessionId());
        final var task = task(event.sessionId());
        final var child = child(event.sessionId());
        if (foreground != null) {
            if (event.turnId() != null) {
                foreground.turn(event.sessionId(), event.turnId());
            }
            foreground.checkRoute(event.settings());
        } else if (task != null) {
            if (event.turnId() != null) {
                task.turn(event.sessionId(), event.turnId());
            }
            task.checkRoute(event.settings());
        } else if (child != null) {
            if (event.turnId() != null) {
                child.requireTurn(event.turnId());
            }
            child.checkRoute(event.settings());
        }
    }

    public void invocationPublication(@OnEvent final SubagentInvocationHistory.Publication publication) {
        final var session = publication.sessionId();
        final var turn = publication.turnId();
        final var foreground = foreground(session);
        final var task = task(session);
        final var child = child(session);
        if (foreground != null) {
            publication.respond(foreground.turn(session, turn)::publishInvocation);
        } else if (task != null) {
            publication.respond(task.turn(session, turn)::publishInvocation);
        } else if (child != null) {
            child.requireTurn(turn);
            publication.respond(child::publishInvocation);
        }
    }

    public void invocation(@OnEvent @Order(0) final SubagentInvocationHistory.Persistence persistence) {
        final var event = persistence.event();
        final var foreground = foreground(event.sessionId());
        final var task = task(event.sessionId());
        final var child = child(event.sessionId());
        if (foreground == null && task == null && child == null) {
            return;
        }
        // Never allow ambient persistence to handle a marker from a Bestie-owned session.
        persistence.handled(true);
        if (foreground != null) {
            final var turn = foreground.turn(event.sessionId(), persistence.turnId());
            turn.appendInvocation(event, persistence.childSession());
        } else if (task != null) {
            task.turn(event.sessionId(), persistence.turnId()).appendInvocation(event, persistence.childSession());
        } else {
            child.requireTurn(persistence.turnId());
            child.appendInvocation(event, persistence.childSession());
        }
    }

    private <T> Registration register(final ConcurrentMap<String, T> sessions, final String sessionId, final T state) {
        registration.lock();
        try {
            if (foreground.containsKey(sessionId) || tasks.containsKey(sessionId) || children.containsKey(sessionId)) {
                throw new IllegalStateException("Bestie session is already registered");
            }
            sessions.put(sessionId, state);
        } finally {
            registration.unlock();
        }
        return () -> sessions.remove(sessionId, state);
    }

    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        @Override
        void close();
    }
}
