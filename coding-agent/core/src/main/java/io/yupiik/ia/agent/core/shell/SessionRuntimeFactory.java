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

import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.MemoryExtractor;
import io.yupiik.ia.agent.core.agent.SubagentBudget;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentExecution;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.codegraph.StructuralCodeGraph;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.context.CompactionCoordinator;
import io.yupiik.ia.agent.core.context.ContextManager;
import io.yupiik.ia.agent.core.context.ContextView;
import io.yupiik.ia.agent.core.context.ContextWindowCache;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.events.EventContext;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryCompactor;
import io.yupiik.ia.agent.core.memory.MemoryProductionPolicy;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.notifications.NotificationService;
import io.yupiik.ia.agent.core.permissions.BashRulesRegistry;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.question.UserFeedbackService;
import io.yupiik.ia.agent.core.runtime.StatusReporter;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.session.SessionMetadata;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.snapshot.SnapshotStore;
import io.yupiik.ia.agent.core.todo.TodoStore;
import io.yupiik.ia.agent.core.tools.ArtifactOutput;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.builtin.ApplyPatchTool;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.EditFileTool;
import io.yupiik.ia.agent.core.tools.builtin.GlobTool;
import io.yupiik.ia.agent.core.tools.builtin.GrepTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
import io.yupiik.ia.agent.core.usage.QuotaSnapshotStore;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * Creates one {@link SessionRuntime} per session (one TUI tab, the CLI session):
 * the single place where the process scoped beans and the session scoped {@code new}
 * instances are assembled. No session state is injected from the container.
 */
@ApplicationScoped
public class SessionRuntimeFactory {
    private final SkillLocator skillLocator;

    private final SubagentDeliveryBus deliveryBus;
    private final ChatClient chatClient;
    private final ToolRegistry toolRegistry;
    private final ToolExecutionService toolExecutionService;
    private final CodingAgentConfiguration configuration;
    private final ContextWindowCache contextWindowCache;
    private final SessionStore sessionStore;
    private final MemoryStore memoryStore;
    private final AgentProvider agentProvider;
    private final ProviderManager providerManager;
    private final TodoPromptResolver todoPromptResolver;
    private final MavenRepositoryKnowledgeService mavenRepositoryKnowledge;
    private final StructuralCodeGraph structuralCodeGraph;
    private final SnapshotStore snapshotStore;
    private final JsonMapper mapper;
    private final Emitter emitter;
    private final Clock clock;
    private final PrecisionDurationMarkerProvider precisionDurationMarker;
    private final BackoffSleeper backoffSleeper;
    private final ExecutorService executor;
    private final BashRulesRegistry bashRulesRegistry;
    private final MemoryProductionPolicy memoryProductionPolicy;
    private final QuotaSnapshotStore quotaStore;
    private final SecretRedactor secretRedactor;
    private final NotificationService notificationService;

    public SessionRuntimeFactory(
            final SkillLocator skillLocator,
            final SubagentDeliveryBus deliveryBus,
            final ChatClient chatClient,
            final ToolRegistry toolRegistry,
            final ToolExecutionService toolExecutionService,
            final CodingAgentConfiguration configuration,
            final ContextWindowCache contextWindowCache,
            final SessionStore sessionStore,
            final MemoryStore memoryStore,
            final AgentProvider agentProvider,
            final ProviderManager providerManager,
            final TodoPromptResolver todoPromptResolver,
            final MavenRepositoryKnowledgeService mavenRepositoryKnowledge,
            final StructuralCodeGraph structuralCodeGraph,
            final SnapshotStore snapshotStore,
            final JsonMapper mapper,
            final Emitter emitter,
            final Clock clock,
            final PrecisionDurationMarkerProvider precisionDurationMarker,
            final BackoffSleeper backoffSleeper,
            final ExecutorService executor,
            final BashRulesRegistry bashRulesRegistry,
            final MemoryProductionPolicy memoryProductionPolicy,
            final QuotaSnapshotStore quotaStore,
            final SecretRedactor secretRedactor,
            final NotificationService notificationService) {
        this.skillLocator = skillLocator;
        this.deliveryBus = Objects.requireNonNull(deliveryBus, "deliveryBus");
        this.chatClient = chatClient;
        this.toolRegistry = toolRegistry;
        this.toolExecutionService = toolExecutionService;
        this.configuration = configuration;
        this.contextWindowCache = contextWindowCache;
        this.sessionStore = sessionStore;
        this.memoryStore = memoryStore;
        this.agentProvider = agentProvider;
        this.providerManager = providerManager;
        this.todoPromptResolver = todoPromptResolver;
        this.mavenRepositoryKnowledge = mavenRepositoryKnowledge;
        this.structuralCodeGraph = structuralCodeGraph;
        this.snapshotStore = snapshotStore;
        this.mapper = mapper;
        this.emitter = emitter;
        this.clock = clock;
        this.precisionDurationMarker = precisionDurationMarker;
        this.backoffSleeper = backoffSleeper;
        this.executor = executor;
        this.bashRulesRegistry = bashRulesRegistry;
        this.memoryProductionPolicy = memoryProductionPolicy;
        this.quotaStore = quotaStore;
        this.secretRedactor = secretRedactor;
        this.notificationService = notificationService;
    }

