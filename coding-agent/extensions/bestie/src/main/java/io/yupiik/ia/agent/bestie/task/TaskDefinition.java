/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;
import java.util.Map;

/** Owner-authored task data, not an execution or activation grant. Null denotes omission only before validation. */
@JsonModel
public record TaskDefinition(
        @Property(documentation = "Human-readable task name.")
        String name,

        @Property(documentation = "ID of the configured agent that runs this task.")
        String agent,

        @Property(documentation = "Skill IDs to include as required knowledge references.")
        List<String> skills,

        @Property(documentation = "Instruction IDs to include as required knowledge references.")
        List<String> instructions,

        @Property(documentation = "ID of the trusted project associated with this task.")
        String project,

        @Property(documentation = "Optional existing project workspace to use instead of a task-managed workspace.")
        Workspace workspace,

        @Property(documentation = "Instructions given to the agent for this task.")
        String prompt,

        @Property(documentation = "ID of the owner-defined execution policy that bounds this task.")
        String executionPolicy,

        @Property(documentation = "Agent operating mode: PLAN or BUILD.")
        String mode,

        @Property(documentation = "Accepted input definitions, keyed by input name.")
        Map<String, Input> inputs,

        @Property(documentation = "Task-specific access restrictions and selections within the owner policy.")
        Restrictions restrictions,

        @Property(documentation = "Model reference in $providerId/model form for worker execution.")
        String modelRef,

        @Property(
                documentation =
                        "Fallback model references. Worker execution currently requires this list to be empty or omitted.")
        List<String> fallbackModelRefs,

        @Property(
                documentation =
                        "Knowledge scopes, explicit references, and provider exceptions requested by this task.")
        Knowledge knowledge,

        @Property(documentation = "Time, usage, and output ceilings for the run and its invocations.")
        Limits limits,

        @Property(documentation = "Optional policy for continuing the same run in later invocations.")
        Continuation continuation,

        @Property(documentation = "Report generation, size, and retention settings for this task.")
        Reports reports,

        @Property(documentation = "Conflict keys used to prevent concurrent runs that share a key.")
        List<String> conflicts,

        @Property(documentation = "Destination for task result notifications.")
        Delivery delivery,

        @Property(
                documentation =
                        "Opt in to workspace-local structural graph or pre-generated Maven knowledge lookups. Both are off when omitted.")
        Enrichment enrichment) {
    public TaskDefinition(
            final String name,
            final String agent,
            final List<String> skills,
            final List<String> instructions,
            final String project,
            final Workspace workspace,
            final String prompt,
            final String executionPolicy,
            final String mode,
            final Map<String, Input> inputs,
            final Restrictions restrictions,
            final String modelRef,
            final List<String> fallbackModelRefs,
            final Knowledge knowledge,
            final Limits limits,
            final Continuation continuation,
            final Reports reports,
            final List<String> conflicts,
            final Delivery delivery) {
        this(
                name,
                agent,
                skills,
                instructions,
                project,
                workspace,
                prompt,
                executionPolicy,
                mode,
                inputs,
                restrictions,
                modelRef,
                fallbackModelRefs,
                knowledge,
                limits,
                continuation,
                reports,
                conflicts,
                delivery,
                null);
    }

    @JsonModel
    public record Enrichment(
            @Property(documentation = "Enable on-demand, model-free Java indexing with the admitted code_resolve tool.")
            boolean structuralCodeGraph,

            @Property(
                    documentation =
                            "Enable on-demand reads of pre-generated dependency knowledge in the workspace with the admitted maven_knowledge_content tool.")
            boolean mavenRepositoryKnowledge) {
        public static final String GRAPH_TOOL = "code_resolve";
        public static final String MAVEN_TOOL = "maven_knowledge_content";

        public static Enrichment selected(final Enrichment value) {
            return value == null || (!value.structuralCodeGraph && !value.mavenRepositoryKnowledge) ? null : value;
        }

        public static boolean permits(final Enrichment value, final String tool) {
            return value != null
                    && switch (tool) {
                        case GRAPH_TOOL -> value.structuralCodeGraph;
                        case MAVEN_TOOL -> value.mavenRepositoryKnowledge;
                        default -> false;
                    };
        }

        public static boolean isScopedTool(final String tool) {
            return GRAPH_TOOL.equals(tool) || MAVEN_TOOL.equals(tool);
        }
    }

    public TaskDefinition {
        skills = skills == null ? null : List.copyOf(skills);
        instructions = instructions == null ? null : List.copyOf(instructions);
        inputs = inputs == null ? null : Map.copyOf(inputs);
        fallbackModelRefs = fallbackModelRefs == null ? null : List.copyOf(fallbackModelRefs);
        conflicts = conflicts == null ? null : List.copyOf(conflicts);
    }

    @JsonModel
    public record Workspace(
            @Property(documentation = "Path to an existing workspace directory within the trusted project.")
            String path) {}

    @JsonModel
    public record Input(
            @Property(documentation = "Accepted scalar type: string, integer, or boolean.")
            String type,

            @Property(documentation = "Whether a value must be available after applying any configured default.")
            Boolean required,

            @Property(
                    documentation =
                            "Literal value to use when the caller omits this input; it must match the declared type and bounds.")
            Value defaultValue,

            @Property(documentation = "Maximum UTF-8 byte length for a string input.")
            Long maxBytes,

            @Property(documentation = "Inclusive lower bound for an integer input.")
            Long minimum,

            @Property(documentation = "Inclusive upper bound for an integer input.")
            Long maximum) {}

    /** Literal scalar values only; no interpolation, authority fields, or mutable arbitrary JSON trees. */
    @JsonModel
    public record Value(
            @Property(
                    documentation =
                            "Literal scalar type: string, integer, or boolean. Supply only the matching value field.")
            String type,

            @Property(documentation = "Literal text when the type is string; no interpolation is performed.")
            String stringValue,

            @Property(documentation = "Literal whole number when the type is integer.")
            Long integerValue,

            @Property(documentation = "Literal true or false when the type is boolean.")
            Boolean booleanValue) {}

    @JsonModel
    public record Restrictions(
            @Property(documentation = "Tool IDs retained from the tools allowed by the execution policy.")
            List<String> tools,

            @Property(documentation = "Integration IDs retained from those allowed by the sandbox policy.")
            List<String> integrations,

            @Property(documentation = "Credential reference IDs requested from the execution policy's allowlist.")
            List<String> credentials,

            @Property(documentation = "Task-level filesystem rules that narrow sandbox access.")
            Filesystem filesystem,

            @Property(documentation = "Task-level network destination restrictions.")
            Network network,

            @Property(
                    documentation =
                            "Command environment variable names mapped to named secret references, not literal values.")
            Map<String, String> environment,

            @Property(documentation = "Mediated Git grant IDs requested from the execution policy's allowlist.")
            List<String> gitGrants) {
        public Restrictions {
            gitGrants = gitGrants == null ? null : List.copyOf(gitGrants);
            tools = tools == null ? null : List.copyOf(tools);
            integrations = integrations == null ? null : List.copyOf(integrations);
            credentials = credentials == null ? null : List.copyOf(credentials);
            if (environment != null && environment.size() > 32) {
                throw new IllegalArgumentException("Too many task secret bindings");
            }
            environment = environment == null ? null : Map.copyOf(environment);
        }
    }

    @JsonModel
    public record Filesystem(
            @Property(documentation = "Paths this task may read within the owner policy's read permissions.")
            List<String> allowRead,

            @Property(documentation = "Paths this task may write within the owner policy's write permissions.")
            List<String> allowWrite,

            @Property(documentation = "Additional paths this task may not read, even if otherwise allowed.")
            List<String> denyRead,

            @Property(documentation = "Additional paths this task may not write, even if otherwise allowed.")
            List<String> denyWrite) {
        public Filesystem {
            allowRead = allowRead == null ? null : List.copyOf(allowRead);
            allowWrite = allowWrite == null ? null : List.copyOf(allowWrite);
            denyRead = denyRead == null ? null : List.copyOf(denyRead);
            denyWrite = denyWrite == null ? null : List.copyOf(denyWrite);
        }
    }

    @JsonModel
    public record Network(
            @Property(documentation = "Exact hostname:port destinations retained from the sandbox network allowlist.")
            List<String> allowedDomains) {
        public Network {
            allowedDomains = allowedDomains == null ? null : List.copyOf(allowedDomains);
        }
    }

    @JsonModel
    public record Knowledge(
            @Property(documentation = "Scopes from which the task requests knowledge.")
            List<Scope> scopes,

            @Property(documentation = "Explicit skill, instruction, or memory references to load for the task.")
            List<Reference> references,

            @Property(documentation = "Source-specific exceptions for sending knowledge to named provider models.")
            List<ProviderException> providerExceptions) {
        public Knowledge {
            scopes = scopes == null ? null : List.copyOf(scopes);
            references = references == null ? null : List.copyOf(references);
            providerExceptions = providerExceptions == null ? null : List.copyOf(providerExceptions);
        }
    }

    @JsonModel
    public record Scope(
            @Property(documentation = "Knowledge scope type: owner-global or project.")
            String kind,

            @Property(documentation = "Project ID for a project scope; omit for owner-global.")
            String id) {}

    @JsonModel
    public record Reference(
            @Property(documentation = "Kind of knowledge entry: skill, instruction, or memory.")
            String kind,

            @Property(documentation = "ID of the knowledge entry.")
            String id,

            @Property(
                    documentation =
                            "Whether the entry must be available for the task to proceed. Set false to make it optional.")
            Boolean required) {}

    @JsonModel
    public record ProviderException(
            @Property(documentation = "ID of the knowledge source covered by this exception.")
            String sourceId,

            @Property(documentation = "ID of the data policy governing the source.")
            String policyId,

            @Property(documentation = "Exact revision of the data policy to which the exception applies.")
            String policyRevision,

            @Property(
                    documentation =
                            "Exact model references allowed to receive content from this source under the exception.")
            List<String> allowedModelRefs) {
        public ProviderException {
            allowedModelRefs = allowedModelRefs == null ? null : List.copyOf(allowedModelRefs);
        }
    }

    @JsonModel
    public record Limits(
            @Property(
                    defaultValue = "\"PT1H\"",
                    documentation =
                            "Maximum lifetime of the whole run, including continuations, as an ISO-8601 duration.")
            String maxDuration,

            @Property(
                    documentation =
                            "Maximum duration of one invocation, no greater than the run lifetime, as an ISO-8601 duration.")
            String maxInvocationDuration,

            @Property(documentation = "Maximum number of model rounds in one invocation.")
            Long maxModelRoundsPerInvocation,

            @Property(defaultValue = "48L", documentation = "Maximum number of model requests across the run.")
            Long maxRequests,

            @Property(
                    defaultValue = "50000000L",
                    documentation = "Run-wide input token ceiling. Free request-count mode requires Long.MAX_VALUE"
                            + " to opt out of hard token enforcement.")
            Long maxInputTokens,

            @Property(
                    defaultValue = "1000000L",
                    documentation = "Run-wide output token ceiling. Free request-count mode requires Long.MAX_VALUE"
                            + " to opt out of hard token enforcement.")
            Long maxOutputTokens,

            @Property(documentation = "Maximum number of tool calls across the run.")
            Long maxToolCalls,

            @Property(documentation = "Maximum size in bytes of the task result.")
            Long maxResultBytes,

            @Property(documentation = "Maximum artifact bytes allowed for the run.")
            Long maxArtifactBytes) {
        public Limits {
            maxDuration = maxDuration == null ? "PT1H" : maxDuration;
            maxRequests = maxRequests == null ? 48L : maxRequests;
            maxInputTokens = maxInputTokens == null ? 50_000_000L : maxInputTokens;
            maxOutputTokens = maxOutputTokens == null ? 1_000_000L : maxOutputTokens;
        }
    }

    @JsonModel
    public record Continuation(
            @Property(documentation = "Maximum total invocations for the run, including the initial invocation.")
            Long maxInvocations,

            @Property(documentation = "Shortest delay between invocations, as an ISO-8601 duration.")
            String minDelay,

            @Property(documentation = "Delay to use when a continuation does not specify one, as an ISO-8601 duration.")
            String defaultDelay) {}

    @JsonModel
    public record Delivery(
            @Property(documentation = "Notification destination type. The supported value is agent-inbox.")
            String type) {}

    @JsonModel
    public record Reports(
            @Property(documentation = "Whether this task may produce a report.")
            Boolean enabled,

            @Property(
                    documentation =
                            "Whether a successful task must produce a report. Requires reporting to be enabled.")
            Boolean required,

            @Property(documentation = "Maximum report size in bytes, no greater than the artifact byte ceiling.")
            Long maxReportBytes,

            @Property(
                    documentation =
                            "How long to retain the report, as an ISO-8601 duration within the owner retention ceiling.")
            String retention) {}
}
