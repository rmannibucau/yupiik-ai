/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxHelperConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxMacOsConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxNetworkConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixConfiguration;
import io.yupiik.ia.agent.core.sandbox.SandboxPaths;
import io.yupiik.ia.agent.core.sandbox.SandboxPolicyResolver;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Headless task adapter. No provider request, integration discovery or host fallback during preparation.
 * The controller supplies explicit owner ceilings separately from CODING built-in defaults.
 * Unsupported integrations, bridges, inherited environment and hard resource guarantees are not admitted here.
 */
public final class BestieExecutionAdapter {
    private final BestieScratch scratch;

    public BestieExecutionAdapter(final BestieScratch scratch) {
        this.scratch = Objects.requireNonNull(scratch);
    }

    /** Applies optional task restrictions to an already admitted policy, never adding authority.
     * Integrations and credentials remain unsupported, even when the ordinary foreground trusts them.
     */
    public TaskScope prepare(
            final BackendSettings backend,
            final SandboxFilesystemConfiguration ownerFilesystem,
            final List<Path> controllerTrees,
            final String identity,
            final AgentMode mode,
            final Path taskDirectory,
            final Path workspace,
            final Set<String> tools,
            final List<SandboxFilesystemConfiguration> restrictions,
            final List<String> domains,
            final boolean repositoryControl,
            final TaskDefinition.Restrictions taskRestrictions) {
        if (taskRestrictions == null) {
            return prepare(
                    backend,
                    ownerFilesystem,
                    controllerTrees,
                    identity,
                    mode,
                    taskDirectory,
                    workspace,
                    tools,
                    restrictions,
                    domains,
                    repositoryControl);
        }
        if ((taskRestrictions.integrations() != null
                        && !taskRestrictions.integrations().isEmpty())
                || (taskRestrictions.credentials() != null
                        && !taskRestrictions.credentials().isEmpty())) {
            throw new IllegalArgumentException("unsupported-capability: task integrations and credentials");
        }
        final var narrowedTools = taskRestrictions.tools() == null ? tools : Set.copyOf(taskRestrictions.tools());
        if (!tools.containsAll(narrowedTools)) {
            throw new IllegalArgumentException("Task tools exceed admitted policy");
        }
        final var narrowedDomains =
                taskRestrictions.network() == null || taskRestrictions.network().allowedDomains() == null
                        ? domains
                        : taskRestrictions.network().allowedDomains();
        new SandboxPolicyResolver().requireNetworkSubset(narrowedDomains, domains);
        final var layers = new ArrayList<>(restrictions);
        final var fs = taskRestrictions.filesystem();
        if (fs != null) {
            layers.add(
                    new SandboxFilesystemConfiguration(fs.allowRead(), fs.allowWrite(), fs.denyRead(), fs.denyWrite()));
        }
        return prepare(
                backend,
                ownerFilesystem,
                controllerTrees,
                identity,
                mode,
                taskDirectory,
                workspace,
                narrowedTools,
                layers,
                narrowedDomains,
                repositoryControl);
    }