    /**
     * @param sessionKey the stable per-tab key for event routing;
     *                   usually the session id at tab creation
     * @param sessionId  the initial chat session id owned by the runtime
     */
    public SessionRuntime create(final String sessionKey, final String sessionId, final Path workdir) {
        return create(sessionKey, sessionId, workdir, null);
    }

    /** Creates a runtime with a launch-time override of sandbox enforcement only. */
    public SessionRuntime create(
            final String sessionKey, final String sessionId, final Path workdir, final Boolean sandboxOverride) {
        return create(sessionKey, sessionId, toolRegistry, workdir, sandboxOverride);
    }

    /** Creates a runtime with an isolated tool registry for this session's loop. */
    public SessionRuntime create(
            final String sessionKey, final String sessionId, final ToolRegistry sessionTools, final Path workdir) {
        return create(sessionKey, sessionId, sessionTools, workdir, null);
    }

    /** Creates a runtime with isolated tools and a launch-time sandbox enforcement override. */
    public SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final ToolRegistry sessionTools,
            final Path workdir,
            final Boolean sandboxOverride) {
        return create(sessionKey, sessionId, sessionTools, workdir, sandboxOverride, null, null);
    }

    /** Fresh task runtime; callers supply built-ins without touching the global discovery registry.
     * Integration adapters are intentionally unsupported until their identity/fingerprint/effects can be qualified.
     */
    public SessionRuntime createTask(
            final String sessionKey,
            final String sessionId,
            final List<EmbeddedTool> taskTools,
            final SandboxConfiguration root,
            final TaskSandboxPolicy task) {
        Objects.requireNonNull(task, "task");
        if (configuration.hooks() != null
                && configuration.hooks().hooks() != null
                && !configuration.hooks().hooks().isEmpty()) {
            throw new IllegalArgumentException(
                    "unsupported-capability: mandatory tasks cannot run unconfined event hooks");
        }
        final var tools = ToolRegistry.isolated(taskTools.stream()
                .filter(t -> ToolExecutionService.admittedTaskTool(t, task))
                .toList());
        return create(sessionKey, sessionId, tools, task.workspace(), null, root, task);
    }

    /** Trusted headless wiring, with pinned prose/profile and a task-only mediated provider client. */
    public SessionRuntime createTask(
            final String sessionKey,
            final String sessionId,
            final List<EmbeddedTool> taskTools,
            final SandboxConfiguration root,
            final TaskSandboxPolicy task,
            final TaskRuntimeWiring wiring) {
        Objects.requireNonNull(wiring);
        if (configuration.hooks() != null
                && configuration.hooks().hooks() != null
                && !configuration.hooks().hooks().isEmpty()) {
            throw new IllegalArgumentException("unsupported-capability: mandatory tasks cannot run event hooks");
        }
        final var tools = ToolRegistry.isolated(taskTools.stream()
                .filter(t -> ToolExecutionService.admittedTaskTool(t, task))
                .toList());
        return create(sessionKey, sessionId, tools, task.workspace(), null, root, task, wiring);
    }

    /**
     * Explicit task-only wiring. Artifact output is absent by default; a trusted controller may bind
     * a producer scoped to this admitted runtime. It must reauthorize every submission, and must not
     * forward this authority to children without an explicitly narrowed producer binding.
     * Register ArtifactOutputTool separately and admit its name in the ordinary tool/permission ceilings.
     */
    public record TaskRuntimeWiring(
            ChatClient client,
            SystemPromptBuilder prompt,
            AgentProvider profiles,
            Runnable reserveTool,
            CanonicalKnowledgeAccess.Selection knowledgeSelection,
            ArtifactOutput artifactOutput,
            TaskToolEvidence toolEvidence,
            Runnable finalToolAdmission,
            CompactionCoordinator.TaskSummarizer taskSummarizer) {
        public TaskRuntimeWiring(
                final ChatClient client,
                final SystemPromptBuilder prompt,
                final AgentProvider profiles,
                final Runnable reserveTool,
                final CanonicalKnowledgeAccess.Selection knowledgeSelection,
                final ArtifactOutput artifactOutput,
                final TaskToolEvidence toolEvidence,
                final Runnable finalToolAdmission) {
            this(
                    client,
                    prompt,
                    profiles,
                    reserveTool,
                    knowledgeSelection,
                    artifactOutput,
                    toolEvidence,
                    finalToolAdmission,
                    null);
        }

        public TaskRuntimeWiring(
                final ChatClient client,
                final SystemPromptBuilder prompt,
                final AgentProvider profiles,
                final Runnable reserveTool,
                final CanonicalKnowledgeAccess.Selection knowledgeSelection,
                final ArtifactOutput artifactOutput,
                final TaskToolEvidence toolEvidence) {
            this(client, prompt, profiles, reserveTool, knowledgeSelection, artifactOutput, toolEvidence, null);
        }

        public TaskRuntimeWiring(
                final ChatClient client,
                final SystemPromptBuilder prompt,
                final AgentProvider profiles,
                final Runnable reserveTool,
                final CanonicalKnowledgeAccess.Selection knowledgeSelection,
                final ArtifactOutput artifactOutput) {
            this(client, prompt, profiles, reserveTool, knowledgeSelection, artifactOutput, null);
        }

        public TaskRuntimeWiring(
                final ChatClient client,
                final SystemPromptBuilder prompt,
                final AgentProvider profiles,
                final Runnable reserveTool,
                final CanonicalKnowledgeAccess.Selection knowledgeSelection) {
            this(client, prompt, profiles, reserveTool, knowledgeSelection, null);
        }

        public TaskRuntimeWiring(
                final ChatClient client,
                final SystemPromptBuilder prompt,
                final AgentProvider profiles,
                final Runnable reserveTool) {
            this(client, prompt, profiles, reserveTool, CanonicalKnowledgeAccess.Selection.legacy());
        }

        public TaskRuntimeWiring {
            Objects.requireNonNull(knowledgeSelection, "knowledgeSelection");
            if (knowledgeSelection.canonicalRequired()
                            != prompt.knowledgeSelection().canonicalRequired()
                    || knowledgeSelection.access()
                            != prompt.knowledgeSelection().access()) {
                throw new IllegalArgumentException("Task prompt and tools must share the same knowledge pin");
            }
            Objects.requireNonNull(client);
            Objects.requireNonNull(prompt);
            Objects.requireNonNull(profiles);
            Objects.requireNonNull(reserveTool);
        }
    }

    private SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final ToolRegistry sessionTools,
            final Path workdir,
            final Boolean sandboxOverride,
            final SandboxConfiguration taskRoot,
            final TaskSandboxPolicy task) {
        return create(sessionKey, sessionId, sessionTools, workdir, sandboxOverride, taskRoot, task, null);
    }

    private SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final ToolRegistry sessionTools,
            final Path workdir,
            final Boolean sandboxOverride,
            final SandboxConfiguration taskRoot,
            final TaskSandboxPolicy task,
            final TaskRuntimeWiring wiring) {
        return create(
                sessionKey,
                sessionId,
                sessionTools,
                workdir,
                sandboxOverride,
                taskRoot,
                task,
                wiring,
                wiring == null ? CanonicalKnowledgeAccess.capture(configuration) : wiring.knowledgeSelection());
    }

    /** Already expanded immutable persona prose, never an agent/model/tool lookup. */
    public SessionRuntime createForegroundConversation(
            final String sessionId,
            final Path workdir,
            final ChatClient client,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final String persona) {
        return createForeground(
                sessionId,
                workdir,
                client,
                knowledgeSelection,
                persona,
                List.of(),
                List.of(),
                null,
                () -> {},
                null,
                false);
    }

    /** Explicit owner ceiling, separate from persona selection. Only final known local read implementations. */
    public SessionRuntime createForegroundReadOnly(
            final String sessionId,
            final ChatClient client,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final String persona,
            final List<EmbeddedTool> tools,
            final TaskSandboxPolicy policy,
            final Runnable authorizeTool) {
        if (policy.mode() != AgentMode.PLAN) {
            throw new IllegalArgumentException("Foreground read-only requires PLAN");
        }
        return createForegroundLocal(
                sessionId, client, knowledgeSelection, persona, tools, policy, authorizeTool, null);
    }

    /** Exact synchronous local implementations only. No shell, network, integrations or delegation. */
    public SessionRuntime createForegroundLocal(
            final String sessionId,
            final ChatClient client,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final String persona,
            final List<EmbeddedTool> tools,
            final TaskSandboxPolicy policy,
            final Runnable authorizeTool,
            final TaskToolEvidence evidence) {
        return createForegroundLocal(
                sessionId,
                client,
                knowledgeSelection,
                persona,
                tools,
                List.of(),
                policy,
                authorizeTool,
                evidence,
                false);
    }

    /** Explicit delegation opt-in, limited to exact local and subagent tools under a mandatory task ceiling. */
    public SessionRuntime createForegroundDelegating(
            final String sessionId,
            final ChatClient client,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final String persona,
            final List<EmbeddedTool> tools,
            final TaskSandboxPolicy policy,
            final Runnable authorizeTool,
            final TaskToolEvidence evidence) {
        return createForegroundLocal(
                sessionId,
                client,
                knowledgeSelection,
                persona,
                tools,
                List.of(),
                policy,
                authorizeTool,
                evidence,
                true);
    }

    /**
     * Explicit BUILD-only controller authority, bound to the supplied tool instances, not their names or equality.
     * The caller must enforce controller-only, root-only use with explicit human confirmation.
     * These owner-only tools are excluded from descendant discovery and dispatch, in addition to their tool ceilings.
     * Controller bindings are defensively copied and never registered as ambient or default tools.
     */
    public SessionRuntime createForegroundManaged(
            final String sessionId,
            final ChatClient client,
            final CanonicalKnowledgeAccess.Selection knowledge,
            final String persona,
            final List<EmbeddedTool> tools,
            final List<EmbeddedTool> controllerTools,
            final TaskSandboxPolicy policy,
            final Runnable authorizeTool,
            final TaskToolEvidence evidence,
            final boolean delegating) {
        Objects.requireNonNull(policy, "policy");
        final var controls = List.copyOf(controllerTools);
        final var boundTools = List.copyOf(tools);
        final var reserved = Set.of(
                "read",
                "glob",
                "grep",
                "write_file",
                "edit_file",
                "apply_patch",
                "spawn_subagent",
                "check_subagents",
                "list_subagent_options");
        if (policy.mode() != AgentMode.BUILD
                || controls.isEmpty()
                || controls.stream().map(EmbeddedTool::name).collect(toSet()).size() != controls.size()
                || controls.stream()
                        .anyMatch(control -> reserved.contains(control.name())
                                || boundTools.stream().noneMatch(tool -> tool == control))) {
            throw new IllegalArgumentException(
                    "Foreground managed tools require explicit non-shadowing BUILD bindings");
        }
        return createForegroundLocal(
                sessionId,
                client,
                knowledge,
                persona,
                boundTools,
                controls,
                policy,
                authorizeTool,
                evidence,
                delegating);
    }

    private SessionRuntime createForegroundLocal(
            final String sessionId,
            final ChatClient client,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final String persona,
            final List<EmbeddedTool> tools,
            final List<EmbeddedTool> controllerTools,
            final TaskSandboxPolicy policy,
            final Runnable authorizeTool,
            final TaskToolEvidence evidence,
            final boolean delegating) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(authorizeTool, "authorizeTool");
        final var names = tools.stream().map(EmbeddedTool::name).collect(toSet());
        final var controllerNames =
                controllerTools.stream().map(EmbeddedTool::name).collect(toSet());
        final var allowed = policy.mode() == AgentMode.BUILD
                ? Set.of("read", "glob", "grep", "write_file", "edit_file", "apply_patch")
                : Set.of("read", "glob", "grep");
        if (policy.repositoryControl()
                || !policy.allowedDomains().isEmpty()
                || names.stream()
                        .anyMatch(name -> !allowed.contains(name)
                                && !controllerNames.contains(name)
                                && !(delegating
                                        && Set.of("spawn_subagent", "check_subagents", "list_subagent_options")
                                                .contains(name)))
                || names.size() != tools.size()
                || !names.equals(policy.tools())
                || tools.stream()
                        .anyMatch(tool -> controllerTools.stream().noneMatch(control -> control == tool)
                                && tool.getClass() != ReadFileTool.class
                                && tool.getClass() != GlobTool.class
                                && tool.getClass() != GrepTool.class
                                && tool.getClass() != WriteFileTool.class
                                && tool.getClass() != EditFileTool.class
                                && tool.getClass() != ApplyPatchTool.class
                                && !(delegating
                                        && (tool.getClass() == SpawnSubagentTool.class
                                                || tool.getClass() == CheckSubagentsTool.class
                                                || tool.getClass() == ListSubagentOptionsTool.class)))) {
            throw new IllegalArgumentException("Foreground local tools exceed their explicit ceiling");
        }
        return createForeground(
                sessionId,
                policy.workspace(),
                client,
                knowledgeSelection,
                persona,
                tools,
                controllerTools,
                policy,
                authorizeTool,
                evidence,
                delegating);
    }

    private SessionRuntime createForeground(
            final String sessionId,
            final Path workdir,
            final ChatClient client,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final String persona,
            final List<EmbeddedTool> tools,
            final List<EmbeddedTool> controllerTools,
            final TaskSandboxPolicy policy,
            final Runnable authorizeTool,
            final TaskToolEvidence evidence,
            final boolean delegating) {
        if (!knowledgeSelection.canonicalRequired()
                || !knowledgeSelection.access().requiresExplicitTurn()) {
            throw new IllegalArgumentException("Foreground conversation requires explicit canonical turns");
        }
        if (configuration.hooks() != null
                && configuration.hooks().hooks() != null
                && !configuration.hooks().hooks().isEmpty()) {
            throw new IllegalArgumentException("unsupported-capability: foreground conversation cannot run hooks");
        }
        final var prompt =
                new SystemPromptBuilder(
                        skillLocator,
                        configuration,
                        memoryStore,
                        null,
                        null,
                        null,
                        providerManager,
                        todoPromptResolver,
                        null,
                        secretRedactor,
                        workdir,
                        knowledgeSelection) {
                    @Override
                    public String build(final String input, final AgentConfiguration agent) {
                        if (agent != null) {
                            throw new IllegalArgumentException(
                                    "Foreground conversation cannot select execution agents");
                        }
                        final var base = super.build(input, null);
                        return persona == null || persona.isBlank()
                                ? base
                                : base + "\n\n<foreground-persona>\n" + persona + "\n</foreground-persona>\n";
                    }
                };
        return create(
                sessionId,
                sessionId,
                ToolRegistry.isolated(tools),
                workdir,
                null,
                policy == null ? null : configuration.sandbox().withEnabled(true),
                policy,
                new TaskRuntimeWiring(
                        client,
                        prompt,
                        new AgentProvider(configuration),
                        () -> {
                            if (policy == null) {
                                throw new IllegalStateException("Foreground conversation has no tools");
                            }
                            knowledgeSelection.checkActive();
                        },
                        knowledgeSelection,
                        null,
                        evidence,
                        () -> {
                            knowledgeSelection.checkActive();
                            authorizeTool.run();
                        }),
                knowledgeSelection,
                policy != null && !delegating,
                delegating,
                List.copyOf(controllerTools));
    }

    /** Regular runtime with an explicit immutable knowledge pin. */
    public SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final ToolRegistry sessionTools,
            final Path workdir,
            final Boolean sandboxOverride,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection) {
        return create(
                sessionKey, sessionId, sessionTools, workdir, sandboxOverride, null, null, null, knowledgeSelection);
    }

    public SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final Path workdir,
            final Boolean sandboxOverride,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection) {
        return create(sessionKey, sessionId, toolRegistry, workdir, sandboxOverride, knowledgeSelection);
    }

    private SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final ToolRegistry sessionTools,
            final Path workdir,
            final Boolean sandboxOverride,
            final SandboxConfiguration taskRoot,
            final TaskSandboxPolicy task,
            final TaskRuntimeWiring wiring,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection) {
        return create(
                sessionKey,
                sessionId,
                sessionTools,
                workdir,
                sandboxOverride,
                taskRoot,
                task,
                wiring,
                knowledgeSelection,
                false,
                task != null || knowledgeSelection.canonicalRequired());
    }

    private SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final ToolRegistry sessionTools,
            final Path workdir,
            final Boolean sandboxOverride,
            final SandboxConfiguration taskRoot,
            final TaskSandboxPolicy task,
            final TaskRuntimeWiring wiring,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final boolean foregroundLocal,
            final boolean bindSubagentExecution) {
        return create(
                sessionKey,
                sessionId,
                sessionTools,
                workdir,
                sandboxOverride,
                taskRoot,
                task,
                wiring,
                knowledgeSelection,
                foregroundLocal,
                bindSubagentExecution,
                List.of());
    }

    private SessionRuntime create(
            final String sessionKey,
            final String sessionId,
            final ToolRegistry sessionTools,
            final Path workdir,
            final Boolean sandboxOverride,
            final SandboxConfiguration taskRoot,
            final TaskSandboxPolicy task,
            final TaskRuntimeWiring wiring,
            final CanonicalKnowledgeAccess.Selection knowledgeSelection,
            final boolean foregroundLocal,
            final boolean bindSubagentExecution,
            final List<EmbeddedTool> controllerTools) {
        Objects.requireNonNull(knowledgeSelection, "knowledgeSelection");
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        if (wiring != null && wiring.artifactOutput() != null && task == null) {
            throw new IllegalArgumentException("Artifact output authority requires an admitted task runtime");
        }
        if (!knowledgeSelection.canonicalRequired() && CanonicalKnowledgeAccess.installed(configuration)) {
            throw new IllegalStateException("Canonical runtime requires an explicit knowledge authority pin");
        }
        final var chatClient = wiring == null ? this.chatClient : wiring.client();
        final var agentProvider = wiring == null ? this.agentProvider : wiring.profiles();
        Objects.requireNonNull(workdir, "workdir");
        if (!workdir.isAbsolute() || !workdir.equals(workdir.normalize())) {
            throw new IllegalArgumentException("workdir must be absolute and normalized: " + workdir);
        }
        final var permissions = new PermissionService(configuration, emitter, bashRulesRegistry, workdir);
        final var boundary = task != null
                ? new SessionSandbox(taskRoot, permissions, task)
                : SessionSandbox.forSession(
                        configuration.sandbox().withEnabled(sandboxOverride),
                        configuration.resolveWorkingDir(),
                        workdir,
                        permissions,
                        sessionId);
        final Sandbox sandbox =
                foregroundLocal ? new ForegroundLocalSandbox(boundary, wiring.toolEvidence()) : boundary;
        try {
            final var feedback = new UserFeedbackService();
            final var usage = new UsageTracker(providerManager, chatClient, contextWindowCache, clock);
            final var todos = new TodoStore(configuration, mapper, sessionId);
            todos.load();
            final var status = new StatusReporter();
            final var contextView = new ContextView(configuration.compression());
            // Keep scoped compaction inside the calling
            // turn; a speculative request could outlive that turn's authority.
            final var compactionCoordinator = new CompactionCoordinator(
                    configuration,
                    chatClient,
                    usage,
                    providerManager,
                    emitter,
                    sessionId,
                    backoffSleeper,
                    workdir,
                    wiring != null,
                    wiring == null ? null : wiring.taskSummarizer());
            final var contextManager = new ContextManager(configuration, usage, compactionCoordinator, wiring == null);
            final var memoryCompactor = new MemoryCompactor(
                    chatClient, configuration, memoryStore, providerManager, usage, emitter, sessionId);
            final var memoryExtractor = wiring != null || knowledgeSelection.canonicalRequired()
                    ? null
                    : new MemoryExtractor(
                            chatClient,
                            configuration,
                            providerManager,
                            memoryStore,
                            mapper,
                            executor,
                            emitter,
                            clock,
                            usage,
                            sessionId,
                            memoryCompactor,
                            memoryProductionPolicy,
                            secretRedactor,
                            workdir);
            final var systemPromptBuilder = wiring != null
                    ? wiring.prompt()
                    : new SystemPromptBuilder(
                            skillLocator,
                            configuration,
                            memoryStore,
                            todos,
                            permissions,
                            agentProvider,
                            providerManager,
                            todoPromptResolver,
                            mavenRepositoryKnowledge,
                            secretRedactor,
                            workdir,
                            knowledgeSelection);
            systemPromptBuilder.attachSession(sessionId);
            final var executions = wiring == null
                    ? toolExecutionService
                    : wiring.finalToolAdmission() == null
                            ? toolExecutionService.withTaskReservation(wiring.reserveTool(), wiring.toolEvidence())
                            : controllerTools.isEmpty()
                                    ? toolExecutionService.withTaskReservation(
                                            wiring.reserveTool(), wiring.toolEvidence(), wiring.finalToolAdmission())
                                    : toolExecutionService.withTaskReservation(
                                            wiring.reserveTool(),
                                            wiring.toolEvidence(),
                                            wiring.finalToolAdmission(),
                                            controllerTools);
            final var loop = new AgentLoop(
                    deliveryBus,
                    chatClient,
                    sessionTools,
                    executions,
                    configuration,
                    permissions,
                    usage,
                    wiring == null ? quotaStore : null,
                    contextManager,
                    contextView,
                    sessionStore,
                    systemPromptBuilder,
                    memoryExtractor,
                    status,
                    emitter,
                    mapper,
                    wiring == null ? structuralCodeGraph : null,
                    providerManager,
                    agentProvider,
                    clock,
                    snapshotStore,
                    todos,
                    executor,
                    sessionId,
                    null,
                    null,
                    feedback,
                    precisionDurationMarker,
                    null,
                    wiring == null ? notificationService : null,
                    null,
                    null,
                    null,
                    workdir,
                    sandbox,
                    wiring == null ? null : wiring.artifactOutput());
            if (bindSubagentExecution) {
                loop.subagentExecution(new SubagentExecution(
                        chatClient,
                        executions,
                        usage,
                        systemPromptBuilder.knowledgeSelection(),
                        sandbox,
                        controllerTools));
            }
            // bounded initialization telemetry: mark the runtime wiring window so pre-first-request
            // startup is decomposable (runtime creation -> model resolution -> prompt build -> initial prompt)
            emitPhase(emitter, sessionId, AgentEvent.Phase.RUNTIME_CREATE_START, workdir);
            if (wiring == null && mavenRepositoryKnowledge != null) {
                mavenRepositoryKnowledge.warmUp(workdir);
            }

            // One root-owned budget is shared with descendants. Resolve the active provider at
            // admission time so switching providers changes the cap without losing reservations.
            if (configuration != null && configuration.subagents() != null) {
                loop.subagentBudget(new SubagentBudget(() -> subagentMaxConcurrent(loop.chatSettings())));
            }
            if (emitter != null) {
                emitter.emit(new SessionStartedEvent(
                        new EventContext(null, null, null, workdir.toString(), null, null, null, null),
                        sessionId,
                        sessionKey));
            }
            emitPhase(emitter, sessionId, AgentEvent.Phase.RUNTIME_CREATE_END, workdir);
            return new SessionRuntime(
                    loop,
                    permissions,
                    feedback,
                    usage,
                    todos,
                    status,
                    contextManager,
                    systemPromptBuilder,
                    memoryProductionPolicy,
                    sessionId,
                    workdir,
                    sandbox,
                    secretRedactor);
        } catch (final RuntimeException | Error failure) {
            try {
                sandbox.close();
            } catch (final RuntimeException | Error closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            if (secretRedactor != null) {
                secretRedactor.closeSession(sessionId);
            }
            throw failure;
        }
    }

    /** Positive idle evidence for the resource-free foreground local seam, not terminal drainage. */
    public static boolean foregroundLocalIdle(final SessionRuntime runtime) {
        return runtime.sandbox() instanceof ForegroundLocalSandbox local && local.idle();
    }

    /** Resource proof for the explicit delegating seam, never inferred from child Future status. */
    public static boolean foregroundDelegatingIdle(final SessionRuntime runtime) {
        return runtime.sandbox().getClass() == SessionSandbox.class
                && ((SessionSandbox) runtime.sandbox()).resourcesQuiescent();
    }

    private int subagentMaxConcurrent(final ChatSettings settings) {
        final var global = configuration.subagents().maxConcurrent();
        if (providerManager == null) {
            return global;
        }
        final var selection = settings == null ? ChatSettings.EMPTY : settings;
        final var provider = selection.model() != null && selection.model().startsWith("$")
                ? providerManager.resolve(selection.model()).provider()
                : selection.providerId() == null
                        ? providerManager.current()
                        : providerManager.provider(selection.providerId());
        final var override = provider == null || provider.subagents() == null
                ? null
                : provider.subagents().maxConcurrent();
        return override == null || override < 0 ? global : override;
    }

    /** No resource-capable API escapes this seam. Exact local tools only use synchronous file checks. */
    private record ForegroundLocalSandbox(Sandbox delegate, TaskToolEvidence evidence) implements Sandbox {
        private boolean idle() {
            if (evidence == null || evidence.snapshot().active() != 0) {
                return false;
            }
            try {
                delegate.checkActive();
                return delegate.enabled();
            } catch (final SecurityException | IllegalStateException revoked) {
                return delegate.resourcesDrained();
            }
        }

        @Override
        public boolean resourcesDrained() {
            return delegate.resourcesDrained();
        }

        @Override
        public TaskSandboxPolicy taskPolicy() {
            return delegate.taskPolicy();
        }

        @Override
        public void checkActive() {
            delegate.checkActive();
        }

        @Override
        public boolean enabled() {
            return delegate.enabled();
        }

        @Override
        public Path tempDir() {
            return delegate.tempDir();
        }

        @Override
        public void requireRead(final Path path) {
            delegate.requireRead(path);
        }

        @Override
        public void requireWrite(final Path path) {
            delegate.requireWrite(path);
        }

        @Override
        public Sandbox approvalView(final PermissionService permissions) {
            return this;
        }

        @Override
        public AutoCloseable own(final AutoCloseable resource) {
            throw unsupported();
        }

        @Override
        public void requireNetwork(final URI uri) {
            throw unsupported();
        }

        @Override
        public void request(final String kind, final String target, final boolean write) {
            throw unsupported();
        }

        @Override
        public Command launch(final ProcessBuilder builder) {
            throw unsupported();
        }

        @Override
        public void revoke() {
            delegate.revoke();
        }

        @Override
        public void close() {
            delegate.close();
        }

        private SecurityException unsupported() {
            return new SecurityException(
                    "unsupported-capability: foreground local scope cannot own resources, launch processes, access network or widen grants");
        }
    }

    /** Convenience: the key and the initial session id are the same value. */
    public SessionRuntime create(final String sessionId, final Path workdir) {
        return create(sessionId, workdir, null);
    }

    /** Convenience with a command-specific sandbox enforcement override. */
    public SessionRuntime create(final String sessionId, final Path workdir, final Boolean sandboxOverride) {
        return create(sessionId, sessionId, workdir, sandboxOverride);
    }

    /** Validate prompt budget/context before a frontend allocates a persistent session or publishes resources. */
    public void validateSessionContext(
            final ChatSettings settings,
            final Path workdir,
            final List<Path> additionalDirectories,
            final SessionMetadata.Instructions instructions) {
        final var builder = new SystemPromptBuilder(
                skillLocator,
                configuration,
                memoryStore,
                null,
                null,
                agentProvider,
                providerManager,
                todoPromptResolver,
                mavenRepositoryKnowledge,
                secretRedactor,
                workdir);
        builder.attach(settings);
        builder.configureSessionContext(additionalDirectories, instructions);
    }

    /**
     * Resolves frontend input once: explicit cwd, eligible resumed metadata, then the configured default.
     * Relative frontend paths are normalized here, without resolving symlinks.
     * An invalid explicit cwd fails rather than selecting another directory.
     */
    public Path resolveWorkdir(final Path explicitWorkdir, final String resumedSessionId) {
        if (explicitWorkdir == null && sessionStore != null && resumedSessionId != null) {
            final var recorded = sessionStore.projectDirOf(resumedSessionId);
            if (recorded != null && !recorded.isBlank()) {
                try {
                    final var candidate = Path.of(recorded);
                    if (candidate.isAbsolute() && Files.isDirectory(candidate)) {
                        return candidate.normalize();
                    }
                } catch (final InvalidPathException ignored) {
                    // Malformed or stale metadata is ineligible; explicit input never falls back.
                }
            }
        }
        final var root = (explicitWorkdir == null ? configuration.resolveWorkingDir() : explicitWorkdir)
                .toAbsolutePath()
                .normalize();
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("workdir is not an existing directory: " + root);
        }
        return root;
    }

    /** For subclasses wiring a fake session (tests). */
    protected SessionRuntimeFactory() {
        this.skillLocator = null;
        this.deliveryBus = null;
        this.chatClient = null;
        this.toolRegistry = null;
        this.toolExecutionService = null;
        this.configuration = null;
        this.contextWindowCache = null;
        this.sessionStore = null;
        this.memoryStore = null;
        this.agentProvider = null;
        this.providerManager = null;
        this.todoPromptResolver = null;
        this.mavenRepositoryKnowledge = null;
        this.structuralCodeGraph = null;
        this.snapshotStore = null;
        this.mapper = null;
        this.emitter = null;
        this.clock = null;
        this.backoffSleeper = new BackoffSleeper();
        this.executor = null;
        this.precisionDurationMarker = null;
        this.bashRulesRegistry = null;
        this.memoryProductionPolicy = null;
        this.quotaStore = null;
        this.secretRedactor = null;
        this.notificationService = null;
    }

    private void emitPhase(final Emitter emitter, final String sessionId, final String name, final Path workdir) {
        if (emitter != null) {
            emitter.emit(new AgentEvent.Phase(name, sessionId, workdir));
        }
    }
}
