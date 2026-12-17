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

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.nio.file.Path;
import java.util.List;

@RootConfiguration("yca")
@JsonModel
@ApplicationScoped
public record CodingAgentConfiguration(
        @Property(
                defaultValue = "\"~/.yupiik/coding-agent\"",
                documentation =
                        "Directory for saved sessions, memory, task lists, and the user-level configuration file. Defaults to "
                                + "`~/.yupiik/coding-agent`.")
        String storageHome,

        @Property(
                documentation =
                        "Home directory used to find user-wide instructions and skills, such as those under `~/.config/opencode` and "
                                + "`~/.claude`. Defaults to the Java process's `user.home`.")
        String home,

        @Property(
                defaultValue = "\".\"",
                documentation =
                        "Directory from which YCA discovers project instructions (`AGENTS.md`) and skills. Defaults to the current "
                                + "directory.")
        String workingDir,

        @Property(
                documentation =
                        "Project directory where the agent should read or create files. Defaults to the working directory. When pointed "
                                + "at a new or empty directory, the agent does not index another repository or include its README in the prompt.")
        String projectDir,

        @Property(
                documentation =
                        "Model providers and the default provider for new sessions. Configure named providers or use the flat settings "
                                + "to define a single provider named `default`.")
        ProviderListConfiguration provider,

        @Property(
                documentation =
                        "Models and request settings for background work such as compacting history, pruning old content, and "
                                + "extracting memory. If omitted, YCA falls back to the applicable provider or session model.")
        ModelConfiguration model,

        @Property(
                documentation =
                        "How YCA sends model requests: retry and concurrency limits, context-overflow recovery, and safeguards for "
                                + "turns that keep running without an answer.")
        LlmConfiguration llm,

        @Property(
                documentation =
                        "When YCA makes room in the model's context window and how it preserves or summarizes conversation history.")
        CompactionConfiguration compaction,

        @Property(
                documentation =
                        "How YCA shortens old tool results and removes redundant calls. Automatic threshold-based pruning is off by "
                                + "default; pruning rules can still be used during other context cleanup.")
        PruningConfiguration pruning,

        @Property(
                documentation =
                        "How the model can use `compress` to replace parts of the conversation with summaries, and when YCA suggests "
                                + "doing so.")
        CompressConfiguration compression,

        @Property(
                documentation =
                        "What YCA remembers across sessions, where it stores that information, and when it updates it.")
        MemoryConfiguration memory,

        @Property(
                documentation =
                        "How task lists guide the model and when YCA automatically continues work on unfinished items.")
        TodoConfiguration todos,

        @Property(
                documentation =
                        "How YCA filters and shortens tool results before passing them to the model to reduce token usage.")
        OptimizeConfiguration optimize,

        @Property(
                documentation =
                        "Rules that determine which tools and commands are allowed, denied, or require confirmation.")
        PermissionsConfiguration permissions,

        @Property(
                documentation =
                        "Operating-system restrictions on what agent commands can access. Set only in trusted user-level configuration "
                                + "or via CLI, environment, or system properties. Use `--sandbox true|false` in any mode. See "
                                + "link:/yupiik-ai/coding-agent/sandboxing/overview.html[Sandboxing] and "
                                + "link:/yupiik-ai/coding-agent/sandboxing/helper.html[Sandbox helper] for setup and limitations.")
        SandboxConfiguration sandbox,

        @Property(documentation = "Model Context Protocol (MCP) servers that provide additional tools to the agent.")
        McpConfiguration mcp,

        @Property(
                documentation =
                        "Indexing of documentation and skills packaged in dependencies in the local Maven repository.")
        MavenRepositoryKnowledgeConfiguration mavenRepositoryKnowledge,

        @Property(
                documentation =
                        "Project source index used to look up symbols and relationships such as calls between methods.")
        StructuralCodeGraphConfiguration structuralCodeGraph,

        @Property(documentation = "How long saved sessions are kept and when older session files are compressed.")
        SessionConfiguration sessions,

        @Property(
                documentation =
                        "Where YCA discovers reusable instructions (skills) and how it makes them available to the model.")
        SkillsConfiguration skills,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Custom agent definitions, each with its own instructions and optional model and tools. None are configured by "
                                + "default. Select one with `--agent`, `/agent`, or an `@name` prompt prefix.")
        List<AgentConfiguration> agents,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.AgentMode.PLAN",
                documentation =
                        "Default agent mode: `plan` (the default) exposes only read-only tools; `build` also exposes tools that can "
                                + "make changes, subject to permissions and sandbox rules. Switch modes with `/mode`.")
        AgentMode mode,

        @Property(
                documentation =
                        "Shared HTTP connection, proxy, and certificate settings for `webfetch`, `websearch`, and HTTP-based MCP "
                                + "servers.")
        HttpClientConfiguration httpClient,

        @Property(
                documentation =
                        "Built-in and custom tools, including web search, tool output limits, and how tool calls run.")
        ToolsConfiguration tools,

        @Property(
                documentation =
                        "How delegated agents start, what work they can do, and how their progress and results are reported.")
        SubagentConfiguration subagents,

        @Property(
                defaultValue = "Math.clamp(Runtime.getRuntime().availableProcessors(), 1, 2)",
                documentation =
                        "Threads shared by scheduled jobs such as source indexing and terminal Git branch polling. Defaults to the "
                                + "available processor count, capped at two. Set to `1` to use a single thread.")
        int schedulerThreads,

        @Property(documentation = "Which model request, reasoning, and tool timings appear in the interface.")
        MetricsConfiguration metrics,

        @Property(
                defaultValue = "10000",
                documentation =
                        "Maximum number of characters per line eligible for syntax highlighting in the terminal UI. Longer lines "
                                + "display as plain text. Defaults to 10,000 characters.")
        int maxLineLength,

        @Property(
                defaultValue = "java.util.List.of(\"continue\", \"go\")",
                documentation =
                        "Inputs that resume work on the existing conversation without adding a user message. Defaults to `continue` and "
                                + "`go`; matching ignores case and leading or trailing whitespace.")
        List<String> resumeAliases,

        @Property(
                documentation = "Settings for commands entered with a leading `/`, such as `/btw` for side questions.")
        SlashCommandConfiguration slashcommands,

        @Property(documentation = "How the input prompt looks in the interactive command-line interface.")
        PromptTemplateConfiguration prompt,

        @Property(
                documentation =
                        "Display names for speakers in terminal transcripts, including `run` output. These labels do not change the "
                                + "message roles sent to the model.")
        LabelsConfiguration labels,

        @Property(
                documentation =
                        "Java logging level and formatting, and whether YCA redirects standard output and error to protect the "
                                + "interactive prompt.")
        LoggingConfiguration logging,

        @Property(
                documentation =
                        "External programs to run when selected agent events occur, such as events listed in the hooks reference.")
        HooksConfiguration hooks,

        @Property(
                documentation =
                        "Desktop notifications when an agent turn ends or needs attention. Disabled by default.")
        NotificationsConfiguration notifications,

        @Property(documentation = "How YCA detects and masks configured secrets before sending content to the model.")
        SecretRedactionConfiguration secrets,

        @Property(documentation = "Display preferences shared by the command line, terminal UI, and web interface.")
        ViewConfiguration view,

        @Property(
                documentation =
                        "Credential vault settings. Set only in trusted configuration, not in project configuration.")
        VaultConfiguration vault) {

    public CodingAgentConfiguration {
        if (vault == null) {
            vault = new VaultConfiguration(VaultMode.CLEAR);
        }
    }

    /** Retains the constructor used by embedders before vault configuration was added. */
    public CodingAgentConfiguration(
            final String storageHome,
            final String home,
            final String workingDir,
            final String projectDir,
            final ProviderListConfiguration provider,
            final ModelConfiguration model,
            final LlmConfiguration llm,
            final CompactionConfiguration compaction,
            final PruningConfiguration pruning,
            final CompressConfiguration compression,
            final MemoryConfiguration memory,
            final TodoConfiguration todos,
            final OptimizeConfiguration optimize,
            final PermissionsConfiguration permissions,
            final SandboxConfiguration sandbox,
            final McpConfiguration mcp,
            final MavenRepositoryKnowledgeConfiguration mavenRepositoryKnowledge,
            final StructuralCodeGraphConfiguration structuralCodeGraph,
            final SessionConfiguration sessions,
            final SkillsConfiguration skills,
            final List<AgentConfiguration> agents,
            final AgentMode mode,
            final HttpClientConfiguration httpClient,
            final ToolsConfiguration tools,
            final SubagentConfiguration subagents,
            final int schedulerThreads,
            final MetricsConfiguration metrics,
            final int maxLineLength,
            final List<String> resumeAliases,
            final SlashCommandConfiguration slashcommands,
            final PromptTemplateConfiguration prompt,
            final LabelsConfiguration labels,
            final LoggingConfiguration logging,
            final HooksConfiguration hooks,
            final NotificationsConfiguration notifications,
            final SecretRedactionConfiguration secrets,
            final ViewConfiguration view) {
        this(
                storageHome,
                home,
                workingDir,
                projectDir,
                provider,
                model,
                llm,
                compaction,
                pruning,
                compression,
                memory,
                todos,
                optimize,
                permissions,
                sandbox,
                mcp,
                mavenRepositoryKnowledge,
                structuralCodeGraph,
                sessions,
                skills,
                agents,
                mode,
                httpClient,
                tools,
                subagents,
                schedulerThreads,
                metrics,
                maxLineLength,
                resumeAliases,
                slashcommands,
                prompt,
                labels,
                logging,
                hooks,
                notifications,
                secrets,
                view,
                null);
    }

    /** Whether the typed input is a resume alias (see {@code yca.resumeAliases}). */
    public boolean isResumeAlias(final String input) {
        if (input == null || resumeAliases == null) {
            return false;
        }
        final var stripped = input.strip();
        if (stripped.isEmpty()) {
            return false;
        }
        for (final var alias : resumeAliases) {
            if (alias != null && alias.strip().equalsIgnoreCase(stripped)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Expands a leading {@code ~/} to the JVM user home ({@link System#getProperty user.home}),
     * leaving the value unchanged otherwise. Central home expansion for every configured path that
     * accepts a {@code ~/...} shorthand (storage home, home root, env files, Maven settings, local
     * repository, agent/secret files): call this instead of re-implementing the expansion inline. A
     * bare {@code ~} (no trailing slash) or null/blank is returned as-is.
     *
     * @param value the configured path, may be null
     * @return {@code value} with a leading {@code ~/} replaced by {@code user.home}, else {@code value}
     */
    public static String expandHome(final String value) {
        if (value != null && value.startsWith("~/")) {
            return System.getProperty("user.home") + value.substring(1);
        }
        return value;
    }

    public String resolveStorageHome() {
        var home = storageHome == null || storageHome.isBlank() ? "~/.yupiik/coding-agent" : storageHome;
        return expandHome(home);
    }

    public Path resolveWorkingDir() {
        final var value = workingDir == null || workingDir.isBlank() ? "." : workingDir;
        return Path.of(value).toAbsolutePath().normalize();
    }

    public Path resolveProjectDir() {
        if (projectDir != null && !projectDir.isBlank()) {
            return Path.of(projectDir).toAbsolutePath().normalize();
        }
        return resolveWorkingDir();
    }

    public String resolveHome() {
        final var value = home == null || home.isBlank() ? System.getProperty("user.home") : home;
        return expandHome(value);
    }
}
