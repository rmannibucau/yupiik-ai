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
package io.yupiik.ia.agent.bestie.knowledge;

import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import java.nio.file.Path;
import java.util.List;

/** Bestie skill capability. Runtime wrappers revalidate their own authority on every operation. */
public interface BestieSkillAccess extends CanonicalKnowledgeAccess.Access {
    @Override
    default <T> T extension(final Class<T> type) {
        return type == BestieSkillAccess.class ? type.cast(this) : null;
    }

    List<Skill> skills(Path workdir);

    String skill(String id, Path workdir);

    String skillResource(String id, String resource, Path workdir);

    record Skill(String id, String description) {}
}
