/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;
import java.util.Map;

@JsonModel
public record AcpClientConfiguration(
        @Property(
                documentation = "Unique ID matching `[a-z][a-z0-9_-]{0,31}`. "
                        + "`default` and IDs of native providers are reserved (ignoring case).")
        String id,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Argument vector for an installed ACP v1 stdio entrypoint. "
                                + "A leading `~/` in any item expands to the JVM user home. "
                                + "The first item must then be an absolute executable path. No shell or other interpolation is used.")
        List<String> argv,

        @Property(
                documentation =
                        "Additional environment variables to inherit and literal values to set for the ACP process. "
                                + "Explicit values override inherited values and are not interpolated. The launcher reserves PATH.")
        SandboxEnvironmentConfiguration environment,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation = "Exact names from `yca.mcp.servers` to forward to this ACP client on session setup. "
                        + "None by default. Set only in trusted configuration, with no project ACP client or MCP overrides. "
                        + "A single `*` includes all eligible servers, including future ones. "
                        + "The ACP agent receives any configured stdio environment or HTTP credentials.")
        List<String> mcpServers) {
    public AcpClientConfiguration {
        environment = environment == null ? new SandboxEnvironmentConfiguration(List.of(), Map.of()) : environment;
        mcpServers = mcpServers == null ? List.of() : mcpServers;
    }

    public AcpClientConfiguration(
            final String id, final List<String> argv, final SandboxEnvironmentConfiguration environment) {
        this(id, argv, environment, List.of());
    }
}
