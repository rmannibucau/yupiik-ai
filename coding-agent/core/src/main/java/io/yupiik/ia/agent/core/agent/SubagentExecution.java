/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import static java.util.stream.Collectors.toUnmodifiableSet;

import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.session.SessionInvocationEvidence;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Explicit immutable binding to already-qualified execution infrastructure, never a service lookup.
 * Installing this capability does not qualify a client, reserve a budget, or transfer ownership of
 * the shared client/service. The root owner must do that before publishing the loop.
 */
public final class SubagentExecution {
    private final ChatClient client;
    private final ToolExecutionService tools;
    private final UsageTracker rootUsage;
    private final UsageTracker usage;
    private final CanonicalKnowledgeAccess.Selection knowledge;
    private final Sandbox sandbox;
    private final TurnToolResources children;
    private final TurnToolResources rootChildren;
    private final List<EmbeddedTool> ownerTools;
    private final Set<String> ownerToolNames;

    public SubagentExecution(
            final ChatClient client,
            final ToolExecutionService tools,
            final UsageTracker rootUsage,
            final CanonicalKnowledgeAccess.Selection knowledge,
            final Sandbox sandbox) {
        this(client, tools, rootUsage, knowledge, sandbox, List.of());
    }

    /** Explicit owner-only implementations; neither these identities nor their names may be delegated. */
    public SubagentExecution(
            final ChatClient client,
            final ToolExecutionService tools,
            final UsageTracker rootUsage,
            final CanonicalKnowledgeAccess.Selection knowledge,
            final Sandbox sandbox,
            final List<EmbeddedTool> ownerTools) {
        this(client, tools, rootUsage, rootUsage, knowledge, sandbox, new TurnToolResources(), null, ownerTools, null);
    }

    private SubagentExecution(
            final ChatClient client,
            final ToolExecutionService tools,
            final UsageTracker rootUsage,
            final UsageTracker usage,
            final CanonicalKnowledgeAccess.Selection knowledge,
            final Sandbox sandbox,
            final TurnToolResources children,
            final TurnToolResources rootChildren,
            final List<EmbeddedTool> ownerTools,
            final Set<String> ownerToolNames) {
        this.client = Objects.requireNonNull(client, "client");
        this.tools = Objects.requireNonNull(tools, "tools");
        this.rootUsage = Objects.requireNonNull(rootUsage, "rootUsage");
        this.usage = Objects.requireNonNull(usage, "usage");
        this.knowledge = Objects.requireNonNull(knowledge, "knowledge");
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.children = Objects.requireNonNull(children, "children");
        this.rootChildren = rootChildren == null ? children : rootChildren;
        this.ownerTools = List.copyOf(ownerTools);
        this.ownerToolNames = ownerToolNames == null
                ? this.ownerTools.stream().map(EmbeddedTool::name).collect(toUnmodifiableSet())
                : ownerToolNames;
    }

    /** Recognize excluded requests without treating a denied owner name as an unknown ordinary tool. */
    public boolean ownerOnlyTool(final String name) {
        return ownerToolNames.contains(name);
    }

    /** One immutable registry for descendant discovery and dispatch, never a description-only filter. */
    public ToolRegistry delegableRegistry(final ToolRegistry registry) {
        if (registry == null || ownerTools.isEmpty()) {
            return registry;
        }
        return ToolRegistry.isolated(registry.tools().stream()
                .filter(tool -> !ownerToolNames.contains(tool.name())
                        && ownerTools.stream().noneMatch(owner -> owner == tool))
                .toList());
    }

    public ChatClient client() {
        return client;
    }

    public ToolExecutionService tools() {
        return tools;
    }

    public UsageTracker rootUsage() {
        return rootUsage;
    }

    public void checkBinding(
            final ChatClient client,
            final ToolExecutionService tools,
            final UsageTracker usage,
            final CanonicalKnowledgeAccess.Selection knowledge,
            final Sandbox sandbox) {
        if (this.client != client
                || this.tools != tools
                || this.usage != usage
                || this.knowledge != knowledge
                || this.sandbox != sandbox) {
            throw new IllegalArgumentException("Child execution capability belongs to a different runtime");
        }
        knowledge.checkActive();
    }

    public SubagentExecution forTurn(final CanonicalKnowledgeAccess.Turn turn, final String session) {
        if (turn == null) {
            knowledge.checkActive();
            return this;
        }
        turn.check(knowledge, session);
        return new SubagentExecution(
                client,
                tools,
                rootUsage,
                usage,
                turn.selection(),
                sandbox,
                turn.selection().access() instanceof SessionEvidence evidence ? evidence.toolResources() : children,
                rootChildren,
                ownerTools,
                ownerToolNames);
    }

    /** Derive on the submitting thread; unsupported canonical delegation remains a denial. */
    public Child prepareChild(
            final ToolContext context,
            final SubagentRegistry.SubagentState state,
            final Consumer<SessionEntry> history) {
        Objects.requireNonNull(history, "history");
        checkBinding(client, tools, context.usage(), context.knowledgeSelection(), context.sandbox());
        if (!Objects.equals(context.sessionId(), state.parentSessionId())) {
            throw new IllegalArgumentException("Child execution belongs to a different immediate parent");
        }
        final var derived = knowledge.child(state.childSessionId(), state.id(), state.profile());
        final var selection = derived.access() instanceof SessionEvidence
                ? CanonicalKnowledgeAccess.Selection.canonicalRequired(new ObservedEvidence(derived.access(), history))
                : derived;
        final var child = new Child(this, selection, state);
        rootChildren.own(child);
        try {
            if (children != rootChildren) {
                children.own(child);
            }
        } catch (final RuntimeException | Error failure) {
            // No worker has been published, so construction failure is positive local completion.
            child.completed();
            throw failure;
        }
        return child;
    }

