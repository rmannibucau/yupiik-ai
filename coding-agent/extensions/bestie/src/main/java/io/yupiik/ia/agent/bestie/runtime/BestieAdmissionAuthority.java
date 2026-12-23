/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection.Reason;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskProjectMembership;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.sandbox.SandboxPolicyResolver;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Model-free production admission for sandbox-adapted builtin workers. The trusted snapshot
 * supplier must resolve owner configuration, never request/model data. No default grants or dynamic
 * prompt loaders are used. Changes conservatively block existing runs rather than refreshing pins.
 */
public final class BestieAdmissionAuthority implements AdmissionAuthority {
    private static final Logger LOGGER = Logger.getLogger(BestieAdmissionAuthority.class.getName());
    private final Supplier<CoordinatorModels.Catalog> catalog;
    private final Supplier<TrustedConfiguration> trusted;
    private final CodingAgentConfiguration configuration;
    private final ProviderManager providers;
    private final BestieKnowledgeService knowledge;
    private final BestieWorkerComposition workers;
    private final JsonMapper mapper;
    private final Clock clock;
    private final BestieWorkerCredentials credentials;
    private final BestieCustomTools customTools;
    private final TaskValidationService validation = new TaskValidationService();

    public BestieAdmissionAuthority(
            final Supplier<CoordinatorModels.Catalog> catalog,
            final Supplier<TrustedConfiguration> trusted,
            final CodingAgentConfiguration configuration,
            final ProviderManager providers,
            final BestieKnowledgeService knowledge,
            final BestieWorkerComposition workers,
            final JsonMapper mapper,
            final Clock clock) {
        this(
                catalog,
                trusted,
                configuration,
                providers,
                knowledge,
                workers,
                mapper,
                clock,
                BestieWorkerCredentials.unavailable(mapper));
    }

    public BestieAdmissionAuthority(
            final Supplier<CoordinatorModels.Catalog> catalog,
            final Supplier<TrustedConfiguration> trusted,
            final CodingAgentConfiguration configuration,
            final ProviderManager providers,
            final BestieKnowledgeService knowledge,
            final BestieWorkerComposition workers,
            final JsonMapper mapper,
            final Clock clock,
            final BestieWorkerCredentials credentials) {
        this(catalog, trusted, configuration, providers, knowledge, workers, mapper, clock, credentials, null);
    }

    public BestieAdmissionAuthority(
            final Supplier<CoordinatorModels.Catalog> catalog,
            final Supplier<TrustedConfiguration> trusted,
            final CodingAgentConfiguration configuration,
            final ProviderManager providers,
            final BestieKnowledgeService knowledge,
            final BestieWorkerComposition workers,
            final JsonMapper mapper,
            final Clock clock,
            final BestieWorkerCredentials credentials,
            final BestieCustomTools customTools) {
        this.catalog = Objects.requireNonNull(catalog);
        this.trusted = Objects.requireNonNull(trusted);
        this.configuration = Objects.requireNonNull(configuration);
        this.providers = Objects.requireNonNull(providers);
        this.knowledge = Objects.requireNonNull(knowledge);
        this.workers = Objects.requireNonNull(workers);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.credentials = Objects.requireNonNull(credentials);
        this.customTools = customTools;
    }

