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
public record McpConfiguration(
        @Property(
                defaultValue = "true",
                documentation = "Load configured Model Context Protocol (MCP) servers. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation = "MCP server definitions. No servers are configured by default.")
        List<McpServerConfiguration> servers,

        @Property(
                defaultValue = "60",
                documentation =
                        "Timeout in seconds for HTTP or SSE tool calls, and for all standard-input/output transport requests and "
                                + "notification writes. Defaults to 60. A standard-input/output request shares one deadline across writing and "
                                + "reading its reply; discovery pages also share a deadline. Values at or below `0` use 60 seconds for that "
                                + "transport.")
        int callTimeoutSeconds,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Streamable HTTP servers that require explicit OAuth login. Set only in trusted configuration.")
        List<McpOAuthServerConfiguration> oauthServers,

        @Property(
                defaultValue = "20",
                documentation =
                        "Maximum duration in seconds for each MCP OAuth HTTP exchange, including the response body.")
        int oauthHttpTimeoutSeconds,

        @Property(
                defaultValue = "262144",
                documentation = "Maximum size in bytes of an MCP OAuth metadata, registration, or token response body.")
        int oauthMaxResponseBytes) {
    public McpConfiguration(
            final boolean enabled, final List<McpServerConfiguration> servers, final int callTimeoutSeconds) {
        this(enabled, servers, callTimeoutSeconds, List.of());
    }

    public McpConfiguration(
            final boolean enabled,
            final List<McpServerConfiguration> servers,
            final int callTimeoutSeconds,
            final List<McpOAuthServerConfiguration> oauthServers) {
        this(enabled, servers, callTimeoutSeconds, oauthServers, 20, 262144);
    }
}
