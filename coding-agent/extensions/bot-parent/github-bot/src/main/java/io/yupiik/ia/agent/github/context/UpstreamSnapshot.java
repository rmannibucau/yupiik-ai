/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.github.context;

import io.yupiik.ia.agent.github.model.TaskDocument;
import io.yupiik.ia.agent.github.model.TaskState;
import io.yupiik.ia.agent.github.service.FixRequestAuthority;
import io.yupiik.ia.agent.github.store.TaskStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Host-recorded read provenance; eligibility to publish is a separate policy decision. */
public record UpstreamSnapshot(String id, String repositoryId, String repository, String ref, String sha) {
    private static final String JOURNAL = "fixUpstreamSnapshots";
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    /** Resolves only snapshots successfully prepared by the broker for the durable current attempt. */
    public static UpstreamSnapshot require(final TaskDocument task, final String snapshotId) {
        if (snapshotId == null || !ID.matcher(snapshotId).matches() || task.recovery() == null) {
            throw new IllegalArgumentException("Unknown upstream snapshot");
        }
        final var journal = TaskStore.map(task.recovery().get(JOURNAL));
        if (!matches(task, journal)) {
            throw new IllegalArgumentException("Upstream snapshot belongs to another task attempt");
        }
        final var entry = TaskStore.map(TaskStore.map(journal.get("entries")).get(snapshotId));
        final var binding = FixRequestAuthority.binding(task);
        if (binding == null
                || !binding.upstreamRepositoryId().equals(entry.get("repositoryId"))
                || !binding.upstreamRepository().equals(entry.get("repository"))
                || !(entry.get("ref") instanceof String ref)
                || !ref.startsWith("refs/heads/")
                || !FixRequestAuthority.fullBranchRef(ref.substring("refs/heads/".length()))
                        .equals(ref)
                || !(entry.get("sha") instanceof String sha)
                || !sha.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("Invalid upstream snapshot provenance");
        }
        return new UpstreamSnapshot(snapshotId, binding.upstreamRepositoryId(), binding.upstreamRepository(), ref, sha);
    }

    void journal(final TaskStore store, final TaskDocument task) {
        store.transaction(state -> {
            final var actual = state.task(task.id());
            final var current = actual.document();
            if (current.state() != TaskState.running
                    || !Objects.equals(current.attempts(), task.attempts())
                    || !Objects.equals(current.runtimeId(), task.runtimeId())
                    || !Objects.equals(FixRequestAuthority.binding(current), FixRequestAuthority.binding(task))) {
                throw new IllegalStateException("Upstream snapshot attempt changed");
            }
            final var recovery = new LinkedHashMap<>(current.recovery());
            final var previous = recovery.get(JOURNAL);
            final var entries = previous instanceof Map<?, ?> journal && matches(task, journal)
                    ? new LinkedHashMap<>(TaskStore.map(journal.get("entries")))
                    : new LinkedHashMap<String, Object>();
            final var metadata = metadata();
            final var existing = entries.putIfAbsent(id, metadata);
            if ((existing != null && !existing.equals(metadata)) || entries.size() > 32) {
                throw new IllegalStateException("Upstream snapshot journal limit or conflict");
            }
            recovery.put(
                    JOURNAL,
                    Map.of(
                            "version",
                            "1",
                            "task",
                            task.id(),
                            "attempt",
                            task.attempts().toString(),
                            "runtime",
                            task.runtimeId(),
                            "entries",
                            entries));
            actual.recovery(recovery);
            return null;
        });
    }

    Map<String, Object> metadata() {
        return Map.of("snapshotId", id, "repositoryId", repositoryId, "repository", repository, "ref", ref, "sha", sha);
    }

    private static boolean matches(final TaskDocument task, final Map<?, ?> journal) {
        return "1".equals(journal.get("version"))
                && task.id() != null
                && task.id().equals(journal.get("task"))
                && task.attempts() != null
                && task.attempts().toString().equals(journal.get("attempt"))
                && task.runtimeId() != null
                && task.runtimeId().equals(journal.get("runtime"));
    }
}
