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

import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** An ordered source for default local skill discovery and loading. */
public interface SkillLoader {
    /** Lists declarations in discovery order, including those whose contents are not yet available. */
    List<SkillLocator.SkillDescriptor> catalog(CodingAgentConfiguration configuration, Path workdir) throws IOException;

    /**
     * Whether this loader declares the name, independent of companion resource availability.
     * A loader may override this to check declarations without collecting metadata.
     */
    default boolean owns(final CodingAgentConfiguration configuration, final Path workdir, final String name)
            throws IOException {
        return catalog(configuration, workdir).stream()
                .anyMatch(skill -> skill.name().equals(name));
    }

    /**
     * Loads the skill body when {@code resource} is null. For a body, null means the name is not declared;
     * a declared but unreadable body must fail rather than let another loader supply it. For a resource,
     * null may also mean the owning loader does not have the requested resource.
     */
    String load(CodingAgentConfiguration configuration, Path workdir, String name, String resource) throws IOException;
}
