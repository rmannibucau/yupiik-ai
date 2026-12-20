/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.framework.build.api.json.JsonProperty;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import java.util.List;
import java.util.Set;

@JsonModel
public record BestieExecutionConfiguration(
        @Property(
                defaultValue = "\"/tmp/yca-work-bestie\"",
                documentation = "Absolute path for Bestie's private scratch files. Defaults to /tmp/yca-work-bestie."
                        + " Bestie creates it at startup if needed. It must not point to the ordinary YCA"
                        + " scratch directory or use symlinks. Existing directories must belong to the"
                        + " current user and have POSIX permissions 0700.")
        String tempRoot,

        @Property(
                documentation = "Daily limits on task requests and tokens across this Bestie home. Omitted values"
                        + " keep the home's pinned limits, or use the built-in UTC defaults for a new policy."
                        + " Limits do not authorize execution or spending.")
        BestieDailyExecutionLimits dailyLimits,

        @Property(
                documentation = "Owner-reviewed spending limits for the exact provider route and model. No limits are"
                        + " supplied by default. Paid tasks require these limits; setting them does not"
                        + " approve sending a request.")
        BestieTaskMoneyConfiguration money,

        @Property(
                documentation = "Tools explicitly available in foreground sessions; defaults to none. PLAN and BUILD"
                        + " allow read, glob, grep, spawn_subagent, check_subagents, and list_subagent_options."
                        + " BUILD also allows write_file, edit_file, apply_patch, and bestie_tasks. Saving or running"
                        + " a task still needs interactive confirmation. Persona text cannot add tools, and"
                        + " subagents stay on the same model route and within the same workspace limits.")
        List<String> foregroundTools,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.AgentMode.PLAN",
                documentation = "Sets the maximum permissions for foreground sessions: PLAN (the default) or BUILD."
                        + " BUILD lets you list editing and task tools, but grants no tools by itself."
                        + " Neither mode enables shell commands, network tools, or integrations."
                        + " To use subagents, explicitly list the relevant tools in foregroundTools.")
        AgentMode foregroundMode,

        @JsonProperty("https")
        @Property(
                value = "https",
                documentation = "Home-wide limits the Bestie owner sets for controller HTTPS reads."
                        + " These limits do not grant network access. Restart the controller to apply changes.")
        BestieHttpsConfiguration httpsLimits) {
    public BestieExecutionConfiguration {
        dailyLimits = dailyLimits == null ? new BestieDailyExecutionLimits(null, null, null, null) : dailyLimits;
        foregroundMode = foregroundMode == null ? AgentMode.PLAN : foregroundMode;
        foregroundTools = foregroundTools == null ? List.of() : List.copyOf(foregroundTools);
        final var allowed = foregroundMode == AgentMode.BUILD
                ? Set.of(
                        "read",
                        "glob",
                        "grep",
                        "write_file",
                        "edit_file",
                        "apply_patch",
                        "bestie_tasks",
                        "spawn_subagent",
                        "check_subagents",
                        "list_subagent_options")
                : Set.of("read", "glob", "grep", "spawn_subagent", "check_subagents", "list_subagent_options");
        if (!allowed.containsAll(foregroundTools) || Set.copyOf(foregroundTools).size() != foregroundTools.size()) {
            throw new IllegalArgumentException("Unsupported or duplicate foreground tool ceiling");
        }
    }

    public BestieExecutionConfiguration(
            final String tempRoot,
            final BestieDailyExecutionLimits dailyLimits,
            final BestieTaskMoneyConfiguration money,
            final List<String> foregroundTools,
            final AgentMode foregroundMode) {
        this(tempRoot, dailyLimits, money, foregroundTools, foregroundMode, null);
    }

    public BestieHttpsConfiguration https() {
        return httpsLimits == null ? BestieHttpsConfiguration.DEFAULT : httpsLimits;
    }

    public static BestieExecutionConfiguration scratchOnly(final String tempRoot) {
        return new BestieExecutionConfiguration(tempRoot, null, null, List.of(), AgentMode.PLAN);
    }
}
