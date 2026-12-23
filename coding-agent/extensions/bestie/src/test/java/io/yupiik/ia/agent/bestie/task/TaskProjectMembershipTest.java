/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskProjectMembershipTest {
    @TempDir
    Path home;

    @Test
    void nestedAndAliasedProjectsAreNotPrivateButUnrelatedProjectsAre() throws Exception {
        final var root = Files.createDirectory(home.resolve("app"));
        final var nested = Files.createDirectory(root.resolve("subproject"));
        final var alias = Files.createSymbolicLink(home.resolve("alias"), nested);
        final var sibling = Files.createDirectory(home.resolve("app-sibling"));
        final Map<String, Supplier<Path>> projects =
                Map.of("root", () -> root, "nested", () -> nested, "alias", () -> alias, "sibling", () -> sibling);
        final var overlapping = new TaskProjectMembership(projects, Map.of("first", "root", "second", "alias"));
        assertFalse(overlapping.isPrivate("first", "root"));
        assertFalse(overlapping.isPrivate("second", "alias"));

        final var distinct = new TaskProjectMembership(projects, Map.of("first", "root", "second", "sibling"));
        assertTrue(distinct.isPrivate("first", "root"));
        assertTrue(distinct.isPrivate("second", "sibling"));

        final var unknown = new TaskProjectMembership(projects, Map.of("first", "root", "second", "missing"));
        assertFalse(unknown.isPrivate("first", "root"));
    }
}
