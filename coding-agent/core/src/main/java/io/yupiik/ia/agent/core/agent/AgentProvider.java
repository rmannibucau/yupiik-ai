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

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ModelVariantConfiguration;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

@ApplicationScoped
public class AgentProvider {
    private static final int MAX_PROMPT_LENGTH = 8000;
    private static final int MAX_DOCUMENT_LENGTH = 256 * 1024 + MAX_PROMPT_LENGTH + 2;
    // Not a legal path character on any supported platform. Only discovered prompts use this marker.
    private static final String LITERAL_PROMPT = "\0";
    private static final Logger LOGGER = Logger.getLogger(AgentProvider.class.getName());

    private final CodingAgentConfiguration configuration;
    private final FrontmatterParser frontmatter;
    private final ToolRegistry toolRegistry;
    private final JsonMapper mapper;
    private final Set<String> loggedWarnings = ConcurrentHashMap.newKeySet();

    public AgentProvider(
            final CodingAgentConfiguration configuration,
            final FrontmatterParser frontmatter,
            final ToolRegistry toolRegistry,
            final JsonMapper mapper) {
        this.configuration = configuration;
        this.frontmatter = frontmatter;
        this.toolRegistry = toolRegistry;
        this.mapper = mapper;
    }

    /** A configuration-only catalog for controller-owned runtimes, without ambient discovery. */
    public AgentProvider(final CodingAgentConfiguration configuration) {
        this(configuration, null, null, null);
    }

    protected AgentProvider() {
        this(null);
    }

    public List<AgentConfiguration> agents() {
        return frontmatter == null ? configuredAgents() : agents(configuration.resolveProjectDir());
    }

    public List<AgentConfiguration> agents(final Path projectDir) {
        return frontmatter == null
                ? agents()
                : catalog(projectDir).values().stream().map(Entry::agent).toList();
    }

    public AgentConfiguration byName(final String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        for (final var agent : agents()) {
            if (name.equals(agent.name())) {
                return agent;
            }
        }
        return null;
    }

    public AgentConfiguration byName(final String name, final Path projectDir) {
        if (frontmatter == null) {
            return byName(name);
        }
        if (name == null || name.isBlank()) {
            return null;
        }
        final var definition = definitions(projectDir).get(name);
        return definition == null
                ? null
                : validate(definition, knownTools(List.of(definition))).agent();
    }

    public Map<String, List<String>> warnings(final Path projectDir) {
        if (frontmatter == null) {
            return Map.of();
        }
        final var result = new LinkedHashMap<String, List<String>>();
        catalog(projectDir).forEach((name, entry) -> {
            if (!entry.warnings().isEmpty()) {
                result.put(name, entry.warnings());
            }
        });
        return result;
    }

    /** Returns the configured profile tool ceiling, or null when the profile has no restriction. */
    public Set<String> allowedTools(final String name) {
        return toolCeiling(byName(name));
    }

    public Set<String> allowedTools(final String name, final Path projectDir) {
        return frontmatter == null ? allowedTools(name) : toolCeiling(byName(name, projectDir));
    }

    static Set<String> toolCeiling(final AgentConfiguration agent) {
        return agent == null || agent.tools() == null ? null : Set.copyOf(agent.tools());
    }

    /** Existing configured prompts can reference a file; discovered Markdown bodies are always literal. */
    public String resolvePrompt(final AgentConfiguration agent) {
        final var raw = agent.prompt() == null ? "" : agent.prompt();
        if (raw.startsWith(LITERAL_PROMPT)) {
            return limitPrompt(raw.substring(LITERAL_PROMPT.length()));
        }
        if (raw.isBlank()) {
            return "";
        }
        final Path path;
        try {
            path = Path.of(CodingAgentConfiguration.expandHome(raw.strip()))
                    .toAbsolutePath()
                    .normalize();
        } catch (final InvalidPathException e) {
            return raw.substring(0, Math.min(MAX_PROMPT_LENGTH, raw.length()));
        }
        if (Files.isRegularFile(path)) {
            try {
                return limitPrompt(readPrefix(path, MAX_PROMPT_LENGTH + 1));
            } catch (final IOException e) {
                return "Agent prompt file unreadable: " + path;
            }
        }
        return raw.substring(0, Math.min(MAX_PROMPT_LENGTH, raw.length()));
    }

    private static String limitPrompt(final String prompt) {
        return prompt.length() > MAX_PROMPT_LENGTH
                ? prompt.substring(0, MAX_PROMPT_LENGTH) + "\n[...truncated...]"
                : prompt;
    }

    private static String readPrefix(final Path path, final int limit) throws IOException {
        try (final var reader = Files.newBufferedReader(path)) {
            final var buffer = new char[4096];
            final var result = new StringBuilder();
            while (result.length() < limit) {
                final var count = reader.read(buffer, 0, Math.min(buffer.length, limit - result.length()));
                if (count < 0) {
                    break;
                }
                result.append(buffer, 0, count);
            }
            return result.toString();
        }
    }

