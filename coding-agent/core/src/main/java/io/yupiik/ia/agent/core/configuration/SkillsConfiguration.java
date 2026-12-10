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

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.nio.file.Path;
import java.util.List;

@JsonModel
public record SkillsConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Discover reusable instructions from project and user skill directories. On by default. For project skills, "
                                + "search `.opencode/skills`, `.claude/skills`, and `.yca/skills` upward from the working directory. User roots "
                                + "are `~/.yupiik/coding-agent/skills`, `~/.config/opencode/skills`, `~/.claude/skills`, and `~/.agents/skills`.")
        boolean enabled,

        @Property(
                defaultValue = "false",
                documentation =
                        "Use only `roots` for skill names, metadata, and contents. Off by default. When on, YCA skips ancestor and user "
                                + "directories and Maven-generated skills; an empty `roots` list makes no skills available. This controls "
                                + "discovery, not filesystem access.")
        boolean exclusiveRoots,

        @Property(
                documentation =
                        "Absolute skill directories to search in order. Each skill lives at `<name>/SKILL.md` under a root. Used only "
                                + "when `exclusiveRoots` is on; YCA adds no implicit directories.")
        List<String> roots) {
    public SkillsConfiguration {
        roots = roots == null
                ? List.of()
                : roots.stream()
                        .map(root -> {
                            final var path = Path.of(root);
                            if (!path.isAbsolute()) {
                                throw new IllegalArgumentException("skills.roots must be absolute: " + root);
                            }
                            return path.normalize().toString();
                        })
                        .toList();
    }

    public SkillsConfiguration(final boolean enabled) {
        this(enabled, false, List.of());
    }
}
