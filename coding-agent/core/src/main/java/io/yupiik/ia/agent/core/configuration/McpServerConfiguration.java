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
public record McpServerConfiguration(
        @Property(
                required = true,
                documentation = "Name used to prefix this server's tool names, such as `context7_resolve-library-id`.")
        String name,

        @Property(
                documentation =
                        "Executable to start for a server that communicates over standard input and output, such as `npx`. Required "
                                + "when `url` is unset.")
        String command,

        @Property(
                documentation =
                        "Arguments for the server command. Use comma-separated values in flat configuration or a JSON array in "
                                + "`configuration.json`.")
        List<String> args,

        @Property(documentation = "Environment variables for the server process, with each entry in `KEY=VALUE` form.")
        List<String> env,

        @Property(
                documentation =
                        "Working directory for the server process. Defaults to the agent process directory. Ignored for HTTP servers.")
        String dir,

        @Property(documentation = "URL of a Streamable HTTP MCP server. Use instead of a local `command`.")
        String url,

        @Property(documentation = "Optional API key for the HTTP server. Sent in the `Authorization: Bearer` header.")
        String apiKey,

        @Property(documentation = "Extra headers for the HTTP server, one `KEY=VALUE` entry per header.")
        List<String> headers,

        @Property(defaultValue = "true", documentation = "Connect to this server and expose its tools. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Server tools declared read-only and therefore eligible in plan mode. By default no tools are declared "
                                + "read-only; `*` declares all tools read-only. Only list tools that do not change state.")
        List<String> readonly,

        @Property(
                defaultValue =
                        "io.yupiik.ia.agent.core.configuration.McpServerConfiguration.DEFAULT_AVOID_ON_ERROR_PATTERNS",
                documentation =
                        "Regular expressions matched against sanitized failure messages. A match tells the model to avoid this server's "
                                + "tools for the current task without disabling them. Defaults recognize explicit quota or request-limit "
                                + "exhaustion. A custom list replaces the defaults; an empty list disables this advice.")
        List<String> avoidOnErrorPatterns) {

    public McpServerConfiguration {
        avoidOnErrorPatterns =
                avoidOnErrorPatterns == null || DEFAULT_AVOID_ON_ERROR_PATTERNS.equals(avoidOnErrorPatterns)
                        ? DEFAULT_AVOID_ON_ERROR_PATTERNS
                        : List.copyOf(avoidOnErrorPatterns);
    }

    public McpServerConfiguration(
            final String name,
            final String command,
            final List<String> args,
            final List<String> env,
            final String dir,
            final String url,
            final String apiKey,
            final List<String> headers,
            final boolean enabled,
            final List<String> readonly) {
        this(name, command, args, env, dir, url, apiKey, headers, enabled, readonly, null);
    }

    public static final List<String> DEFAULT_AVOID_ON_ERROR_PATTERNS = List.of(
            "(?i)\\b(?:daily|monthly)\\s+quota\\s+(?:reached|exceeded|exhausted)\\b",
            "(?i)\\b(?:daily|monthly)\\s+(?:request|API request)\\s+limit\\s+(?:reached|exceeded|exhausted)\\b");

    public boolean isReadOnly(final String toolName) {
        return readonly != null && (readonly.contains("*") || readonly.contains(toolName));
    }
}
