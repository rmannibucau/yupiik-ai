/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService.Resolved;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Shared foreground project visibility and admission, based on a caller's trusted settings snapshot. */
public final class BestieForegroundProjects {
    private final BestieConfigurationService configuration;

    public BestieForegroundProjects(final BestieConfigurationService configuration) {
        this.configuration = configuration;
    }

    public record Project(String id, Path path) {}

    public record Catalog(List<Project> projects, String defaultProject, boolean allowCustomProjectDir) {
        public Catalog {
            projects = List.copyOf(projects);
        }
    }

    /** The canonical project root, not its catalog ID, is the foreground session identity. */
    public record Selection(Path project, Path workingDirectory, String dataPolicy) {}

    public Catalog catalog() {
        return catalog(configuration.resolve());
    }

    public static Catalog catalog(final Resolved resolved) {
        final var foreground = resolved.settings().foreground();
        if (foreground == null) {
            return new Catalog(List.of(), null, false);
        }
        final var enabled = resolved.settings().projects().entrySet().stream()
                .filter(entry -> entry.getValue().foreground())
                .sorted(Map.Entry.comparingByKey())
                .toList();
        final var taskOnly = enabled.isEmpty() ? List.<Path>of() : taskOnlyRoots(resolved);
        final var projects = enabled.stream()
                .map(entry -> new Project(
                        entry.getKey(),
                        outsideTaskScopes(
                                realDirectory(entry.getValue().directory(), "Foreground project directory"), taskOnly)))
                .toList();
        return new Catalog(projects, foreground.defaultProject(), foreground.allowCustomProjectDir());
    }

    /** Resolves a modern project ID or an explicitly allowed absolute directory. Only null means omitted. */
    public static Selection resolve(final Resolved resolved, final String project, final String workingDirectory) {
        return resolve(resolved, project, workingDirectory, null, null);
    }

    /** Legacy mode uses the caller's existing runtime directories and configured foreground learning source policy. */
    public static Selection resolve(
            final Resolved resolved,
            final String project,
            final String workingDirectory,
            final Path legacyProject,
            final Path legacyWorkingDirectory) {
        final var foreground = resolved.settings().foreground();
        if (foreground == null) {
            return legacy(resolved, project, workingDirectory, legacyProject, legacyWorkingDirectory);
        }

        final var requested = project == null ? foreground.defaultProject() : project;
        if (requested == null || requested.isBlank()) {
            throw new IllegalArgumentException(
                    "Select a foreground project with --project or set bestie.foreground.defaultProject");
        }
        final var registered = resolved.settings().projects().get(requested);
        final Path directory;
        if (registered != null) {
            if (!registered.foreground()) {
                throw new IllegalArgumentException(
                        "Project is not enabled for foreground use; choose a project marked foreground: true");
            }
            directory = registered.directory();
        } else {
            directory = Path.of(requested);
            if (!directory.isAbsolute()) {
                throw new IllegalArgumentException(
                        "Unknown foreground project ID; check --project against bestie.projects");
            }
            if (!foreground.allowCustomProjectDir()) {
                throw new IllegalArgumentException(
                        "Custom foreground directories are not allowed; choose a registered foreground project ID");
            }
        }
        final var root =
                outsideTaskScopes(realDirectory(directory, "Foreground project directory"), taskOnlyRoots(resolved));
        if (workingDirectory == null) {
            return new Selection(root, root, foreground.dataPolicy());
        }
        final var relative = Path.of(workingDirectory);
        if (workingDirectory.isBlank() || relative.isAbsolute() || relative.getRoot() != null) {
            throw new IllegalArgumentException(
                    "--working-dir must be relative to the selected foreground project (e.g. src); "
                            + "omit it to use the project root for a new session");
        }
        return selection(root, root.resolve(relative), foreground.dataPolicy());
    }

    private static Selection legacy(
            final Resolved resolved,
            final String project,
            final String workingDirectory,
            final Path legacyProject,
            final Path legacyWorkingDirectory) {
        if (legacyProject == null || (workingDirectory == null && legacyWorkingDirectory == null)) {
            throw new IllegalArgumentException("Legacy foreground requires the runtime project and working directory");
        }
        final var learning = resolved.settings().learning();
        final var source = learning == null ? null : learning.sources().get("foreground");
        if (source == null || !Boolean.TRUE.equals(learning.enabled())) {
            throw new IllegalArgumentException("Legacy foreground requires enabled learning.sources.foreground setup");
        }
        final var root = realDirectory(legacyProject, "Foreground project directory");
        if ((project != null && !project.equals(root.toString()))
                || !source.projects().contains(root.toString())) {
            throw new IllegalArgumentException("Foreground project is not authorized by legacy setup");
        }
        if (source.dataPolicy() == null || !resolved.settings().dataPolicies().containsKey(source.dataPolicy())) {
            throw new IllegalArgumentException("Legacy foreground source requires a configured data policy");
        }
        return selection(
                root,
                workingDirectory == null ? legacyWorkingDirectory : Path.of(workingDirectory),
                source.dataPolicy());
    }

    private static List<Path> taskOnlyRoots(final Resolved resolved) {
        // Use the same path interpretation as task admission. Fail closed if a protected root cannot be resolved.
        return resolved.settings().projects().values().stream()
                .filter(project -> !project.foreground())
                .map(project -> realDirectory(project.directory(), "Task-only project directory"))
                .toList();
    }

    private static Path outsideTaskScopes(final Path root, final List<Path> taskOnly) {
        if (taskOnly.stream().anyMatch(taskRoot -> root.startsWith(taskRoot) || taskRoot.startsWith(root))) {
            throw new IllegalArgumentException("Foreground directory overlaps a task-only project");
        }
        return root;
    }

    private static Selection selection(final Path root, final Path directory, final String dataPolicy) {
        final var workdir = realDirectory(directory, "Foreground working directory (--working-dir)");
        if (!workdir.startsWith(root)) {
            throw new IllegalArgumentException(
                    "--working-dir resolves outside the project; choose a directory inside it");
        }
        return new Selection(root, workdir, dataPolicy);
    }

    private static Path realDirectory(final Path path, final String role) {
        try {
            final var real = path.toRealPath();
            if (Files.isDirectory(real)) {
                return real;
            }
        } catch (final IOException failure) {
            throw new IllegalArgumentException(role + " is unavailable", failure);
        }
        throw new IllegalArgumentException(role + " must be a directory");
    }
}
