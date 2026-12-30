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
package io.yupiik.ia.agent.web;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentEvent.Pause.Kind;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.DiffViewMode;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.SpeakerLabels;
import io.yupiik.ia.agent.core.shell.SubagentLifecycle;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Web {@link ShellFrontend}: every agent event (already routed to this session
 * by the shared {@code ShellRegistry}) is appended to the shared transcript and
 * forwarded to the SSE broker as a typed event. The status/usage/metrics are
 * also accumulated so the browser can render the status bar without re-deriving
 * them.
 */
public class WebShellFrontend implements ShellFrontend {
    private static final int ACP_TOOL_HISTORY_LIMIT = 128;
    private final String sessionId;
    private final SseBroker broker;
    private final ConversationTranscript transcript;
    private final JsonMapper mapper;
    private final SpeakerLabels speakerLabels;
    private final Function<String, String> sessionCreator;
    private final ReentrantLock eventLock = new ReentrantLock();
    private Supplier<String> acpProvider = () -> null;
    private Supplier<Map<String, Object>> acpControlState;
    private boolean turnRunning;
    // Guarded by eventLock, like live event publication and subscription registration/replay.
    private WebEventDto acpUsage;
    // Display-only ACP calls, in start order. No diagnostics, raw ACP payloads or file contents.
    private final Map<Long, AcpToolCall> acpTools = new LinkedHashMap<>();
    private final SubagentLifecycle subagentLifecycle = new SubagentLifecycle();
    // Guarded by eventLock.
    // A null key is the main turn; each child can independently start and clear a wait.
    private final Map<String, LiveWait> waits = new LinkedHashMap<>();
    private final Set<String> activeChildren = new HashSet<>();
    private boolean disposed;
    private volatile String subagentOutputMode = "rolling";

    public String subagentOutputMode() {
        return subagentOutputMode;
    }

    public void subagentOutputMode(final String mode) {
        subagentOutputMode = mode;
    }

    public WebShellFrontend(
            final String sessionId,
            final SseBroker broker,
            final ConversationTranscript transcript,
            final JsonMapper mapper) {
        this(sessionId, broker, transcript, mapper, null);
    }

    public WebShellFrontend(
            final String sessionId,
            final SseBroker broker,
            final ConversationTranscript transcript,
            final JsonMapper mapper,
            final SpeakerLabels speakerLabels) {
        this(sessionId, broker, transcript, mapper, speakerLabels, null);
    }

    public WebShellFrontend(
            final String sessionId,
            final SseBroker broker,
            final ConversationTranscript transcript,
            final JsonMapper mapper,
            final SpeakerLabels speakerLabels,
            final Function<String, String> sessionCreator) {
        this.sessionId = sessionId;
        this.broker = broker;
        this.transcript = transcript;
        this.mapper = mapper;
        this.speakerLabels = speakerLabels;
        this.sessionCreator = sessionCreator;
    }

    public String createSession() {
        if (sessionCreator == null) {
            throw new IllegalStateException("No web session creator configured");
        }
        return sessionCreator.apply(sessionId);
    }

    void acpProvider(final Supplier<String> acpProvider) {
        this.acpProvider = acpProvider;
    }

    void acpControlState(final Supplier<Map<String, Object>> state) {
        acpControlState = state;
    }

    private WebEventDto acpControlsEvent() {
        final var data = acpControlState == null ? null : acpControlState.get();
        return data == null ? null : new WebEventDto("acp-controls", sessionId, null, null, null, data);
    }

    WebEventDto acpUsage(final String provider) {
        eventLock.lock();
        try {
            return acpUsage != null && provider.equals(acpUsage.data().get("acpProvider")) ? acpUsage : null;
        } finally {
            eventLock.unlock();
        }
    }

    /** Seeds ordering at attachment only, before live routing. Client replay must never call this. */
    public void restoreSubagentInvocations(final List<AgentEvent.SubagentInvocationChanged> events) {
        for (final var event : events) {
            if (sessionId.equals(event.sessionId())) {
                subagentLifecycle.accept(event);
            }
        }
    }

    @Override
    public void onEvent(final AgentEvent event) {
        eventLock.lock();
        try {
            onEventLocked(event);
        } finally {
            eventLock.unlock();
        }
    }

