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

import io.yupiik.ia.agent.core.agent.AgentEvent;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Append-only child feedback blocks, serialized by the owning frontend's event lock.
 * Retains at most 64 actors and 16K characters of text per actor, flushing rather than dropping
 * on capacity. Paragraphs and semantic events publish available blocks before task completion.
 */
public final class SubagentFeedbackBuffer {
    private static final int MAX_ACTORS = 64;
    private static final int MAX_CHARS = 16 * 1024;
    private final LinkedHashMap<Actor, Pending> pending = new LinkedHashMap<>();
    private final BiFunction<AgentEvent, Long, String> labels;
    private final Consumer<Block> output;

    public SubagentFeedbackBuffer(final BiFunction<AgentEvent, Long, String> labels, final Consumer<Block> output) {
        this.labels = labels;
        this.output = output;
    }

    /** Returns true only for feedback events handled instead of the ordinary stream renderer. */
    public boolean accept(final AgentEvent event, final boolean showThinking) {
        return accept(event, showThinking, false);
    }

    boolean accept(final AgentEvent event, final boolean showThinking, final boolean inline) {
        if (event.subagentId() == null) {
            return false;
        }
        final var actor = new Actor(event.sessionId(), event.subagentId());
        if (event instanceof AgentEvent.TextReset) {
            final var value = pending.get(actor);
            if (value != null && "text".equals(value.kind)) {
                pending.remove(actor);
            }
            return true;
        }
        final String kind;
        final String delta;
        final Long at;
        if (event instanceof AgentEvent.FeedbackStarted started) {
            flush(actor);
            kind = started.kind();
            at = started.startedAt();
            delta = "";
        } else if (event instanceof AgentEvent.TextDelta text) {
            kind = "text";
            at = null;
            delta = text.delta();
        } else if (event instanceof AgentEvent.ThinkingDelta thought) {
            kind = "thinking";
            at = null;
            delta = thought.delta();
        } else {
            if (event instanceof AgentEvent.ToolStarted
                    || event instanceof AgentEvent.ToolFinished
                    || event instanceof AgentEvent.ToolDiagnostic
                    || event instanceof AgentEvent.Phase
                    || event instanceof AgentEvent.TurnDone
                    || event instanceof AgentEvent.TurnCancelled
                    || event instanceof AgentEvent.LlmRequestCompleted
                    || event instanceof AgentEvent.SubagentCompleted
                    || event instanceof AgentEvent.SubagentInvocationChanged
                    || event instanceof AgentEvent.Error
                    || event instanceof AgentEvent.Notice
                    || (inline
                            && (event instanceof AgentEvent.ToolFilesChanged
                                    || event instanceof AgentEvent.Status
                                    || event instanceof AgentEvent.Pause))) {
                flush(actor);
            }
            return false;
        }
        if ("thinking".equals(kind) && !showThinking) {
            return true;
        }
        var value = pending.get(actor);
        if (value != null && !kind.equals(value.kind)) {
            flush(actor);
            value = null;
        }
        if (value == null) {
            if (pending.size() >= MAX_ACTORS) {
                flush(pending.keySet().iterator().next());
            }
            // A delta can be arbitrarily large. Retain its identity, not its payload.
            final var source = event instanceof AgentEvent.FeedbackStarted
                    ? event
                    : new AgentEvent.FeedbackStarted(
                            kind, 0, event.sessionId(), event.subagentId(), event.subagentName(), event.workdir());
            value = new Pending(source, kind, at, labels.apply(event, at));
            pending.put(actor, value);
        }
        for (var offset = 0; offset < delta.length(); ) {
            if (!inline
                    && !value.text.isEmpty()
                    && value.text.charAt(value.text.length() - 1) == '\n'
                    && delta.charAt(offset) == '\n') {
                value.text.append('\n');
                offset++;
                emit(value);
                continue;
            }
            final var paragraph = inline ? -1 : delta.indexOf("\n\n", offset);
            var end =
                    Math.min(paragraph < 0 ? delta.length() : paragraph + 2, offset + MAX_CHARS - value.text.length());
            if (end < delta.length()
                    && Character.isHighSurrogate(delta.charAt(end - 1))
                    && Character.isLowSurrogate(delta.charAt(end))) {
                end--;
            }
            value.text.append(delta, offset, end);
            final var atCapacity = end < delta.length() && value.text.length() >= MAX_CHARS - 1;
            offset = end;
            if (atCapacity
                    || value.text.length() == MAX_CHARS
                    || (!inline
                            && value.text.length() >= 2
                            && value.text.charAt(value.text.length() - 2) == '\n'
                            && value.text.charAt(value.text.length() - 1) == '\n')) {
                emit(value);
            }
        }
        return true;
    }

    /** Flushes currently available text without forgetting active child feedback metadata. */
    public void flushAvailable() {
        pending.values().forEach(this::emit);
    }

    public void flushAll() {
        flushAvailable();
        pending.clear();
    }

    public void flushSession(final String sessionId) {
        final var iterator = pending.entrySet().iterator();
        while (iterator.hasNext()) {
            final var entry = iterator.next();
            if (Objects.equals(sessionId, entry.getKey().sessionId())) {
                emit(entry.getValue());
                iterator.remove();
            }
        }
    }

    private void flush(final Actor actor) {
        final var value = pending.remove(actor);
        if (value != null) {
            emit(value);
        }
    }

    private void emit(final Pending value) {
        if (!value.text.isEmpty()) {
            output.accept(new Block(value.event, value.kind, value.at, value.label, value.text.toString()));
            value.text.setLength(0);
        }
    }

    public record Block(AgentEvent event, String kind, Long at, String label, String text) {}

    private record Actor(String sessionId, String id) {}

    private static final class Pending {
        private final AgentEvent event;
        private final String kind;
        private final Long at;
        private final String label;
        private final StringBuilder text = new StringBuilder();

        private Pending(final AgentEvent event, final String kind, final Long at, final String label) {
            this.event = event;
            this.kind = kind;
            this.at = at;
            this.label = label;
        }
    }
}
