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
package io.yupiik.ia.agent.core.shell.slash;

import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.mcp.McpManager;
import io.yupiik.ia.agent.core.session.AgentSessionService;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.file.Path;
import java.util.List;

/** Shared, best-effort lookups for slash completion candidates. */
public final class CompletionSources {
    private CompletionSources() {}

    public static List<String> providersOf(final AgentSessionService sessions, final ProviderManager nativeProviders) {
        return sessions == null ? providersOf(nativeProviders) : sessions.interactiveProviderIds();
    }

    public static List<String> providersOf(final ProviderManager providerManager) {
        if (providerManager == null) {
            return List.of();
        }
        try {
            final var providers = providerManager.providers();
            return providers == null
                    ? List.of()
                    : providers.stream().map(ProviderConfiguration::id).toList();
        } catch (final RuntimeException e) {
            return List.of();
        }
    }

    public static List<String> agentsOf(final AgentProvider agentProvider) {
        return agentsOf(agentProvider, null);
    }

    public static List<String> agentsOf(final AgentProvider agentProvider, final Path root) {
        if (agentProvider == null) {
            return List.of();
        }
        try {
            final var agents = root == null ? agentProvider.agents() : agentProvider.agents(root);
            return agents == null
                    ? List.of()
                    : agents.stream().map(AgentConfiguration::name).toList();
        } catch (final RuntimeException e) {
            return List.of();
        }
    }

    public static List<String> sessionsOf(final SessionStore sessionStore) {
        if (sessionStore == null) {
            return List.of();
        }
        try {
            final var sessions = sessionStore.list();
            return sessions == null
                    ? List.of()
                    : sessions.stream().map(SessionStore.SessionInfo::id).toList();
        } catch (final RuntimeException e) {
            return List.of();
        }
    }

    public static List<String> toolsOf(final McpManager mcpManager) {
        if (mcpManager == null) {
            return List.of();
        }
        try {
            final var byServer = mcpManager.toolsByServer();
            if (byServer == null) {
                return List.of();
            }
            return byServer.values().stream()
                    .flatMap(List::stream)
                    .map(EmbeddedTool::name)
                    .distinct()
                    .sorted()
                    .toList();
        } catch (final RuntimeException e) {
            return List.of();
        }
    }

    public static List<String> serversOf(final McpManager mcpManager) {
        if (mcpManager == null) {
            return List.of();
        }
        try {
            final var statuses = mcpManager.serverStatuses();
            return statuses == null
                    ? List.of()
                    : statuses.stream().map(McpManager.ServerStatus::name).toList();
        } catch (final RuntimeException e) {
            return List.of();
        }
    }
}
