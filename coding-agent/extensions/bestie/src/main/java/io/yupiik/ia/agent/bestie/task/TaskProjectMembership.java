/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Membership of effective tasks by trusted physical project directory, not by project name. */
public final class TaskProjectMembership {
    private final Map<String, Path> roots = new HashMap<>();
    private final Map<String, String> assignments;

    public TaskProjectMembership(
            final Map<String, ? extends Supplier<Path>> projects, final Map<String, String> assignments) {
        projects.forEach((id, directory) -> {
            try {
                final var path = directory.get();
                if (path == null) {
                    return;
                }
                final var root = path.toRealPath();
                if (Files.isDirectory(root)) {
                    roots.put(id, root);
                }
            } catch (final IOException | IllegalArgumentException | SecurityException unavailable) {
                // Never guess that an unresolved assignment is distinct from a resolved one.
            }
        });
        this.assignments = Map.copyOf(assignments);
    }

    public boolean isPrivate(final String taskId, final String project) {
        final var root = project == null ? null : roots.get(project);
        return root != null
                && assignments.entrySet().stream()
                        .filter(entry -> !entry.getKey().equals(taskId))
                        .noneMatch(entry -> {
                            final var other = roots.get(entry.getValue());
                            return other == null || root.startsWith(other) || other.startsWith(root);
                        });
    }

    public boolean unresolved(final String project) {
        return project != null && !roots.containsKey(project);
    }

    public List<String> resolvedProjectIds() {
        return roots.keySet().stream().sorted().toList();
    }

    /** Safe editor metadata: no path, and no attempt to infer aliases of unresolved roots. */
    public List<String> aliases(final String project) {
        final var root = project == null ? null : roots.get(project);
        return root == null
                ? List.of()
                : roots.entrySet().stream()
                        .filter(entry -> root.equals(entry.getValue()))
                        .map(Map.Entry::getKey)
                        .sorted()
                        .toList();
    }
}
