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
package io.yupiik.ia.agent.core.skills;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves skills through synchronous events, with ordered loaders as the local default.
 * Shared by the system prompt builder and the skill tool.
 */
@ApplicationScoped
public class SkillLocator {
    private final List<SkillLoader> loaders;
    private final EventSender emitter;

    public SkillLocator(final List<SkillLoader> loaders) {
        this(loaders, null);
    }

    public SkillLocator(final List<SkillLoader> loaders, final EventSender emitter) {
        this.loaders = loaders;
        this.emitter = emitter;
    }

    public List<Path> skillDirectories(
            final CodingAgentConfiguration configuration, final Path workingDir, final String sessionId) {
        final var event = catalogEvent(sessionId, workingDir);
        if (event != null && (event.vetoed() || event.response() != null)) {
            return List.of();
        }
        return filesystem()
                .map(loader -> loader.skillDirectories(configuration, workingDir))
                .orElseGet(List::of);
    }

    public Path find(
            final CodingAgentConfiguration configuration,
            final String name,
            final Path workingDir,
            final String sessionId) {
        final var event = catalogEvent(sessionId, workingDir);
        if (event != null
                && (event.vetoed()
                        || event.response() != null
                        || event.contributions().stream().anyMatch(skill -> Objects.equals(name, skill.name())))) {
            return null;
        }
        return findLocal(configuration, name, workingDir);
    }

    public List<String> skillNames(
            final CodingAgentConfiguration configuration, final Path workingDir, final String sessionId) {
        return availableSkills(configuration, workingDir, sessionId).stream()
                .map(SkillDescriptor::name)
                .toList();
    }

    public List<Path> skillDirectories(final CodingAgentConfiguration configuration, final Path workingDir) {
        return skillDirectories(configuration, workingDir, null);
    }

    public List<String> skillNames(final CodingAgentConfiguration configuration, final Path workingDir) {
        return availableSkills(configuration, workingDir).stream()
                .map(SkillDescriptor::name)
                .toList();
    }

    /** Returns the winning skill's filesystem path, if the owner is a filesystem loader. */
    public Path find(final CodingAgentConfiguration configuration, final String name, final Path workingDir) {
        return find(configuration, name, workingDir, null);
    }

