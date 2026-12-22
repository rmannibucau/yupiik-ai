/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OwnerOrphanLinuxProofTest {
    @Test
    void unitMustHaveExactlyTheCurrentControllerAndNoChildGroups(@TempDir final Path group) throws IOException {
        final var procs = Files.writeString(group.resolve("cgroup.procs"), "123\n");
        final var type = Files.writeString(group.resolve("cgroup.type"), "domain\n");
        final var identity = OwnerOrphanLinuxProof.controllerOnly(group, 123);
        assertEquals(identity, OwnerOrphanLinuxProof.controllerOnly(group, 123));
        assertThrows(IOException.class, () -> OwnerOrphanLinuxProof.controllerOnly(group, 124));
        Files.writeString(procs, "123\n124\n");
        assertThrows(IOException.class, () -> OwnerOrphanLinuxProof.controllerOnly(group, 123));
        Files.writeString(procs, "123\n");
        Files.writeString(type, "domain threaded\n");
        assertThrows(IOException.class, () -> OwnerOrphanLinuxProof.controllerOnly(group, 123));
        Files.writeString(type, "domain\n");
        Files.createDirectory(group.resolve("empty-child"));
        assertThrows(IOException.class, () -> OwnerOrphanLinuxProof.controllerOnly(group, 123));
    }
}
