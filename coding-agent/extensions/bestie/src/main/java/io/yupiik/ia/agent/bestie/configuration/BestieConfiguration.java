/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Map;

/** Typed settings projection, materialized only after presence-based document merging. */
@RootConfiguration("yca.bestie")
@JsonModel
public record BestieConfiguration(
        @Property(
                defaultValue = "1",
                documentation = "Version of the Bestie settings format. Defaults to 1, the only supported version.")
        Integer schemaVersion,

        @Property(
                documentation = "Scratch storage, foreground tool access, and task spending limits. Setting limits"
                        + " does not approve or start a task.")
        BestieExecutionConfiguration execution,

        @Property(
                documentation = "How long Bestie keeps routine history and reports. The overall age limit defaults"
                        + " to seven days; individual categories can use a shorter limit.")
        BestieRetentionConfiguration retention,

        @Property(documentation = "How often the activity view refreshes. The settings do not start monitoring.")
        BestieMonitoringConfiguration monitoring,

        @Property(
                documentation = "Selects the data policy used at runtime. It does not import knowledge or give a"
                        + " model permission to see it.")
        BestieKnowledgeConfiguration knowledge,

        @Property(
                documentation = "Controls report generation, storage limits, and the local viewer. Generation and"
                        + " HTTP serving are both off by default and have separate controls.")
        BestieReportsConfiguration reports,

        @Property(
                documentation =
                        "Controls what Bestie can learn from, which model it can use, and how results are"
                                + " published. Learning is off by default. Configuration is separate from consent to run or publish.")
        BestieLearningConfiguration learning,

        @Property(
                documentation = "Named lists of eligible model destinations. No policies are defined by default."
                        + " Listing a destination is not permission to send it data.")
        Map<String, BestieDataPolicyConfiguration> dataPolicies,

        @Property(
                documentation = "Controls whether the controller can use separately approved custom tools. Off by"
                        + " default; does not make these tools available to workers.")
        BestieCustomToolsConfiguration customTools,

        @Property(
                documentation = "Project selection and data policy for interactive Bestie sessions. If omitted,"
                        + " Bestie uses the legacy foreground setup.")
        BestieForegroundConfiguration foreground,

        @Property(documentation = "Trusted local project directories, keyed by project ID.")
        Map<String, BestieProjectConfiguration> projects,

        @Property(documentation = "Bestie-only policy overrides keyed by the exact YCA provider ID.")
        Map<String, ProviderOverrideConfiguration> providerOverrides) {
    public BestieConfiguration(
            final Integer schemaVersion,
            final BestieExecutionConfiguration execution,
            final BestieRetentionConfiguration retention,
            final BestieMonitoringConfiguration monitoring,
            final BestieKnowledgeConfiguration knowledge,
            final BestieReportsConfiguration reports,
            final BestieLearningConfiguration learning,
            final Map<String, BestieDataPolicyConfiguration> dataPolicies,
            final BestieCustomToolsConfiguration customTools,
            final BestieForegroundConfiguration foreground,
            final Map<String, BestieProjectConfiguration> projects) {
        this(
                schemaVersion,
                execution,
                retention,
                monitoring,
                knowledge,
                reports,
                learning,
                dataPolicies,
                customTools,
                foreground,
                projects,
                null);
    }

    public BestieConfiguration(
            final Integer schemaVersion,
            final BestieExecutionConfiguration execution,
            final BestieRetentionConfiguration retention,
            final BestieMonitoringConfiguration monitoring,
            final BestieKnowledgeConfiguration knowledge,
            final BestieReportsConfiguration reports,
            final BestieLearningConfiguration learning,
            final Map<String, BestieDataPolicyConfiguration> dataPolicies,
            final BestieCustomToolsConfiguration customTools) {
        this(
                schemaVersion,
                execution,
                retention,
                monitoring,
                knowledge,
                reports,
                learning,
                dataPolicies,
                customTools,
                null,
                null);
    }

    public BestieConfiguration(
            final Integer schemaVersion,
            final BestieExecutionConfiguration execution,
            final BestieRetentionConfiguration retention,
            final BestieMonitoringConfiguration monitoring,
            final BestieKnowledgeConfiguration knowledge,
            final BestieReportsConfiguration reports,
            final BestieLearningConfiguration learning,
            final Map<String, BestieDataPolicyConfiguration> dataPolicies) {
        this(schemaVersion, execution, retention, monitoring, knowledge, reports, learning, dataPolicies, null);
    }

    public BestieConfiguration {
        schemaVersion = schemaVersion == null ? 1 : schemaVersion;
        execution = execution == null ? BestieExecutionConfiguration.scratchOnly(null) : execution;
        dataPolicies = dataPolicies == null ? Map.of() : Map.copyOf(dataPolicies);
        projects = projects == null ? Map.of() : Map.copyOf(projects);
        providerOverrides = providerOverrides == null ? Map.of() : Map.copyOf(providerOverrides);
    }

    public boolean enforcesCostBudget(final String providerId) {
        final var override = providerOverrides.get(providerId);
        return override == null || !Boolean.FALSE.equals(override.enforceCostBudget());
    }

    public BestieConfiguration(final int schemaVersion, final BestieExecutionConfiguration execution) {
        this(schemaVersion, execution, null, null, null, null, null, Map.of());
    }

    public BestieConfiguration(final BestieExecutionConfiguration execution) {
        this(1, execution);
    }
}
