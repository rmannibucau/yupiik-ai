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
package io.yupiik.ia.agent.core.agent;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.codegraph.StructuralCodeGraph;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.PermissionMode;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.CompactionCoordinator;
import io.yupiik.ia.agent.core.context.ContextManager;
import io.yupiik.ia.agent.core.context.ContextView;
import io.yupiik.ia.agent.core.context.ContextWindowCache;
import io.yupiik.ia.agent.core.context.SubagentUsageTracker;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.runtime.StatusReporter;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionInvocationEvidence;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.session.SubagentInvocationHistory;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.snapshot.SnapshotStore;
import io.yupiik.ia.agent.core.todo.InMemoryTodoStore;
import io.yupiik.ia.agent.core.todo.TodoStore;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.usage.QuotaSnapshotStore;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class SubagentRunner {
    private final SkillLocator skillLocator;

    private final SubagentDeliveryBus deliveryBus;
    private final List<SubagentSessionHook> sessionHooks;
    protected final ChatClient chatClient;
    protected final ToolRegistry toolRegistry;
    protected final ToolExecutionService toolExecutionService;
    protected final CodingAgentConfiguration configuration;
    protected final ContextWindowCache contextWindowCache;
    protected final MemoryStore memoryStore;
    protected final Emitter emitter;
    protected final JsonMapper mapper;
    protected final StructuralCodeGraph structuralCodeGraph;
    protected final ProviderManager providerManager;
    protected final AgentModelResolver agentModelResolver;
    protected final AgentProvider agentProvider;
    protected final TodoPromptResolver todoPromptResolver;
    protected final MavenRepositoryKnowledgeService mavenRepositoryKnowledge;
    protected final Clock clock;
    protected final PrecisionDurationMarkerProvider precisionDurationMarker;
    protected final BackoffSleeper backoffSleeper;
    protected final ExecutorService executor;
    protected final SubagentRegistry subagentRegistry;
    protected final SecretRedactor secretRedactor;
    protected final QuotaSnapshotStore quotaStore;

    public SubagentRunner(
            final SkillLocator skillLocator,
            final SubagentDeliveryBus deliveryBus,
            final List<SubagentSessionHook> sessionHooks,
            final ChatClient chatClient,
            final ToolRegistry toolRegistry,
            final ToolExecutionService toolExecutionService,
            final CodingAgentConfiguration configuration,
            final ContextWindowCache contextWindowCache,
            final MemoryStore memoryStore,
            final Emitter emitter,
            final JsonMapper mapper,
            final StructuralCodeGraph structuralCodeGraph,
            final ProviderManager providerManager,
            final AgentModelResolver agentModelResolver,
            final AgentProvider agentProvider,
            final TodoPromptResolver todoPromptResolver,
            final MavenRepositoryKnowledgeService mavenRepositoryKnowledge,
            final Clock clock,
            final ExecutorService executor,
            final SubagentRegistry subagentRegistry,
            final PrecisionDurationMarkerProvider precisionDurationMarker,
            final BackoffSleeper backoffSleeper,
            final SecretRedactor secretRedactor,
            final QuotaSnapshotStore quotaStore) {
        this.skillLocator = skillLocator;
        this.deliveryBus = Objects.requireNonNull(deliveryBus, "deliveryBus");
        this.sessionHooks = List.copyOf(sessionHooks);
        this.chatClient = chatClient;
        this.toolRegistry = toolRegistry;
        this.toolExecutionService = toolExecutionService;
        this.configuration = configuration;
        this.contextWindowCache = contextWindowCache;
        this.memoryStore = memoryStore;
        this.emitter = emitter;
        this.mapper = mapper;
        this.structuralCodeGraph = structuralCodeGraph;
        this.providerManager = providerManager;
        this.agentModelResolver = agentModelResolver;
        this.agentProvider = agentProvider;
        this.todoPromptResolver = todoPromptResolver;
        this.mavenRepositoryKnowledge = mavenRepositoryKnowledge;
        this.clock = clock;
        this.executor = executor;
        this.subagentRegistry = subagentRegistry;
        this.precisionDurationMarker = precisionDurationMarker;
        this.backoffSleeper = backoffSleeper;
        this.secretRedactor = secretRedactor;
        this.quotaStore = quotaStore;
    }

    protected SubagentRunner() {
        this.skillLocator = null;
        this.deliveryBus = null;
        this.sessionHooks = List.of();
        this.chatClient = null;
        this.toolRegistry = null;
        this.toolExecutionService = null;
        this.configuration = null;
        this.contextWindowCache = null;
        this.memoryStore = null;
        this.emitter = null;
        this.mapper = null;
        this.structuralCodeGraph = null;
        this.providerManager = null;
        this.agentModelResolver = null;
        this.agentProvider = null;
        this.todoPromptResolver = null;
        this.mavenRepositoryKnowledge = null;
        this.clock = null;
        this.executor = null;
        this.subagentRegistry = null;
        this.precisionDurationMarker = null;
        this.backoffSleeper = null;
        this.secretRedactor = null;
        this.quotaStore = null;
    }

    /**
     * @param parentContext the spawning session's tool context: the sub-agent
     *                      inherits the parent's project directory, effective permission ceiling and feedback gate
     *                      (so a question raised by a sub-agent answers in the
     *                      spawning tab) and its events carry the parent session
     *                      id so they route back to that tab.
     */
    public void runAsync(
            final SubagentRegistry.SubagentState state,
            final SessionStore parentSessionStore,
            final SnapshotStore parentSnapshotStore,
            final TodoStore parentTodoStore,
            final ToolContext parentContext,
            final BooleanSupplier cancelled) {
        final var retained = new RetainedChild(state, parentContext);
        subagentRegistry.retain(
                state.id(),
                state.invocation(),
                () -> schedule(state, parentSnapshotStore, parentContext, cancelled, retained),
                retained::close);
        schedule(state, parentSnapshotStore, parentContext, cancelled, retained);
    }

    private void schedule(
            final SubagentRegistry.SubagentState state,
            final SnapshotStore parentSnapshotStore,
            final ToolContext parentContext,
            final BooleanSupplier cancelled,
            final RetainedChild retained) {
        final var invocation = state.invocation();
        final var workdir =
                Objects.requireNonNull(parentContext, "parentContext").projectDir();
        final BooleanSupplier parentCancelled =
                () -> cancelled.getAsBoolean() || parentContext.isCancelled() || parentContext.isCallCancelled();
        if (parentCancelled.getAsBoolean() || state.isCancelled() || retained.closed) {
            publish(state, invocation, SubagentRegistry.SubagentResult.cancelled(""), parentContext);
            return;
        }
        final var name = state.name() != null ? state.name() : state.id();
        if (invocation == 1) {
            emitter.emit(
                    new AgentEvent.SubagentStarted(state.task(), state.parentSessionId(), state.id(), name, workdir));
        }
        SubagentInvocationHistory.emit(
                emitter,
                new AgentEvent.SubagentInvocationChanged(
                        invocation == 1 ? "running" : "continuing",
                        invocation,
                        false,
                        state.task(),
                        state.parentSessionId(),
                        state.id(),
                        name,
                        workdir,
                        clock.millis(),
                        identityOf(state)),
                parentContext.knowledgeSelection(),
                state.childSessionId());
        if (!subagentRegistry.beginWork(state, invocation)) {
            return;
        }
        var submitted = false;
        try {
            final var parentKnowledge = parentContext.knowledgeSelection().canonicalRequired()
                    ? parentContext.knowledgeSelection()
                    : CanonicalKnowledgeAccess.capture(configuration);
            final var execution = parentContext.subagentExecution();
            if (parentKnowledge.canonicalRequired() && execution == null) {
                throw new IllegalStateException("Canonical children require explicit qualified child execution");
            }
            final var histories = retained.histories;
            final var child = execution == null
                    ? null
                    : execution.prepareChild(
                            parentContext, state, entry -> retained.session.append(state.childSessionId(), entry));
            final var childKnowledge = child == null
                    ? parentKnowledge.child(state.childSessionId(), state.id(), state.profile())
                    : child.knowledge();
            try {
                executor.execute(() -> {
                    try {
                        SubagentRegistry.SubagentResult result;
                        try {
                            result = runSubagent(
                                    state,
                                    parentSnapshotStore,
                                    parentContext,
                                    parentCancelled,
                                    childKnowledge,
                                    child,
                                    histories,
                                    retained);
                            // A registry outcome is not resource-closure proof. In particular, a failed
                            // history/sandbox close must retain the parent's child ownership debt.
                            if (child != null) {
                                child.completed();
                            }
                        } catch (final Exception e) {
                            final var wasCancelled = state.isCancelled() || parentCancelled.getAsBoolean();
                            result = wasCancelled
                                    ? SubagentRegistry.SubagentResult.cancelled("")
                                    : SubagentRegistry.SubagentResult.error("Subagent failed: " + e.getMessage(), "");
                        }
                        publish(state, invocation, result, parentContext);
                    } finally {
                        subagentRegistry.endWork(state);
                    }
                });
                submitted = true;
            } catch (final RuntimeException schedulingFailure) {
                if (child != null) {
                    child.completed();
                }
                throw schedulingFailure;
            }
        } catch (final RuntimeException e) {
            publish(
                    state,
                    invocation,
                    SubagentRegistry.SubagentResult.error(
                            "Subagent could not be authorized or scheduled: " + e.getMessage(), ""),
                    parentContext);
        } finally {
            if (!submitted) {
                subagentRegistry.endWork(state);
            }
        }
    }

    private void publish(
            final SubagentRegistry.SubagentState state,
            final long invocation,
            final SubagentRegistry.SubagentResult outcome,
            final ToolContext parentContext) {
        if (parentContext.knowledgeSelection().access() instanceof SessionInvocationEvidence evidence) {
            evidence.publishInvocation(() -> publishOwned(state, invocation, outcome, parentContext));
        } else {
            publishOwned(state, invocation, outcome, parentContext);
        }
    }

    private void publishOwned(
            final SubagentRegistry.SubagentState state,
            final long invocation,
            final SubagentRegistry.SubagentResult outcome,
            final ToolContext parentContext) {
        if (!subagentRegistry.complete(state.id(), invocation, outcome)) {
            return;
        }
        // Resume resets state.result to null; never dereference it twice across that boundary.
        final var result = state.result();
        if (result == null
                || result.invocation() != invocation
                || state.invocation() != invocation
                || state.isCancelled()) {
            return;
        }
        final var summary = result.summary() == null ? result.error() : result.summary();
        final var name = state.name() == null ? state.id() : state.name();
        final var identity = identityOf(state);
        SubagentInvocationHistory.emit(
                emitter,
                new AgentEvent.SubagentInvocationChanged(
                        result.status().name().toLowerCase(Locale.ROOT),
                        invocation,
                        result.resumable(),
                        summary,
                        state.parentSessionId(),
                        state.id(),
                        name,
                        parentContext.projectDir(),
                        clock.millis(),
                        identity),
                parentContext.knowledgeSelection(),
                state.childSessionId());
        if (!result.budgetExhausted()) {
            emitter.emit(new AgentEvent.SubagentCompleted(
                    summary,
                    result.success(),
                    result.cancelled(),
                    state.parentSessionId(),
                    state.id(),
                    name,
                    identity == null ? null : identity.model(),
                    parentContext.projectDir(),
                    clock.millis(),
                    identity));
        }
        if (state.invocation() != invocation
                || state.isCancelled()
                || parentContext.isCancelled()
                || parentContext.isCallCancelled()) {
            return;
        }
        deliveryBus.deliver(
                state.parentSessionId(),
                new SubagentDeliveryBus.Delivery(
                        state.id(),
                        state.name(),
                        result,
                        () -> subagentRegistry
                                .resume(state.parentSessionId(), state.id(), invocation)
                                .admitted(),
                        () -> subagentRegistry
                                .get(state.parentSessionId(), state.id())
                                .map(current -> !current.isDone())
                                .orElse(false),
                        identity),
                parentContext.subagentId() != null);
    }

    /** No live loop or sandbox survives an invocation; only history, todos and the original ceilings. */
    private final class RetainedChild implements AutoCloseable {
        private final SubagentRegistry.SubagentState state;
        private final ToolContext parent;
        private final ReentrantLock historyLock = new ReentrantLock();
        private List<String> artifacts = List.of();
        private final List<SubagentSessionHook.History> histories = new ArrayList<>();
        private final InMemorySessionStore session = new InMemorySessionStore(clock) {
            @Override
            public void append(final String id, final SessionEntry entry) {
                historyLock.lock();
                try {
                    if (!closed) {
                        histories.forEach(history -> history.append(entry));
                        super.append(id, entry);
                    }
                } finally {
                    historyLock.unlock();
                }
            }

            @Override
            public void replace(final String id, final List<Message> messages) {
                historyLock.lock();
                try {
                    if (!closed) {
                        super.replace(id, messages);
                    }
                } finally {
                    historyLock.unlock();
                }
            }
        };
        private final InMemoryTodoStore todos = new InMemoryTodoStore();
        private final PermissionService permissions;
        private volatile boolean closed;
        private Set<String> tools;
        private EffectiveAgentModel model;

        private RetainedChild(final SubagentRegistry.SubagentState state, final ToolContext parent) {
            this.state = state;
            this.parent = parent;
            final var parentRegistry = parent.toolRegistry() == null ? toolRegistry : parent.toolRegistry();
            final var registry = parent.subagentExecution() == null
                    ? parentRegistry
                    : parent.subagentExecution().delegableRegistry(parentRegistry);
            final var visible = registry == null
                    ? Set.<String>of()
                    : registry
                            .toWireTools(
                                    parent.projectDir(),
                                    tool -> parent.permissions() == null
                                            || parent.permissions().mode() != AgentMode.PLAN
                                            || parent.permissions().permissionMode() == PermissionMode.FULL_YOLO
                                            || tool.category() != ToolCategory.EDIT)
                            .stream()
                            .map(tool -> tool.function().name())
                            .collect(Collectors.toUnmodifiableSet());
            this.tools = intersectToolCeilings(visible, parent.allowedTools());
            this.permissions = parent.permissions() == null
                    ? new PermissionService(configuration, emitter, parent.projectDir())
                    : parent.permissions().forkForChild();
            // Retain the original consent ceiling even if the parent subsequently relaxes its mode.
            this.permissions.setPermissionMode(this.permissions.permissionMode());
        }

        private void boundHistory() {
            historyLock.lock();
            try {
                if (!closed) {
                    session.replace(state.childSessionId(), boundedHistory(session.load(state.childSessionId())));
                }
            } finally {
                historyLock.unlock();
            }
        }

        @Override
        public void close() {
            final boolean notifyCancellation;
            historyLock.lock();
            try {
                notifyCancellation = !closed && state.isCancelled();
                closed = true;
                session.delete(state.childSessionId());
                artifacts = List.of();
                if (secretRedactor != null) {
                    secretRedactor.closeSession(state.childSessionId());
                }
            } finally {
                historyLock.unlock();
            }
            if (notifyCancellation) {
                SubagentInvocationHistory.emit(
                        emitter,
                        new AgentEvent.SubagentInvocationChanged(
                                "cancelled",
                                state.invocation(),
                                false,
                                "Sub-agent cancelled",
                                state.parentSessionId(),
                                state.id(),
                                state.name(),
                                parent.projectDir(),
                                clock.millis(),
                                identityOf(state)),
                        parent.knowledgeSelection(),
                        state.childSessionId());
                if (!parent.isCancelled() && !parent.isCallCancelled()) {
                    deliveryBus.deliver(
                            state.parentSessionId(),
                            new SubagentDeliveryBus.Delivery(
                                    state.id(),
                                    state.name(),
                                    SubagentRegistry.SubagentResult.cancelled("")
                                            .withInvocation(state.invocation(), false),
                                    null,
                                    null,
                                    identityOf(state)),
                            parent.subagentId() != null);
                }
            }
        }
    }

    /** The child's resolved routing, never the parent's current settings or a requested model guess. */
    private Message.Identity identityOf(final SubagentRegistry.SubagentState state) {
        return subagentRegistry
                .identityOf(state.id())
                .map(identity -> new Message.Identity(identity.provider(), identity.model(), state.profile()))
                .orElse(null);
    }

    @SuppressWarnings("try") // The task-only resource owns cleanup, including failed AgentLoop construction.
    private SubagentRegistry.SubagentResult runSubagent(
            final SubagentRegistry.SubagentState state,
            final SnapshotStore parentSnapshotStore,
            final ToolContext parentContext,
            final BooleanSupplier cancelled,
            final CanonicalKnowledgeAccess.Selection childKnowledge,
            final SubagentExecution.Child child,
            final List<SubagentSessionHook.History> histories,
            final RetainedChild retained) {
        try {
            // Only this child's bounded history is replayed; parent provenance is never inherited.
            return runChild(
                    state, parentSnapshotStore, parentContext, cancelled, childKnowledge, child, histories, retained);
        } finally {
            try {
                retained.boundHistory();
            } finally {
                histories.clear();
                if (retained.closed && secretRedactor != null) {
                    secretRedactor.closeSession(state.childSessionId());
                }
            }
        }
    }

    @SuppressWarnings("try")
    private SubagentRegistry.SubagentResult runChild(
            final SubagentRegistry.SubagentState state,
            final SnapshotStore parentSnapshotStore,
            final ToolContext parentContext,
            final BooleanSupplier cancelled,
            final CanonicalKnowledgeAccess.Selection childKnowledge,
            final SubagentExecution.Child child,
            final List<SubagentSessionHook.History> histories,
            final RetainedChild retained) {
        final var effectiveClient = parentContext.subagentExecution() == null
                ? chatClient
                : parentContext.subagentExecution().client();
        final var effectiveExecutions = parentContext.subagentExecution() == null
                ? toolExecutionService
                : parentContext.subagentExecution().tools();
        final var subagentSessionId = state.childSessionId();
        final var subagentName = state.name() != null ? state.name() : state.id();
        final var parentWorkdir =
                Objects.requireNonNull(parentContext, "parentContext").projectDir();
        if (cancelled.getAsBoolean() || state.isCancelled()) {
            return SubagentRegistry.SubagentResult.cancelled("");
        }
        final var parentRegistry = parentContext.toolRegistry() == null ? toolRegistry : parentContext.toolRegistry();
        final var effectiveToolRegistry = parentContext.subagentExecution() == null
                ? parentRegistry
                : parentContext.subagentExecution().delegableRegistry(parentRegistry);
        final var profile =
                state.profile() == null || state.profile().isBlank() ? null : agentProvider.byName(state.profile());
        if (state.profile() != null && profile == null) {
            return SubagentRegistry.SubagentResult.error("Unknown agent profile: " + state.profile(), "");
        }
        final Set<String> profileTools = profile == null ? null : agentProvider.allowedTools(profile.name());
        Set<String> requestedTools = state.allowedTools();
        if (state.parentAllowedTools() != null || profileTools != null || state.allowedTools() != null) {
            // Validate requests against the parent's vocabulary; the descendant registry/ceilings below
            // still remove owner-only authority even when it was explicitly requested.
            final var tools = parentRegistry == null ? List.<EmbeddedTool>of() : parentRegistry.tools();
            final var registered = tools.stream().map(EmbeddedTool::name).collect(Collectors.toSet());
            final var available = tools.stream()
                    .filter(tool -> tool.usable(parentWorkdir))
                    .map(EmbeddedTool::name)
                    .collect(Collectors.toSet());
            requestedTools = normalizeRequestedTools(requestedTools, registered, available);
            final var unknown = new TreeSet<String>();
            if (profileTools != null) {
                unknown.addAll(profileTools);
            }
            if (requestedTools != null) {
                unknown.addAll(requestedTools);
            }
            if (state.parentAllowedTools() != null) {
                unknown.addAll(state.parentAllowedTools());
            }
            unknown.removeAll(available);
            if (parentContext.subagentExecution() != null) {
                unknown.removeIf(parentContext.subagentExecution()::ownerOnlyTool);
            }
            if (!unknown.isEmpty()) {
                return SubagentRegistry.SubagentResult.error(
                        "Requested tools are not available: " + String.join(", ", unknown), "");
            }
        }
        final var parentProjection = effectiveToolRegistry == null
                ? Set.<String>of()
                : effectiveToolRegistry
                        .toWireTools(
                                parentWorkdir,
                                tool -> parentContext.permissions() == null
                                        || parentContext.permissions().mode() != AgentMode.PLAN
                                        || parentContext.permissions().permissionMode() == PermissionMode.FULL_YOLO
                                        || tool.category() != ToolCategory.EDIT)
                        .stream()
                        .map(tool -> tool.function().name())
                        .collect(Collectors.toUnmodifiableSet());
        final var effectiveAllowedTools = intersectToolCeilings(
                parentProjection,
                parentContext.allowedTools(),
                state.parentAllowedTools(),
                profileTools,
                requestedTools,
                retained.tools);
        retained.tools = effectiveAllowedTools;

        // Create isolated services for this subagent: explicit instances built from shared infrastructure and
        // child-owned policy/history/todo state. The parent approval UI and usage aggregation are reused.
        final var subagentSessionStore = retained.session;
        final var subagentTodoStore = retained.todos;
        final var parentUsage = parentContext.usage() != null
                ? parentContext.usage()
                : new UsageTracker(providerManager, effectiveClient, contextWindowCache, clock);
        final var subagentUsageTracker = new SubagentUsageTracker(parentUsage, state.id());
        final var subagentStatusReporter = new StatusReporter();
        final var subagentPermissions = retained.permissions;

        final var subagentSystemPromptBuilder = new SystemPromptBuilder(
                skillLocator,
                configuration,
                memoryStore,
                subagentTodoStore,
                subagentPermissions,
                agentProvider,
                providerManager,
                todoPromptResolver,
                mavenRepositoryKnowledge,
                secretRedactor,
                parentWorkdir,
                childKnowledge);
        subagentSystemPromptBuilder.attachSession(subagentSessionId);

        final var subagentContextView = new ContextView(configuration.compression());
        final var subagentCompactionCoordinator = new CompactionCoordinator(
                configuration,
                effectiveClient,
                subagentUsageTracker,
                providerManager,
                emitter,
                state.parentSessionId(),
                backoffSleeper,
                parentWorkdir);
        final var subagentContextManager =
                new ContextManager(configuration, subagentUsageTracker, subagentCompactionCoordinator);

        // Legacy sessions borrow the boundary; mandatory tasks allocate an independently owned child scope.
        final var childSandbox = parentContext.sandbox().approvalView(subagentPermissions);
        try (final var ownedSandbox = childSandbox.taskPolicy() == null ? null : childSandbox) {
            final var childExecution = child == null ? null : child.bind(subagentUsageTracker, childSandbox);
            final var agentLoop = new AgentLoop(
                    deliveryBus,
                    effectiveClient,
                    effectiveToolRegistry,
                    effectiveExecutions,
                    configuration,
                    subagentPermissions,
                    subagentUsageTracker,
                    quotaStore,
                    subagentContextManager,
                    subagentContextView,
                    subagentSessionStore,
                    subagentSystemPromptBuilder,
                    null, // sub-agents never run memory extraction: no user instructions there, and the parent
                    // session's extractor (same shared MemoryStore) already captures durable facts surfaced
                    // through the sub-agent result; a per-subagent extractor would only add duplicate calls
                    subagentStatusReporter,
                    emitter,
                    mapper,
                    structuralCodeGraph,
                    providerManager,
                    agentProvider,
                    clock,
                    parentSnapshotStore, // snapshot store can be shared (per-session isolation)
                    subagentTodoStore,
                    executor,
                    state.parentSessionId(),
                    state.id(),
                    subagentName,
                    parentContext.feedback(),
                    precisionDurationMarker,
                    null,
                    null,
                    null,
                    null,
                    null,
                    parentWorkdir,
                    childSandbox);
            try {
                if (childExecution != null) {
                    agentLoop.subagentExecution(childExecution);
                }
                agentLoop.subagentBudget(parentContext.subagentBudget());
                deliveryBus.open(subagentSessionId);
                // Tool-admitted children use exactly the approved settings, even if the parent changes model
                // while they queue. The fallback is for standalone registry callers without tool admission.
                final var requested = state.model();
                final var baseSettings = agentLoop.chatSettings().inheritFrom(parentContext.settings());
                final var resolver =
                        agentModelResolver == null ? new AgentModelResolver(providerManager) : agentModelResolver;
                final var effectiveModel = retained.model != null
                        ? retained.model
                        : state.admittedModel() != null
                                ? state.admittedModel()
                                : resolver.resolve(
                                        baseSettings,
                                        profile,
                                        requested,
                                        parentContext.settings() == null || providerManager == null
                                                ? null
                                                : providerManager.provider(parentContext
                                                                        .settings()
                                                                        .providerId())
                                                                == null
                                                        ? null
                                                        : providerManager.effectiveSubagentDefault(
                                                                parentContext.settings()));
                retained.model = effectiveModel;
                final var subagentSettings = effectiveModel.settings();
                childKnowledge.checkActive();
                if (childKnowledge.canonicalRequired()) {
                    childKnowledge.access().checkRoute(subagentSettings);
                }
                for (final var hook : sessionHooks) {
                    histories.add(Objects.requireNonNull(hook.open(new SubagentSessionHook.Origin(
                            state.parentSessionId(),
                            subagentSessionId,
                            state.id(),
                            parentWorkdir,
                            subagentSettings,
                            childKnowledge))));
                }
                agentLoop.subagentScope(
                        state.spec().subagentScope() != null
                                ? state.spec().subagentScope()
                                : new SubagentScope(
                                        1,
                                        subagentSettings.providerId(),
                                        candidate -> true,
                                        candidate -> false,
                                        cancelled));
                agentLoop.updateChatSettings(subagentSettings);
                // The transcript identity must reflect this child's effective provider/model, even when
                // the UI created the transcript before model resolution finished.
                subagentRegistry.setTranscriptIdentity(
                        state.id(),
                        effectiveModel.resolved() != null
                                        && effectiveModel.resolved().provider() != null
                                ? effectiveModel.resolved().provider().id()
                                : subagentSettings.providerId(),
                        effectiveModel.reference());
                agentLoop.agentModelTuning(profile == null ? null : profile.model());
                agentLoop.skipConfiguredAgentModel(true);
                agentLoop.allowedTools(effectiveAllowedTools);
                final var configuredCap = configuration.subagents() == null
                        ? null
                        : configuration.subagents().maxIterations();
                final var maxIterationsCap = resolveMaxIterationsCap(
                        configuredCap,
                        configuration.llm().maxIterations(),
                        state.invocation() == 1 ? state.maxTurns() : null);
                agentLoop.maxIterationsCap(maxIterationsCap);

                final var history = subagentSessionStore.load(subagentSessionId);
                final var input = state.invocation() == 1
                        ? state.task()
                        : "Continue and finish the original task using your retained history and todos. "
                                + "Do not repeat completed work. Original task: " + state.task();
                final BooleanSupplier subagentCancelled = () -> cancelled.getAsBoolean() || state.isCancelled();
                final var childTurn = childKnowledge.canonicalRequired()
                                && childKnowledge.access().requiresExplicitTurn()
                        ? childKnowledge.turn(subagentSessionId, state.id() + ":" + state.invocation())
                        : null;
                final var result = childTurn == null
                        ? agentLoop.run(input, state.profile(), subagentSessionId, history, subagentCancelled)
                        : agentLoop.run(
                                input,
                                state.profile(),
                                subagentSessionId,
                                history,
                                subagentCancelled,
                                null,
                                null,
                                childTurn);
                if (childTurn != null
                        && childTurn.selection().access() instanceof SessionEvidence evidence
                        && !evidence.toolResources().drained()) {
                    throw new IllegalStateException("Child turn resources have not terminated");
                }

                final var messages = subagentSessionStore.load(subagentSessionId);
                final var systemPrompt = subagentSystemPromptBuilder.build(state.task(), profile);
                final var systemTranscript =
                        "System: " + systemPrompt.substring(0, Math.min(systemPrompt.length(), 16_384)) + "\n\n";
                final var fullConversation =
                        systemTranscript + progress(messages, false, 65_536 - systemTranscript.length());
                // Preserve landed artifacts even when old history is trimmed before a continuation.
                final var artifacts = Stream.concat(
                                retained.artifacts.stream(),
                                extractArtifacts(subagentSessionStore, subagentSessionId).stream())
                        .map(path -> path.substring(0, Math.min(path.length(), 4096)))
                        .distinct()
                        .limit(128)
                        .toList();
                retained.artifacts = artifacts;
                subagentUsageTracker.mergeToParent();
                if (subagentCancelled.getAsBoolean()) {
                    return SubagentRegistry.SubagentResult.cancelled(fullConversation.toString());
                }

                if (result == null) {
                    if (agentLoop.iterationLimitReached()) {
                        return SubagentRegistry.SubagentResult.budgetExhausted(
                                progress(messages, true, 16_384),
                                fullConversation,
                                artifacts,
                                "Maximum subagent iteration budget reached");
                    }
                    return nullRunResult(fullConversation, false, false);
                }
                return SubagentRegistry.SubagentResult.success(result, fullConversation, artifacts);
            } finally {
                try {
                    try {
                        agentLoop.close();
                    } finally {
                        // Close every observer even if another product observer fails cleanup.
                        RuntimeException failure = null;
                        for (final var history : histories.reversed()) {
                            try {
                                history.close();
                            } catch (final RuntimeException e) {
                                if (failure == null) {
                                    failure = e;
                                } else {
                                    failure.addSuppressed(e);
                                }
                            }
                        }
                        if (failure != null) {
                            throw failure;
                        }
                    }
                } finally {
                    try {
                        subagentRegistry.cancelByParentSession(subagentSessionId);
                    } finally {
                        try {
                            deliveryBus.close(subagentSessionId);
                        } finally {
                            if (childExecution != null) {
                                childExecution.closeChildren();
                            }
                        }
                    }
                }
            }
        }
    }

    /** Keep complete assistant/tool blocks so replay never grants authority to orphan tool output. */
    private List<Message> boundedHistory(final List<Message> messages) {
        final var blocks = new ArrayList<List<Message>>();
        var size = 0;
        var count = 0;
        for (var end = messages.size(); end > 0; ) {
            var start = end - 1;
            while (start > 0 && "tool".equals(messages.get(start).role())) {
                start--;
            }
            final var block = messages.subList(start, end);
            end = start;
            final var first = block.getFirst();
            if ("system".equals(first.role()) || "tool".equals(first.role())) {
                continue;
            }
            if (first.toolCalls() != null && !first.toolCalls().isEmpty()) {
                final var landed = block.stream()
                        .filter(m -> "tool".equals(m.role()))
                        .map(Message::toolCallId)
                        .collect(Collectors.toSet());
                if (first.toolCalls().stream().anyMatch(call -> !landed.contains(call.id()))) {
                    continue;
                }
            }
            final var blockSize = mapper.toString(block).length();
            if (size + blockSize > 262_144 || count + block.size() > 256) {
                break;
            }
            blocks.add(List.copyOf(block));
            size += blockSize;
            count += block.size();
        }
        return blocks.reversed().stream().flatMap(List::stream).toList();
    }

    private String progress(final List<Message> messages, final boolean partial, final int limit) {
        final var lines = new ArrayList<String>();
        var remaining = limit;
        final var names = Message.toolNames(messages);
        for (final var message : messages.reversed()) {
            if ("system".equals(message.role())
                    || partial && !Set.of("assistant", "tool").contains(message.role())) {
                continue;
            }
            final var text = message.content() == null ? "" : message.content().toString();
            final var line = new StringBuilder(message.role()).append(": ");
            if ("tool".equals(message.role())) {
                line.append(names.getOrDefault(message.toolCallId(), "tool")).append(": ");
            }
            line.append(text, 0, Math.min(text.length(), 4096));
            if (message.toolCalls() != null) {
                for (final var call : message.toolCalls()) {
                    if (call.function() != null) {
                        line.append(" [tool: ").append(call.function().name()).append(']');
                    }
                }
            }
            if (text.isBlank()
                    && (message.toolCalls() == null || message.toolCalls().isEmpty())) {
                continue;
            }
            line.append('\n');
            final var length = Math.min(remaining, line.length());
            lines.add(line.substring(0, length));
            remaining -= length;
            if (remaining == 0) {
                break;
            }
        }
        return lines.isEmpty()
                ? (partial ? "No assistant or tool progress recorded." : "")
                : String.join("", lines.reversed());
    }

    private Set<String> normalizeRequestedTools(
            final Set<String> requested, final Set<String> registered, final Set<String> available) {
        if (requested == null) {
            return null;
        }
        // Models can copy the presentation namespace into allowlist arguments. Only alias known,
        // usable targets; real registered names take precedence, even when currently unusable.
        return requested.stream()
                .map(name -> {
                    if (!registered.contains(name) && name.startsWith("functions.")) {
                        final var bareName = name.substring("functions.".length());
                        if (!bareName.startsWith("functions.") && available.contains(bareName)) {
                            return bareName;
                        }
                    }
                    return name;
                })
                .collect(Collectors.toUnmodifiableSet());
    }

    @SafeVarargs
    static Set<String> intersectToolCeilings(final Set<String>... ceilings) {
        HashSet<String> result = null;
        for (final var ceiling : ceilings) {
            if (ceiling == null) {
                continue;
            }
            if (result == null) {
                result = new HashSet<>(ceiling);
            } else {
                result.retainAll(ceiling);
            }
        }
        return result == null ? null : Set.copyOf(result);
    }

    static int resolveMaxIterationsCap(final Integer configuredCap, final int globalCap, final Integer requestedCap) {
        var resolved = configuredCap == null || configuredCap < 1 ? globalCap : configuredCap;
        if (requestedCap != null) {
            resolved = Math.min(resolved, requestedCap);
        }
        return resolved;
    }

    static SubagentRegistry.SubagentResult nullRunResult(
            final String conversation, final boolean cancelled, final boolean iterationLimitReached) {
        if (cancelled) {
            return SubagentRegistry.SubagentResult.cancelled(conversation);
        }
        if (iterationLimitReached) {
            return SubagentRegistry.SubagentResult.budgetExhausted(
                    conversation, "Maximum subagent iteration budget reached");
        }
        return SubagentRegistry.SubagentResult.error("Subagent completed without result", conversation);
    }

    private List<String> extractArtifacts(final SessionStore sessionStore, final String sessionId) {
        final var messages = sessionStore.load(sessionId);
        // tool messages never carry toolCalls(): the calls live on the assistant message that
        // declared them. Only keep calls whose result actually landed (skip interrupted/lost).
        final var landed = messages.stream()
                .filter(m -> "tool".equals(m.role()) && m.toolCallId() != null)
                .map(Message::toolCallId)
                .collect(Collectors.toSet());
        return messages.stream()
                .filter(m -> "assistant".equals(m.role()))
                .filter(m -> m.toolCalls() != null)
                .flatMap(m -> m.toolCalls().stream())
                .filter(tc -> tc.function() != null)
                .filter(tc -> Set.of("write_file", "edit_file", "apply_patch")
                        .contains(tc.function().name()))
                .filter(tc -> landed.contains(tc.id()))
                .map(tc -> {
                    try {
                        final var args =
                                mapper.fromString(Map.class, tc.function().arguments());
                        return args.get("path") instanceof String p ? p : null;
                    } catch (final Exception e) {
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }
}
