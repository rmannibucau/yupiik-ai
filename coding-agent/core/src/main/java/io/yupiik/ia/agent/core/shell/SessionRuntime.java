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

import io.yupiik.ia.agent.core.acp.AcpControls;
import io.yupiik.ia.agent.core.acp.AcpDelegate;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.agent.SubagentBudget;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.context.ContextCompression;
import io.yupiik.ia.agent.core.context.ContextManager;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.MemoryProductionPolicy;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.question.UserFeedbackService;
import io.yupiik.ia.agent.core.runtime.StatusReporter;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.session.SessionMetadata;
import io.yupiik.ia.agent.core.todo.TodoStore;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Everything a single session (one TUI tab, the CLI session, a sub-agent) owns:
 * its permission state, feedback gate, usage accounting, todo list, status
 * reporter and agent loop.
 *
 * <p>Instances are created with {@code new} (typically by
 * {@link SessionRuntimeFactory}) and passed by reference - never fetched from a
 * thread-local - so concurrent tabs keep independent state while the process
 * scoped services (chat client, providers, tool registry, session store) stay
 * shared on purpose: they own the single LLM concurrency/rate-limit budget.</p>
 */
public final class SessionRuntime {
    private static final Logger LOGGER = Logger.getLogger(SessionRuntime.class.getName());

    private final AgentLoop loop;
    private final Path workdir;
    private final PermissionService permissions;
    private final UserFeedbackService feedback;
    private final UsageTracker usage;
    private final TodoStore todos;
    private final StatusReporter status;
    private final ContextManager contextManager;
    private final SystemPromptBuilder systemPromptBuilder;
    // the per-session memory-production flag holder + the session id it is keyed by, wired by the
    // SessionRuntimeFactory so a closed session releases its entry (no leak in the singleton)
    private final MemoryProductionPolicy memoryProductionPolicy;
    private final String memoryProductionKey;
    private final SecretRedactor secretRedactor;
    private final ChatClient chatClient;
    private final EventSender events;
    private final Lock routingLock = new ReentrantLock();
    private final Map<String, AcpDelegate> acpDelegates = new HashMap<>();
    private volatile String acpProviderId;
    private boolean selectingProvider;
    private boolean turnAdmitted;

    public SessionRuntime(
            final AgentLoop loop,
            final PermissionService permissions,
            final UserFeedbackService feedback,
            final UsageTracker usage,
            final TodoStore todos,
            final StatusReporter status,
            final ContextManager contextManager,
            final SystemPromptBuilder systemPromptBuilder,
            final Path workdir,
            final Sandbox sandbox) {
        this(
                loop,
                permissions,
                feedback,
                usage,
                todos,
                status,
                contextManager,
                systemPromptBuilder,
                null,
                null,
                workdir,
                sandbox);
    }

    SessionRuntime(
            final AgentLoop loop,
            final PermissionService permissions,
            final UserFeedbackService feedback,
            final UsageTracker usage,
            final TodoStore todos,
            final StatusReporter status,
            final ContextManager contextManager,
            final SystemPromptBuilder systemPromptBuilder,
            final MemoryProductionPolicy memoryProductionPolicy,
            final String memoryProductionKey,
            final Path workdir,
            final Sandbox sandbox) {
        this(
                loop,
                permissions,
                feedback,
                usage,
                todos,
                status,
                contextManager,
                systemPromptBuilder,
                memoryProductionPolicy,
                memoryProductionKey,
                workdir,
                sandbox,
                null);
    }

    SessionRuntime(
            final AgentLoop loop,
            final PermissionService permissions,
            final UserFeedbackService feedback,
            final UsageTracker usage,
            final TodoStore todos,
            final StatusReporter status,
            final ContextManager contextManager,
            final SystemPromptBuilder systemPromptBuilder,
            final MemoryProductionPolicy memoryProductionPolicy,
            final String memoryProductionKey,
            final Path workdir,
            final Sandbox sandbox,
            final SecretRedactor secretRedactor) {
        this(
                loop,
                permissions,
                feedback,
                usage,
                todos,
                status,
                contextManager,
                systemPromptBuilder,
                memoryProductionPolicy,
                memoryProductionKey,
                workdir,
                sandbox,
                secretRedactor,
                null,
                null);
    }