    private Path findLocal(final CodingAgentConfiguration configuration, final String name, final Path workingDir) {
        try {
            for (final var loader : loaders) {
                if (loader instanceof DefaultSkillLoader local) {
                    final var path = local.find(configuration, name, workingDir);
                    if (path != null) {
                        return path;
                    }
                } else if (loader.owns(configuration, workingDir, name)) {
                    return null;
                }
            }
            return null;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Optional<DefaultSkillLoader> filesystem() {
        return loaders.stream()
                .filter(DefaultSkillLoader.class::isInstance)
                .map(DefaultSkillLoader.class::cast)
                .findFirst();
    }

    /**
     * The {@code name} and {@code description} of an available skill, read from the SKILL.md frontmatter
     * (or derived from the directory name and first meaningful line when the frontmatter is absent).
     */
    public record SkillDescriptor(String name, String description) {}

    /**
     * Enumerate every discovered skill with its {@code name} and {@code description} (frontmatter only,
     * never the full SKILL.md body). Mirrors opencode's {@code <available_skills>} discovery so the model
     * can decide which skill to load on demand via the {@code skill} tool.
     */
    public List<SkillDescriptor> availableSkills(final CodingAgentConfiguration configuration, final Path workingDir) {
        return availableSkills(configuration, workingDir, null);
    }

    /** Recovery after a loader fails discovery; the same catalog policy applies before accessing files. */
    public List<SkillDescriptor> filesystemSkills(
            final CodingAgentConfiguration configuration, final Path workdir, final String sessionId) {
        try {
            return catalog(
                    configuration, workdir, sessionId, filesystem().stream().toList());
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Renders metadata only for the supplied session root; callers enforce the skills enabled setting. */
    public String availableSkillsCatalog(final CodingAgentConfiguration configuration, final Path workingDir) {
        return renderCatalog(availableSkills(configuration, workingDir));
    }

    public List<SkillDescriptor> availableSkills(
            final CodingAgentConfiguration configuration, final Path workingDir, final String sessionId) {
        try {
            return catalog(configuration, workingDir, sessionId);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String availableSkillsCatalog(
            final CodingAgentConfiguration configuration, final Path workingDir, final String sessionId) {
        return renderCatalog(availableSkills(configuration, workingDir, sessionId));
    }

    public String renderCatalog(final List<SkillDescriptor> skills) {
        if (skills.isEmpty()) {
            return "";
        }
        final var sb = new StringBuilder("<available_skills>\n");
        for (final var skill : skills) {
            sb.append("<skill><name>")
                    .append(escapeCatalogText(skill.name()))
                    .append("</name><description>")
                    .append(escapeCatalogText(skill.description()))
                    .append("</description></skill>\n");
        }
        return sb.append("</available_skills>").toString();
    }

    private String escapeCatalogText(final String value) {
        return value == null
                ? ""
                : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    public String skill(
            final CodingAgentConfiguration configuration,
            final String name,
            final Path workingDir,
            final String sessionId)
            throws IOException {
        return load(configuration, workingDir, name, null, sessionId);
    }

    public String skillResource(
            final CodingAgentConfiguration configuration,
            final String name,
            final String resource,
            final Path workdir,
            final String sessionId)
            throws IOException {
        return load(configuration, workdir, name, resource, sessionId);
    }

    private String load(
            final CodingAgentConfiguration configuration,
            final Path projectDir,
            final String name,
            final String resource,
            final String sessionId)
            throws IOException {
        if (emitter != null && emitter.hasListeners(SkillLoadEvent.class)) {
            final var event = new SkillLoadEvent(sessionId, projectDir, name, resource);
            emitter.emit(event);
            if (event.vetoed()) {
                return null;
            }
            if (event.answered()) {
                return event.response();
            }
        }
        for (final var loader : loaders) {
            if (resource != null) {
                if (loader.owns(configuration, projectDir, name)) {
                    return loader.load(configuration, projectDir, name, resource);
                }
                continue;
            }
            final var content = loader.load(configuration, projectDir, name, null);
            if (content != null) {
                return content;
            }
        }
        return null;
    }

    public List<SkillDescriptor> catalog(
            final CodingAgentConfiguration configuration, final Path projectDir, final String sessionId)
            throws IOException {
        return catalog(configuration, projectDir, sessionId, loaders);
    }

    private SkillCatalogEvent catalogEvent(final String sessionId, final Path workdir) {
        if (emitter == null || !emitter.hasListeners(SkillCatalogEvent.class)) {
            return null;
        }
        final var event = new SkillCatalogEvent(sessionId, workdir);
        emitter.emit(event);
        return event;
    }

    private List<SkillDescriptor> catalog(
            final CodingAgentConfiguration configuration,
            final Path projectDir,
            final String sessionId,
            final List<? extends SkillLoader> defaults)
            throws IOException {
        final var event = catalogEvent(sessionId, projectDir);
        if (event != null && event.vetoed()) {
            return List.of();
        }
        if (event != null && event.response() != null) {
            return event.response();
        }
        final var skills = new ArrayList<SkillDescriptor>();
        final var names = new HashSet<String>();
        if (event != null) {
            addSkills(skills, names, event.contributions());
        }
        for (final var loader : defaults) {
            addSkills(skills, names, loader.catalog(configuration, projectDir));
        }
        return skills;
    }

    private void addSkills(
            final List<SkillDescriptor> skills, final Set<String> names, final List<SkillDescriptor> additions) {
        for (final var skill : additions) {
            if (names.add(skill.name())) {
                skills.add(skill);
            }
        }
    }
}
