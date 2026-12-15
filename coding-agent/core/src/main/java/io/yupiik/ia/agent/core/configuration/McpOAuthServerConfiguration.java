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
public record McpOAuthServerConfiguration(
        @Property(required = true, documentation = "Unique server name used in /mcp login and to prefix tool names.")
        String name,

        @Property(required = true, documentation = "Streamable HTTP MCP endpoint (HTTPS or literal loopback HTTP).")
        String url,

        @Property(documentation = "OAuth client ID, if already registered with the authorization server.")
        String clientId,

        @Property(defaultValue = "java.util.List.of()", documentation = "OAuth scopes to request.")
        List<String> scopes,

        @Property(defaultValue = "true", documentation = "Connect when credentials are available. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation = "Server tools allowed in plan mode, or * for all.")
        List<String> readonly,

        @Property(
                documentation =
                        "Canonical OAuth resource URL, if different from the tool endpoint. Must be on the same origin and at the same or a parent path.")
        String resource,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation = "Additional HTTPS origins trusted to host advertised OAuth metadata or endpoints.")
        List<String> trustedOrigins,

        @Property(documentation = "Inline OAuth client secret. Requires a registered client ID and a pinned issuer.")
        String clientSecret,

        @Property(
                documentation =
                        "Exact HTTPS authorization-server issuer. Optional for a pre-registered public client; required for a confidential client.")
        String issuer,

        @Property(
                documentation =
                        "Registered or published HTTP callback URI on localhost or 127.0.0.1 with a fixed port.")
        String redirectUri,

        @Property(
                documentation =
                        "HTTPS URL of the published OAuth Client ID Metadata Document for a public client. Replaces clientId and requires redirectUri.")
        String clientMetadataDocument) {
    public McpOAuthServerConfiguration {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
        readonly = readonly == null ? List.of() : List.copyOf(readonly);
        trustedOrigins = trustedOrigins == null ? List.of() : List.copyOf(trustedOrigins);
    }

    public McpOAuthServerConfiguration(
            final String name,
            final String url,
            final String clientId,
            final List<String> scopes,
            final boolean enabled,
            final List<String> readonly) {
        this(name, url, clientId, scopes, enabled, readonly, null, List.of());
    }

    public McpOAuthServerConfiguration(
            final String name,
            final String url,
            final String clientId,
            final List<String> scopes,
            final boolean enabled,
            final List<String> readonly,
            final String resource,
            final List<String> trustedOrigins) {
        this(name, url, clientId, scopes, enabled, readonly, resource, trustedOrigins, null, null, null, null);
    }

    public McpOAuthServerConfiguration(
            final String name,
            final String url,
            final String clientId,
            final List<String> scopes,
            final boolean enabled,
            final List<String> readonly,
            final String resource,
            final List<String> trustedOrigins,
            final String clientSecret,
            final String issuer,
            final String redirectUri) {
        this(
                name,
                url,
                clientId,
                scopes,
                enabled,
                readonly,
                resource,
                trustedOrigins,
                clientSecret,
                issuer,
                redirectUri,
                null);
    }

    @Override
    public String toString() {
        return "McpOAuthServerConfiguration[name=" + name + ", credentials redacted]";
    }

    public McpServerConfiguration transportConfiguration() {
        return new McpServerConfiguration(name, null, null, null, null, url, null, null, enabled, readonly);
    }
}
