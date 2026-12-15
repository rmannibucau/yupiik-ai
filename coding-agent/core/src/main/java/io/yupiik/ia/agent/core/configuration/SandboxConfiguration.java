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
public record SandboxConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Restrict command access through the operating system, separately from tool approval. On by default. Set only "
                                + "in trusted configuration; `--sandbox true|false` is available in all modes. `full_yolo` bypasses sandboxing "
                                + "and is not recommended. See link:/yupiik-ai/coding-agent/sandboxing/overview.html[Sandboxing] and "
                                + "link:/yupiik-ai/coding-agent/sandboxing/helper.html[Linux sandbox helper].")
        boolean enabled,

        @Property(documentation = "Executable YCA uses to prepare and run sandboxed commands on supported systems.")
        SandboxHelperConfiguration helper,

        @Property(
                documentation =
                        "Paths sandboxed tools may read or write. Denies win. Use `~/`, `${projectdir}`, `${workdir}`, or `${tempdir}` "
                                + "for common roots and `glob:` for patterns. On Linux, Bubblewrap applies patterns to existing paths at each "
                                + "command start, not continuously as files appear. Unsafe or unsupported roots are rejected. See "
                                + "link:/yupiik-ai/coding-agent/features/sandboxes.html[Sandbox limitations] before relying on these rules.")
        SandboxFilesystemConfiguration filesystem,

        @Property(
                documentation =
                        "Destinations sandboxed commands can reach. Only listed destinations are allowed; private, loopback, and "
                                + "link-local addresses are rejected even if listed.")
        SandboxNetworkConfiguration network,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Extra trusted integrations allowed while sandboxed. Defaults to none; configured and client-supplied MCP "
                                + "servers are already trusted. Use full exact IDs such as `acp:fs.readTextFile`, with no wildcards, in trusted "
                                + "settings only. Trust does not confine what the integration can access, and tool permissions still apply.")
        List<String> trustedIntegrations,

        @Property(documentation = "Settings for launching sandboxed commands on macOS.")
        SandboxMacOsConfiguration macOs,

        @Property(
                documentation =
                        "Variables available to sandboxed command processes. No variables are inherited from the launcher environment "
                                + "by default.")
        SandboxEnvironmentConfiguration environment,

        @Property(
                documentation =
                        "Explicit access to trusted Unix socket peers on Linux. These peers are outside the sandbox's filesystem and "
                                + "network restrictions.")
        SandboxUnixConfiguration unix) {
    /** Applies a launch-time override without changing the trusted sandbox policy. */
    public SandboxConfiguration withEnabled(final Boolean override) {
        if (override == null || override == enabled) {
            return this;
        }
        return new SandboxConfiguration(
                override, helper, filesystem, network, trustedIntegrations, macOs, environment, unix);
    }
}