    @Override
    public Pin authorize(
            final CoordinatorModels.Catalog definitions,
            final String taskId,
            final TaskDefinition task,
            final Map<String, TaskDefinition.Value> inputs) {
        final var current = catalog.get();
        require(current.revision().equals(definitions.revision()), Reason.CONFIGURATION_CHANGED);
        final var settings = trusted.get();
        String privateProjectTask = null;
        if (task.workspace() != null && Boolean.TRUE.equals(task.independentRuns())) {
            requirePrivateProject(current, settings, taskId, task);
            privateProjectTask = taskId;
        }
        final var resolved = resolve(settings, taskId, task, true);
        final var session = resolved.worker();
        final var references = checked(Reason.INVALID_TASK, () -> validation.normalizeKnowledge(task));
        final var metadata = new HashMap<String, TaskValidationService.KnowledgeItem>();
        references.forEach(
                ref -> metadata.put(ref.id(), new TaskValidationService.KnowledgeItem(ref.kind(), "available")));
        final var bindings = bindings(settings, task, metadata).withPrivateProjectTask(privateProjectTask);
        final var validated = checked(Reason.INVALID_TASK, () -> validation.validate(taskId, task, inputs, bindings));
        final var required = references.stream()
                .filter(ref -> !Boolean.FALSE.equals(ref.required()))
                .map(TaskDefinition.Reference::id)
                .collect(toSet());
        final var optional = references.stream()
                .filter(ref -> Boolean.FALSE.equals(ref.required()))
                .map(TaskDefinition.Reference::id)
                .collect(toSet());
        final var destination = BestieWorkerSessionFactory.knowledgeDestination(
                session.providerId(), session.providerDigest(), session.model());
        require(
                knowledge.permits(settings.knowledgePolicy(), destination, KnowledgePolicy.Use.REUSE, clock.instant()),
                Reason.KNOWLEDGE_DISCLOSURE_DENIED);
        final var id = "bestie-worker-" + UUID.randomUUID();
        final var selected = checked(
                Reason.KNOWLEDGE_UNAVAILABLE,
                () -> knowledge.pin(
                        UUID.randomUUID().toString(),
                        id,
                        task.project(),
                        task.prompt(),
                        destination,
                        required,
                        optional,
                        24000,
                        clock.instant()));
        metadata.clear();
        selected.documents()
                .forEach(document -> metadata.put(
                        document.id(),
                        new TaskValidationService.KnowledgeItem(
                                document.kind().name().toLowerCase(java.util.Locale.ROOT), "available")));
        final var actualBindings = bindings(settings, task, metadata).withPrivateProjectTask(privateProjectTask);
        checked(
                Reason.KNOWLEDGE_UNAVAILABLE,
                () -> validation.validateKnowledgeReferences(validated.references(), actualBindings));
        final var content = new HashMap<>(Map.of(
                WorkerSessionPin.KEY, mapper.toString(session),
                BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY, selected.id(),
                BestieWorkerComposition.POLICY_PIN_KEY, mapper.toString(settings.knowledgePolicy())));
        if (resolved.custom() != null) {
            content.put(BestieCustomTools.PIN, mapper.toString(resolved.custom()));
        }
        if (resolved.command() != null) {
            content.put(BestieCustomTools.COMMAND_PIN, mapper.toString(resolved.command()));
        }
        final var claims = new ArrayList<String>();
        claims.add("workspace:" + session.workspace());
        if (session.countOnly()) {
            // Durable disclosure: ledger token fields are unused, not observed zero usage.
            content.put(WorkerRequestPolicy.TOKEN_USAGE_PIN, "UNQUALIFIED");
        }
        final var credentialClaim =
                resolved.command() != null && resolved.command().operation() != null
                        ? "credential-" + resolved.command().operation() + ":"
                        : "credential-local-trust-output-disclosure:";
        (resolved.command() == null ? session.credentials() : resolved.command().grants())
                .forEach(grant -> claims.add(credentialClaim + grant.reference() + ":" + grant.revision() + ":"
                        + grant.fingerprint() + ":" + grant.environment()));
        checked(
                Reason.WORKER_NOT_QUALIFIED,
                () -> workers.qualify(new CoordinatorModels.RunSpec(
                        taskId,
                        "preflight",
                        definitions.revision(),
                        task,
                        validated.inputs(),
                        content,
                        claims,
                        clock.instant().toString(),
                        null,
                        "agent-task",
                        null)));
        return new Pin(actualBindings, content, claims);
    }

