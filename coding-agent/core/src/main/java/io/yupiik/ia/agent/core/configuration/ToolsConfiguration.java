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
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

@JsonModel
public record ToolsConfiguration(
        @Property(documentation = "Which built-in tools YCA makes available to the agent.")
        BuiltinToolsConfiguration builtin,

        @Property(documentation = "Which agents and model routes the `spawn_subagent` tool can use.")
        SpawnSubagentToolConfiguration spawnSubagent,

        @Property(documentation = "Search providers and defaults for the `websearch` tool.")
        WebSearchConfiguration websearch,

        @Property(
                documentation = "Whether the model can use `manage_context` to shorten or reduce conversation history.")
        ManageContextToolConfiguration manageContext,

        @Property(
                defaultValue = "true",
                documentation =
                        "Run consecutive read-only calls from one model reply in parallel. On by default. Calls that can change state "
                                + "stay sequential, and results are recorded in the original call order. Turn off to run every tool call "
                                + "sequentially.")
        boolean parallelReadonly,

        @Property(
                defaultValue = "65536",
                documentation =
                        "Maximum characters of shell command output kept in the transcript and returned to the model. Defaults to "
                                + "65,536 characters; longer output is truncated with a marker. See `optimize.logNoise` to filter repetitive "
                                + "logs.")
        int maxOutputChars,

        @Property(
                defaultValue = "3",
                documentation =
                        "Maximum consecutive successful repeats of the same tool and equivalent arguments with no change in output, "
                                + "ignoring dates and timestamps. Defaults to 3; YCA refuses the next repeat and asks the model to change "
                                + "strategy. Failures or new information reset the count. `0` disables the guard. Model or provider settings can "
                                + "override it.")
        int repeatSuccessThreshold,

        @Property(
                defaultValue = "false",
                documentation =
                        "Include a Maven dependency documentation hint in `code_resolve` even when the local source index finds the "
                                + "symbol. Off by default. Requires Maven repository knowledge to be enabled.")
        boolean alwaysSuggestMavenKnowledge,

        @Property(
                documentation =
                        "Shell used by the `bash` tool. Unset or `auto` uses Bash from `/bin/bash` or `/usr/bin/bash` if available, "
                                + "otherwise `/bin/sh`. Set `bash`, `sh`, or `dash` to request a specific shell; if unavailable, YCA reports the "
                                + "fallback to `/bin/sh` in the output.")
        String shell,

        @Property(
                documentation =
                        "When the shell tool can run supported read-only commands directly inside YCA instead of starting a shell.")
        BashOverridesConfiguration bashOverrides,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation = "Executable tools you define for the agent to call. None are configured by default.")
        List<CustomToolConfiguration> custom,

        @Property(
                documentation =
                        "Time limits and polling for communication with worker processes, separate from custom-tool command timeouts.")
        WorkerControlConfiguration workerControl) {
    public ToolsConfiguration {
        custom = custom == null ? List.of() : List.copyOf(custom);
        workerControl = workerControl == null ? WorkerControlConfiguration.defaults() : workerControl;
    }

    public ToolsConfiguration(
            final BuiltinToolsConfiguration builtin,
            final SpawnSubagentToolConfiguration spawnSubagent,
            final WebSearchConfiguration websearch,
            final ManageContextToolConfiguration manageContext,
            final boolean parallelReadonly,
            final int maxOutputChars,
            final int repeatSuccessThreshold,
            final boolean alwaysSuggestMavenKnowledge,
            final String shell,
            final BashOverridesConfiguration bashOverrides,
            final List<CustomToolConfiguration> custom) {
        this(
                builtin,
                spawnSubagent,
                websearch,
                manageContext,
                parallelReadonly,
                maxOutputChars,
                repeatSuccessThreshold,
                alwaysSuggestMavenKnowledge,
                shell,
                bashOverrides,
                custom,
                WorkerControlConfiguration.defaults());
    }

    public ToolsConfiguration(
            final BuiltinToolsConfiguration builtin,
            final SpawnSubagentToolConfiguration spawnSubagent,
            final WebSearchConfiguration websearch,
            final ManageContextToolConfiguration manageContext,
            final boolean parallelReadonly,
            final int maxOutputChars,
            final int repeatSuccessThreshold,
            final boolean alwaysSuggestMavenKnowledge,
            final String shell,
            final BashOverridesConfiguration bashOverrides) {
        this(
                builtin,
                spawnSubagent,
                websearch,
                manageContext,
                parallelReadonly,
                maxOutputChars,
                repeatSuccessThreshold,
                alwaysSuggestMavenKnowledge,
                shell,
                bashOverrides,
                List.of());
    }
}
