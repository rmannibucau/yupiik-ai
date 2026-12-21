/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.DEFAULT_ACCESS_LIFETIME_ISO;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.DEFAULT_ALGORITHM_NAME;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.DEFAULT_ISSUER;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.DEFAULT_PRIVATE_KEY_FILE;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.DEFAULT_REFRESH_LIFETIME_ISO;
import static io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.DEFAULT_STATELESS;

import io.yupiik.fusion.framework.build.api.configuration.ConfigurationModel;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.git.BestieGitPolicy;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerCredentials.Reference;
import io.yupiik.ia.agent.bestie.runtime.WorkerRequestPolicy;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import java.util.List;
import java.util.Map;

/** Schema model for the raw Bestie declarations alongside {@link BestieConfiguration}; not a runtime parser. */
@JsonModel
@ConfigurationModel
public record BestieConfigurationDeclarations(
        @Property(documentation = "IDs to remove when merging this configuration with inherited settings.")
        Inheritance inheritance,

        @Property(documentation = "Owner-defined execution boundaries for tasks, keyed by policy ID.")
        Map<String, ExecutionPolicy> executionPolicies,

        @Property(
                documentation =
                        "Owner-defined references to worker credentials, keyed by reference ID. Do not put secret values here.")
        Map<String, Reference> credentialReferences,

        @Property(documentation = "Settings and owner-defined repository grants for mediated Git access.")
        BestieGitPolicy.Settings git,

        @Property(documentation = "Reusable task definitions, keyed by task ID.")
        Map<String, TaskDefinition> tasks,

        @Property(documentation = "Scheduled actions and their triggers, keyed by automation ID.")
        Map<String, AutomationDefinition> automations,

        @Property(documentation = "Settings for the Bestie management interface.")
        Management management,

        @Property(documentation = "Global JWT policy for all Bestie web listeners. Not configurable per project.")
        Jwt jwt) {
    /** Fusion binds the ISO-8601 strings; the JWT policy converts and validates the typed durations. */
    @JsonModel
    @RootConfiguration("bestie.jwt")
    public record Jwt(
            @Property(
                    defaultValue = "\"" + DEFAULT_ISSUER + "\"",
                    documentation = "JWT issuer, without whitespace or controls.")
            String issuer,

            @Property(
                    defaultValue = "io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration.Algorithm."
                            + DEFAULT_ALGORITHM_NAME,
                    documentation = "RSA signing algorithm.")
            BestieJwtConfiguration.Algorithm algorithm,

            @Property(
                    defaultValue = "\"" + DEFAULT_ACCESS_LIFETIME_ISO + "\"",
                    documentation = "Access lifetime as a positive ISO-8601 duration.")
            String accessLifetime,

            @Property(
                    defaultValue = "\"" + DEFAULT_REFRESH_LIFETIME_ISO + "\"",
                    documentation = "Refresh lifetime as a positive ISO-8601 duration.")
            String refreshLifetime,

            @Property(defaultValue = "" + DEFAULT_STATELESS, documentation = "Whether to use stateless JWT sessions.")
            boolean stateless,

            @Property(
                    defaultValue = "\"" + DEFAULT_PRIVATE_KEY_FILE + "\"",
                    documentation = "Absolute path to the RSA signing key, or empty for an ephemeral key.")
            String privateKeyFile) {}

    @JsonModel
    public record Management(
            @Property(documentation = "Access policy and model route for management chat.")
            ManagementChat chat) {}

    /** Schema metadata; the document parser enforces the boolean-or-AUTO union. */
    @JsonModel
    public record ManagementChat(
            @Property(
                    documentation = "Defaults to AUTO (authenticated admins only). Use true for all authenticated"
                            + " users, subject to tool permissions, or false to disable chat.")
            String enabled,

            @Property(documentation = "Exact $provider/model reference. Chat has no default route.")
            String modelRef) {}

    /** IDs to remove from the merged configuration. */
    @JsonModel
    public record Inheritance(
            @Property(documentation = "Provider IDs to remove from the merged settings.")
            List<String> removeProviderIds,

            @Property(documentation = "Project IDs to remove from the merged settings.")
            List<String> removeProjectIds,

            @Property(documentation = "Execution policy IDs to remove from the merged settings.")
            List<String> removeExecutionPolicyIds,

            @Property(documentation = "Task IDs to remove from the merged settings.")
            List<String> removeTaskIds,

            @Property(documentation = "Automation IDs to remove from the merged settings.")
            List<String> removeAutomationIds,

            @Property(documentation = "Data policy IDs to remove from the merged settings.")
            List<String> removeDataPolicyIds,

            @Property(documentation = "Learning source IDs to remove from the merged settings.")
            List<String> removeLearningSourceIds) {}

    /** Includes the Git grant ceiling, which is read from the raw policy rather than the worker projection. */
    @JsonModel
    public record ExecutionPolicy(
            @Property(documentation = "Worker sandbox settings for this execution policy.")
            SandboxConfiguration sandbox,

            @Property(documentation = "Additional filesystem policy layers that constrain task access.")
            List<SandboxFilesystemConfiguration> filesystem,

            @Property(documentation = "Opt in to owner-composed filesystem grants for tasks using this policy.")
            TaskSandboxFilesystem sandboxFilesystem,

            @Property(documentation = "Tool IDs this policy permits tasks to use.")
            List<String> tools,

            @Property(
                    documentation =
                            "Whether this policy permits control of local Git repository metadata, subject to sandbox rules.")
            Boolean repositoryControl,

            @Property(documentation = "Credential reference IDs this policy allows tasks to request.")
            List<String> credentials,

            @Property(
                    documentation =
                            "Worker model request accounting policy and, for free request counting, the exact allowed route.")
            WorkerRequestPolicy requestPolicy,

            @Property(documentation = "Mediated Git grant IDs that tasks under this policy may request.")
            List<String> gitGrants) {}
}