    private List<AgentConfiguration> configuredAgents() {
        final var agents = configuration == null ? null : configuration.agents();
        return agents == null ? List.of() : agents;
    }

    private Map<String, Entry> catalog(final Path projectDir) {
        final var definitions = definitions(projectDir);
        final var knownTools = knownTools(definitions.values());
        final var entries = new LinkedHashMap<String, Entry>();
        definitions.forEach((name, definition) -> entries.put(name, validate(definition, knownTools)));
        return entries;
    }

    private Set<String> knownTools(final Collection<Definition> definitions) {
        if (toolRegistry == null
                || definitions.stream()
                        .noneMatch(definition -> definition.tools() instanceof List<?> list && !list.isEmpty())) {
            return null;
        }
        return toolRegistry.tools().stream().map(EmbeddedTool::name).collect(toSet());
    }

    private Map<String, Definition> definitions(final Path projectDir) {
        final var root = projectDir == null ? configuration.resolveProjectDir() : projectDir;
        final var definitions = new LinkedHashMap<String, Definition>();
        discover(root.resolve(".yca/agents"), definitions);
        for (final var agent : configuredAgents()) {
            definitions.putIfAbsent(agent.name(), new Definition(agent, agent.tools(), "configuration.json"));
        }
        discover(Path.of(configuration.resolveStorageHome(), "agents"), definitions);
        return definitions;
    }

    private void discover(final Path directory, final Map<String, Definition> definitions) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (final var files = Files.list(directory)) {
            files.filter(path -> path.getFileName().toString().endsWith(".md"))
                    .filter(path -> Files.isRegularFile(path, NOFOLLOW_LINKS))
                    .sorted()
                    .forEach(path -> {
                        final var definition = readDefinition(path);
                        if (definition != null) {
                            definitions.putIfAbsent(definition.agent().name(), definition);
                        }
                    });
        } catch (final IOException | UncheckedIOException e) {
            warn("Cannot discover agents in " + directory + ": " + e.getMessage());
        }
    }

    private Definition readDefinition(final Path path) {
        final FrontmatterParser.Document document;
        try {
            document = frontmatter.parseDocument(readPrefix(path, MAX_DOCUMENT_LENGTH));
        } catch (final IOException | IllegalArgumentException e) {
            warn("Cannot read agent profile " + path + ": " + e.getMessage());
            return null;
        }
        if (document == null || !(document.metadata().get("name") instanceof String name) || name.isBlank()) {
            return null;
        }
        final var metadata = document.metadata();
        final ModelVariantConfiguration model;
        try {
            model = metadata.get("model") == null
                    ? null
                    : mapper.fromString(ModelVariantConfiguration.class, mapper.toString(metadata.get("model")));
        } catch (final RuntimeException e) {
            warn("Invalid model in agent profile " + path);
            return null;
        }
        final var agent = new AgentConfiguration(
                name,
                LITERAL_PROMPT + document.body(),
                metadata.get("description") instanceof String description ? description : null,
                model,
                null);
        final var tools = metadata.get("tools");
        return new Definition(
                agent, tools == null && metadata.containsKey("tools") ? InvalidTools.NULL : tools, path.toString());
    }

    private Entry validate(final Definition definition, final Set<String> knownTools) {
        final var configured = definition.agent();
        if (definition.tools() == null) {
            return new Entry(configured, List.of());
        }
        final var warnings = new ArrayList<String>();
        final var tools = new LinkedHashSet<String>();
        if (definition.tools() instanceof List<?> candidates) {
            for (int i = 0; i < candidates.size(); i++) {
                final var value = candidates.get(i);
                if (!(value instanceof String tool) || tool.isBlank()) {
                    warnings.add("ignored invalid tools entry #" + (i + 1));
                } else if (knownTools != null && !knownTools.contains(tool)) {
                    warnings.add("ignored unknown tool: " + tool);
                } else {
                    tools.add(tool);
                }
            }
        } else {
            warnings.add("tools is not a list; no tools are allowed");
        }
        warnings.forEach(warning -> warn("Agent " + configured.name() + " (" + definition.source() + "): " + warning));
        return new Entry(
                new AgentConfiguration(
                        configured.name(),
                        configured.prompt(),
                        configured.description(),
                        configured.model(),
                        List.copyOf(tools)),
                List.copyOf(warnings));
    }

    private void warn(final String message) {
        if (loggedWarnings.add(message)) {
            LOGGER.warning(message);
        }
    }

    private enum InvalidTools {
        NULL
    }

    private record Definition(AgentConfiguration agent, Object tools, String source) {}

    private record Entry(AgentConfiguration agent, List<String> warnings) {}
}
