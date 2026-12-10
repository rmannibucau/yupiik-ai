/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitsTest {
    @TempDir
    Path home;

    @Test
    void pinsTheFirstExecutableFromAbsoluteContextAndDoesNotSearchWorkingDirectory() throws Exception {
        final var first = Files.createDirectory(home.resolve("first"));
        final var second = Files.createDirectory(home.resolve("second"));
        final var executable = Files.writeString(second.resolve("git"), "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(first.resolve("git"), "not executable");
        assertEquals(executable.toRealPath(), Gits.resolve(".:" + first + File.pathSeparator + second));
        Files.setPosixFilePermissions(first.resolve("git"), PosixFilePermissions.fromString("rwx------"));
        assertEquals(first.resolve("git").toRealPath(), Gits.resolve(first + File.pathSeparator + second));
        assertThrows(IllegalStateException.class, () -> Gits.resolve(".:relative:"));
        assertThrows(IllegalStateException.class, () -> Gits.resolve(null));
        assertThrows(IllegalStateException.class, () -> Gits.resolve(""));
    }
}