    private void onEventLocked(final AgentEvent event) {
        if (disposed || !subagentLifecycle.accept(event)) {
            return;
        }
        if (event instanceof AgentEvent.AcpControlsChanged) {
            if (acpUsage != null
                    && !Objects.equals(acpProvider.get(), acpUsage.data().get("acpProvider"))) {
                acpUsage = null;
            }
            publishAcpControls();
            return;
        }
        if (event instanceof AgentEvent.Pause pause) {
            publishPause(pause);
            return;
        }

        switch (event) {
            case AgentEvent.SubagentStarted started -> activeChildren.add(started.subagentId());
            case AgentEvent.SubagentInvocationChanged changed -> {
                switch (changed.invocationState()) {
                    case RUNNING, CONTINUING -> activeChildren.add(changed.subagentId());
                    default -> finishChild(changed.subagentId());
                }
            }
            case AgentEvent.SubagentCompleted completed -> finishChild(completed.subagentId());
            case AgentEvent.TurnDone _, AgentEvent.Error _ -> clearWait(event.subagentId());
            case AgentEvent.TurnCancelled _ -> {
                if (event.subagentId() == null) {
                    clearWaits();
                } else {
                    clearWait(event.subagentId());
                }
            }
            default -> {
                // Other progress events do not end a wait; RETRY/THROTTLE may outlast their planned delays.
            }
        }
        final var provider = acpProvider.get();
        if (provider != null && event.subagentId() == null) {
            switch (event) {
                case AgentEvent.ToolStarted started -> {
                    transcript.onEvent(started);
                    final var dto = acpToolEvent(started, provider);
                    acpTools.put(started.ordinal(), new AcpToolCall(dto, null));
                    if (acpTools.size() > ACP_TOOL_HISTORY_LIMIT) {
                        final var oldest = acpTools.keySet().iterator();
                        oldest.next();
                        oldest.remove();
                    }
                    broker.pushAgentEvent(sessionId, dto);
                    return;
                }
                case AgentEvent.ToolFinished finished -> {
                    transcript.onEvent(finished);
                    final var dto = acpToolEvent(finished, provider);
                    // A late finish of an evicted call still goes to live tabs, but cannot reinsert it.
                    acpTools.computeIfPresent(finished.ordinal(), (_, tool) -> new AcpToolCall(tool.start(), dto));
                    broker.pushAgentEvent(sessionId, dto);
                    return;
                }
                case AgentEvent.ToolFilesChanged changed -> {
                    broker.pushAgentEvent(sessionId, acpToolEvent(changed, provider));
                    return;
                }
                default -> {
                    // Other events follow the normal event routing below.
                }
            }
        }
        if (event instanceof AgentEvent.TitleChanged
                || event instanceof AgentEvent.ToolDiagnostic
                || event instanceof AgentEvent.ToolFilesChanged) {
            // Live display only: never fold private diagnostics or file content into a transcript.
            broker.pushAgentEvent(sessionId, event);
            return;
        }
        if (provider != null
                && event instanceof AgentEvent.UsageUpdated usage
                && usage.subagentId() == null
                && usage.model() != null) {
            // A parked native quota fetch can complete after the switch to ACP.
            return;
        }
        transcript.onEvent(event);
        if (event instanceof AgentEvent.FeedbackStarted started) {
            final var data =
                    new LinkedHashMap<String, Object>(WebEventDto.of(event).data());
            data.put("speakerLabel", transcript.feedbackLabel(null, false, started.startedAt()));
            broker.broadcast(
                    sessionId,
                    AGENT_EVENT
                            + json(new WebEventDto(
                                    "feedback-started",
                                    sessionId,
                                    event.subagentId(),
                                    event.subagentName(),
                                    started.kind(),
                                    data))
                            + AGENT_END);
        } else if (event instanceof AgentEvent.UserIntegrated integrated) {
            final var data =
                    new LinkedHashMap<String, Object>(WebEventDto.of(event).data());
            data.put("speakerLabel", transcript.feedbackLabel(integrated.identity(), true, integrated.occurredAt()));
            broker.broadcast(
                    sessionId,
                    AGENT_EVENT
                            + json(new WebEventDto(
                                    "user-integrated",
                                    sessionId,
                                    event.subagentId(),
                                    event.subagentName(),
                                    integrated.text(),
                                    data))
                            + AGENT_END);
        } else if (event.subagentId() == null
                && (event instanceof AgentEvent.UsageUpdated || event instanceof AgentEvent.TextDelta)
                && provider != null) {
            final var dto = WebEventDto.of(event);
            final var data = new LinkedHashMap<String, Object>(dto.data() == null ? Map.of() : dto.data());
            if (event instanceof AgentEvent.UsageUpdated) {
                data.put("acpProvider", provider);
            } else {
                data.put(
                        "speakerLabel",
                        speakerLabels == null ? provider + " [ACP]" : transcript.feedbackLabel(null, false, null));
            }
            final var acpEvent = new WebEventDto(dto.type(), sessionId, null, null, dto.message(), data);
            if (event instanceof AgentEvent.UsageUpdated) {
                acpUsage = acpEvent;
            }
            broker.pushAgentEvent(sessionId, acpEvent);
        } else if (event instanceof AgentEvent.SubagentInvocationChanged
                || event instanceof AgentEvent.SubagentCompleted
                || event instanceof AgentEvent.SubagentStarted) {
            broker.broadcast(
                    sessionId, AGENT_EVENT + json(WebEventDto.withSpeakerLabels(event, speakerLabels)) + AGENT_END);
        } else {
            broker.pushAgentEvent(sessionId, event);
        }
    }

