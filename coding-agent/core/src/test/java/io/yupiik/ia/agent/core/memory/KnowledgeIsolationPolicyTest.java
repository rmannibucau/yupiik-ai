/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.MemoryExtractor;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.agent.TodoPromptResolver;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.MemoryConfiguration;
import io.yupiik.ia.agent.core.configuration.SkillsConfiguration;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.maven.MavenRepositoryKnowledgeService;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.AgentSessionService;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.builtin.MemoryWriteTool;
import io.yupiik.ia.agent.core.tools.builtin.SkillTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgeIsolationPolicyTest {
    private static final SkillLocator LOCATOR =
            new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser())));

    @Nested
    @FusionSupport(modules = Isolated.Module.class)
    class Isolated {
        @TempDir
        static Path temp;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(isolatedSettings(temp));
            }
        }

        @Test
        void blocksOnlineAndForcedExtractionWithoutDisablingExplicitWrites(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var store = new MemoryStore(configuration);
            final var client = new ScriptedClient();
            final var policy = new MemoryProductionPolicy();
            final var root = configuration.resolveWorkingDir();
            final var original = MemoryStore.HEADER + "- repeated observation\n".repeat(4000);
            final var file = store.projectMemoryFile(root);
            Files.createDirectories(file.getParent());
            Files.writeString(file, original);
            final var compactor = new MemoryCompactor(client, configuration, store, null, null);
            try (final var executor = new QueuedExecutor()) {
                // These represent new/resumed/replaced sessions and standalone subagents. No mutable
                // session override (including clear at close) can widen the immutable authorization.
                for (final var id : new String[] {"new", "resumed", "replacement", null}) {
                    final var extractor = new MemoryExtractor(
                            client,
                            configuration,
                            null,
                            store,
                            null,
                            executor,
                            null,
                            Clock.systemUTC(),
                            null,
                            id,
                            compactor,
                            policy,
                            null,
                            root);
                    final var messages = List.of(Message.user("remember that this is a durable decision"));
                    policy.set(id, true);
                    extractor.asyncExtractNow(messages);
                    extractor.asyncExtractNow(messages, ChatSettings.EMPTY, true);
                    assertFalse(extractor.forceExtractNow(messages));
                    policy.set(id, false);
                    policy.clear(id);
                    assertFalse(extractor.forceExtractNow(messages, ChatSettings.EMPTY));
                }
                assertEquals(0, executor.tasks.size(), "disabled extraction must not even enqueue work");
            }
            assertNull(compactor.maybeCompact(ChatSettings.EMPTY, root));
            assertNull(compactor.state(root));
            assertEquals(original, Files.readString(file));
            assertEquals(0, client.calls);
            assertFalse(Files.exists(file.resolveSibling("MEMORY.md.bak")));

            final var tool = new MemoryWriteTool(store, policy);
            assertTrue(tool.execute(Map.of("fact", "explicit project directive"), context(root))
                    .success());
            assertTrue(tool.execute(Map.of("fact", "explicit global directive", "scope", "global"), context(root))
                    .success());
            assertTrue(store.readProject(root).contains("explicit project directive"));
            assertTrue(store.readGlobal().contains("explicit global directive"));
            assertTrue(store.promptSection("directive", 8000, root).contains("explicit project directive"));
            assertFalse(Files.exists(MemoryStore.projectFile(root)));
            assertEquals(0, client.calls);
        }

        @Test
        void isolatesReadsWritesReplacementBackupCompactionAndInspection(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var store = new MemoryStore(configuration);
            final var alpha = temp.resolve("alpha");
            final var beta = temp.resolve("beta");
            final var legacy = MemoryStore.projectFile(alpha);
            Files.createDirectories(legacy.getParent());
            Files.writeString(legacy, "- ordinary coding secret\n");
            assertEquals("", store.readProject(alpha), "never read the legacy file as a fallback");
            assertFalse(store.promptSection("secret", 8000, alpha).contains("ordinary coding secret"));
            assertEquals(store.projectMemoryFile(alpha), store.projectMemoryFile(alpha.resolve("x/..")));
            assertNotEquals(store.projectMemoryFile(alpha), store.projectMemoryFile(beta));
            assertTrue(store.projectMemoryFile(alpha).startsWith(temp.resolve("knowledge/projects")));
            assertTrue(store.projectMemoryFile(alpha)
                    .getParent()
                    .getFileName()
                    .toString()
                    .matches("[0-9a-f]{64}"));
            assertThrows(IllegalArgumentException.class, () -> store.projectMemoryFile(Path.of("relative")));
            assertThrows(NullPointerException.class, () -> store.projectMemoryFile(null));
            store.append(false, List.of("alpha fact"), alpha);
            store.append(false, List.of("beta fact"), beta);
            final var original = MemoryStore.HEADER + "- repetitive old observation\n".repeat(4000);
            Files.writeString(store.projectMemoryFile(alpha), original);
            final var client = new ScriptedClient();
            final var compactor = new MemoryCompactor(client, configuration, store, null, null);
            assertNull(compactor.maybeCompact(ChatSettings.EMPTY, alpha));
            assertEquals(0, client.calls);
            assertTrue(compactor.compactNow(alpha).startsWith("memory compacted"));
            assertEquals(1, client.calls, "manual compaction remains authorized");
            assertTrue(store.readProject(alpha).contains("short retained fact"));
            assertTrue(store.readProject(beta).contains("beta fact"));
            assertEquals(
                    original, Files.readString(store.projectMemoryFile(alpha).resolveSibling("MEMORY.md.bak")));
            assertNotNull(compactor.state(alpha));
            assertNull(compactor.state(beta));
            assertEquals("- ordinary coding secret\n", Files.readString(legacy));
            assertFalse(Files.exists(legacy.resolveSibling("compaction.txt")));
            assertFalse(Files.exists(MemoryStore.projectFile(beta)));
            final var service = new AgentSessionService(
                    null, null, null, null, store, null, null, null, configuration, null, compactor);
            final var inspection = service.memory(alpha);
            assertEquals(store.projectMemoryFile(alpha).toString(), inspection.projectPath());
            assertEquals(store.readProject(alpha), inspection.project());
            assertTrue(inspection.projectExists());
            assertNotNull(service.memoryStats(alpha).lastCompaction());
        }

        @Test
        void exclusiveRootsControlMetadataLookupBodiesAndPromptContributions(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var root = configuration.resolveWorkingDir();
            final var first = temp.resolve("pin/skills");
            final var second = temp.resolve("other-pin/skills");
            final var selected = skill(first, "collision", "selected metadata", "selected body");
            skill(second, "collision", "second metadata", "second body");
            skill(second, "second-only", "second metadata", "second body");
            for (final var ordinary : List.of(
                    root.resolve(".yca/skills"),
                    temp.resolve(".opencode/skills"),
                    temp.resolve("storage/skills"),
                    temp.resolve("home/.config/opencode/skills"),
                    temp.resolve("home/.claude/skills"),
                    temp.resolve("home/.agents/skills"))) {
                skill(ordinary, "collision", "ordinary metadata", "ordinary body");
                skill(ordinary, "ordinary-only", "ordinary metadata", "ordinary body");
            }
            assertEquals(List.of(first, second), LOCATOR.skillDirectories(configuration, root));
            assertEquals(List.of("collision", "second-only"), LOCATOR.skillNames(configuration, root));
            assertEquals(selected, LOCATOR.find(configuration, "collision", root));
            assertEquals(
                    List.of(
                            new SkillLocator.SkillDescriptor("collision", "selected metadata"),
                            new SkillLocator.SkillDescriptor("second-only", "second metadata")),
                    LOCATOR.availableSkills(configuration, root));
            assertEquals(selected, LOCATOR.find(configuration, "collision", temp.resolve("unrelated")));
            assertNull(LOCATOR.find(configuration, "ordinary-only", root));
            final var tool = new SkillTool(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))), configuration);
            assertTrue(tool.execute(Map.of("name", "collision"), context(root))
                    .output()
                    .contains("selected body"));
            final var missing = tool.execute(Map.of("name", "ordinary-only"), context(root));
            assertFalse(missing.success());
            assertTrue(missing.output().contains("Available: collision, second-only"));
            assertFalse(tool.execute(Map.of("name", "../ordinary-only"), context(root))
                    .success());
            final var maven = new MavenContribution();
            final var prompt = prompt(configuration, maven, root);
            assertTrue(prompt.contains("selected metadata"));
            assertFalse(prompt.contains("selected body"));
            assertFalse(prompt.contains("ordinary metadata"));
            assertFalse(prompt.contains("maven contribution"));
            assertEquals(0, maven.calls, "exclude the contributor, not only its returned text");
        }
    }

    @Nested
    @FusionSupport(modules = QueuedWork.Module.class)
    class QueuedWork {
        @TempDir
        static Path temp;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(settings());
            }

            private static Map<String, String> settings() {
                final var settings = isolatedSettings(temp);
                settings.put("yca.memory.automaticExtractionEnabled", "true");
                return settings;
            }
        }

        @Test
        void queuedExtractionRechecksProductionAndCannotTriggerDisabledCompaction(
                @Fusion final CodingAgentConfiguration configuration) throws Exception {
            final var root = configuration.resolveWorkingDir();
            final var store = new MemoryStore(configuration);
            final var file = store.projectMemoryFile(root);
            final var original = MemoryStore.HEADER + "- repeated observation\n".repeat(4000);
            Files.createDirectories(file.getParent());
            Files.writeString(file, original);
            final var client = new ScriptedClient();
            final var policy = new MemoryProductionPolicy();
            final var compactor = new MemoryCompactor(client, configuration, store, null, null);
            try (final var executor = new QueuedExecutor()) {
                final var extractor = new MemoryExtractor(
                        client,
                        configuration,
                        null,
                        store,
                        null,
                        executor,
                        null,
                        Clock.systemUTC(),
                        null,
                        "queued",
                        compactor,
                        policy,
                        null,
                        root);
                extractor.asyncExtractNow(List.of(Message.user("durable observation")), ChatSettings.EMPTY, true);
                assertEquals(1, executor.tasks.size());
                policy.set("queued", false);
                executor.tasks.getFirst().run();
            }
            assertEquals(0, client.calls);
            assertEquals(original, Files.readString(file));
            assertNull(compactor.state(root));
            assertFalse(Files.exists(file.resolveSibling("MEMORY.md.bak")));
        }
    }

    @Nested
    @FusionSupport(modules = EmptyExclusive.Module.class)
    class EmptyExclusive {
        @TempDir
        static Path temp;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(Map.of(
                        "yca.home",
                        temp.resolve("home").toString(),
                        "yca.storageHome",
                        temp.toString(),
                        "yca.skills.exclusiveRoots",
                        "true"));
            }
        }

        @Test
        void emptyExclusiveRootsDoNotFallBack(@Fusion final CodingAgentConfiguration configuration) throws Exception {
            skill(temp.resolve("skills"), "ordinary", "ordinary metadata", "body");
            assertTrue(LOCATOR.skillDirectories(configuration, temp).isEmpty());
            assertTrue(LOCATOR.skillNames(configuration, temp).isEmpty());
            assertEquals("", LOCATOR.availableSkillsCatalog(configuration, temp));
            assertNull(LOCATOR.find(configuration, "ordinary", temp));
        }
    }

    @Nested
    @FusionSupport(modules = CodingDefaults.Module.class)
    class CodingDefaults {
        @TempDir
        static Path temp;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(Map.of("yca.home", temp.resolve("home").toString(), "yca.storageHome", temp.toString()));
            }
        }

        @Test
        void preservesCodingDefaultsAndMavenPromptContribution(@Fusion final CodingAgentConfiguration configuration)
                throws Exception {
            assertTrue(configuration.memory().automaticExtractionEnabled());
            assertTrue(configuration.memory().compactEnabled());
            assertFalse(configuration.skills().exclusiveRoots());
            assertTrue(configuration.skills().roots().isEmpty());
            final var store = new MemoryStore(configuration);
            assertEquals(MemoryStore.projectFile(temp), store.projectMemoryFile(temp));
            final var file = skill(temp.resolve("skills"), "ordinary", "ordinary metadata", "body");
            assertEquals(file, LOCATOR.find(configuration, "ordinary", temp.resolve("project")));
            final var maven = new MavenContribution();
            assertTrue(prompt(configuration, maven, temp).contains("maven contribution"));
            assertEquals(1, maven.calls);
        }
    }

    @Test
    void rootsAreValidatedAndDefensivelyCopied() {
        final var roots = new ArrayList<>(List.of(Path.of("/pin/skills").toString()));
        final var config = new SkillsConfiguration(true, true, roots);
        roots.clear();
        assertEquals(1, config.roots().size());
        assertThrows(UnsupportedOperationException.class, () -> config.roots().clear());
        assertThrows(IllegalArgumentException.class, () -> new SkillsConfiguration(true, true, List.of("relative")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new MemoryConfiguration(true, null, 8000, .2, false, 0, 200, 50, 2, 3, true, false, "relative"));
        assertTrue(new SkillsConfiguration(true).roots().isEmpty());
        assertFalse(new SkillsConfiguration(true).exclusiveRoots());
    }

    private static Map<String, String> isolatedSettings(final Path temp) {
        final var settings = new HashMap<String, String>();
        settings.put("yca.home", temp.resolve("home").toString());
        settings.put("yca.storageHome", temp.resolve("storage").toString());
        settings.put("yca.workingDir", temp.resolve("project").toString());
        settings.put("yca.memory.automaticExtractionEnabled", "false");
        settings.put("yca.memory.compactEnabled", "false");
        settings.put(
                "yca.memory.projectMemoryRoot",
                temp.resolve("knowledge/projects").toString());
        settings.put("yca.skills.exclusiveRoots", "true");
        settings.put("yca.skills.roots", temp.resolve("pin/skills") + "," + temp.resolve("other-pin/skills"));
        return settings;
    }

    private static ToolContext context(final Path root) {
        return ToolContext.empty(root, new DisabledSandbox(root));
    }

    private static Path skill(final Path root, final String name, final String description, final String body)
            throws Exception {
        final var file = root.resolve(name).resolve("SKILL.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "---\nname: " + name + "\ndescription: " + description + "\n---\n" + body);
        return file;
    }

    private static String prompt(
            final CodingAgentConfiguration configuration,
            final MavenRepositoryKnowledgeService maven,
            final Path root) {
        return new SystemPromptBuilder(
                        new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                        configuration,
                        null,
                        null,
                        null,
                        null,
                        null,
                        new TodoPromptResolver(),
                        maven,
                        null,
                        root)
                .build("hello", null);
    }

    private static final class MavenContribution extends MavenRepositoryKnowledgeService {
        private int calls;

        @Override
        public List<String> sessionSkillBlocks(final Path root) {
            calls++;
            return List.of("<skill>maven contribution</skill>");
        }
    }

    private static final class ScriptedClient extends ChatClient {
        private int calls;

        @Override
        public StructuredResult chatStructured(
                final ChatCompletionRequest request, final String name, final Map<String, Object> schema) {
            calls++;
            throw new AssertionError("Online extraction must be forbidden");
        }

        @Override
        public ChatResult chat(final ChatCompletionRequest request) {
            calls++;
            return new ChatResult(Message.assistant("- short retained fact", null), new Usage(0, 0, 0));
        }
    }

    private static final class QueuedExecutor extends AbstractExecutorService {
        private final List<Runnable> tasks = new ArrayList<>();
        private boolean shutdown;

        @Override
        public void execute(final Runnable command) {
            tasks.add(command);
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            return List.copyOf(tasks);
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(final long timeout, final TimeUnit unit) {
            return shutdown;
        }
    }
}
