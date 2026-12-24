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

import io.yupiik.ia.agent.core.skills.SkillLocator.SkillDescriptor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Synchronous skill discovery. A listener can contribute metadata, replace the catalog, or veto discovery. */
public final class SkillCatalogEvent {
    private final String sessionId;
    private final Path workdir;
    private final List<SkillDescriptor> contributions = new ArrayList<>();
    private List<SkillDescriptor> response;
    private boolean vetoed;

    SkillCatalogEvent(final String sessionId, final Path workdir) {
        this.sessionId = sessionId;
        this.workdir = workdir;
    }

    public String sessionId() {
        return sessionId;
    }

    public Path workdir() {
        return workdir;
    }

    /** Adds metadata ahead of default loaders, in listener order, unless replaced or vetoed. */
    public void contribute(final List<SkillDescriptor> skills) {
        contributions.addAll(List.copyOf(skills));
    }

    public void contribute(final SkillDescriptor skill) {
        contributions.add(Objects.requireNonNull(skill, "skill"));
    }

    /** Supplies the entire catalog, even if it is empty; it bypasses default loaders. */
    public void respond(final List<SkillDescriptor> skills) {
        if (response != null) {
            throw new IllegalStateException("Skill catalog already answered");
        }
        response = List.copyOf(skills);
    }

    /** Suppresses discovery, including any response or contribution from other listeners. */
    public void veto() {
        vetoed = true;
    }

    boolean vetoed() {
        return vetoed;
    }

    List<SkillDescriptor> response() {
        return response;
    }

    List<SkillDescriptor> contributions() {
        return List.copyOf(contributions);
    }
}
