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

import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess.Access;
import java.nio.file.Path;
import java.util.List;

/** Synchronous requests against a canonical session pin. An unanswered request never falls back to local skills. */
public abstract sealed class CanonicalSkillRequest<T>
        permits CanonicalSkillRequest.Catalog, CanonicalSkillRequest.Load {
    private final Access access;
    private final Path workdir;
    private T result;
    private boolean answered;

    private CanonicalSkillRequest(final Access access, final Path workdir, final T defaultResult) {
        this.access = access;
        this.workdir = workdir;
        this.result = defaultResult;
    }

    public final Access access() {
        return access;
    }

    public final Path workdir() {
        return workdir;
    }

    final T result() {
        return result;
    }

    final void answer(final T value) {
        if (answered) {
            throw new IllegalStateException("Canonical skill request already answered");
        }
        result = value;
        answered = true;
    }

    public static final class Catalog extends CanonicalSkillRequest<List<SkillLocator.SkillDescriptor>> {
        Catalog(final Access access, final Path workdir) {
            super(access, workdir, List.of());
        }

        public void respond(final List<SkillLocator.SkillDescriptor> skills) {
            answer(List.copyOf(skills));
        }
    }

    public static final class Load extends CanonicalSkillRequest<String> {
        private final String name;
        private final String resource;

        Load(final Access access, final Path workdir, final String name, final String resource) {
            super(access, workdir, null);
            this.name = name;
            this.resource = resource;
        }

        public String name() {
            return name;
        }

        /** Null requests the skill body rather than a companion resource. */
        public String resource() {
            return resource;
        }

        public void respond(final String content) {
            answer(content);
        }
    }
}