    private WebEventDto acpToolEvent(final AgentEvent event, final String provider) {
        final var dto = broker.agentEvent(sessionId, event);
        final var data = new LinkedHashMap<>(dto.data());
        data.put("acpProvider", provider);
        return new WebEventDto(dto.type(), dto.sessionId(), null, null, dto.message(), data);
    }

    private void publishAcpControls() {
        final var controls = acpControlsEvent();
        if (controls != null) {
            broker.pushAgentEvent(sessionId, controls);
        }
    }

    void onChildEvent(final AgentEvent event) {
        eventLock.lock();
        try {
            if (disposed || !activeChildren.contains(event.subagentId())) {
                return;
            }
            if (event instanceof AgentEvent.Pause pause) {
                publishPause(pause);
                return;
            }
            if (event instanceof AgentEvent.TurnDone
                    || event instanceof AgentEvent.TurnCancelled
                    || event instanceof AgentEvent.Error) {
                clearWait(event.subagentId());
            } else if (!(event instanceof AgentEvent.FeedbackStarted
                    || event instanceof AgentEvent.TextDelta
                    || event instanceof AgentEvent.TextReset
                    || event instanceof AgentEvent.ThinkingDelta
                    || event instanceof AgentEvent.ToolStarted
                    || event instanceof AgentEvent.ToolStream
                    || event instanceof AgentEvent.ToolDiagnostic
                    || event instanceof AgentEvent.ToolFinished
                    || event instanceof AgentEvent.ToolFilesChanged
                    || event instanceof AgentEvent.Notice
                    || event instanceof AgentEvent.Status)) {
                return;
            }
            broker.pushChildEvent(sessionId, event);
        } finally {
            eventLock.unlock();
        }
    }

    private void publishPause(final AgentEvent.Pause pause) {
        final var dto = broker.agentEvent(sessionId, pause);
        switch (pause.kind()) {
            case ADMISSION, RESPONSE, RETRY, THROTTLE -> waits.put(pause.subagentId(), new LiveWait(pause.kind(), dto));
            case CLEAR -> waits.remove(pause.subagentId());
            case LIMIT -> {
                // LIMIT is informational: it neither replaces a wait nor survives reconnect.
            }
        }
        broker.pushAgentEvent(sessionId, dto);
    }

