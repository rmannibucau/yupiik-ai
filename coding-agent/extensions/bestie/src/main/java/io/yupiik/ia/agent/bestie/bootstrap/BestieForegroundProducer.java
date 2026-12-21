/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningPublication;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningSourceConfiguration;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieChildSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundPresets;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundProjects;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundResources;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundRoutes;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTool;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.agent.AgentModelResolver;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.agent.SubagentRunner;
import io.yupiik.ia.agent.core.cli.Symbols;
import io.yupiik.ia.agent.core.cli.ToolPresenter;
import io.yupiik.ia.agent.core.cli.prompt.Prompt;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ProviderConcurrencyGates;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.shell.AnsiShellIO;
import io.yupiik.ia.agent.core.shell.RunShellFrontend;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import io.yupiik.ia.agent.core.snapshot.SnapshotStore;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Lazy local entry composition; borrows the shared learning and ordinary core authorities. */
@DefaultScoped
public class BestieForegroundProducer {
    @Bean
    @ApplicationScoped
    public BestieForegroundResources foregroundResources(
            final ChatClient chatClient,
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ProviderManager providers,
            final Clock clock,
            final ProviderConcurrencyGates gates,
            final SessionRuntimeFactory runtimes,
            final BestieConfigurationService settings,
            final SubagentRegistry subagents,
            final SubagentRunner runner,
            final FileSessionStore store,
            final SnapshotStore snapshots,
            final AgentProvider agents,
            final AgentModelResolver models,
            final BestieActivityOwners observations,
            final BestieManagement management,
            final BestieManagement.Owner owner) {
        final var resources = new BestieForegroundResources(
                chatClient,
                configuration,
                mapper,
                providers,
                clock,
                gates,
                runtimes,
                () -> settings.resolve().settings().execution().foregroundTools(),
                () -> new BestieScratch(settings.resolve().settings()).createScope(),
                () -> settings.resolve().settings().execution().foregroundMode(),
                List.of(
                        new SpawnSubagentTool(subagents, runner, store, snapshots, configuration, providers, models),
                        new CheckSubagentsTool(subagents, mapper),
                        new ListSubagentOptionsTool(agents, providers, configuration, mapper, models),
                        new BestieTaskTool(mapper, () -> management, () -> {
                            final var execution = settings.resolve().settings().execution();
                            if (execution.foregroundMode() != AgentMode.BUILD
                                    || !execution.foregroundTools().contains("bestie_tasks")) {
                                throw new SecurityException("Foreground task management is no longer enabled");
                            }
                            return owner;
                        })));
        observations.foreground(resources::activitySnapshot);
        observations.children(subagents);
        return resources;
    }

    @Bean
    @ApplicationScoped
    public BestieForegroundRoutes foregroundRoutes(final ProviderManager providers, final JsonMapper mapper) {
        return new BestieForegroundRoutes(providers, mapper);
    }

    @Bean
    @ApplicationScoped
    public BestieForegroundSessions foregroundSessions(
            final KnowledgeRecords records,
            final BestieKnowledgeService knowledge,
            final LearningSources sources,
            final BestieKnowledgeAdapter adapter,
            final BestieForegroundOwnership ownership,
            final BestieForegroundResources resources,
            final FileSessionStore store,
            final Clock clock,
            final BestieForegroundRoutes routes,
            final BestieOwnedSessionPurge transcripts) {
        return new BestieForegroundSessions(
                records,
                knowledge,
                sources,
                adapter,
                ownership,
                (session, generation, selection, authority) -> {
                    transcripts.createdForeground(session, generation);
                    return resources.create(session, generation, selection, authority);
                },
                store,
                resources,
                clock,
                routes);
    }

    @Bean
    @ApplicationScoped
    public BestieForegroundFrontend foregroundFrontend(
            final BestieForegroundSessions sessions,
            final TurnRunner turns,
            final FileSessionStore store,
            final BestieForegroundResources resources,
            final BtwAnswerer answerer,
            final BestieChildSessions children,
            final JsonMapper mapper) {
        return new BestieForegroundFrontend(sessions, turns, store, resources, answerer, children, mapper);
    }