    SessionRuntime(
            final AgentLoop loop,
            final PermissionService permissions,
            final UserFeedbackService feedback,
            final UsageTracker usage,
            final TodoStore todos,
            final StatusReporter status,
            final ContextManager contextManager,
            final SystemPromptBuilder systemPromptBuilder,
            final MemoryProductionPolicy memoryProductionPolicy,
            final String memoryProductionKey,
            final Path workdir,
            final Sandbox sandbox,
            final SecretRedactor secretRedactor,
            final ChatClient chatClient,
            final EventSender events) {
        this.workdir = Objects.requireNonNull(workdir, "workdir");
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.loop = loop;
        this.permissions = permissions;
        permissions.setAgentModeChangeListener(sandbox::revoke);
        permissions.setPermissionModeChangeListener(sandbox::revoke);
        this.feedback = feedback;
        this.usage = usage;
        this.todos = todos;
        this.status = status;
        this.contextManager = contextManager;
        this.systemPromptBuilder = systemPromptBuilder;
        this.memoryProductionPolicy = memoryProductionPolicy;
        this.memoryProductionKey = memoryProductionKey;
        this.secretRedactor = secretRedactor;
        this.chatClient = chatClient;
        this.events = events;
    }

    private final Sandbox sandbox;
    private final AtomicBoolean closed = new AtomicBoolean();

    public Sandbox sandbox() {
        return sandbox;
    }

    public Path workdir() {
        return workdir;
    }

    /** The stable local session ID used for session-scoped events. */
    public String sessionId() {
        return memoryProductionKey;
    }

    /** Redacts display-only file content before it crosses the terminal boundary. */
    public String redactForDisplay(final String text, final String sessionId) {
        if (secretRedactor == null || text == null) {
            return text;
        }
        try {
            return secretRedactor.redact(text, sessionId);
        } catch (final RuntimeException unavailable) {
            return "(redacted content unavailable)";
        }
    }

    /** Session setup instructions and extra context roots; does not widen this runtime's permission ceiling. */
    public void configureSessionContext(final List<Path> directories, final SessionMetadata.Instructions instructions) {
        if (systemPromptBuilder == null) {
            if (!directories.isEmpty() || instructions != null) {
                throw new IllegalArgumentException("Session context is unavailable");
            }
            return;
        }
        systemPromptBuilder.attach(chatSettings());
        systemPromptBuilder.configureSessionContext(directories, instructions);
    }

    /** The session's own agent loop (turn execution, per-turn metrics). */
    public AgentLoop loop() {
        return loop;
    }

    /** The session's permission state: mode and approval gate. */
    public PermissionService permissions() {
        return permissions;
    }

    /** The session's feedback gate, rendering its questions in its own tab. */
    public UserFeedbackService feedback() {
        return feedback;
    }

    /** The session's own cached quota snapshot; does not trigger a provider refresh. */
    public AgentEvent.UsageUpdated.Quota quotaSnapshot() {
        final var delegate = acpDelegate();
        if (delegate != null) {
            return Objects.requireNonNullElse(delegate.quota(), AgentEvent.UsageUpdated.Quota.NONE);
        }
        return isClosed() || acpSelected() ? AgentEvent.UsageUpdated.Quota.NONE : loop.cachedQuotaSnapshot();
    }

    /** The session's usage accounting (context anchor, token counters). */
    public UsageTracker usage() {
        return usage;
    }

    /** The session's todo list, persisted under its own key. */
    public TodoStore todos() {
        return todos;
    }

    /** The session's status reporter (optimization notices, indexing progress). */
    public StatusReporter status() {
        return status;
    }

    /** The session's context manager (compaction, context budget). */
    public ContextManager contextManager() {
        return contextManager;
    }

    /** The session's shared context-compression ref source (live refs) for seam-scrub render surfaces. */
    public ContextCompression compression() {
        return loop.compression();
    }

    /** The session's system prompt builder (reflects this session's mode and todos). */
    public SystemPromptBuilder systemPromptBuilder() {
        return systemPromptBuilder;
    }

    /** The session's per-tab provider/model selection (owned by the agent loop). */
    public ChatSettings chatSettings() {
        return loop.chatSettings();
    }

    /** The next turn's destination, independent of the parked native model selection. */
    public String effectiveProviderId() {
        final var selected = acpProviderId;
        if (selected != null) {
            return selected;
        }
        final var settings = chatSettings();
        return chatClient == null
                ? (settings == null || settings.providerId() == null ? "default" : settings.providerId())
                : chatClient.providerId(settings);
    }

    public boolean acpSelected() {
        return acpProviderId != null;
    }

    /** The active delegate, if any. Inactive delegates are kept alive by this runtime. */
    public AcpDelegate acpDelegate() {
        routingLock.lock();
        try {
            return acpDelegates.get(acpProviderId);
        } finally {
            routingLock.unlock();
        }
    }

