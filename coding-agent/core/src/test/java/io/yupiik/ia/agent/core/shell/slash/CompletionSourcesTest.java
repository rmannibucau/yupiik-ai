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

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.mcp.McpManager;
import io.yupiik.ia.agent.core.mcp.McpManager.ServerState;
import io.yupiik.ia.agent.core.mcp.McpManager.ServerStatus;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.session.SessionStore.SessionInfo;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class CompletionSourcesTest {
    @Test
    void preservesSourceOrderExceptForSortedDistinctToolNames() {
        assertEquals(
                List.of("z", "a"),
                CompletionSources.providersOf(providers(() -> List.of(provider("z"), provider("a")))));
        assertEquals(
                List.of("z", "a"),
                CompletionSources.agentsOf(
                        agents(() -> List.of(new AgentConfiguration("z", ""), new AgentConfiguration("a", "")))));
        assertEquals(
                List.of("z", "a"),
                CompletionSources.sessionsOf(
                        sessions(() -> List.of(new SessionInfo("z", 2, 0), new SessionInfo("a", 1, 0)))));
        try (final var manager = mcp(
                () -> Map.of(
                        "z",
                        List.of(new NamedTool("write"), new NamedTool("read")),
                        "a",
                        List.of(new NamedTool("read"))),
                () -> List.of(
                        new ServerStatus("z", ServerState.DISABLED), new ServerStatus("a", ServerState.ENABLED)))) {
            assertEquals(List.of("read", "write"), CompletionSources.toolsOf(manager));
            assertEquals(List.of("z", "a"), CompletionSources.serversOf(manager));
        }
    }

    @Test
    void toleratesMissingSourcesAndNullResults() {
        assertEquals(List.of(), CompletionSources.providersOf(null));
        assertEquals(List.of(), CompletionSources.agentsOf(null));
        assertEquals(List.of(), CompletionSources.sessionsOf(null));
        assertEquals(List.of(), CompletionSources.toolsOf(null));
        assertEquals(List.of(), CompletionSources.serversOf(null));

        assertEquals(List.of(), CompletionSources.providersOf(providers(() -> null)));
        assertEquals(List.of(), CompletionSources.agentsOf(agents(() -> null)));
        assertEquals(List.of(), CompletionSources.sessionsOf(sessions(() -> null)));
        try (final var manager = mcp(() -> null, () -> null)) {
            assertEquals(List.of(), CompletionSources.toolsOf(manager));
            assertEquals(List.of(), CompletionSources.serversOf(manager));
        }
    }

    @Test
    void toleratesLookupFailures() {
        assertEquals(List.of(), CompletionSources.providersOf(providers(CompletionSourcesTest::failLookup)));
        assertEquals(List.of(), CompletionSources.agentsOf(agents(CompletionSourcesTest::failLookup)));
        assertEquals(List.of(), CompletionSources.sessionsOf(sessions(CompletionSourcesTest::failLookup)));
        try (final var manager = mcp(CompletionSourcesTest::failLookup, CompletionSourcesTest::failLookup)) {
            assertEquals(List.of(), CompletionSources.toolsOf(manager));
            assertEquals(List.of(), CompletionSources.serversOf(manager));
        }
    }

    private static ProviderConfiguration provider(final String id) {
        return new ProviderConfiguration(
                id, null, null, null, null, 0, 0, null, null, null, 0, 0, null, null, null, null, null, null, null,
                null, null);
    }

    private static ProviderManager providers(final Supplier<List<ProviderConfiguration>> source) {
        return new ProviderManager() {
            @Override
            public List<ProviderConfiguration> providers() {
                return source.get();
            }
        };
    }

    private static AgentProvider agents(final Supplier<List<AgentConfiguration>> source) {
        return new AgentProvider() {
            @Override
            public List<AgentConfiguration> agents() {
                return source.get();
            }
        };
    }

    private static SessionStore sessions(final Supplier<List<SessionInfo>> source) {
        return new SessionStore() {
            @Override
            public List<SessionInfo> list() {
                return source.get();
            }
        };
    }

    private static McpManager mcp(
            final Supplier<Map<String, List<EmbeddedTool>>> tools, final Supplier<List<ServerStatus>> statuses) {
        return new McpManager() {
            @Override
            public Map<String, List<EmbeddedTool>> toolsByServer() {
                return tools.get();
            }

            @Override
            public List<ServerStatus> serverStatuses() {
                return statuses.get();
            }
        };
    }

    private static <T> T failLookup() {
        throw new IllegalStateException("source unavailable");
    }

    private record NamedTool(String name) implements EmbeddedTool {
        @Override
        public String description(final Path workdir) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolCategory category() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, Object> schema() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
            throw new UnsupportedOperationException();
        }
    }
}
