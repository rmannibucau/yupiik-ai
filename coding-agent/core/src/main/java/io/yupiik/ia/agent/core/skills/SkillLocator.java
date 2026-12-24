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

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess.Access;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves skills from ordered loaders, or exclusively from the session's canonical authority.
 * Shared by the system prompt builder and the skill tool.
 */
@ApplicationScoped
public class SkillLocator {
    private final List<SkillLoader> loaders;
    private final Emitter emitter;

    public SkillLocator(final List<SkillLoader> loaders) {
        this(loaders, null);
    }

    public SkillLocator(final List<SkillLoader> loaders, final Emitter emitter) {
        this.loaders = loaders;
        this.emitter = emitter;
    }

    public List<Path> skillDirectories(
            final CodingAgentConfiguration configuration,
            final Path workingDir,
            final CanonicalKnowledgeAccess.Selection selection) {
        Objects.requireNonNull(selection, "knowledgeSelection");
        if (selection.canonicalRequired()) {
            throw new UnsupportedOperationException("Canonical skills have no filesystem directory");
        }
        return skillDirectories(configuration, workingDir);
    }

    public Path find(
            final CodingAgentConfiguration configuration,
            final String name,
            final Path workingDir,
            final CanonicalKnowledgeAccess.Selection selection) {
        Objects.requireNonNull(selection, "knowledgeSelection");
        if (selection.canonicalRequired()) {
            throw new UnsupportedOperationException(
                    "Canonical skills have no filesystem path; load their body explicitly");
        }
        return find(configuration, name, workingDir);
    }

    public List<String> skillNames(
            final CodingAgentConfiguration configuration,
            final Path workingDir,
            final CanonicalKnowledgeAccess.Selection selection) {
        return availableSkills(configuration, workingDir, selection).stream()
                .map(SkillDescriptor::name)
                .toList();
    }

    public List<Path> skillDirectories(final CodingAgentConfiguration configuration, final Path workingDir) {
        return CanonicalKnowledgeAccess.resolve(configuration) != null
                ? List.of()
                : filesystem()
                        .map(loader -> loader.skillDirectories(configuration, workingDir))
                        .orElseGet(List::of);
    }

    public List<String> skillNames(final CodingAgentConfiguration configuration, final Path workingDir) {
        return availableSkills(configuration, workingDir).stream()
                .map(SkillDescriptor::name)
                .toList();
    }

    /** Returns the winning skill's filesystem path, if the owner is a filesystem loader. */
    public Path find(final CodingAgentConfiguration configuration, final String name, final Path workingDir) {
        if (CanonicalKnowledgeAccess.resolve(configuration) != null) {
            return null;
        }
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
        return availableSkills(configuration, workingDir, CanonicalKnowledgeAccess.Selection.legacy());
    }

    /** Local-only recovery when a loader fails discovery; canonical sessions cannot fall back to files. */
    public List<SkillDescriptor> filesystemSkills(
            final CodingAgentConfiguration configuration,
            final Path workdir,
            final CanonicalKnowledgeAccess.Selection selection) {
        return canonical(configuration, selection) != null
                ? List.of()
                : filesystem()
                        .map(loader -> loader.catalog(configuration, workdir))
                        .orElseGet(List::of);
    }

    /** Renders metadata only for the supplied session root; callers enforce the skills enabled setting. */
    public String availableSkillsCatalog(final CodingAgentConfiguration configuration, final Path workingDir) {
        return renderCatalog(availableSkills(configuration, workingDir));
    }

    public List<SkillDescriptor> availableSkills(
            final CodingAgentConfiguration configuration,
            final Path workingDir,
            final CanonicalKnowledgeAccess.Selection selection) {
        try {
            return catalog(configuration, workingDir, selection);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String availableSkillsCatalog(
            final CodingAgentConfiguration configuration,
            final Path workingDir,
            final CanonicalKnowledgeAccess.Selection selection) {
        return renderCatalog(availableSkills(configuration, workingDir, selection));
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
            final CanonicalKnowledgeAccess.Selection selection)
            throws IOException {
        final var canonical = canonical(configuration, selection);
        if (canonical != null) {
            return request(new CanonicalSkillRequest.Load(canonical, workingDir, name, null));
        }
        return load(configuration, workingDir, name, null);
    }

    public String skillResource(
            final CodingAgentConfiguration configuration,
            final String name,
            final String resource,
            final Path workdir,
            final CanonicalKnowledgeAccess.Selection selection)
            throws IOException {
        final var canonical = canonical(configuration, selection);
        if (canonical != null) {
            return request(new CanonicalSkillRequest.Load(canonical, workdir, name, resource));
        }
        return load(configuration, workdir, name, resource);
    }

    private Access canonical(
            final CodingAgentConfiguration configuration, final CanonicalKnowledgeAccess.Selection selection) {
        Objects.requireNonNull(selection, "knowledgeSelection");
        return selection.canonicalRequired() ? selection.access() : CanonicalKnowledgeAccess.resolve(configuration);
    }

    private List<SkillDescriptor> canonicalCatalog(final Access access, final Path workdir) {
        return request(new CanonicalSkillRequest.Catalog(access, workdir));
    }

    private <T> T request(final CanonicalSkillRequest<T> request) {
        if (emitter != null) {
            emitter.emit(request);
        }
        return request.result();
    }

    private String load(
            final CodingAgentConfiguration configuration,
            final Path projectDir,
            final String name,
            final String resource)
            throws IOException {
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
            final CodingAgentConfiguration configuration,
            final Path projectDir,
            final CanonicalKnowledgeAccess.Selection selection)
            throws IOException {
        final var canonical = canonical(configuration, selection);
        if (canonical != null) {
            return canonicalCatalog(canonical, projectDir);
        }
        final var skills = new ArrayList<SkillDescriptor>();
        final var names = new HashSet<String>();
        for (final var loader : loaders) {
            for (final var skill : loader.catalog(configuration, projectDir)) {
                if (names.add(skill.name())) {
                    skills.add(skill);
                }
            }
        }
        return skills;
    }
}
