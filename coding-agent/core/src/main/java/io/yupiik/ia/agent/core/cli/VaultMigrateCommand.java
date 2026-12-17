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
package io.yupiik.ia.agent.core.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.McpOAuthServerConfiguration;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.security.SensitiveDataVaultFacade;
import io.yupiik.ia.agent.core.security.SensitiveDataVaultMigration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;

@DefaultScoped
@Command(
        name = {"vault", "migrate"},
        description = "Move clear OAuth credential files to the OS vault. Stop all credential writers first.")
public class VaultMigrateCommand implements Runnable {
    private final CodingAgentConfiguration configuration;
    private final Stdout stdout;
    private final JsonMapper mapper;

    public VaultMigrateCommand(
            final Options options,
            final CodingAgentConfiguration configuration,
            final Stdout stdout,
            final JsonMapper mapper) {
        this.configuration = configuration;
        this.stdout = stdout;
        this.mapper = mapper;
    }

    @RootConfiguration("vault-migrate")
    public record Options() {}

    @Override
    public void run() {
        final var home = Path.of(configuration.resolveStorageHome());
        final var mcp = configuration.mcp();
        final List<McpOAuthServerConfiguration> servers =
                mcp == null || mcp.oauthServers() == null ? List.of() : mcp.oauthServers();
        try {
            final int count =
                    SensitiveDataVaultMigration.migrate(home, SensitiveDataVaultFacade.os(home), servers, mapper);
            stdout.stream().println("Clear credential files migrated to the OS vault: " + count);
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot complete clear-to-OS vault migration: " + e.getMessage(), e);
        }
    }
}