    @Override
    public void revalidate(final CoordinatorModels.RunSpec spec) {
        require("agent-task".equals(spec.action()), Reason.INVALID_TASK);
        // Validate the live catalog, but its edit revision is not revocation authority for an
        // admitted specification: schedule pause/removal and unrelated edits only affect new work.
        // Resolve the retained task against current trusted dependencies below, without refreshing pins.
        final var definitions = catalog.get();
        final var settings = trusted.get();
        if (spec.task().workspace() != null && Boolean.TRUE.equals(spec.task().independentRuns())) {
            requirePrivateProject(definitions, settings, spec.taskId(), spec.task());
        }
        final var current = resolve(settings, spec.taskId(), spec.task(), false);
        final var retained =
                mapper.fromString(WorkerSessionPin.class, spec.pins().get(WorkerSessionPin.KEY));
        require(current.worker().equals(retained), Reason.CONFIGURATION_CHANGED);
        require(
                Objects.equals(current.command(), BestieCustomTools.controllerCommand(spec, mapper)),
                Reason.CONFIGURATION_CHANGED);
        require(
                settings.knowledgePolicy()
                        .equals(mapper.fromString(
                                KnowledgePolicy.class, spec.pins().get(BestieWorkerComposition.POLICY_PIN_KEY))),
                Reason.CONFIGURATION_CHANGED);
        require(spec.claims().contains("workspace:" + current.worker().workspace()), Reason.WORKSPACE_NOT_ALLOWED);
        final var required = validation.normalizeKnowledge(spec.task()).stream()
                .filter(reference -> !Boolean.FALSE.equals(reference.required()))
                .toList();
        if (!required.isEmpty()) {
            final var liveKnowledge = knowledge.current();
            for (final var reference : required) {
                final var document = liveKnowledge.get(reference.id());
                require(
                        document != null && document.state() == BestieKnowledgeService.State.ACTIVE,
                        Reason.KNOWLEDGE_UNAVAILABLE);
            }
        }
        // Loads the ORIGINAL durable knowledge pin and checks all current authority constraints.
        // Backend health is probed at admission/runtime construction, not on each control exchange.
        if (customTools != null) {
            customTools.revalidate(spec);
        }
        workers.revalidateAuthority(spec);
    }

    private void requirePrivateProject(
            final CoordinatorModels.Catalog definitions,
            final TrustedConfiguration settings,
            final String taskId,
            final TaskDefinition task) {
        final var projects = new HashMap<String, Supplier<Path>>();
        settings.projects().forEach((id, path) -> projects.put(id, () -> path));
        final var assignments = ConfigurationCatalog.projectAssignments(definitions.tasks(), definitions.automations());
        require(
                new TaskProjectMembership(projects, assignments).isPrivate(taskId, task.project()),
                Reason.PRIVATE_PROJECT_REQUIRED);
    }

    private record ResolvedSession(
            WorkerSessionPin worker, BestieCustomTools.Selection custom, BestieCustomTools.ControllerCommand command) {}

