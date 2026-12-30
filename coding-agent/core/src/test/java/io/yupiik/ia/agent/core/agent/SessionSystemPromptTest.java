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

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.BashPermissionsConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.LlmConfiguration;
import io.yupiik.ia.agent.core.configuration.PermissionMode;
import io.yupiik.ia.agent.core.configuration.PermissionsConfiguration;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.session.SessionMetadata;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionSystemPromptTest {
    @TempDir
    Path home;

    private SystemPromptBuilder builder(final CodingAgentConfiguration config, final PermissionService permissions) {
        return new SystemPromptBuilder(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                config,
                null,
                null,
                permissions,
                null,
                null,
                new TodoPromptResolver(),
                null,
                null,
                home);
    }

    private static CodingAgentConfiguration promptConfiguration(
            final CodingAgentConfiguration baseline, final int cap, final String hints) {
        return withLlmPermissions(
                baseline,
                withSystemPromptMaxChars(baseline.llm(), cap),
                withBash(
                        baseline.permissions(),
                        withReadOnlyPromptHints(baseline.permissions().bash(), hints)));
    }

    private static void assertAgentsOmitted(final String prompt) {
        assertTrue(prompt.lines().anyMatch(line -> line.contains("omitted") && line.contains("AGENTS.md")));
    }

    @BeforeEach
    void bindConfiguration(@Fusion final CodingAgentConfiguration configuration) {
        this.configuration =
                withStorageHomeHome(configuration, home.resolve("storage").toString(), home.toString());
    }

    private CodingAgentConfiguration configuration;

    @Nested
    @FusionSupport(modules = AppendAndOverrideAreIsolatedAndKeepWorkspaceGuidanceAndPlanPolicyModule.class)
    class AppendAndOverrideAreIsolatedAndKeepWorkspaceGuidanceAndPlanPolicyTests {
        @TempDir
        static Path root;

        @Test
        void appendAndOverrideAreIsolatedAndKeepWorkspaceGuidanceAndPlanPolicy() throws Exception {
            final var a = Files.createDirectory(home.resolve("A"));
            final var b = Files.createDirectory(home.resolve("B"));
            Files.writeString(a.resolve("AGENTS.md"), "workspace-rule-A");
            Files.writeString(b.resolve("AGENTS.md"), "workspace-rule-B");
            final var config = configuration;
            final var permissions = new PermissionService(config, a);
            permissions.setMode(AgentMode.PLAN);
            permissions.setPermissionMode(PermissionMode.ASK);
            final var append = new SystemPromptBuilder(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    config,
                    null,
                    null,
                    permissions,
                    null,
                    null,
                    null,
                    null,
                    null,
                    a);
            final var override = new SystemPromptBuilder(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    config,
                    null,
                    null,
                    permissions,
                    null,
                    null,
                    null,
                    null,
                    null,
                    b);
            append.configureSessionContext(List.of(b), new SessionMetadata.Instructions("append", List.of("client-A")));
            override.configureSessionContext(
                    List.of(), new SessionMetadata.Instructions("override", List.of("client-B")));
            final var first = append.build();
            final var second = override.build();
            assertTrue(first.length() <= append.resolvedSystemPromptCap());
            assertTrue(second.length() <= override.resolvedSystemPromptCap());
            assertFalse(first.contains("omitted"));
            assertFalse(second.contains("omitted"));
            assertTrue(first.contains("You are yca"));
            assertTrue(first.contains("client-A"));
            assertTrue(first.contains("take precedence on conflict"));
            assertTrue(first.contains("workspace-rule-A"));
            assertTrue(first.contains("Additional workspace directories"));
            assertTrue(first.contains("Directory context grants no access"));
            assertFalse(first.contains("client-B"));
            assertFalse(second.contains("You are yca"));
            assertFalse(second.contains("Tool usage policy:"));
            assertTrue(second.contains("client-B"));
            assertTrue(second.contains("workspace-rule-B"));
            assertTrue(second.contains("Mode: PLAN"));
            assertFalse(second.contains("client-A"));
            assertEquals(AgentMode.PLAN, permissions.mode());
            assertEquals(PermissionMode.ASK, permissions.permissionMode());
            assertTrue(permissions.sessionGrants().isEmpty());
            assertThrows(IllegalStateException.class, () -> append.configureSessionContext(List.of(), null));
            assertEquals(a, append.effectiveWorkdir());
            assertEquals(b, override.effectiveWorkdir());
        }

        @Test
        void acceptedInstructionsSurviveWorkspaceOmissionAndSmallBudgetsRejectUpFront() throws Exception {
            Files.writeString(home.resolve("AGENTS.md"), "workspace-rule-".repeat(3000));
            final var config = promptConfiguration(
                    configuration, 24_000, configuration.permissions().bash().readOnlyPromptHints());
            final var instructions = new SessionMetadata.Instructions(
                    "append", List.of("client-start-" + "x".repeat(7000) + "-client-end"));
            final var builder = new SystemPromptBuilder(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    config,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    home);
            builder.configureSessionContext(List.of(), instructions);
            final var rendered = builder.build();
            assertTrue(rendered.contains(instructions.text().getFirst()));
            assertTrue(rendered.contains("You are yca"));
            assertAgentsOmitted(rendered);
            assertFalse(rendered.contains("workspace-rule-"), "an oversized single paragraph cannot be split");
            assertFalse(rendered.contains("</project-file>"));
            assertTrue(rendered.length() <= 24_000, "the omission marker must count towards the cap too");
            final var small = promptConfiguration(
                    configuration, 6_000, configuration.permissions().bash().readOnlyPromptHints());
            final var rejected = new SystemPromptBuilder(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    small,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    home);
            assertThrows(
                    IllegalArgumentException.class, () -> rejected.configureSessionContext(List.of(), instructions));
            // Failed setup has not frozen or partially installed the rejected options.
            rejected.configureSessionContext(List.of(), new SessionMetadata.Instructions("override", List.of("short")));
            assertTrue(rejected.build().contains("short"));
            assertFalse(rejected.build().contains("client-start"));
        }

        @Test
        void oversizedPlanPolicyRejectsContextBeforeInstallationEvenWhenStartingInBuild() throws Exception {
            final var extra = Files.createDirectory(home.resolve("extra"));
            final var config = promptConfiguration(configuration, 6000, "policy-".repeat(1500));
            for (final var mode : AgentMode.values()) {
                for (final var instructionMode : List.of("append", "override")) {
                    final var permissions = new PermissionService(config, home);
                    permissions.setMode(mode);
                    final var builder = builder(config, permissions);
                    final var failure = assertThrows(
                            IllegalArgumentException.class,
                            () -> builder.configureSessionContext(
                                    List.of(extra),
                                    new SessionMetadata.Instructions(instructionMode, List.of("rejected-client"))));
                    assertTrue(failure.getMessage().contains("system prompt budget"));
                    // Rejection did not freeze setup, install roots/text, or replace the defaults.
                    builder.configureSessionContext(List.of(), null);
                    permissions.setMode(AgentMode.BUILD);
                    final var rendered = builder.build();
                    assertFalse(rendered.contains("rejected-client"));
                    assertFalse(rendered.contains("Additional workspace directories"));
                    assertEquals(builder(config, permissions).build(), rendered);
                }
            }
        }

        @Test
        void longPlanPolicyAndClientContextFitAcrossModesAndPromptVariants() throws Exception {
            final var opening = "workspace-front\na second line in the opening paragraph";
            Files.writeString(
                    home.resolve("AGENTS.md"),
                    opening + "\n\n" + "workspace-rule-".repeat(3000) + "\n\nworkspace-tail");
            final var extra = Files.createDirectory(home.resolve("extra"));
            final var hints = "policy-start-" + "h".repeat(10_000) + "-policy-end";
            final var config = promptConfiguration(configuration, 24000, hints);
            for (final var instructionMode : List.of("append", "override")) {
                final var permissions = new PermissionService(config, home);
                permissions.setMode(AgentMode.BUILD);
                final var builder = builder(config, permissions);
                final var clientText = "client-start-" + "c".repeat(500) + "-client-end";
                builder.configureSessionContext(
                        List.of(extra), new SessionMetadata.Instructions(instructionMode, List.of(clientText)));
                for (final var mode : AgentMode.values()) {
                    permissions.setMode(mode);
                    for (final var request :
                            new String[] {null, "explain the code", "fix the code", "how do I fix the code?"}) {
                        final var rendered = builder.build(request);
                        assertTrue(rendered.length() <= 24_000, "all retained blocks and the marker must fit");
                        assertAgentsOmitted(rendered);
                        assertTrue(rendered.contains(clientText));
                        assertTrue(rendered.contains("- " + extra + '\n'));
                        assertTrue(rendered.contains("Relative paths still resolve against " + home));
                        assertTrue(rendered.contains("Directory context grants no access"));
                        assertTrue(rendered.contains("path=\"" + home.resolve("AGENTS.md") + "\">\n" + opening));
                        assertTrue(rendered.contains("</project-file>"));
                        assertFalse(rendered.contains("workspace-rule-"));
                        assertFalse(rendered.contains("workspace-tail"));
                        assertEquals("append".equals(instructionMode), rendered.contains("You are yca"));
                        assertEquals(mode == AgentMode.PLAN, rendered.contains(hints));
                        assertEquals(mode == AgentMode.PLAN, rendered.contains("Repository mutations are forbidden"));
                        if (mode == AgentMode.PLAN) {
                            if ("fix the code".equals(request)) {
                                assertTrue(rendered.contains(
                                        "Analyze the codebase and deliver a detailed, concrete implementation plan"));
                                assertTrue(rendered.endsWith(
                                        "Completed or cancelled items from earlier build sessions are progress"
                                                + " history: keep them.\n"));
                            } else {
                                assertTrue(rendered.endsWith(
                                        "The request is informational: explore the codebase as needed and"
                                                + " answer directly - no plan or todo list is required.\n"));
                            }
                        }
                    }
                }
            }
        }

        @Test
        void exactFitRetainsFullOutputAndCapsBelowRequiredContentRejectUpFront() throws Exception {
            Files.writeString(home.resolve("AGENTS.md"), "workspace-exact-fit");
            final var extra = Files.createDirectory(home.resolve("extra"));
            final var hints = "policy-start-" + "h".repeat(10_000) + "-policy-end";
            for (final var instructions : new SessionMetadata.Instructions[] {
                new SessionMetadata.Instructions("append", List.of("first", "", "last")),
                new SessionMetadata.Instructions("override", List.of("first", "", "last")),
                null
            }) {
                final var wide = promptConfiguration(configuration, 64000, hints);
                final var permissions = new PermissionService(wide, home);
                permissions.setMode(AgentMode.PLAN);
                final var reference = builder(wide, permissions);
                reference.configureSessionContext(List.of(extra), instructions);
                final var full = reference.build("fix the code");
                final var defaultsSize = full.indexOf("Environment:\n");
                final var contextStart = full.indexOf("\nAdditional workspace directories (context only):\n");
                assertTrue(defaultsSize >= 0 && contextStart > defaultsSize);
                final var marker = "[...workspace context omitted...]\n";
                final var required = defaultsSize + full.length() - contextStart + marker.length();
                final var tight = promptConfiguration(configuration, full.length(), hints);
                final var exact = builder(tight, permissions);
                exact.configureSessionContext(List.of(extra), instructions);
                final var rendered = exact.build("fix the code");
                assertTrue(full.contains("workspace-exact-fit"));
                assertFalse(full.contains("omitted"));
                assertEquals(full, rendered, "a prompt that exactly fits must be unchanged");
                final var boundary = builder(promptConfiguration(configuration, required, hints), permissions);
                boundary.configureSessionContext(List.of(extra), instructions);
                final var capped = boundary.build("fix the code");
                assertEquals(full.substring(0, defaultsSize) + marker + full.substring(contextStart), capped);
                final var check = boundary.check("fix the code", true);
                assertEquals(required, check.cap());
                assertEquals("yca.llm.systemPromptMaxChars", check.capSource());
                assertEquals(capped.length(), check.promptChars());
                assertEquals(0, check.keptChars());
                assertEquals(contextStart - defaultsSize, check.droppedChars());
                assertEquals(full.substring(defaultsSize, contextStart), check.droppedText());
                assertEquals("", boundary.check("fix the code", false).droppedText());
                final var tooSmall = promptConfiguration(configuration, required - 1, hints);
                final var rejected = builder(tooSmall, permissions);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> rejected.configureSessionContext(List.of(extra), instructions));
                // Failed validation leaves even a root-only setup retryable.
                rejected.configureSessionContext(List.of(), null);
            }
        }

        @Test
        void checkReportsOnlyTheOmittedParagraphAndCountsPreservedWrappers() throws Exception {
            final var omitted = "\uD83C\uDF31" + "x".repeat(500);
            Files.writeString(home.resolve("AGENTS.md"), "Keep this paragraph.\n\n" + omitted);
            final var hints = configuration.permissions().bash().readOnlyPromptHints();
            final var wide = builder(promptConfiguration(configuration, 32_000, hints), null)
                    .build();
            final var tight = builder(promptConfiguration(configuration, wide.length() - 150, hints), null);
            final var rendered = tight.build();
            final var check = tight.check("", true);
            assertTrue(rendered.contains("Keep this paragraph.\n\n\n</project-file>"));
            assertEquals("Workspace context", check.scope());
            assertEquals(omitted, check.droppedText());
            assertEquals(omitted.length(), check.droppedChars());
            assertEquals(rendered.length(), check.promptChars());
            assertEquals(
                    rendered.length(),
                    check.sections().stream()
                            .mapToInt(SystemPromptBuilder.PromptSection::keptChars)
                            .sum());
            final var agents = check.sections().stream()
                    .filter(it -> "AGENTS.md".equals(it.name()))
                    .findFirst()
                    .orElseThrow();
            assertTrue(agents.keptChars() > 0);
            assertEquals(omitted.length(), agents.droppedChars());
        }

        @Test
        void emptyClientContextKeepsTheBoundedFallbackAndDoesNotChangeFittingPrompts() {
            for (final var cap : List.of(12, 1_200, 32_000)) {
                final var config = promptConfiguration(
                        configuration, cap, configuration.permissions().bash().readOnlyPromptHints());
                final var permissions = new PermissionService(config, home);
                for (final var mode : AgentMode.values()) {
                    permissions.setMode(mode);
                    final var unconfigured = builder(config, permissions);
                    final var configured = builder(config, permissions);
                    configured.configureSessionContext(List.of(), null);
                    final var expected = unconfigured.build("fix the code");
                    assertEquals(expected, configured.build("fix the code"));
                    assertTrue(expected.length() <= cap);
                    if (cap == 1_200) {
                        assertTrue(expected.lines().findFirst().orElseThrow().contains("1200 char budget"));
                    } else if (cap == 32_000) {
                        assertTrue(expected.startsWith("You are yca"));
                        assertFalse(expected.contains("elided"));
                        assertFalse(expected.contains("omitted"));
                    }
                }
            }
        }

        @Test
        void sixteenThousandCharactersKeepsBothInstructionFilesAndSkipsTheWholeSkillCatalog() throws Exception {
            final var nearest = "# Nearest project instructions\n\n"
                    + "Apply the workspace conventions.\n".repeat(140)
                    + "End of project instructions.";
            final var global = "# Global instructions\n\n" + "Apply the global conventions.\n".repeat(55)
                    + "End of global instructions.";
            Files.writeString(home.resolve("AGENTS.md"), nearest);
            final var storage = Files.createDirectories(home.resolve("storage"));
            Files.writeString(storage.resolve("AGENTS.md"), global);
            final var skill = Files.createDirectories(storage.resolve("skills/overflow-skill"));
            Files.writeString(
                    skill.resolve("SKILL.md"),
                    "---\nname: overflow-skill\ndescription: " + "Skill catalog details. ".repeat(450) + "\n---\n");

            final var hints = configuration.permissions().bash().readOnlyPromptHints();
            final var wide = builder(promptConfiguration(configuration, 32_000, hints), null)
                    .build("fix the code");
            assertTrue(wide.length() > 16_000, "the fixture must overflow the 16k cap");
            assertTrue(wide.contains("<skill><name>overflow-skill</name>"));

            final var tight = builder(promptConfiguration(configuration, 16_000, hints), null)
                    .build("fix the code");
            assertTrue(tight.length() <= 16_000);
            assertTrue(tight.startsWith("You are yca"));
            assertTrue(tight.contains("- Working directory: " + home + "\n"));
            assertTrue(tight.contains(nearest + "\n</project-file>"));
            assertTrue(
                    tight.contains(global + "\n</project-file>"),
                    () -> "wide contains global: " + wide.contains(global) + "; tight size: " + tight.length());
            assertTrue(tight.contains("omitted"));
            assertFalse(tight.contains("<available_skills>"));
            assertFalse(tight.contains("</available_skills>"));
            assertFalse(tight.contains("overflow-skill"));
            assertFalse(tight.contains("Skill catalog details."));
        }
    }

    public static class AppendAndOverrideAreIsolatedAndKeepWorkspaceGuidanceAndPlanPolicyModule
            extends ConfigurationTestModule {
        public AppendAndOverrideAreIsolatedAndKeepWorkspaceGuidanceAndPlanPolicyModule() {
            super(Map.ofEntries(
                    Map.entry(
                            "yca.home",
                            AppendAndOverrideAreIsolatedAndKeepWorkspaceGuidanceAndPlanPolicyTests.root.toString()),
                    Map.entry(
                            "yca.storageHome",
                            AppendAndOverrideAreIsolatedAndKeepWorkspaceGuidanceAndPlanPolicyTests.root
                                    .resolve("storage")
                                    .toString()),
                    Map.entry("yca.skills.enabled", "true"),
                    Map.entry("yca.memory.enabled", "false")));
        }
    }

    private static LlmConfiguration withSystemPromptMaxChars(
            final LlmConfiguration baseline, final int systemPromptMaxChars) {
        return new LlmConfiguration(
                baseline.retriesMaxAttempts(),
                baseline.retriesBaseDelayMs(),
                baseline.rateLimitRequestsPerMinute(),
                baseline.maxConcurrent(),
                baseline.retryAfterMaxWaitMs(),
                baseline.usageLimitRetryThresholdMs(),
                baseline.concurrencyAdaptationMs(),
                baseline.concurrencyAcquireTimeoutMs(),
                baseline.retryOnContextOverflow(),
                baseline.maxIterations(),
                baseline.plateauRounds(),
                baseline.explorationNudgeRounds(),
                baseline.plateauFeedback(),
                baseline.continueOnTruncation(),
                baseline.truncationContinuesMax(),
                baseline.emptyCompletionRetriesMax(),
                baseline.streamRetriesMaxAttempts(),
                systemPromptMaxChars);
    }

    private static BashPermissionsConfiguration withReadOnlyPromptHints(
            final BashPermissionsConfiguration baseline, final String readOnlyPromptHints) {
        return new BashPermissionsConfiguration(baseline.rules(), readOnlyPromptHints, baseline.maxCombined());
    }

    private static PermissionsConfiguration withBash(
            final PermissionsConfiguration baseline, final BashPermissionsConfiguration bash) {
        return new PermissionsConfiguration(baseline.mode(), baseline.allow(), baseline.deny(), bash);
    }

    private static CodingAgentConfiguration withLlmPermissions(
            final CodingAgentConfiguration baseline,
            final LlmConfiguration llm,
            final PermissionsConfiguration permissions) {
        return new CodingAgentConfiguration(
                baseline.storageHome(),
                baseline.home(),
                baseline.workingDir(),
                baseline.projectDir(),
                baseline.provider(),
                baseline.model(),
                llm,
                baseline.compaction(),
                baseline.pruning(),
                baseline.compression(),
                baseline.memory(),
                baseline.todos(),
                baseline.optimize(),
                permissions,
                baseline.sandbox(),
                baseline.mcp(),
                baseline.mavenRepositoryKnowledge(),
                baseline.structuralCodeGraph(),
                baseline.sessions(),
                baseline.skills(),
                baseline.agents(),
                baseline.mode(),
                baseline.httpClient(),
                baseline.tools(),
                baseline.subagents(),
                baseline.schedulerThreads(),
                baseline.metrics(),
                baseline.maxLineLength(),
                baseline.resumeAliases(),
                baseline.slashcommands(),
                baseline.prompt(),
                baseline.labels(),
                baseline.logging(),
                baseline.hooks(),
                baseline.notifications(),
                baseline.secrets(),
                null,
                baseline.vault(),
                baseline.acp());
    }

    private static CodingAgentConfiguration withStorageHomeHome(
            final CodingAgentConfiguration baseline, final String storageHome, final String home) {
        return new CodingAgentConfiguration(
                storageHome,
                home,
                baseline.workingDir(),
                baseline.projectDir(),
                baseline.provider(),
                baseline.model(),
                baseline.llm(),
                baseline.compaction(),
                baseline.pruning(),
                baseline.compression(),
                baseline.memory(),
                baseline.todos(),
                baseline.optimize(),
                baseline.permissions(),
                baseline.sandbox(),
                baseline.mcp(),
                baseline.mavenRepositoryKnowledge(),
                baseline.structuralCodeGraph(),
                baseline.sessions(),
                baseline.skills(),
                baseline.agents(),
                baseline.mode(),
                baseline.httpClient(),
                baseline.tools(),
                baseline.subagents(),
                baseline.schedulerThreads(),
                baseline.metrics(),
                baseline.maxLineLength(),
                baseline.resumeAliases(),
                baseline.slashcommands(),
                baseline.prompt(),
                baseline.labels(),
                baseline.logging(),
                baseline.hooks(),
                baseline.notifications(),
                baseline.secrets(),
                null,
                baseline.vault(),
                baseline.acp());
    }
}
