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
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.session.SessionEvidence;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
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

    private final Sandbox sandbox;
    private final TurnToolResources children;
    private final TurnToolResources rootChildren;
    private final List<EmbeddedTool> ownerTools;
    private final Set<String> ownerToolNames;
    private final Consumer<SessionEntry> history;

    public SubagentExecution(
            final ChatClient client,
            final ToolExecutionService tools,
            final UsageTracker rootUsage,
            final Sandbox sandbox) {
        this(client, tools, rootUsage, sandbox, List.of());
    }

    /** Explicit owner-only implementations; neither these identities nor their names may be delegated. */
    public SubagentExecution(
            final ChatClient client,
            final ToolExecutionService tools,
            final UsageTracker rootUsage,
            final Sandbox sandbox,
            final List<EmbeddedTool> ownerTools) {
        this(client, tools, rootUsage, rootUsage, sandbox, new TurnToolResources(), null, ownerTools, null, null);
    }

    private SubagentExecution(
            final ChatClient client,
            final ToolExecutionService tools,
            final UsageTracker rootUsage,
            final UsageTracker usage,
            final Sandbox sandbox,
            final TurnToolResources children,
            final TurnToolResources rootChildren,
            final List<EmbeddedTool> ownerTools,
            final Set<String> ownerToolNames,
            final Consumer<SessionEntry> history) {
        this.history = history;
        this.client = Objects.requireNonNull(client, "client");
        this.tools = Objects.requireNonNull(tools, "tools");
        this.rootUsage = Objects.requireNonNull(rootUsage, "rootUsage");
        this.usage = Objects.requireNonNull(usage, "usage");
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

    public void committed(final SessionEntry entry) {
        if (history != null) {
            history.accept(entry);
        }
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
            final Sandbox sandbox) {
        if (this.client != client || this.tools != tools || this.usage != usage || this.sandbox != sandbox) {
            throw new IllegalArgumentException("Child execution capability belongs to a different runtime");
        }
    }

    public SubagentExecution forTurn(final String turnId, final String sessionId, final SessionEvidence evidence) {
        if (evidence == null) {
            return this;
        }
        return new SubagentExecution(
                client,
                tools,
                rootUsage,
                usage,
                sandbox,
                evidence.toolResources(),
                rootChildren,
                ownerTools,
                ownerToolNames,
                history);
    }

    /** Derive on the submitting thread; unsupported canonical delegation remains a denial. */
    public Child prepareChild(
            final ToolContext context,
            final SubagentRegistry.SubagentState state,
            final Consumer<SessionEntry> history) {
        Objects.requireNonNull(history, "history");
        checkBinding(client, tools, context.usage(), context.sandbox());
        if (!Objects.equals(context.sessionId(), state.parentSessionId())) {
            throw new IllegalArgumentException("Child execution belongs to a different immediate parent");
        }
        final var child = new Child(this, state, history);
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
        private final Consumer<SessionEntry> history;

        private SubagentRegistry.SubagentState state;
        private final AtomicBoolean terminated = new AtomicBoolean();
        private final AtomicBoolean bound = new AtomicBoolean();

        private Child(
                final SubagentExecution parent,
                final SubagentRegistry.SubagentState state,
                final Consumer<SessionEntry> history) {
            this.history = history;
            this.parent = parent;
            this.state = state;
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
                        childSandbox,
                        new TurnToolResources(),
                        null,
                        parent.ownerTools,
                        parent.ownerToolNames,
                        history);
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