    /** Only the private-home Owner's direct CLI input is accepted, never transcript/model metadata. */
    @Bean
    @ApplicationScoped
    public BestieForegroundCommand.EntryAuthority foregroundEntry(
            final BestieManagement.Owner owner,
            final BestieConfigurationService configuration,
            final CodingAgentConfiguration runtime,
            final FileSessionStore store,
            final BestieForegroundRoutes routes,
            final Clock clock,
            final Prompt prompt,
            final JsonMapper mapper,
            final BestieForegroundResources resources,
            final BestieForegroundSessions sessions,
            final Stdout stdout,
            final Stderr stderr) {
        return input -> {
            Objects.requireNonNull(owner, "Private-home Owner is required");
            if (!input.send() || input.prompt() == null || input.prompt().isBlank()) {
                throw new IllegalArgumentException("Explicit foreground human input is required");
            }
            final var resolved = configuration.resolve();
            final var learning = resolved.settings().learning();
            final var source = learning == null ? null : learning.sources().get("foreground");
            final var resume = input.resume() == null ? null : sessions.resumeScope(input.resume());
            final var legacy = resolved.settings().foreground() == null;
            final BestieForegroundProjects.Selection scope;
            if (legacy) {
                scope = BestieForegroundProjects.resolve(
                        resolved,
                        input.project(),
                        input.workingDir(),
                        runtime.resolveProjectDir(),
                        resume == null ? runtime.resolveWorkingDir() : resume.workdir());
                if (!matchesLearningSource(source, scope.project(), store)) {
                    throw new IllegalArgumentException("Foreground source is not authorized by trusted setup");
                }
            } else {
                var requestedProject = input.project();
                if (requestedProject == null && resume != null) {
                    requestedProject = BestieForegroundProjects.catalog(resolved).projects().stream()
                            .filter(entry -> entry.path().toString().equals(resume.project()))
                            .map(BestieForegroundProjects.Project::id)
                            .findFirst()
                            .orElse(resume.project());
                }
                var requestedWorkdir = input.workingDir();
                if (requestedWorkdir == null && resume != null) {
                    final var relative = Path.of(resume.project())
                            .relativize(resume.workdir())
                            .toString();
                    requestedWorkdir = relative.isEmpty() ? null : relative;
                }
                scope = BestieForegroundProjects.resolve(resolved, requestedProject, requestedWorkdir);
            }
            final var project = scope.project();
            final var workdir = scope.workingDirectory();
            final var dataPolicy = scope.dataPolicy();
            if (resume != null && (!project.toString().equals(resume.project()) || !workdir.equals(resume.workdir()))) {
                throw new IllegalArgumentException(
                        "Foreground project/workdir changed; start a new session to change them");
            }
            final var settings = BestieForegroundPresets.resolve(
                    store, input.resume(), input.provider(), input.model(), routes.defaults(runtime));
            final var profile = BestieForegroundPresets.profile(store, input.resume(), input.profile(), runtime);
            final var destination = routes.destination(settings);
            final var policyConfig = resolved.settings().dataPolicies().get(dataPolicy);
            if (policyConfig == null
                    || !policyConfig
                            .allowedModelRefs()
                            .contains("$" + settings.providerId() + "/" + settings.model())) {
                throw new IllegalArgumentException("Foreground exact route is outside the configured data policy; "
                        + "check --provider and --model against its allowedModelRefs ($provider/model)");
            }
            final var retention = resolved.settings().retention();
            final var age = retention == null ? Duration.ofDays(7) : Duration.parse(retention.maxAge());
            final var revision = resolved.snapshot().revision();
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    dataPolicy,
                    revision,
                    List.of(destination),
                    true,
                    true,
                    clock.instant().plus(age).toEpochMilli())));
            final var setup = learning != null
                            && Boolean.TRUE.equals(learning.enabled())
                            && (legacy
                                    || (learning.publication() != null
                                            && learning.publication() != BestieLearningPublication.off
                                            && source != null
                                            && dataPolicy.equals(source.dataPolicy())
                                            && matchesLearningSource(source, project, store)))
                    ? new LearningSources.Setup("foreground", revision, policy, true, false)
                    : null;
            final var selection = new BestieForegroundSessions.Selection(
                    workdir,
                    project.toString(),
                    destination,
                    policy,
                    input.prompt(),
                    Set.of(),
                    24000,
                    null,
                    settings,
                    profile);
            resources.validate(selection);
            final var remember = input.remember() == null
                    ? null
                    : new BestieKnowledgeService.HumanInstruction("bestie-cli", input.remember(), project.toString());
            return new BestieForegroundCommand.Entry(
                    new BestieForegroundFrontend.Admission(setup, selection, remember),
                    new RunShellFrontend(false, ToolOutputVisibility.HIDDEN, new ToolPresenter(mapper), stdout, stderr),
                    new AnsiShellIO(
                            prompt,
                            new Symbols(true),
                            () -> Thread.currentThread().interrupt(),
                            stdout,
                            stderr));
        };
    }

    private static boolean matchesLearningSource(
            final BestieLearningSourceConfiguration source, final Path project, final FileSessionStore store) {
        if (source == null
                || source.path() == null
                || !source.sessions().isEmpty()
                || !source.projects().contains(project.toString())) {
            return false;
        }
        try {
            return real(Path.of(source.path())).equals(real(store.dir()));
        } catch (final IllegalArgumentException unavailable) {
            return false;
        }
    }

    private static Path real(final Path path) {
        try {
            final var real = path.toRealPath();
            if (!Files.isDirectory(real)) {
                throw new IllegalArgumentException("Foreground directory required");
            }
            return real;
        } catch (final IOException failure) {
            throw new UncheckedIOException("Foreground trusted directory is unavailable", failure);
        }
    }
}