    void subscribe(final SseBroker.SseSubscription subscription, final Consumer<List<WebEventDto>> seedSnapshot) {
        eventLock.lock();
        try {
            // Seed and register under the event publication lock: a finish is either in the
            // snapshot or delivered live, including when its start is in the snapshot.
            final var tools = new ArrayList<WebEventDto>(acpTools.size() * 2);
            for (final var tool : acpTools.values()) {
                tools.add(tool.start());
                if (tool.finish() != null) {
                    tools.add(tool.finish());
                }
            }
            seedSnapshot.accept(tools);
            broker.subscribe(sessionId, subscription);
            final var controls = acpControlsEvent();
            if (controls != null) {
                // Read the current controls after registering, in the same order as live updates.
                subscription.push(broker.agentFrame(controls));
                subscription.push(broker.agentFrame(
                        new WebEventDto("status", sessionId, null, null, null, Map.of("busy", turnRunning))));
            }
            if (acpUsage != null
                    && Objects.equals(acpProvider.get(), acpUsage.data().get("acpProvider"))) {
                // Close the gap between taking the snapshot and registering for live peer updates.
                subscription.push(broker.agentFrame(acpUsage));
            }
            // Enqueue under the same lock as live updates so an old wait cannot follow a live CLEAR.
            waits.values().forEach(wait -> subscription.push(broker.agentFrame(wait.event())));
        } finally {
            eventLock.unlock();
        }
    }

    boolean hasActiveChildren() {
        eventLock.lock();
        try {
            return !activeChildren.isEmpty();
        } finally {
            eventLock.unlock();
        }
    }

    String waitMessage() {
        eventLock.lock();
        try {
            // Prefer admission/backoff over response latency, including when a child is queued.
            var wait = waits.get(null);
            for (final var candidate : waits.values()) {
                if (wait == null || (wait.kind() == Kind.RESPONSE && candidate.kind() != Kind.RESPONSE)) {
                    wait = candidate;
                }
            }
            if (wait == null) {
                return null;
            }
            // Never expose provider diagnostics, child names, prompts or tool arguments in the activity feed.
            return switch (wait.kind()) {
                case ADMISSION -> "Waiting for a provider slot";
                case RESPONSE -> "Waiting for provider response";
                case RETRY -> "Waiting to retry";
                case THROTTLE -> "Waiting for provider rate limit";
                case CLEAR, LIMIT -> throw new IllegalStateException("Not a live wait: " + wait.kind());
            };
        } finally {
            eventLock.unlock();
        }
    }

    private void finishChild(final String childId) {
        activeChildren.remove(childId);
        clearWait(childId);
    }

    private void clearWait(final String childId) {
        final var wait = waits.remove(childId);
        if (wait != null) {
            broker.pushAgentEvent(
                    sessionId,
                    new WebEventDto(
                            "pause",
                            wait.event().sessionId(),
                            childId,
                            wait.event().subagentName(),
                            null,
                            WebEventDto.pauseData(Kind.CLEAR, 0)));
        }
    }

    void clearWaits() {
        eventLock.lock();
        try {
            // ArrayList (rather than List.copyOf) permits the null key of the main turn.
            new ArrayList<>(waits.keySet()).forEach(this::clearWait);
        } finally {
            eventLock.unlock();
        }
    }

    @Override
    public void disposeSession(final String id) {
        eventLock.lock();
        try {
            if (sessionId.equals(id) && !disposed) {
                disposed = true;
                acpTools.clear();
                clearWaits();
                activeChildren.clear();
            }
        } finally {
            eventLock.unlock();
        }
    }

    private record LiveWait(Kind kind, WebEventDto event) {}

    private record AcpToolCall(WebEventDto start, WebEventDto finish) {}

    private static final String AGENT_EVENT = "event: agent\ndata: ";
    private static final String AGENT_END = "\n\n";

    @Override
    public void status(final String message) {
        broadcastStatus(message, null);
    }

    /**
     * Turn start: the browser must leave the "ready" state and reveal the pause/stop control.
     * Emitted as a {@code status} frame carrying {@code busy: true}; the frontend {@code foldStatus}
     * reads that field to drive the status bar and the Stop button (which otherwise would stay hidden,
     * because the plain AgentLoop {@code Status} events carry no busy flag).
     */
    @Override
    public void beginTurn() {
        eventLock.lock();
        try {
            if (!disposed) {
                turnRunning = true;
                broker.pushAgentEvent(
                        sessionId, new WebEventDto("status", sessionId, null, null, "working", Map.of("busy", true)));
            }
        } finally {
            eventLock.unlock();
        }
    }

