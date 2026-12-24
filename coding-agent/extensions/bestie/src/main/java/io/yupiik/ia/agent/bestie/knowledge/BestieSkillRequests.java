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
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter.Snapshot;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.core.memory.MemoryBackgroundEvent;
import io.yupiik.ia.agent.core.memory.MemoryReadEvent;
import io.yupiik.ia.agent.core.memory.MemoryWriteEvent;
import io.yupiik.ia.agent.core.skills.SkillCatalogEvent;
import io.yupiik.ia.agent.core.skills.SkillLoadEvent;
import io.yupiik.ia.agent.core.skills.SkillLocator.SkillDescriptor;

/** Resolves knowledge only for registered Bestie sessions. */
@ApplicationScoped
public class BestieSkillRequests {
    private final BestieExecutions executions;

    public BestieSkillRequests(final BestieExecutions executions) {
        this.executions = executions;
    }

    public void catalog(@OnEvent final SkillCatalogEvent event) {
        final var access = snapshot(event.sessionId());
        if (access != null) {
            event.respond(access.skills(event.workdir()).stream()
                    .map(skill -> new SkillDescriptor(skill.id(), skill.description()))
                    .toList());
        }
    }

    public void load(@OnEvent final SkillLoadEvent event) {
        final var access = snapshot(event.sessionId());
        if (access != null) {
            event.respond(
                    event.resource() == null
                            ? access.skill(event.name(), event.workdir())
                            : access.skillResource(event.name(), event.resource(), event.workdir()));
        }
    }

    public void read(@OnEvent final MemoryReadEvent event) {
        final var access = snapshot(event.sessionId());
        if (access != null) {
            event.respond(access.memory(event.global(), event.workdir()));
        }
    }

    public void background(@OnEvent final MemoryBackgroundEvent event) {
        if (executions.foreground(event.sessionId()) != null
                || executions.task(event.sessionId()) != null
                || executions.child(event.sessionId()) != null) {
            event.veto();
        }
    }

    public void write(@OnEvent final MemoryWriteEvent event) {
        final var foreground = executions.foreground(event.sessionId());
        if (foreground != null) {
            event.handle(() -> foreground
                    .turn(event.sessionId(), event.turnId())
                    .write(event.global(), event.fact(), event.workdir()));
        } else if (executions.task(event.sessionId()) != null || executions.child(event.sessionId()) != null) {
            event.handle(() -> snapshot(event.sessionId()).write(event.global(), event.fact(), event.workdir()));
        }
    }

    private Snapshot snapshot(final String sessionId) {
        final var foreground = executions.foreground(sessionId);
        if (foreground != null) {
            final var state = foreground.knowledgeState();
            state.checkActive();
            return state.access();
        }
        final var task = executions.task(sessionId);
        if (task != null) {
            task.checkActive();
            return task.access();
        }
        final var child = executions.child(sessionId);
        if (child != null) {
            child.checkActive();
            return child.access();
        }
        return null;
    }
}
