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
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.builtin.GlobTool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@FusionSupport(modules = AgentProviderTest.Module.class)
class AgentProviderTest {
    @TempDir
    static Path storage;

    public static class Module extends ConfigurationTestModule {
        public Module() {
            super(Map.of(
                    "yca.storageHome", storage.toString(),
                    "yca.agents.length", "1",
                    "yca.agents.0.name", "review",
                    "yca.agents.0.prompt", "JSON prompt",
                    "yca.agents.0.description", "JSON description"));
        }
    }

    @Test
    void discoversWinningProfilesByRoot(
            @TempDir final Path temp,
            @Fusion final CodingAgentConfiguration configuration,
            @Fusion final JsonMapper mapper)
            throws IOException {
        final var first = temp.resolve("first");
        final var second = temp.resolve("second");
        final var literal = Files.writeString(temp.resolve("prompt.txt"), "not the Markdown prompt");
        write(storage.resolve("agents/review.md"), "---\nname: review\n---\nGlobal review");
        write(storage.resolve("agents/shared.md"), "---\nname: shared\n---\nGlobal prompt");
        write(first.resolve(".yca/agents/filename.md"), """
                ---
                name: review
                model:
                  name: $local/reviewer
                  reasoningEffort: high
                ---
                """ + literal);
        write(first.resolve(".yca/agents/nested/hidden.md"), "---\nname: hidden\n---\n");
        write(first.resolve(".yca/agents/missing.md"), "---\ndescription: No name\n---\n");
        write(first.resolve(".yca/agents/blank.md"), "---\nname: '  '\n---\n");
        write(first.resolve(".yca/agents/unclosed.md"), "---\nname: unclosed\n");
        write(first.resolve(".yca/agents/headerless.md"), "name: headerless\n");
        write(first.resolve(".yca/agents/ignored.txt"), "---\nname: ignored\n---\n");

        final var provider =
                new AgentProvider(configuration, new FrontmatterParser(), ToolRegistry.isolated(List.of()), mapper);
        final var project = provider.byName("review", first);
        assertEquals(literal.toString(), provider.resolvePrompt(project));
        assertNull(project.description());
        assertEquals("$local/reviewer", project.model().name());
        assertEquals("high", project.model().reasoningEffort());
        assertEquals(
                List.of("review", "shared"),
                provider.agents(first).stream().map(a -> a.name()).toList());
        assertEquals("JSON prompt", provider.resolvePrompt(provider.byName("review", second)));
        assertEquals("Global prompt", provider.resolvePrompt(provider.byName("shared", second)));
        assertNull(new AgentProvider(configuration).byName("shared", first));
    }

    @Test
    void distinguishesMissingAndInvalidToolLists(
            @TempDir final Path root,
            @Fusion final CodingAgentConfiguration configuration,
            @Fusion final JsonMapper mapper)
            throws IOException {
        write(root.resolve(".yca/agents/absent.md"), "---\nname: absent\n---\nBody");
        write(root.resolve(".yca/agents/empty.md"), "---\nname: empty\ntools: []\n---\nBody");
        write(root.resolve(".yca/agents/invalid.md"), "---\nname: invalid\ntools: read\n---\nBody");
        write(root.resolve(".yca/agents/bad-list.md"), """
                ---
                name: bad-list
                tools:
                  - nonexisting
                  - 42
                  - null
                ---
                Body
                """);
        final var provider =
                new AgentProvider(configuration, new FrontmatterParser(), ToolRegistry.isolated(List.of()), mapper);
        assertNull(provider.allowedTools("absent", root));
        assertEquals(Set.of(), provider.allowedTools("empty", root));
        assertEquals(Set.of(), provider.allowedTools("invalid", root));
        assertEquals(Set.of(), provider.allowedTools("bad-list", root));
        assertEquals(Set.of("invalid", "bad-list"), provider.warnings(root).keySet());
        assertTrue(provider.warnings(root).get("bad-list").contains("ignored unknown tool: nonexisting"));
        assertEquals(3, provider.warnings(root).get("bad-list").size());
    }

    @Test
    void filtersMixedToolListsAndBoundsThePrompt(
            @TempDir final Path root,
            @Fusion final CodingAgentConfiguration configuration,
            @Fusion final JsonMapper mapper)
            throws IOException {
        final var provider = new AgentProvider(
                configuration,
                new FrontmatterParser(),
                ToolRegistry.isolated(List.of(new GlobTool(configuration))),
                mapper);
        write(
                root.resolve(".yca/agents/mixed.md"),
                "---\nname: mixed\ntools: [glob, missing, glob, ' ', null]\n---\n" + "x".repeat(9000));
        write(root.resolve(".yca/agents/null.md"), "---\nname: none\ntools: null\n---\n");
        assertEquals(List.of("glob"), provider.byName("mixed", root).tools());
        assertEquals(3, provider.warnings(root).get("mixed").size());
        assertEquals(Set.of(), provider.allowedTools("none", root));
        assertEquals("x".repeat(8000) + "\n[...truncated...]", provider.resolvePrompt(provider.byName("mixed", root)));
    }

    private static void write(final Path path, final String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
