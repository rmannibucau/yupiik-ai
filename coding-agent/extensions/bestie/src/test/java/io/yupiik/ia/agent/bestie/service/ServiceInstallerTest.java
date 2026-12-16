/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceInstallerTest {
    @Test
    void directoryBaseIsPassedToBothLaunchersWithoutFollowingSymlinks(@TempDir final Path directory) throws Exception {
        final var home = Files.createDirectory(directory.resolve("home"));
        final var overlay = Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.createDirectory(directory.resolve("base %"));
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx------"));
        final var fragment = Files.writeString(base.resolve("10_config.sorted.yca.json"), "{}");
        Files.setPosixFilePermissions(fragment, PosixFilePermissions.fromString("rw-------"));
        Files.createSymbolicLink(base.resolve("20_link.sorted.yca.json"), overlay);
        final var linkedBase = Files.createSymbolicLink(directory.resolve("linked-base"), base);
        final var launcher = Files.writeString(directory.resolve("launcher"), "fixture; never executed");
        assertTrue(launcher.toFile().setExecutable(true, true));
        final var jar = Files.writeString(directory.resolve("bestie.jar"), "fixture; never executed");
        final var installer = new ServiceInstaller();
        final var escaped = base.toString().replace("%", "%%");
        final var nativeUnit = installer
                .generate(new ServiceInstaller.Request(home, base, launcher, null, null, null, null))
                .files()
                .get("bestie.service");
        assertTrue(nativeUnit.contains("\"YCA_CONFIGURATION_JSON=" + escaped + "\""));
        final var javaUnit = installer
                .generate(new ServiceInstaller.Request(home, base, null, launcher, jar, null, null))
                .files()
                .get("bestie.service");
        assertTrue(javaUnit.contains("\"-Dyca.configuration.json=" + escaped + "\""));
        assertThrows(
                JournalException.class,
                () -> installer.generate(
                        new ServiceInstaller.Request(home, linkedBase, launcher, null, null, null, null)));
        assertThrows(
                JournalException.class,
                () -> installer.generate(new ServiceInstaller.Request(home, home, launcher, null, null, null, null)));
        Files.setPosixFilePermissions(fragment, PosixFilePermissions.fromString("rw-rw-r--"));
        assertThrows(
                JournalException.class,
                () -> installer.generate(new ServiceInstaller.Request(home, base, launcher, null, null, null, null)));
    }

    @Test
    void jvmServiceUsesTheSameStartupRetryBoundaryAsItsWorkers(@TempDir final Path directory) throws Exception {
        final var home = Files.createDirectory(directory.resolve("home"));
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("ordinary.json"), "{}");
        final var java = Files.writeString(directory.resolve("java"), "fixture; never executed");
        assertTrue(java.toFile().setExecutable(true, true));
        final var jar = Files.writeString(directory.resolve("bestie.jar"), "fixture; never executed");
        final var bundle =
                new ServiceInstaller().generate(new ServiceInstaller.Request(home, base, null, java, jar, 3600L, null));
        for (final var name : List.of("bestie.service", "bestie-learn.service")) {
            final var unit = bundle.files().get(name);
            assertTrue(unit.contains("\"-Djdk.httpclient.disableRetryConnect=true\""));
            assertTrue(unit.contains("\"-Djdk.httpclient.enableAllMethodRetry=false\""));
            assertTrue(unit.contains("\"-Dfusion.launcher.useHook=true\""));
            assertTrue(unit.contains("\"--interactive\" \"false\""));
            assertFalse(unit.contains("\"--interactive\" \"true\""));
            assertTrue(unit.indexOf("disableRetryConnect") < unit.indexOf("\"-jar\""));
        }
        assertFalse(Files.exists(home.resolve("bestie.service")));
    }

    @Test
    void explicitGenerationEscapesSystemdNotShellAndPerformsNoInstallation(@TempDir final Path directory)
            throws Exception {
        final var home = Files.createDirectory(directory.resolve("home % with $quotes\""));
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("ordinary.json"), "{}");
        final var executable = Files.writeString(directory.resolve("bestie %$\" launcher"), "fixture; never executed");
        assertTrue(executable.toFile().setExecutable(true, true));
        final var installer = new ServiceInstaller();
        final var bundle =
                installer.generate(new ServiceInstaller.Request(home, base, executable, null, null, 3600L, null));
        assertEquals(3, bundle.files().size());
        final var unit = bundle.files().get("bestie.service");
        assertTrue(unit.contains("Type=simple"));
        assertTrue(unit.contains("bestie %%$$\\\" launcher\" \"bestie\" \"serve\""));
        assertTrue(unit.contains("RestartSec=30s"));
        assertFalse(unit.contains("sudo"));
        assertFalse(unit.contains("ExecStart=/bin/sh"));
        assertTrue(bundle.files().get("bestie-learn.timer").contains("OnUnitInactiveSec=3600s"));
        assertTrue(bundle.files().get("bestie-learn.service").contains("\"bestie\" \"learn\""));
        for (final var name : List.of("bestie.service", "bestie-learn.service")) {
            assertTrue(bundle.files().get(name).contains("\"--interactive\" \"false\""));
        }
        assertFalse(Files.exists(home.resolve("bestie.service")));
        assertFalse(Files.exists(directory.resolve(".config")));
        assertTrue(bundle.warnings().getFirst().contains("Not installed"));
        assertEquals(
                1,
                installer
                        .generate(new ServiceInstaller.Request(home, base, executable, null, null, null, null))
                        .files()
                        .size());
    }

    @Test
    void unsafeSymlinksRelativePathsAndMixedLaunchersAreRejected(@TempDir final Path directory) throws Exception {
        final var home = Files.createDirectory(directory.resolve("home"));
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("ordinary.json"), "{}");
        final var executable = Files.writeString(directory.resolve("bestie"), "fixture");
        assertTrue(executable.toFile().setExecutable(true, true));
        final var link = Files.createSymbolicLink(directory.resolve("linked"), executable);
        final var installer = new ServiceInstaller();
        assertThrows(
                JournalException.class,
                () -> installer.generate(new ServiceInstaller.Request(home, base, link, null, null, null, null)));
        assertThrows(
                JournalException.class,
                () -> installer.generate(
                        new ServiceInstaller.Request(Path.of("relative"), base, executable, null, null, null, null)));
        assertThrows(
                JournalException.class,
                () -> installer.generate(
                        new ServiceInstaller.Request(home, base, executable, executable, executable, null, null)));
        assertThrows(
                JournalException.class,
                () -> installer.generate(new ServiceInstaller.Request(home, base, executable, null, null, 1L, null)));
    }
}
