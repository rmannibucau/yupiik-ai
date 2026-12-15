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
package io.yupiik.ia.agent.core.cli;

import io.yupiik.ai.mcp.client.McpOAuth;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.io.Stdout;
import java.net.URI;
import java.util.Arrays;

@DefaultScoped
@Command(
        name = {"mcp", "client-metadata-document"},
        description = "Print an OAuth Client ID Metadata Document as JSON for publication at its HTTPS URL.")
public class McpClientMetadataDocumentCommand implements Runnable {
    private final Options options;
    private final JsonMapper mapper;
    private final Stdout stdout;

    public McpClientMetadataDocumentCommand(final Options options, final JsonMapper mapper, final Stdout stdout) {
        this.options = options;
        this.mapper = mapper;
        this.stdout = stdout;
    }

    @RootConfiguration("mcp-client-metadata-document")
    public record Options(
            @Property(required = true, documentation = "HTTPS URL where you will publish the document (the client ID).")
            String url,

            @Property(defaultValue = "\"YCA\"", documentation = "Public display name of the OAuth client.")
            String name,

            @Property(required = true, documentation = "Comma-separated list of exact loopback callback URLs.")
            String redirects) {}

    @Override
    public void run() {
        final var document = McpOAuth.clientMetadataDocument(
                URI.create(options.url()),
                options.name(),
                Arrays.stream(options.redirects().split(",", -1))
                        .map(String::strip)
                        .map(URI::create)
                        .toList());
        stdout.stream().println(mapper.toString(document));
    }
}