    /** Selected peer's live controls or advisory preview. Reading a snapshot does not start a peer. */
    public AcpControls acpControls() {
        routingLock.lock();
        try {
            final var delegate = acpDelegates.get(acpProviderId);
            return isClosed() || delegate == null ? AcpControls.empty() : delegate.controls();
        } finally {
            routingLock.unlock();
        }
    }

    public void setAcpOption(final String id, final String value) {
        setAcpOption(acpDelegate(), id, value);
    }

    /** Reject an explicit choice made against a route which is no longer selected. */
    public void setAcpOption(final AcpDelegate expected, final String id, final String value) {
        routingLock.lock();
        try {
            if (!canSelectProvider()) {
                throw new IllegalStateException(isClosed() ? "Session is closed" : "Session is busy");
            }
            if (expected == null || acpDelegates.get(acpProviderId) != expected) {
                throw new IllegalStateException("The ACP provider is not selected or has changed.");
            }
            // Reserve the route, but do not hold this lock while awaiting a peer response.
            selectingProvider = true;
        } finally {
            routingLock.unlock();
        }
        try {
            expected.setOption(id, value);
        } finally {
            routingLock.lock();
            try {
                selectingProvider = false;
            } finally {
                routingLock.unlock();
            }
        }
    }

    /** Invalidates the selected route's controls snapshot after a preview or live update. */
    public void acpControlsChanged(final AcpDelegate source) {
        if (source != null && acpDelegate() == source) {
            publishAcpControlsChanged();
        }
    }

    private void publishAcpControlsChanged() {
        try {
            publish(new AgentEvent.AcpControlsChanged(sessionId(), workdir()));
        } catch (final RuntimeException failure) {
            LOGGER.warning("Failed to refresh the ACP controls display");
        }
    }

    /** Publishes a session-scoped delegate event through the same bus as native events. */
    public void publish(final AgentEvent event) {
        if (!isClosed() && events != null) {
            events.emit(event);
        }
    }

    /** The factory only constructs a local delegate; it must not acquire a process or do I/O. */
    public boolean selectAcpProvider(
            final String id, final Supplier<AcpDelegate> factory, final BooleanSupplier cancelled) {
        final AcpDelegate selected;
        routingLock.lock();
        try {
            if (!canSelectProvider() || cancelled.getAsBoolean()) {
                return false;
            }
            selected = acpDelegates.computeIfAbsent(id, ignored -> Objects.requireNonNull(factory.get()));
            if (id.equals(acpProviderId)) {
                return true;
            }
            final var previous = acpDelegates.get(acpProviderId);
            if (previous != null) {
                previous.clearOptionsPreview();
            }
            acpProviderId = id;
            selectingProvider = true;
        } finally {
            routingLock.unlock();
        }
        try {
            publishAcpControlsChanged();
            refreshUsage();
            return true;
        } catch (final RuntimeException failure) {
            // The route is already committed and an observer cannot veto it after the fact.
            LOGGER.log(Level.WARNING, "Failed to refresh the ACP usage display");
            return true;
        } finally {
            routingLock.lock();
            try {
                if (!isClosed()) {
                    selected.startOptionsPreview();
                }
            } finally {
                selectingProvider = false;
                routingLock.unlock();
            }
        }
    }

    /** Reserve the route across native model-switch hooks without holding the routing lock. */
    public boolean selectNativeProvider(final BooleanSupplier update, final BooleanSupplier cancelled) {
        routingLock.lock();
        try {
            if (!canSelectProvider() || cancelled.getAsBoolean()) {
                return false;
            }
            selectingProvider = true;
        } finally {
            routingLock.unlock();
        }
        try {
            if (!update.getAsBoolean()) {
                return false;
            }
            final boolean wasAcp;
            routingLock.lock();
            try {
                if (isClosed()) {
                    return false;
                }
                wasAcp = acpProviderId != null;
                if (wasAcp) {
                    acpDelegates.get(acpProviderId).clearOptionsPreview();
                }
                acpProviderId = null;
            } finally {
                routingLock.unlock();
            }
            if (wasAcp) {
                publishAcpControlsChanged();
            }
            return true;
        } finally {
            routingLock.lock();
            try {
                selectingProvider = false;
            } finally {
                routingLock.unlock();
            }
        }
    }

    private boolean canSelectProvider() {
        return !isClosed() && !selectingProvider && !turnAdmitted;
    }

