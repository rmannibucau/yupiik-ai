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

import java.nio.file.Path;

/** Synchronous request for a skill body or companion resource. */
public final class SkillLoadEvent {
    private final String sessionId;
    private final Path workdir;
    private final String name;
    private final String resource;
    private String response;
    private boolean answered;
    private boolean vetoed;

    SkillLoadEvent(final String sessionId, final Path workdir, final String name, final String resource) {
        this.sessionId = sessionId;
        this.workdir = workdir;
        this.name = name;
        this.resource = resource;
    }

    public String sessionId() {
        return sessionId;
    }

    public Path workdir() {
        return workdir;
    }

    public String name() {
        return name;
    }

    /** Null requests the skill body rather than a companion resource. */
    public String resource() {
        return resource;
    }

    /** Answers the request; null is authoritative absence, not permission to fall back. */
    public void respond(final String content) {
        if (answered) {
            throw new IllegalStateException("Skill load already answered");
        }
        response = content;
        answered = true;
    }

    /** Suppresses loading, including any response from another listener. */
    public void veto() {
        vetoed = true;
    }

    boolean vetoed() {
        return vetoed;
    }

    boolean answered() {
        return answered;
    }

    String response() {
        return response;
    }
}