    private ResolvedSession resolve(
            final TrustedConfiguration settings,
            final String taskId,
            final TaskDefinition task,
            final boolean prepare) {
        TaskValidationService.identifier(taskId, "task");
        final var agent = settings.agents().get(task.agent());
        final var policy = settings.executionPolicies().get(task.executionPolicy());
        final var project = settings.projects().get(task.project());
        require(agent != null && agent.name().equals(task.agent()), Reason.AGENT_UNAVAILABLE);
        require(project != null, Reason.PROJECT_UNAVAILABLE);
        require(policy != null, Reason.EXECUTION_POLICY_UNAVAILABLE);
        require(task.instructions() == null || task.instructions().isEmpty(), Reason.INSTRUCTIONS_UNSUPPORTED);
        require(
                task.knowledge() == null
                        || ((task.knowledge().scopes() == null
                                        || task.knowledge().scopes().isEmpty())
                                && (task.knowledge().providerExceptions() == null
                                        || task.knowledge().providerExceptions().isEmpty())),
                Reason.KNOWLEDGE_OVERRIDES_UNSUPPORTED);
        final var restrictions = task.restrictions();
        require(restrictions != null && restrictions.tools() != null, Reason.TOOL_CEILING_REQUIRED);
        final var grants = credentials.select(
                restrictions.credentials(), restrictions.environment(), policy.credentials(), task.modelRef());
        final var custom = customTools == null ? null : customTools.select(task);
        final var controllerCommand = (custom != null && customTools.hasHttpsRead(custom))
                || (!grants.isEmpty() && !restrictions.tools().contains("bash"));
        require(
                controllerCommand || credentials.readUrl(task.modelRef(), grants) == null,
                Reason.COMMAND_CAPABILITY_REQUIRED);
        require(!controllerCommand || customTools != null, Reason.COMMAND_CAPABILITY_REQUIRED);
        require(
                policy.sandbox().environment() != null
                        && policy.sandbox().environment().inherit().isEmpty()
                        && policy.sandbox().environment().set().isEmpty(),
                Reason.UNSAFE_WORKER_ENVIRONMENT);
        require(
                task.reports() == null
                        || !Boolean.TRUE.equals(task.reports().enabled())
                        || restrictions.tools().contains("artifact_output"),
                Reason.REPORT_CAPABILITY_REQUIRED);
        final var domains =
                restrictions.network() == null || restrictions.network().allowedDomains() == null
                        ? List.<String>of()
                        : restrictions.network().allowedDomains();
        check(
                Reason.NETWORK_NOT_ALLOWED,
                () -> new SandboxPolicyResolver()
                        .requireNetworkSubset(
                                domains, policy.sandbox().network().allowedDomains()));
        require(
                policy.tools().containsAll(restrictions.tools())
                        && agent.tools() != null
                        && agent.tools().containsAll(restrictions.tools()),
                Reason.TOOL_NOT_ALLOWED);
        if (task.reports() != null
                && Boolean.TRUE.equals(task.reports().required())
                && configuration.permissions() != null
                && configuration.permissions().isDenied("artifact_output")) {
            final var denial = Reason.REPORT_OUTPUT_DENIED;
            LOGGER.warning(() -> "REPORT_ADMISSION_REJECTED code=" + denial.code() + " detail=" + denial.detail());
            throw new AdmissionRejection(denial);
        }
        require(task.modelRef() != null, Reason.ROUTE_UNAVAILABLE);
        final var provider = providers.providers().stream()
                .filter(p -> task.modelRef().startsWith("$" + p.id() + "/"))
                .findFirst()
                .orElseThrow(() -> new AdmissionRejection(Reason.ROUTE_UNAVAILABLE));
        final var model = task.modelRef().substring(provider.id().length() + 2);
        if (policy.requestPolicy() != null) {
            check(Reason.ROUTE_UNAVAILABLE, () -> policy.requestPolicy().checkRoute(provider, model));
            check(
                    Reason.REQUEST_LIMITS_UNSUPPORTED,
                    () -> policy.requestPolicy().checkTask(task));
        }
        final Path taskDirectory;
        try {
            final var root = prepare
                    ? BestieTaskDirectories.provisionTaskRoot(settings.taskRoot())
                    : BestieTaskDirectories.validateTaskRoot(settings.taskRoot());
            final var scratch = root.resolve(taskId);
            taskDirectory = prepare
                    ? BestieTaskDirectories.provisionScratch(scratch)
                    : BestieTaskDirectories.validateScratch(scratch);
        } catch (final IOException | UnsupportedOperationException failure) {
            throw new AdmissionRejection(Reason.TASK_SCRATCH_UNAVAILABLE);
        }
        final var projectDirectory = real(project);
        final var workspace = task.workspace() == null
                ? managedWorkspace(taskDirectory.resolve("workspace"), prepare)
                : real(checked(
                        Reason.WORKSPACE_UNAVAILABLE,
                        () -> Path.of(task.workspace().path())));
        require(task.workspace() == null || workspace.startsWith(projectDirectory), Reason.WORKSPACE_NOT_ALLOWED);
        require(Files.isDirectory(workspace), Reason.WORKSPACE_UNAVAILABLE);
        require(!taskDirectory.startsWith(workspace), Reason.WORKSPACE_NOT_ALLOWED);
        // An exact credential and a selected custom executable must not share a Bash-capable task.
        require(
                custom == null
                        || custom.descriptors().isEmpty()
                        || controllerCommand
                        || grants.stream().noneMatch(grant -> grant.exactArgv() != null),
                Reason.COMMAND_CAPABILITY_REQUIRED);
        final var worker = new WorkerSessionPin(
                provider.id(),
                model,
                provider.baseUrl(),
                digest(provider),
                BestieConfigurationFingerprint.workerRuntimeDigest(mapper, configuration),
                settings.systemPrompt(),
                agent.prompt(),
                taskDirectory.toString(),
                workspace.toString(),
                policy.sandbox(),
                policy.filesystem(),
                domains,
                restrictions.tools(),
                provider.contextWindow(),
                provider.outputTokens(),
                policy.repositoryControl(),
                controllerCommand ? List.of() : grants,
                policy.requestPolicy(),
                settings.costBudgetDisabledProviders().contains(provider.id())
                        && (policy.requestPolicy() == null
                                || !policy.requestPolicy().countOnly()),
                task.enrichment(),
                compactionModel(
                        settings,
                        task,
                        provider.id(),
                        digest(provider),
                        policy.requestPolicy(),
                        !controllerCommand && grants.isEmpty()),
                policy.sandboxFilesystem());
        return new ResolvedSession(
                worker, custom, controllerCommand ? customTools.selectCommand(task, worker, custom, grants) : null);
    }

