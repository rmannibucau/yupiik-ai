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
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.skills.SkillLocator.SkillDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Loads project and user skills from the filesystem. */
@ApplicationScoped
@Order(Integer.MIN_VALUE)
public class DefaultSkillLoader implements SkillLoader {
    private final FrontmatterParser parser;

    public DefaultSkillLoader(final FrontmatterParser parser) {
        this.parser = parser;
    }

    @Override
    public boolean owns(final CodingAgentConfiguration configuration, final Path workdir, final String name) {
        return find(configuration, name, workdir) != null;
    }

    @Override
    public String load(
            final CodingAgentConfiguration configuration,
            final Path projectDir,
            final String name,
            final String resource)
            throws IOException {
        final var file = find(configuration, name, projectDir);
        return file == null || resource != null ? null : Files.readString(file);
    }

    /** Uses the required session working directory, normalized before walking its ancestors. */
    public List<Path> skillDirectories(final CodingAgentConfiguration configuration, final Path workingDir) {
        final var list = new ArrayList<Path>();
        final var base = Objects.requireNonNull(workingDir, "workdir").normalize();
        if (!base.isAbsolute()) {
            throw new IllegalArgumentException("workdir must be absolute: " + workingDir);
        }
        if (configuration.skills() != null && configuration.skills().exclusiveRoots()) {
            return configuration.skills().roots().stream().map(Path::of).toList();
        }
        final var walk = new ArrayList<Path>();
        var dir = base;
        walk.add(dir);
        while (dir.getParent() != null) {
            dir = dir.getParent();
            walk.add(dir);
        }
        final var ancestors = walk.reversed();
        ancestors.forEach(path -> list.add(path.resolve(".yca/skills")));
        list.add(Path.of(configuration.resolveStorageHome(), "skills"));
        final var home = configuration.resolveHome();
        ancestors.forEach(path -> list.add(path.resolve(".agents/skills")));
        list.add(Path.of(home, ".agents", "skills"));
        for (final var path : ancestors) {
            list.add(path.resolve(".opencode/skills"));
            list.add(path.resolve(".claude/skills"));
        }
        list.add(Path.of(home, ".config", "opencode", "skills"));
        list.add(Path.of(home, ".claude", "skills"));
        return list;
    }

    public List<String> skillNames(final CodingAgentConfiguration configuration, final Path workingDir) {
        final var out = new ArrayList<String>();
        for (final var dir : skillDirectories(configuration, workingDir)) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (final var dirs = Files.list(dir)) {
                for (final var skillDir : dirs.sorted().toList()) {
                    if (Files.isDirectory(skillDir) && Files.isRegularFile(skillDir.resolve("SKILL.md"))) {
                        final var name = skillDir.getFileName().toString();
                        if (!out.contains(name)) {
                            out.add(name);
                        }
                    }
                }
            } catch (final Exception e) {
                // skip unreadable dir
            }
        }
        return out;
    }

    public Path find(final CodingAgentConfiguration configuration, final String name, final Path workingDir) {
        for (final var dir : skillDirectories(configuration, workingDir)) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (final var dirs = Files.list(dir)) {
                for (final var skillDir : dirs.toList()) {
                    if (Files.isDirectory(skillDir)
                            && skillDir.getFileName().toString().equals(name)) {
                        final var file = skillDir.resolve("SKILL.md");
                        if (Files.isRegularFile(file)) {
                            return file;
                        }
                    }
                }
            } catch (final Exception e) {
                // skip unreadable dir
            }
        }
        return null;
    }

    @Override
    public List<SkillDescriptor> catalog(final CodingAgentConfiguration configuration, final Path workingDir) {
        final var out = new ArrayList<SkillDescriptor>();
        final var seen = new HashSet<String>();
        for (final var dir : skillDirectories(configuration, workingDir)) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (final var dirs = Files.list(dir)) {
                for (final var skillDir : dirs.sorted().toList()) {
                    if (!Files.isDirectory(skillDir)) {
                        continue;
                    }
                    final var skillFile = skillDir.resolve("SKILL.md");
                    if (!Files.isRegularFile(skillFile)) {
                        continue;
                    }
                    if (!seen.add(skillDir.getFileName().toString())) {
                        continue;
                    }
                    try (final var reader = Files.newBufferedReader(skillFile)) {
                        final var name = skillDir.getFileName().toString();
                        out.add(new SkillDescriptor(
                                name, parser.readMetadata(reader, name).description()));
                    } catch (final IOException e) {
                        // skip unreadable
                    }
                }
            } catch (final IOException e) {
                // skip unreadable dir
            }
        }
        return out;
    }
}
