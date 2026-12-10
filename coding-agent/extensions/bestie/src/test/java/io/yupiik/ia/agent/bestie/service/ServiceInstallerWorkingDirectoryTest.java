/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Parser qualification only: never installs, loads, enables or starts a unit. */
@EnabledOnOs(OS.LINUX)
class ServiceInstallerWorkingDirectoryTest {
    @TempDir
    private Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"ordinary", "space % dollar$ quote\"", "trailing space ", "trailing-backslash\\"})
    void realSystemdAcceptsScalarPathsWithoutCommandLineQuotes(final String name) throws Exception {
        final var verifier = Path.of("/usr/bin/systemd-analyze");
        assumeTrue(Files.isExecutable(verifier), "Real systemd parser is required for this qualification");
        final var home = Files.createDirectory(directory.resolve(name));
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("base.json"), "{}");
        final var java = Path.of(System.getProperty("java.home"), "bin", "java").toRealPath();
        final var jar = Files.writeString(directory.resolve("not-executed.jar"), "parser fixture only");
        final var bundle =
                new ServiceInstaller().generate(new ServiceInstaller.Request(home, base, null, java, jar, 60L, null));
        assertTrue(bundle.files().get("bestie.service").contains("\nSuccessExitStatus=143\n"));
        assertFalse(bundle.files().get("bestie-learn.service").contains("SuccessExitStatus="));
        final var expected = "WorkingDirectory=" + home.toString().replace("%", "%%") + "/\n";
        for (final var entry : bundle.files().entrySet()) {
            if (entry.getKey().endsWith(".service")) {
                assertTrue(entry.getValue().contains(expected), entry.getValue());
            }
            Files.writeString(directory.resolve(entry.getKey()), entry.getValue());
        }
        final var diagnostic = directory.resolve("verify.log");
        final var process = new ProcessBuilder(
                        verifier.toString(),
                        "--user",
                        "verify",
                        directory.resolve("bestie.service").toString(),
                        directory.resolve("bestie-learn.service").toString(),
                        directory.resolve("bestie-learn.timer").toString())
                .redirectErrorStream(true)
                .redirectOutput(diagnostic.toFile())
                .start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "systemd verifier must terminate");
            assertEquals(0, process.exitValue(), () -> {
                try {
                    return Files.readString(diagnostic);
                } catch (final IOException failure) {
                    return failure.toString();
                }
            });
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(2, TimeUnit.SECONDS), "Owned verifier must be reaped");
            }
        }
    }

    @Test
    void nativeControllerAcceptsObservedSignalHandlerExitStatus() throws Exception {
        final var home = Files.createDirectory(directory.resolve("native-home"));
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("base.json"), "{}");
        // Only rendered, never executed as a native image.
        final var executable =
                Path.of(System.getProperty("java.home"), "bin", "java").toRealPath();
        final var bundle = new ServiceInstaller()
                .generate(new ServiceInstaller.Request(home, base, executable, null, null, null, null));
        assertTrue(bundle.files().get("bestie.service").contains("\nSuccessExitStatus=143\n"));
    }
}