    private String compactionModel(
            final TrustedConfiguration settings,
            final TaskDefinition task,
            final String providerId,
            final String providerDigest,
            final WorkerRequestPolicy requestPolicy,
            final boolean noCommandCredentials) {
        final var reference = task.compactionModelRef();
        final var prefix = "$" + providerId + "/";
        if (reference == null
                || !reference.startsWith(prefix)
                || reference.equals(task.modelRef())
                || !noCommandCredentials
                || (requestPolicy != null && requestPolicy.countOnly())) {
            return null;
        }
        final var model = reference.substring(prefix.length());
        final var destination = BestieWorkerSessionFactory.knowledgeDestination(providerId, providerDigest, model);
        return knowledge.permits(settings.knowledgePolicy(), destination, KnowledgePolicy.Use.REUSE, clock.instant())
                ? model
                : null;
    }

    private TaskValidationService.Bindings bindings(
            final TrustedConfiguration settings,
            final TaskDefinition task,
            final Map<String, TaskValidationService.KnowledgeItem> metadata) {
        return new TaskValidationService.Bindings(
                settings.agents().keySet(),
                settings.projects().keySet(),
                settings.executionPolicies().keySet(),
                java.util.stream.Stream.of(task.modelRef(), task.compactionModelRef())
                        .filter(java.util.Objects::nonNull)
                        .filter(ref -> !ref.isBlank())
                        .collect(toSet()),
                settings.conflicts(),
                Set.of(),
                Map.of(),
                metadata,
                "admission");
    }

    private String digest(final Object value) {
        return value instanceof CodingAgentConfiguration
                ? BestieConfigurationFingerprint.workerRuntimeDigest(mapper, value)
                : BestieConfigurationFingerprint.digest(mapper, value);
    }

    private static Path managedWorkspace(final Path path, final boolean prepare) {
        try {
            if (prepare) {
                try {
                    Files.createDirectory(path);
                } catch (final FileAlreadyExistsException ignored) {
                    // The canonical-path and directory checks also apply to existing entries.
                }
            }
            final var physical = real(path);
            require(physical.equals(path), Reason.WORKSPACE_NOT_ALLOWED);
            return physical;
        } catch (final IOException failure) {
            throw new AdmissionRejection(Reason.WORKSPACE_UNAVAILABLE);
        }
    }