    /** Preserve session observers on the explicit evidence path, which intentionally bypasses SessionStore. */
    private record ObservedEvidence(CanonicalKnowledgeAccess.Access delegate, Consumer<SessionEntry> history)
            implements CanonicalKnowledgeAccess.Access, SessionEvidence, SessionInvocationEvidence {
        @Override
        public void publishInvocation(final Runnable publication) {
            if (delegate instanceof SessionInvocationEvidence evidence) {
                evidence.publishInvocation(publication);
            } else {
                // This observer also wraps isolated core evidence stores. Ordering alone grants
                // no persistence authority: appendInvocation still denies unsupported delegates.
                publication.run();
            }
        }

        @Override
        public void appendInvocation(final AgentEvent.SubagentInvocationChanged event, final String childSession) {
            if (!(delegate instanceof SessionInvocationEvidence evidence)) {
                throw new IllegalStateException("Child lost invocation persistence authority");
            }
            evidence.appendInvocation(event, childSession);
        }

        @Override
        public Consumer<SessionEntry> evidenceAppender(final String session) {
            final var append = ((SessionEvidence) delegate).evidenceAppender(session);
            return entry -> {
                append.accept(entry);
                history.accept(entry);
            };
        }

        @Override
        public TurnToolResources toolResources() {
            return ((SessionEvidence) delegate).toolResources();
        }

        @Override
        public boolean requiresExplicitTurn() {
            return delegate.requiresExplicitTurn();
        }

        @Override
        public Consumer<SessionEntry> conversationAppender(final String session) {
            return delegate.conversationAppender(session);
        }

        @Override
        public void checkRoute(final ChatSettings settings) {
            delegate.checkRoute(settings);
        }

        @Override
        public void checkActive() {
            delegate.checkActive();
        }

        @Override
        public CanonicalKnowledgeAccess.Access turn(final String session, final String turn) {
            final var authority = delegate.turn(session, turn);
            if (!(authority instanceof SessionEvidence)) {
                throw new IllegalStateException("Child turn lost its explicit evidence authority");
            }
            return new ObservedEvidence(authority, history);
        }

        @Override
        public CanonicalKnowledgeAccess.Access child(final String session, final String turn, final String policy) {
            // Descendants get their own observers; do not append grandchildren into this child's history.
            return delegate.child(session, turn, policy);
        }

        @Override
        public String memory(final boolean global, final Path workdir) {
            return delegate.memory(global, workdir);
        }

        @Override
        public String write(final boolean global, final String fact, final Path workdir) {
            return delegate.write(global, fact, workdir);
        }

        @Override
        public List<CanonicalKnowledgeAccess.Skill> skills(final Path workdir) {
            return delegate.skills(workdir);
        }

        @Override
        public String skill(final String id, final Path workdir) {
            return delegate.skill(id, workdir);
        }
    }

    /** Closes local descendant admission and requires positive completion, not Future cancellation. */
    public void closeChildren() {
        rootChildren.close();
        children.close();
        if (!children.drained() || !rootChildren.drained()) {
            throw new IllegalStateException("Child execution resources have not terminated");
        }
    }

    public static final class Child implements TurnToolResources.Resource {
        private final ReentrantLock lock = new ReentrantLock();
        private SubagentExecution parent;
        private CanonicalKnowledgeAccess.Selection knowledge;
        private SubagentRegistry.SubagentState state;
        private final AtomicBoolean terminated = new AtomicBoolean();
        private final AtomicBoolean bound = new AtomicBoolean();

        private Child(
                final SubagentExecution parent,
                final CanonicalKnowledgeAccess.Selection knowledge,
                final SubagentRegistry.SubagentState state) {
            this.parent = parent;
            this.knowledge = knowledge;
            this.state = state;
        }

        public CanonicalKnowledgeAccess.Selection knowledge() {
            lock.lock();
            try {
                requireLive();
                return knowledge;
            } finally {
                lock.unlock();
            }
        }

        public SubagentExecution bind(final UsageTracker childUsage, final Sandbox childSandbox) {
            lock.lock();
            try {
                requireLive();
                if (!bound.compareAndSet(false, true)) {
                    throw new IllegalStateException("Child execution cannot be rebound or replayed");
                }
                return new SubagentExecution(
                        parent.client,
                        parent.tools,
                        parent.rootUsage,
                        childUsage,
                        knowledge,
                        childSandbox,
                        new TurnToolResources(),
                        null,
                        parent.ownerTools,
                        parent.ownerToolNames);
            } finally {
                lock.unlock();
            }
        }

        /** Called only after the runner's loop, histories and owned sandbox have closed. */
        public void completed() {
            final SubagentExecution owner;
            lock.lock();
            try {
                if (terminated.get()) {
                    return;
                }
                owner = parent;
                parent = null;
                knowledge = null;
                state = null;
                terminated.set(true);
            } finally {
                lock.unlock();
            }
            owner.children.retire(this);
            owner.rootChildren.retire(this);
        }

        private void requireLive() {
            if (terminated.get()) {
                throw new IllegalStateException("Child execution has completed");
            }
        }

        @Override
        public boolean terminated() {
            return terminated.get();
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (!terminated()) {
                    state.cancel();
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
