/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieForegroundProjectsTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @Test
    void catalogAndResolutionUseTheSameSnapshotAndCanonicalRoot() throws Exception {
        final var main = Files.createDirectory(directory.resolve("main"));
        final var work = Files.createDirectory(main.resolve("src"));
        final var other = Files.createDirectory(directory.resolve("other"));
        final var task = Files.createDirectory(directory.resolve("task"));
        final var alias = Files.createSymbolicLink(directory.resolve("main-alias"), main);
        write(Map.of(
                "foreground", Map.of("dataPolicy", "local", "defaultProject", "zeta"),
                "projects",
                        Map.of(
                                "zeta",
                                project(alias),
                                "alpha",
                                project(other),
                                "task",
                                Map.of("path", task.toString())),
                "dataPolicies", policies()));
        final var service = service();
        final var resolver = new BestieForegroundProjects(service);
        final var original = service.resolve();
        assertEquals(
                new BestieForegroundProjects.Catalog(
                        List.of(
                                new BestieForegroundProjects.Project("alpha", other.toRealPath()),
                                new BestieForegroundProjects.Project("zeta", main.toRealPath())),
                        "zeta",
                        false),
                resolver.catalog());
        assertEquals(
                new BestieForegroundProjects.Selection(main.toRealPath(), work.toRealPath(), "local"),
                BestieForegroundProjects.resolve(original, null, "src"));
        assertEquals(
                new BestieForegroundProjects.Selection(other.toRealPath(), other.toRealPath(), "local"),
                BestieForegroundProjects.resolve(original, "alpha", null));
        for (final var request : List.of("task", "unknown", "", other.toString())) {
            assertThrows(
                    IllegalArgumentException.class, () -> BestieForegroundProjects.resolve(original, request, null));
        }
        final var link = Files.createSymbolicLink(main.resolve("escape"), other);
        Files.writeString(main.resolve("file"), "not a directory");
        for (final var workdir :
                List.of("../other", link.getFileName().toString(), main.toString(), "file", "missing", "")) {
            assertThrows(
                    IllegalArgumentException.class, () -> BestieForegroundProjects.resolve(original, "zeta", workdir));
        }

        service.importOverlay(original.snapshot().revision(), """
                {"bestie":{"foreground":{"defaultProject":"alpha"}}}
                """);
        final var updated = service.resolve();
        assertEquals("alpha", BestieForegroundProjects.catalog(updated).defaultProject());
        assertEquals(
                other.toRealPath(),
                BestieForegroundProjects.resolve(updated, null, null).project());
        assertEquals("zeta", BestieForegroundProjects.catalog(original).defaultProject());
        assertEquals(
                main.toRealPath(),
                BestieForegroundProjects.resolve(original, null, null).project());
    }

    @Test
    void explicitCustomDirectoryCannotOverlapTaskOnlyScopeEvenThroughSymlinks() throws Exception {
        final var parent = Files.createDirectory(directory.resolve("parent"));
        final var task = Files.createDirectory(parent.resolve("task"));
        final var child = Files.createDirectory(task.resolve("subdir"));
        final var alias = Files.createSymbolicLink(directory.resolve("task-alias"), task);
        final var custom = Files.createDirectory(directory.resolve("custom"));
        write(Map.of(
                "foreground", Map.of("dataPolicy", "local", "allowCustomProjectDir", true),
                "projects", Map.of("task", Map.of("path", alias.toString())),
                "dataPolicies", policies()));
        final var service = service();
        final var resolved = service.resolve();
        assertEquals(
                new BestieForegroundProjects.Catalog(List.of(), null, true),
                BestieForegroundProjects.catalog(resolved));
        for (final var candidate : List.of(task, child, parent, alias, alias.resolve("subdir"))) {
            final var rejected = assertThrows(
                    IllegalArgumentException.class,
                    () -> BestieForegroundProjects.resolve(resolved, candidate.toString(), null));
            assertTrue(rejected.getMessage().contains("overlaps a task-only project"));
        }
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundProjects.resolve(resolved, null, null));
        assertEquals(
                custom.toRealPath(),
                BestieForegroundProjects.resolve(resolved, custom.toString(), null)
                        .project());
        Files.delete(alias);
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundProjects.resolve(resolved, custom.toString(), null));
    }

    @Test
    void registeredForegroundAliasCannotBypassTaskScope() throws Exception {
        final var task = Files.createDirectory(directory.resolve("task"));
        final var alias = Files.createSymbolicLink(directory.resolve("alias"), task);
        write(Map.of(
                "foreground", Map.of("dataPolicy", "local", "defaultProject", "alias"),
                "projects", Map.of("task", Map.of("path", task.toString()), "alias", project(alias)),
                "dataPolicies", policies()));
        final var service = service();
        final var resolved = service.resolve();
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundProjects.resolve(resolved, null, null));
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundProjects.catalog(resolved));
    }

    @Test
    void absentForegroundBlockKeepsLegacyRuntimeSelectionAndEmptyCatalog() throws Exception {
        final var root = Files.createDirectory(directory.resolve("project")).toRealPath();
        final var work = Files.createDirectory(root.resolve("work"));
        write(Map.of(
                "projects", Map.of("project", project(root)),
                "learning",
                        Map.of(
                                "enabled",
                                true,
                                "sources",
                                Map.of(
                                        "foreground",
                                        Map.of(
                                                "path",
                                                directory.resolve("sessions").toString(),
                                                "dataPolicy",
                                                "local",
                                                "projects",
                                                List.of(root.toString())))),
                "dataPolicies", policies()));
        final var service = service();
        final var resolved = service.resolve();
        assertEquals(
                new BestieForegroundProjects.Catalog(List.of(), null, false),
                BestieForegroundProjects.catalog(resolved));
        assertEquals(
                new BestieForegroundProjects.Selection(root, work, "local"),
                BestieForegroundProjects.resolve(resolved, root.toString(), work.toString(), root, root));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundProjects.resolve(resolved, "project", null, root, work));
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundProjects.resolve(resolved, null, null));
    }

    private Map<String, Object> project(final Path path) {
        return Map.of("path", path.toString(), "foreground", true);
    }

    private Map<String, Object> policies() {
        return Map.of("local", Map.of("allowedModelRefs", List.of("$provider/model")));
    }

    private void write(final Map<String, Object> bestie) throws Exception {
        Files.writeString(
                directory.resolve("configuration.json"), support.mapper().toString(Map.of("bestie", bestie)));
    }

    private BestieConfigurationService service() {
        return support.service(new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("bestie"),
                directory.resolve("bestie/configuration.json")));
    }
}
