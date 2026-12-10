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
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.sandbox.SandboxPolicyResolver;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.IOException;
import java.io.UncheckedIOException;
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

/**
 * Model-free production admission for sandbox-adapted builtin workers. The trusted snapshot
 * supplier must resolve owner configuration, never request/model data. No default grants or dynamic
 * prompt loaders are used. Changes conservatively block existing runs rather than refreshing pins.
 */
public final class BestieAdmissionAuthority implements AdmissionAuthority {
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
        require(catalog.get().revision().equals(definitions.revision()), "configuration changed during admission");
        final var settings = trusted.get();
        final var session = resolve(settings, taskId, task, true);
        final var references = validation.normalizeKnowledge(task);
        final var metadata = new HashMap<String, TaskValidationService.KnowledgeItem>();
        references.forEach(
                ref -> metadata.put(ref.id(), new TaskValidationService.KnowledgeItem(ref.kind(), "available")));
        final var bindings = bindings(settings, task, metadata);
        final var validated = validation.validate(taskId, task, inputs, bindings);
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
                "runtime disclosure denied");
        final var id = "bestie-worker-" + UUID.randomUUID();
        final var selected = knowledge.pin(
                UUID.randomUUID().toString(),
                id,
                task.project(),
                task.prompt(),
                destination,
                required,
                optional,
                24000,
                clock.instant());
        metadata.clear();
        selected.documents()
                .forEach(document -> metadata.put(
                        document.id(),
                        new TaskValidationService.KnowledgeItem(
                                document.kind().name().toLowerCase(java.util.Locale.ROOT), "available")));
        final var actualBindings = bindings(settings, task, metadata);
        validation.validate(taskId, task, validated.inputs(), actualBindings);
        final var content = new HashMap<>(Map.of(
                WorkerSessionPin.KEY, mapper.toString(session),
                BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY, selected.id(),
                BestieWorkerComposition.POLICY_PIN_KEY, mapper.toString(settings.knowledgePolicy())));
        if (customTools != null) {
            content.put(BestieCustomTools.PIN, mapper.toString(customTools.select(task)));
        }
        final var claims = new ArrayList<String>();
        claims.add("workspace:" + session.workspace());
        if (session.countOnly()) {
            // Durable disclosure: ledger token fields are unused, not observed zero usage.
            content.put(WorkerRequestPolicy.TOKEN_USAGE_PIN, "UNQUALIFIED");
        }
        session.credentials()
                .forEach(grant -> claims.add("credential-local-trust-output-disclosure:" + grant.reference() + ":"
                        + grant.revision() + ":" + grant.fingerprint() + ":" + grant.environment()));
        workers.qualify(new CoordinatorModels.RunSpec(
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
                null));
        return new Pin(actualBindings, content, claims);
    }

    @Override
    public void revalidate(final CoordinatorModels.RunSpec spec) {
        require("agent-task".equals(spec.action()), "agent task action required");
        // Validate the live catalog, but its edit revision is not revocation authority for an
        // admitted specification: schedule pause/removal and unrelated edits only affect new work.
        // Resolve the retained task against current trusted dependencies below, without refreshing pins.
        catalog.get();
        final var settings = trusted.get();
        final var current = resolve(settings, spec.taskId(), spec.task(), false);
        final var retained =
                mapper.fromString(WorkerSessionPin.class, spec.pins().get(WorkerSessionPin.KEY));
        require(current.equals(retained), "trusted runtime configuration changed");
        require(
                settings.knowledgePolicy()
                        .equals(mapper.fromString(
                                KnowledgePolicy.class, spec.pins().get(BestieWorkerComposition.POLICY_PIN_KEY))),
                "runtime policy changed");
        require(spec.claims().contains("workspace:" + current.workspace()), "physical workspace claim missing");
        final var required = validation.normalizeKnowledge(spec.task()).stream()
                .filter(reference -> !Boolean.FALSE.equals(reference.required()))
                .toList();
        if (!required.isEmpty()) {
            final var liveKnowledge = knowledge.current();
            for (final var reference : required) {
                final var document = liveKnowledge.get(reference.id());
                require(
                        document != null && document.state() == BestieKnowledgeService.State.ACTIVE,
                        "not-ready: required knowledge no longer has current active support");
            }
        }
        // Loads the ORIGINAL durable knowledge pin and checks all current authority constraints.
        // Backend health is probed at admission/runtime construction, not on each control exchange.
        if (customTools != null) {
            customTools.revalidate(spec);
        }
        workers.revalidateAuthority(spec);
    }

    private WorkerSessionPin resolve(
            final TrustedConfiguration settings,
            final String taskId,
            final TaskDefinition task,
            final boolean prepare) {
        TaskValidationService.identifier(taskId, "task");
        final var agent = settings.agents().get(task.agent());
        final var policy = settings.executionPolicies().get(task.executionPolicy());
        final var project = settings.projects().get(task.project());
        require(
                agent != null && policy != null && project != null,
                "trusted agent/project/execution policy unavailable");
        require(agent.name().equals(task.agent()), "agent identity changed");
        require(task.instructions() == null || task.instructions().isEmpty(), "instruction references unsupported");
        require(
                task.knowledge() == null
                        || ((task.knowledge().scopes() == null
                                        || task.knowledge().scopes().isEmpty())
                                && (task.knowledge().providerExceptions() == null
                                        || task.knowledge().providerExceptions().isEmpty())),
                "custom knowledge scopes/exceptions unsupported");
        final var restrictions = task.restrictions();
        require(restrictions != null && restrictions.tools() != null, "explicit tool ceiling required");
        final var grants = credentials.select(
                restrictions.credentials(), restrictions.environment(), policy.credentials(), task.modelRef());
        require(grants.isEmpty() || restrictions.tools().contains("bash"), "credentials require command capability");
        require(
                policy.sandbox().environment() != null
                        && policy.sandbox().environment().inherit().isEmpty()
                        && policy.sandbox().environment().set().isEmpty(),
                "worker pins cannot retain literal or inherited command credentials");
        require(
                task.reports() == null
                        || !Boolean.TRUE.equals(task.reports().enabled())
                        || restrictions.tools().contains("artifact_output"),
                "worker report publication requires the admitted artifact_output capability");
        final var domains =
                restrictions.network() == null || restrictions.network().allowedDomains() == null
                        ? List.<String>of()
                        : restrictions.network().allowedDomains();
        new SandboxPolicyResolver()
                .requireNetworkSubset(domains, policy.sandbox().network().allowedDomains());
        require(
                policy.tools().containsAll(restrictions.tools())
                        && agent.tools() != null
                        && agent.tools().containsAll(restrictions.tools()),
                "tool exceeds trusted ceiling");
        require(task.modelRef() != null, "explicit provider/model required");
        final var provider = providers.providers().stream()
                .filter(p -> task.modelRef().startsWith("$" + p.id() + "/"))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unsupported-capability: exact route unavailable"));
        final var model = task.modelRef().substring(provider.id().length() + 2);
        if (policy.requestPolicy() != null) {
            policy.requestPolicy().checkRoute(provider, model);
            policy.requestPolicy().checkTask(task);
        }
        final var root = real(settings.taskRoot());
        final var taskDirectory = directory(root.resolve(taskId), prepare);
        final var projectDirectory = real(project);
        final var workspace = task.workspace() == null
                ? directory(taskDirectory.resolve("workspace"), prepare)
                : real(Path.of(task.workspace().path()));
        require(
                task.workspace() == null || workspace.startsWith(projectDirectory),
                "workspace outside trusted project");
        require(Files.isDirectory(workspace), "workspace directory required");
        require(!taskDirectory.startsWith(workspace), "workspace exposes controller task directory");
        return new WorkerSessionPin(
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
                grants,
                policy.requestPolicy(),
                settings.costBudgetDisabledProviders().contains(provider.id())
                        && (policy.requestPolicy() == null
                                || !policy.requestPolicy().countOnly()),
                task.enrichment());
    }

    private TaskValidationService.Bindings bindings(
            final TrustedConfiguration settings,
            final TaskDefinition task,
            final Map<String, TaskValidationService.KnowledgeItem> metadata) {
        return new TaskValidationService.Bindings(
                settings.agents().keySet(),
                settings.projects().keySet(),
                settings.executionPolicies().keySet(),
                Set.of(task.modelRef()),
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

    private static Path directory(final Path path, final boolean prepare) {
        try {
            if (prepare) {
                Files.createDirectories(path);
            }
            final var physical = real(path);
            require(physical.equals(path), "task directory aliases unsupported");
            return physical;
        } catch (final IOException failure) {
            throw new UncheckedIOException("Task directory unavailable", failure);
        }
    }

    private static Path real(final Path path) {
        try {
            require(path.isAbsolute(), "absolute trusted path required");
            return path.toRealPath();
        } catch (final IOException failure) {
            throw new UncheckedIOException("Worker path unavailable", failure);
        }
    }

    private static void require(final boolean condition, final String reason) {
        if (!condition) {
            throw new IllegalArgumentException("unsupported-capability: " + reason);
        }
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
            WorkerRequestPolicy requestPolicy) {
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
