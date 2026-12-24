/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.shell;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.event.EventSender;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Single hub between the agent event bus and the running shells. Each command
 * registers its {@link ShellEnv} for the session it drives and unregisters it
 * when it stops. Agent events are routed strictly by their {@code sessionId} -
 * every producer tags its events - so several sessions can run concurrently in
 * one process (one tab each) without their streams crossing. An untagged event
 * or one for an unknown session is dropped defensively: there is no implicit
 * fallback shell. Registration and unregistration are broadcast on the event
 * bus so stateful observers can reset themselves.
 */
@ApplicationScoped
public class ShellRegistry {
    private final EventSender emitter;
    private final Map<String, Binding> shellsBySession = new ConcurrentHashMap<>();
    private volatile SubagentRegistry subagentRegistry;
    private volatile boolean isolateSubagents;

    public ShellRegistry(final EventSender emitter) {
        this(emitter, null);
    }

    public ShellRegistry(final EventSender emitter, final SubagentRegistry subagentRegistry) {
        this.emitter = emitter;
        this.subagentRegistry = subagentRegistry;
    }

    /**
     * Binds the process-wide subagent registry so subagent-tagged events are
     * captured into the per-subagent transcripts the TUI renders. Optional:
     * without it the subagent streams are simply dropped from the parent
     * (which is the pre-existing routing behavior).
     */
    public void bindSubagents(final SubagentRegistry subagentRegistry) {
        this.subagentRegistry = subagentRegistry;
        this.isolateSubagents = true;
    }

    /**
     * @return the shell owning {@code sessionId}, or {@code null} when this
     *         session has no running shell.
     */
    public ShellEnv active(final String sessionId) {
        final var binding = sessionId == null ? null : shellsBySession.get(sessionId);
        return binding == null ? null : binding.env;
    }

    /** @return the shell owning {@code sessionId} - same strict lookup as {@link #active(String)}. */
    public ShellEnv resolve(final String sessionId) {
        return active(sessionId);
    }

    public synchronized void register(final String sessionId, final ShellEnv env) {
        if (sessionId == null) {
            throw new IllegalArgumentException("a shell must be registered under its session id");
        }
        final var previous = shellsBySession.get(sessionId);
        if (previous != null && previous.env.equals(env)) {
            return;
        }
        shellsBySession.remove(sessionId);
        if (previous != null) {
            previous.dispose(sessionId);
        }
        shellsBySession.put(sessionId, new Binding(env, env.frontend().bindSession(sessionId)));
        emitter.emit(new ShellRegistered(env));
    }

    public void register(final ShellEnv env) {
        register(sessionIdOf(env), env);
    }

    public synchronized void unregister(final String sessionId, final ShellEnv env) {
        final var binding = sessionId == null ? null : shellsBySession.get(sessionId);
        if (binding != null && binding.env.equals(env) && shellsBySession.remove(sessionId, binding)) {
            binding.dispose(sessionId);
            emitter.emit(new ShellUnregistered(env));
        }
    }

    public void unregister(final ShellEnv env) {
        unregister(sessionIdOf(env), env);
    }

    /** The sessions currently driven by a shell. */
    public Collection<String> sessions() {
        return List.copyOf(shellsBySession.keySet());
    }

    /** Routes session events and offers verified child tool details to the parent's frontend. */
    public void onEvent(@OnEvent final AgentEvent event) {
        final var binding = event.sessionId() == null ? null : shellsBySession.get(event.sessionId());
        if (binding == null) {
            // Headless runtimes have no shell but still expose child conversations through
            // SubagentRegistry. Do not make that process-wide capture depend on a display owner.
            captureChildStream(event);
        } else {
            binding.forward(event);
        }
        forwardChildToolEvent(event);
    }

    private void forwardChildToolEvent(final AgentEvent event) {
        final var subagents = subagentRegistry;
        if (subagents == null
                || event.subagentId() == null
                || !(event instanceof AgentEvent.ToolStarted
                        || event instanceof AgentEvent.ToolStream
                        || event instanceof AgentEvent.ToolFilesChanged
                        || event instanceof AgentEvent.ToolFinished)) {
            return;
        }
        subagents
                .get(event.subagentId())
                .filter(child -> child.childSessionId().equals(event.sessionId()))
                .ifPresent(child -> {
                    final var parent = shellsBySession.get(child.parentSessionId());
                    if (parent != null) {
                        parent.forwardChildToolEvent(event);
                    }
                });
    }

    private void forward(final AgentEvent event, final Consumer<AgentEvent> sink) {
        if (!captureChildStream(event)) {
            sink.accept(event);
        }
    }

    private boolean captureChildStream(final AgentEvent event) {
        // Capture child streams for /subagents in every shell. The TUI additionally
        // isolates them from the parent tab; CLI/run retain live forwarding.
        // Lifecycle markers always reach the parent.
        final var subagents = subagentRegistry;
        if (subagents != null
                && event.subagentId() != null
                && !(event instanceof AgentEvent.SubagentStarted)
                && !(event instanceof AgentEvent.SubagentInvocationChanged)
                && !(event instanceof AgentEvent.SubagentCompleted)) {
            subagents.transcriptOf(event.subagentId()).onEvent(event);
            if (isolateSubagents) {
                return true;
            }
        }
        return false;
    }

    private final class Binding {
        private final ShellEnv env;
        private final Consumer<AgentEvent> sink;
        private boolean disposed;

        private Binding(final ShellEnv env, final Consumer<AgentEvent> sink) {
            this.env = env;
            this.sink = sink;
        }

        private synchronized void forward(final AgentEvent event) {
            if (!disposed) {
                ShellRegistry.this.forward(event, sink);
            }
        }

        private synchronized void forwardChildToolEvent(final AgentEvent event) {
            if (!disposed) {
                env.frontend().onChildToolEvent(event);
            }
        }

        private synchronized void dispose(final String sessionId) {
            disposed = true;
            env.frontend().disposeSession(sessionId);
            if (env.transcript() != null) {
                env.transcript().disposeSession(sessionId);
            }
        }
    }

    private static String sessionIdOf(final ShellEnv env) {
        return env == null || env.session() == null ? null : env.session().sessionId();
    }
}
