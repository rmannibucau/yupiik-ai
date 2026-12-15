/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.configuration.TaskSandboxFilesystem;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxNetworkConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixConfiguration;
import io.yupiik.ia.agent.core.sandbox.SandboxCredentialGrant;
import java.util.List;
import java.util.Map;

/** Private admission content, not caller/model configuration. All prose is already expanded at admission. */
@JsonModel
public record WorkerSessionPin(
        String providerId,
        String model,
        String endpoint,
        String providerDigest,
        String configurationDigest,
        String systemPrompt,
        String agentPrompt,
        String taskDirectory,
        String workspace,
        SandboxConfiguration sandbox,
        List<SandboxFilesystemConfiguration> filesystem,
        List<String> domains,
        List<String> tools,
        long inputUpperBound,
        int outputUpperBound,
        boolean repositoryControl,
        List<SandboxCredentialGrant> credentials,
        WorkerRequestPolicy requestPolicy,
        boolean costBudgetDisabled,
        TaskDefinition.Enrichment enrichment,
        String compactionModel,
        TaskSandboxFilesystem sandboxFilesystem) {
    public static final String KEY = "bestie.worker-session.v1";

    public WorkerSessionPin(
            final String providerId,
            final String model,
            final String endpoint,
            final String providerDigest,
            final String configurationDigest,
            final String systemPrompt,
            final String agentPrompt,
            final String taskDirectory,
            final String workspace,
            final SandboxConfiguration sandbox,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> domains,
            final List<String> tools,
            final long inputUpperBound,
            final int outputUpperBound,
            final boolean repositoryControl,
            final List<SandboxCredentialGrant> credentials,
            final WorkerRequestPolicy requestPolicy,
            final boolean costBudgetDisabled,
            final TaskDefinition.Enrichment enrichment,
            final String compactionModel) {
        this(
                providerId,
                model,
                endpoint,
                providerDigest,
                configurationDigest,
                systemPrompt,
                agentPrompt,
                taskDirectory,
                workspace,
                sandbox,
                filesystem,
                domains,
                tools,
                inputUpperBound,
                outputUpperBound,
                repositoryControl,
                credentials,
                requestPolicy,
                costBudgetDisabled,
                enrichment,
                compactionModel,
                null);
    }

    public SandboxConfiguration effectiveSandbox() {
        return sandboxFilesystem == null ? sandbox : sandboxFilesystem.apply(sandbox);
    }

    public WorkerSessionPin(
            final String providerId,
            final String model,
            final String endpoint,
            final String providerDigest,
            final String configurationDigest,
            final String systemPrompt,
            final String agentPrompt,
            final String taskDirectory,
            final String workspace,
            final SandboxConfiguration sandbox,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> domains,
            final List<String> tools,
            final long inputUpperBound,
            final int outputUpperBound,
            final boolean repositoryControl,
            final List<SandboxCredentialGrant> credentials,
            final WorkerRequestPolicy requestPolicy,
            final boolean costBudgetDisabled,
            final TaskDefinition.Enrichment enrichment) {
        this(
                providerId,
                model,
                endpoint,
                providerDigest,
                configurationDigest,
                systemPrompt,
                agentPrompt,
                taskDirectory,
                workspace,
                sandbox,
                filesystem,
                domains,
                tools,
                inputUpperBound,
                outputUpperBound,
                repositoryControl,
                credentials,
                requestPolicy,
                costBudgetDisabled,
                enrichment,
                null);
    }

    public WorkerSessionPin(
            final String providerId,
            final String model,
            final String endpoint,
            final String providerDigest,
            final String configurationDigest,
            final String systemPrompt,
            final String agentPrompt,
            final String taskDirectory,
            final String workspace,
            final SandboxConfiguration sandbox,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> domains,
            final List<String> tools,
            final long inputUpperBound,
            final int outputUpperBound,
            final boolean repositoryControl,
            final List<SandboxCredentialGrant> credentials,
            final WorkerRequestPolicy requestPolicy,
            final boolean costBudgetDisabled) {
        this(
                providerId,
                model,
                endpoint,
                providerDigest,
                configurationDigest,
                systemPrompt,
                agentPrompt,
                taskDirectory,
                workspace,
                sandbox,
                filesystem,
                domains,
                tools,
                inputUpperBound,
                outputUpperBound,
                repositoryControl,
                credentials,
                requestPolicy,
                costBudgetDisabled,
                null);
    }

    /** Missing opt-out in old durable pins remains false. */
    public WorkerSessionPin(
            final String providerId,
            final String model,
            final String endpoint,
            final String providerDigest,
            final String configurationDigest,
            final String systemPrompt,
            final String agentPrompt,
            final String taskDirectory,
            final String workspace,
            final SandboxConfiguration sandbox,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> domains,
            final List<String> tools,
            final long inputUpperBound,
            final int outputUpperBound,
            final boolean repositoryControl,
            final List<SandboxCredentialGrant> credentials,
            final WorkerRequestPolicy requestPolicy) {
        this(
                providerId,
                model,
                endpoint,
                providerDigest,
                configurationDigest,
                systemPrompt,
                agentPrompt,
                taskDirectory,
                workspace,
                sandbox,
                filesystem,
                domains,
                tools,
                inputUpperBound,
                outputUpperBound,
                repositoryControl,
                credentials,
                requestPolicy,
                false);
    }

    /** Source compatibility: old pins and callers retain hard-qualified semantics. */
    public WorkerSessionPin(
            final String providerId,
            final String model,
            final String endpoint,
            final String providerDigest,
            final String configurationDigest,
            final String systemPrompt,
            final String agentPrompt,
            final String taskDirectory,
            final String workspace,
            final SandboxConfiguration sandbox,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> domains,
            final List<String> tools,
            final long inputUpperBound,
            final int outputUpperBound,
            final boolean repositoryControl,
            final List<SandboxCredentialGrant> credentials) {
        this(
                providerId,
                model,
                endpoint,
                providerDigest,
                configurationDigest,
                systemPrompt,
                agentPrompt,
                taskDirectory,
                workspace,
                sandbox,
                filesystem,
                domains,
                tools,
                inputUpperBound,
                outputUpperBound,
                repositoryControl,
                credentials,
                null);
    }

    public boolean countOnly() {
        return requestPolicy != null && requestPolicy.countOnly();
    }

    public WorkerSessionPin(
            final String providerId,
            final String model,
            final String endpoint,
            final String providerDigest,
            final String configurationDigest,
            final String systemPrompt,
            final String agentPrompt,
            final String taskDirectory,
            final String workspace,
            final SandboxConfiguration sandbox,
            final List<SandboxFilesystemConfiguration> filesystem,
            final List<String> domains,
            final List<String> tools,
            final long inputUpperBound,
            final int outputUpperBound,
            final boolean repositoryControl) {
        this(
                providerId,
                model,
                endpoint,
                providerDigest,
                configurationDigest,
                systemPrompt,
                agentPrompt,
                taskDirectory,
                workspace,
                sandbox,
                filesystem,
                domains,
                tools,
                inputUpperBound,
                outputUpperBound,
                repositoryControl,
                List.of());
    }

    public WorkerSessionPin {
        enrichment = TaskDefinition.Enrichment.selected(enrichment);
        TaskValidationService.validateEnrichment(enrichment, tools);
        // Validate before freezing or serializing: this record is durable authority, not a transport
        // for resolved credentials. Legacy pins with no reference list grant nothing.
        credentials = credentials == null ? List.of() : List.copyOf(credentials);
        if (credentials.size() > 32
                || credentials.stream()
                                .map(grant -> grant.reference())
                                .distinct()
                                .count()
                        != credentials.size()
                || credentials.stream()
                                .map(grant -> grant.environment())
                                .distinct()
                                .count()
                        != credentials.size()
                || (!credentials.isEmpty() && !tools.contains("bash"))) {
            throw new IllegalArgumentException("Invalid worker credential ceiling");
        }

        if (sandbox != null
                && sandbox.environment() != null
                && (!sandbox.environment().inherit().isEmpty()
                        || !sandbox.environment().set().isEmpty())) {
            throw new IllegalArgumentException("unsupported-capability: worker pins cannot retain command credentials");
        }
        filesystem = filesystem.stream().map(WorkerSessionPin::freeze).toList();
        domains = List.copyOf(domains);
        tools = List.copyOf(tools);
        if (sandbox != null) {
            sandbox = new SandboxConfiguration(
                    sandbox.enabled(),
                    sandbox.helper(),
                    freeze(sandbox.filesystem()),
                    sandbox.network() == null
                            ? null
                            : new SandboxNetworkConfiguration(
                                    List.copyOf(sandbox.network().allowedDomains())),
                    sandbox.trustedIntegrations() == null ? null : List.copyOf(sandbox.trustedIntegrations()),
                    sandbox.macOs(),
                    sandbox.environment() == null
                            ? null
                            : new SandboxEnvironmentConfiguration(
                                    List.copyOf(sandbox.environment().inherit()),
                                    Map.copyOf(sandbox.environment().set())),
                    sandbox.unix() == null
                            ? null
                            : new SandboxUnixConfiguration(
                                    List.copyOf(sandbox.unix().socketBridges())));
        }
    }

    public boolean permitsEnrichmentTool(final String name) {
        return TaskDefinition.Enrichment.permits(enrichment, name);
    }

    private static SandboxFilesystemConfiguration freeze(final SandboxFilesystemConfiguration fs) {
        return fs == null
                ? null
                : new SandboxFilesystemConfiguration(
                        freeze(fs.allowRead()), freeze(fs.allowWrite()), freeze(fs.denyRead()), freeze(fs.denyWrite()));
    }

    private static List<String> freeze(final List<String> values) {
        return values == null ? null : List.copyOf(values);
    }
}
