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
package io.yupiik.ia.agent.skillsjar;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonException;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.skills.SkillLoader;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.maven.MavenCoordinate;
import io.yupiik.ia.agent.maven.MavenResolver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Project declarations, with lazy resolution on first use. */
@DefaultScoped
public class ProjectSkillJars implements SkillLoader {
    private static final int MAX_MANIFEST = 64 * 1024;
    private static final Pattern SKILL_ALIAS_PATTERN = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private final JsonMapper mapper;
    private final MavenResolver resolver;
    private final SkillJar archive;
    private final SkillsJarConfiguration configuration;

    public ProjectSkillJars(
            final JsonMapper mapper,
            final MavenResolver resolver,
            final SkillJar archive,
            final SkillsJarConfiguration configuration) {
        this.mapper = mapper;
        this.archive = archive;
        this.configuration = configuration;
        this.resolver = resolver;
    }

    @Override
    public List<SkillLocator.SkillDescriptor> catalog(
            final CodingAgentConfiguration agentConfiguration, final Path workdir) throws IOException {
        final var skills = new ArrayList<SkillLocator.SkillDescriptor>();
        for (final var entry : declarations(agentConfiguration, workdir).entrySet()) {
            final var selection = entry.getValue();
            try {
                final Path jar;
                try {
                    jar = resolver.local(selection.gav());
                } catch (final NoSuchFileException e) {
                    skills.add(new SkillLocator.SkillDescriptor(
                            entry.getKey(),
                            "Unavailable: " + selection.gav() + "; not cached, resolved on first use."));
                    continue;
                }
                final var skill = archive.read(jar, selection.entry());
                skills.add(new SkillLocator.SkillDescriptor(entry.getKey(), skill.description()));
            } catch (final IOException | IllegalArgumentException e) {
                skills.add(new SkillLocator.SkillDescriptor(
                        entry.getKey(),
                        "Unavailable: " + selection.gav() + "; cached archive is invalid or unreadable."));
            }
        }
        return skills;
    }

    @Override
    public boolean owns(final CodingAgentConfiguration configuration, final Path workdir, final String name)
            throws IOException {
        return declarations(configuration, workdir).containsKey(name);
    }

    @Override
    public String load(
            final CodingAgentConfiguration agentConfiguration,
            final Path workdir,
            final String name,
            final String resource)
            throws IOException {
        final var selection = declarations(agentConfiguration, workdir).get(name);
        if (selection == null) {
            return null;
        }
        if (resource != null) {
            SkillJar.validateEntry(resource);
        }
        final Path jar;
        try {
            jar = resolver.resolve(selection.gav());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("SkillsJar resolution interrupted", e);
        }
        return resource == null
                ? archive.read(jar, selection.entry()).body()
                : archive.resource(jar, selection.entry(), resource);
    }

    public int sync(final CodingAgentConfiguration agentConfiguration, final Path workdir)
            throws IOException, InterruptedException {
        final var selections = declarations(agentConfiguration, workdir);
        for (final var selection : selections.values()) {
            archive.read(resolver.resolve(selection.gav()), selection.entry());
        }
        return selections.size();
    }

    private Map<String, Entry> declarations(final CodingAgentConfiguration agentConfiguration, final Path workdir)
            throws IOException {
        if (!configuration.enabled()
                || (agentConfiguration.skills() != null
                        && agentConfiguration.skills().exclusiveRoots())) {
            return Map.of();
        }
        final var manifest = workdir.resolve(".yca/skills.jar.json");
        if (Files.notExists(manifest)) {
            return Map.of();
        }
        try (final var input = Files.newInputStream(manifest)) {
            final var bytes = input.readNBytes(MAX_MANIFEST + 1);
            if (bytes.length > MAX_MANIFEST) {
                throw new IOException("SkillsJars manifest exceeds " + MAX_MANIFEST + " bytes: " + manifest);
            }
            final var root = mapper.fromBytes(Manifest.class, bytes);
            if (root == null || root.skills() == null || root.skills().size() > 128) {
                throw new IOException("Expected a skills array with at most 128 entries: " + manifest);
            }
            final var entries = new LinkedHashMap<String, Entry>();
            for (final var skill : root.skills()) {
                if (skill == null
                        || skill.name() == null
                        || skill.name().length() > 64
                        || !SKILL_ALIAS_PATTERN.matcher(skill.name()).matches()) {
                    throw new IOException("Expected a valid skill name: " + manifest);
                }
                final var name = skill.name();
                try {
                    MavenCoordinate.validate(skill.gav());
                } catch (final IllegalArgumentException e) {
                    throw new IOException("Expected an exact release GAV for skill '" + name + "': " + manifest, e);
                }
                final var override = skill.entry();
                final String entry;
                try {
                    entry = SkillJar.validateEntry(
                            override == null ? "META-INF/skills/" + name + "/SKILL.md" : override);
                } catch (final IllegalArgumentException e) {
                    throw new IOException("Invalid SkillsJar entry for skill '" + name + "': " + e.getMessage(), e);
                }
                if (entries.putIfAbsent(name, new Entry(skill.gav(), entry)) != null) {
                    throw new IOException("Duplicate SkillsJar name '" + name + "': " + manifest);
                }
            }
            return entries;
        } catch (final JsonException | IllegalArgumentException e) {
            throw new IOException("Invalid SkillsJars manifest: " + manifest, e);
        }
    }

    @JsonModel
    record Manifest(List<SkillDeclaration> skills) {}

    @JsonModel
    record SkillDeclaration(String name, String gav, String entry) {}

    private record Entry(String gav, String entry) {}
}
