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
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import java.util.function.Consumer;

/**
 * Single owner of the shared conversation state: it folds agent events into
 * the {@link ConversationTranscript} and {@link TurnStats} whenever the
 * container dispatches them. Shell lifecycle events reset the state so a new
 * command run starts from a clean conversation.
 * <p>
 * Frontends never mutate the state: they only read it (directly or through
 * the registry forwarding) and draw.
 */
@ApplicationScoped
public class ConversationCoordinator {
    private final ConversationTranscript transcript;
    private final TurnStats stats = new TurnStats();
    private ShellEnv owner;
    private Consumer<AgentEvent> sink;

    public ConversationCoordinator() {
        this(null);
    }

    public ConversationCoordinator(final JsonMapper mapper) {
        this.transcript = new ConversationTranscript(mapper);
    }

    public synchronized void onEvent(@OnEvent final AgentEvent event) {
        if (owner == null || !owner.session().sessionId().equals(event.sessionId())) {
            return;
        }
        sink.accept(event);
        if (event instanceof final AgentEvent.UsageUpdated usage) {
            stats.recordUsage(usage);
        } else if (event instanceof final AgentEvent.TurnMetrics metrics) {
            stats.recordTurnMetrics(metrics);
        } else if (event instanceof AgentEvent.ToolFinished) {
            stats.incToolsRun();
        }
    }

    public synchronized void onRegistered(@OnEvent final ShellRegistered event) {
        if (event.env() != null && event.env().transcript() == transcript) {
            owner = event.env();
            reset();
        }
    }

    public synchronized void onUnregistered(@OnEvent final ShellUnregistered event) {
        if (owner != null && owner.equals(event.env())) {
            transcript.disposeSession(owner.session().sessionId());
            owner = null;
            reset();
        }
    }

    /** Clears the transcript and every stat counter, rebinding the active owner to the new generation. */
    public synchronized void reset() {
        transcript.reset();
        stats.reset();
        sink = owner == null ? null : transcript.eventSink();
    }

    public ConversationTranscript transcript() {
        return transcript;
    }

    public TurnStats stats() {
        return stats;
    }
}