    /** Backend configuration contributes helper/platform settings and the owner network ceiling only.
     * ownerFilesystem contains only explicit owner policy, not the ordinary CODING built-ins.
     * controllerTrees must include all configured ordinary/Bestie homes and other controller-owned storage.
     */
    public TaskScope prepare(
            final BackendSettings backend,
            final SandboxFilesystemConfiguration ownerFilesystem,
            final List<Path> controllerTrees,
            final String identity,
            final AgentMode mode,
            final Path taskDirectory,
            final Path workspace,
            final Set<String> tools,
            final List<SandboxFilesystemConfiguration> restrictions,
            final List<String> domains,
            final boolean repositoryControl) {
        final var protectedPaths = new ArrayList<String>();
        if (controllerTrees.isEmpty()
                || controllerTrees.stream()
                        .anyMatch(tree -> SandboxPaths.canonical(tree).equals(workspace))) {
            throw new IllegalArgumentException(
                    "Controller storage roots are required and cannot be the task workspace");
        }
        controllerTrees.forEach(tree -> protect(tree, workspace, protectedPaths));
        final var deniedReads = new ArrayList<>(List.of(
                "~/.ssh",
                "~/.aws",
                "~/.gnupg",
                "~/.bashrc",
                "glob:~/.m2/settings*.xml",
                "glob:${projectdir}/.env*",
                "glob:${projectdir}/**/.env*"));
        deniedReads.addAll(protectedPaths);
        final var deniedWrites = new ArrayList<>(deniedReads);
        deniedWrites.addAll(List.of(
                "${projectdir}/.yca", "${workdir}/.yca", "${projectdir}/AGENTS.md", "glob:${projectdir}/**/AGENTS.md"));
        final var defaults = new SandboxFilesystemConfiguration(
                List.of("${projectdir}", "${workdir}", "${tempdir}"),
                List.of("${projectdir}", "${workdir}", "${tempdir}"),
                List.copyOf(deniedReads),
                List.copyOf(deniedWrites));
        final var root = new SandboxConfiguration(
                true,
                backend.helper(),
                defaults,
                new SandboxNetworkConfiguration(backend.allowedDomains()),
                List.of(),
                backend.macOs(),
                new SandboxEnvironmentConfiguration(List.of(), Map.of()),
                new SandboxUnixConfiguration(List.of()));
        final var layers = new ArrayList<SandboxFilesystemConfiguration>();
        if (ownerFilesystem != null) {
            layers.add(ownerFilesystem);
        }
        layers.addAll(restrictions);
        // No runtime or child process can own this scope until preparation returns successfully.
        final var attemptScratch = scratch.createScope();
        try {
            final var policy = new TaskSandboxPolicy(
                    identity,
                    mode,
                    taskDirectory,
                    workspace,
                    attemptScratch,
                    tools,
                    layers,
                    domains,
                    repositoryControl);
            // Preflight conflicts before runtime allocation. Never remove explicit owner denies to make Git/scratch
            // work.
            new SandboxPolicyResolver().resolve(root, policy);
            return new TaskScope(root, policy);
        } catch (final RuntimeException | Error failure) {
            try {
                // Preparation does not populate scratch. Do not recursively delete unexpected contents.
                Files.delete(attemptScratch);
            } catch (final IOException | RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private void protect(final Path tree, final Path workspace, final List<String> denied) {
        if (Files.isSymbolicLink(tree)) {
            throw new IllegalArgumentException("Controller storage tree must not contain symlinks: " + tree);
        }
        final var actual = SandboxPaths.canonical(tree.toAbsolutePath().normalize());
        if (actual.equals(workspace)) {
            return;
        }
        if (actual.startsWith(workspace)) {
            throw new IllegalArgumentException("Task workspace must not contain controller storage: " + actual);
        }
        if (!workspace.startsWith(actual)) {
            denied.add(actual.toString());
            return;
        }
        // No blanket ancestor-home deny: protect each controller subtree except the admitted workspace chain.
        try (final var children = Files.list(actual)) {
            children.forEach(child -> protect(child, workspace, denied));
        } catch (final IOException error) {
            throw new IllegalStateException("Cannot enumerate controller storage for task admission: " + actual, error);
        }
    }

    /** Serializable worker launch inputs can reconstruct this typed scope; no ambient coordinator workdir. */
    public record BackendSettings(
            SandboxHelperConfiguration helper, SandboxMacOsConfiguration macOs, List<String> allowedDomains) {
        public BackendSettings {
            Objects.requireNonNull(helper);
            Objects.requireNonNull(macOs);
            allowedDomains = List.copyOf(allowedDomains);
        }
    }

    public record TaskScope(SandboxConfiguration root, TaskSandboxPolicy policy) {
        public SessionRuntime createRuntime(
                final SessionRuntimeFactory factory,
                final String sessionKey,
                final String sessionId,
                final List<EmbeddedTool> builtins) {
            return factory.createTask(sessionKey, sessionId, builtins, root, policy);
        }
    }
}