    /** Turn end: reset the busy flag so the status bar returns to "ready" (also covers resume/cancel). */
    @Override
    public void endTurn() {
        eventLock.lock();
        try {
            if (!disposed) {
                turnRunning = false;
                clearWait(null);
                // available_commands_update can arrive as part of the turn without an option change.
                if (acpProvider.get() != null) {
                    publishAcpControls();
                }
                broker.pushAgentEvent(
                        sessionId, new WebEventDto("status", sessionId, null, null, "ready", Map.of("busy", false)));
            }
        } finally {
            eventLock.unlock();
        }
    }

    /**
     * Live activity label ("thinking... (Ns)", "calling <command>", ...): transient progress that must
     * not reset the busy flag, so the message is broadcast with an explicit {@code busy} value only when
     * this frontend is the one driving it (it always is, for the web).
     */
    @Override
    public void activity(final String label) {
        broadcastStatus(label, Boolean.TRUE);
    }

    /** Silence the activity indicator without ending the turn's busy state semantics. */
    @Override
    public void idle() {
        broadcastStatus(null, Boolean.FALSE);
    }

    private void broadcastStatus(final String message, final Boolean busy) {
        // a status label is transient progress: droppable when a slow tab's queue overflows, the
        // next status frame supersedes it and the turn's busy flag is re-derivable from the events.
        broker.broadcastDroppable(
                sessionId,
                AGENT_EVENT
                        + json(new WebEventDto(
                                "status",
                                sessionId,
                                null,
                                null,
                                message,
                                busy == null ? Map.of() : Map.of("busy", busy)))
                        + AGENT_END);
    }

    @Override
    public void notice(final AgentEvent.Notice.Level level, final String message) {
        final var data = new LinkedHashMap<String, Object>();
        data.put("level", level == null ? "INFO" : level.name());
        final var provider = acpProvider.get();
        if (provider != null) {
            data.put("acpProvider", provider);
        }
        broker.broadcast(
                sessionId,
                AGENT_EVENT + json(new WebEventDto("notice", sessionId, null, null, message, data)) + AGENT_END);
    }

    @Override
    public void transcript(final String markdown) {
        transcript.appendTranscript(markdown);
        broker.broadcast(
                sessionId,
                AGENT_EVENT
                        + json(new WebEventDto("transcript", sessionId, null, null, markdown, Map.of()))
                        + AGENT_END);
    }

    @Override
    public void error(final String message) {
        broker.broadcast(
                sessionId,
                AGENT_EVENT + json(new WebEventDto("error", sessionId, null, null, message, Map.of())) + AGENT_END);
    }

    @Override
    public void showThinking(final boolean value) {
        broker.broadcast(
                sessionId,
                AGENT_EVENT
                        + json(new WebEventDto("settings", sessionId, null, null, null, Map.of("showThinking", value)))
                        + AGENT_END);
    }

    @Override
    public void showToolOutput(final ToolOutputVisibility value) {
        broker.broadcast(
                sessionId,
                AGENT_EVENT
                        + json(new WebEventDto(
                                "settings",
                                sessionId,
                                null,
                                null,
                                null,
                                Map.of(
                                        "showToolOutput",
                                        value == null
                                                ? "collapsed"
                                                : value.name().toLowerCase())))
                        + AGENT_END);
    }

    @Override
    public void diffViewMode(final DiffViewMode value) {
        settings(Map.of("diffViewMode", (value == null ? DiffViewMode.AUTO : value).value()));
    }

    public void settings(final Map<String, Object> values) {
        broker.broadcast(
                sessionId,
                AGENT_EVENT + json(new WebEventDto("settings", sessionId, null, null, null, values)) + AGENT_END);
    }

    @Override
    public boolean supportsHtmlPreview() {
        return true;
    }

    @Override
    public void renderHtmlPreview(final Path file, final String html) {
        command("opendiff", Map.of("html", html, "path", file.toString()));
    }

    public void command(final String name, final Map<String, Object> values) {
        final var data = new LinkedHashMap<String, Object>(values);
        data.put("command", name);
        broker.broadcast(
                sessionId,
                AGENT_EVENT + json(new WebEventDto("web-command", sessionId, null, null, null, data)) + AGENT_END);
    }

    @Override
    public void clear() {
        eventLock.lock();
        try {
            acpTools.clear();
            command("clear", Map.of());
        } finally {
            eventLock.unlock();
        }
    }

    private String json(final WebEventDto dto) {
        return mapper.toString(dto);
    }
}