    private static Path real(final Path path) {
        try {
            require(path.isAbsolute(), Reason.WORKSPACE_UNAVAILABLE);
            return path.toRealPath();
        } catch (final IOException failure) {
            throw new AdmissionRejection(Reason.WORKSPACE_UNAVAILABLE);
        }
    }

    private static void require(final boolean condition, final Reason reason) {
        if (!condition) {
            throw new AdmissionRejection(reason);
        }
    }

    /** Translate a specific preflight check, never inspect or forward its exception text or cause. */
    private static <T> T checked(final Reason reason, final Supplier<T> check) {
        try {
            return check.get();
        } catch (final AdmissionRejection rejected) {
            throw rejected;
        } catch (final IllegalArgumentException rejected) {
            throw new AdmissionRejection(reason);
        }
    }

    private static void check(final Reason reason, final Runnable check) {
        checked(reason, () -> {
            check.run();
            return null;
        });
    }

    /** Expanded literal owner configuration, supplied afresh for each admission/revalidation. */
    public record TrustedConfiguration(
            Path taskRoot,
            Map<String, Path> projects,
            Map<String, AgentConfiguration> agents,
            Map<String, ExecutionPolicy> executionPolicies,
            String systemPrompt,
            KnowledgePolicy knowledgePolicy,
            Set<String> conflicts,
            Set<String> costBudgetDisabledProviders) {
        public TrustedConfiguration(
                final Path taskRoot,
                final Map<String, Path> projects,
                final Map<String, AgentConfiguration> agents,
                final Map<String, ExecutionPolicy> executionPolicies,
                final String systemPrompt,
                final KnowledgePolicy knowledgePolicy,
                final Set<String> conflicts) {
            this(taskRoot, projects, agents, executionPolicies, systemPrompt, knowledgePolicy, conflicts, Set.of());
        }

        public TrustedConfiguration {
            Objects.requireNonNull(taskRoot);
            projects = Map.copyOf(projects);
            agents = Map.copyOf(agents);
            executionPolicies = Map.copyOf(executionPolicies);
            Objects.requireNonNull(systemPrompt);
            Objects.requireNonNull(knowledgePolicy);
            conflicts = Set.copyOf(conflicts);
            costBudgetDisabledProviders = Set.copyOf(costBudgetDisabledProviders);
        }
    }

    /** These ceilings only narrow the existing task sandbox; they do not qualify new tool implementations. */
    public record ExecutionPolicy(
            SandboxConfiguration sandbox,
            List<SandboxFilesystemConfiguration> filesystem,
            Set<String> tools,
            boolean repositoryControl,
            Set<String> credentials,
            WorkerRequestPolicy requestPolicy,
            io.yupiik.ia.agent.bestie.configuration.TaskSandboxFilesystem sandboxFilesystem) {
        public ExecutionPolicy(
                final SandboxConfiguration sandbox,
                final List<SandboxFilesystemConfiguration> filesystem,
                final Set<String> tools,
                final boolean repositoryControl,
                final Set<String> credentials,
                final WorkerRequestPolicy requestPolicy) {
            this(sandbox, filesystem, tools, repositoryControl, credentials, requestPolicy, null);
        }
        /** Existing owner compositions remain hard-qualified. */
        public ExecutionPolicy(
                final SandboxConfiguration sandbox,
                final List<SandboxFilesystemConfiguration> filesystem,
                final Set<String> tools,
                final boolean repositoryControl,
                final Set<String> credentials) {
            this(sandbox, filesystem, tools, repositoryControl, credentials, null);
        }

        public ExecutionPolicy(
                final SandboxConfiguration sandbox,
                final List<SandboxFilesystemConfiguration> filesystem,
                final Set<String> tools,
                final boolean repositoryControl) {
            this(sandbox, filesystem, tools, repositoryControl, Set.of());
        }

        public ExecutionPolicy {
            Objects.requireNonNull(sandbox);
            filesystem = List.copyOf(filesystem);
            tools = Set.copyOf(tools);
            credentials = credentials == null ? Set.of() : Set.copyOf(credentials);
        }
    }
}
