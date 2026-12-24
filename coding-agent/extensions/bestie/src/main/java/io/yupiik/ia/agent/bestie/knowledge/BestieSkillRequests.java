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

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.ia.agent.core.skills.CanonicalSkillRequest;
import io.yupiik.ia.agent.core.skills.SkillLocator.SkillDescriptor;

/** Resolves skills through the exact Bestie authority carried by the request, never ambient scope. */
@ApplicationScoped
public class BestieSkillRequests {
    public void catalog(@OnEvent final CanonicalSkillRequest.Catalog request) {
        final var skills = request.access().extension(BestieSkillAccess.class);
        if (skills != null) {
            request.respond(skills.skills(request.workdir()).stream()
                    .map(skill -> new SkillDescriptor(skill.id(), skill.description()))
                    .toList());
        }
    }

    public void load(@OnEvent final CanonicalSkillRequest.Load request) {
        final var skills = request.access().extension(BestieSkillAccess.class);
        if (skills != null) {
            request.respond(
                    request.resource() == null
                            ? skills.skill(request.name(), request.workdir())
                            : skills.skillResource(request.name(), request.resource(), request.workdir()));
        }
    }
}