    /** Holds the target stable from submit through any queue drain, including frontend callbacks. */
    TurnAdmission admitTurn() {
        routingLock.lock();
        try {
            if (!canSelectProvider()) {
                throw new IllegalStateException(isClosed() ? "Session is closed" : "Session is busy");
            }
            turnAdmitted = true;
            return new TurnAdmission(acpDelegates.get(acpProviderId));
        } finally {
            routingLock.unlock();
        }
    }

    final class TurnAdmission implements AutoCloseable {
        private final AcpDelegate delegate;
        private boolean released;

        private TurnAdmission(final AcpDelegate delegate) {
            this.delegate = delegate;
        }

        AcpDelegate delegate() {
            return delegate;
        }

        @Override
        public void close() {
            routingLock.lock();
            try {
                if (!released) {
                    released = true;
                    turnAdmitted = false;
                }
            } finally {
                routingLock.unlock();
            }
        }
    }

    /**
     * The session's sub-agent admission budget (the {@code yca.subagents.maxConcurrent} per-session
     * cap), owned by the agent loop. Null for loops that cannot spawn children (sub-agent child
     * loops, standalone/btw contexts).
     */
    public SubagentBudget subagentBudget() {
        return loop.subagentBudget();
    }

    /** Applies a new session selection (mid-turn changes take effect from the next round/tool call). */
    public void updateChatSettings(final ChatSettings value) {
        if (systemPromptBuilder != null) {
            systemPromptBuilder.validateChatSettings(value);
        }
        loop.updateChatSettings(value);
    }

    /** Cancellable selection; admission and close checks are owned by the loop, after its hooks. */
    public boolean updateChatSettings(final ChatSettings value, final BooleanSupplier cancelled) {
        if (systemPromptBuilder != null) {
            systemPromptBuilder.validateChatSettings(value);
        }
        return loop.updateChatSettings(value, cancelled);
    }

    /** Applies a source session selection to this fresh runtime and returns any feedback for the frontend. */
    public String inheritChatSettings(final ChatSettings source, final ChatClient chatClient) {
        if (source == null || ChatSettings.EMPTY.equals(source)) {
            return null;
        }
        final var rejection = new StringBuilder();
        try {
            if (systemPromptBuilder != null) {
                systemPromptBuilder.validateChatSettings(source);
            }
            if (loop.updateChatSettings(source, () -> false, rejection::append)) {
                return null;
            }
        } catch (final RuntimeException e) {
            final var reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (source.equals(chatSettings())) {
                // A notification or quota refresh can fail after commit; the route was still inherited.
                return "Inherited model selection, but could not finish setup: " + reason;
            }
            rejection.append(reason);
        }
        return "Could not inherit model selection: "
                + (rejection.isEmpty() ? "selection was not applied" : rejection)
                + ". Using the default provider/model: " + chatClient.providerId(ChatSettings.EMPTY)
                + " / " + chatClient.model(ChatSettings.EMPTY) + ".";
    }

    /** Pushes the active route's usage to the TUI/web, even before its first turn. */
    public void refreshUsage() {
        final var delegate = acpDelegate();
        if (delegate != null) {
            delegate.refreshUsage();
        } else if (!acpSelected()) {
            loop.refreshUsage();
        }
    }

    /** Whether this runtime has begun closing, including while its teardown is still in progress. */
    public boolean isClosed() {
        return closed.get();
    }

    /** Releases the session: fires the {@code yca.hooks.SessionEnded} hook once (idempotent like the loop). */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            // Revoke task egress/processes before loop cleanup can block or run close observers.
            if (sandbox.taskPolicy() != null) {
                sandbox.revoke();
            }
            closeAcpDelegates();
            permissions.subagentRoutes().close();
            loop.close();
        } finally {
            try {
                sandbox.close();
            } finally {
                if (secretRedactor != null) {
                    secretRedactor.closeSession(memoryProductionKey);
                }
                // Release the per-session flag even if loop or sandbox cleanup fails.
                if (memoryProductionPolicy != null && memoryProductionKey != null && !memoryProductionKey.isBlank()) {
                    memoryProductionPolicy.clear(memoryProductionKey);
                }
            }
        }
    }

    private void closeAcpDelegates() {
        final List<AcpDelegate> parked;
        routingLock.lock();
        try {
            parked = List.copyOf(acpDelegates.values());
            acpDelegates.clear();
            acpProviderId = null;
        } finally {
            routingLock.unlock();
        }
        for (final var delegate : parked) {
            try {
                delegate.close();
            } catch (final Exception failure) {
                LOGGER.warning("Failed to close an ACP session binding");
            }
        }
    }
}
