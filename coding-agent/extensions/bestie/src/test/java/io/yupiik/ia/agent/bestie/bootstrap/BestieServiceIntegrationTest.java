/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieServiceIntegrationTest {
    @Test
    void separateFusionProcessGeneratesOnlyPreviewAndNeverExecutesLauncher(@TempDir final Path directory)
            throws Exception {
        final var home = Files.createDirectory(directory.resolve("home"));
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("base.json"), "{}");
        final var launcher = Files.writeString(directory.resolve("launcher"), """
                #!/bin/sh
                printf 'launched\\n' > "$0.ran"
                """);
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"));
        final var output = directory.resolve("preview.json");
        final var error = directory.resolve("error.txt");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:TieredStopAtLevel=1",
                        "-XX:ActiveProcessorCount="
                                + Math.min(2, Runtime.getRuntime().availableProcessors()),
                        "-Dyca.configuration.json=" + base,
                        "-Dyca.bestie.home=" + home,
                        "-cp",
                        System.getProperty("java.class.path"),
                        "io.yupiik.fusion.framework.api.main.CliLauncher",
                        "bestie",
                        "service",
                        "generate",
                        "--native-executable",
                        launcher.toString(),
                        "--bestie-execution-tempRoot",
                        home.resolve("scratch").toString())
                .redirectOutput(output.toFile())
                .redirectError(error.toFile())
                .start();
        try (final var mapper = new JsonMapperImpl(List.of(), key -> Optional.empty())) {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Model-free unit generation did not terminate");
            assertEquals(0, process.exitValue(), Files.readString(error));
            final var document = BestieConfigurationDocument.parse(mapper, Files.readString(output));
            final var files = BestieConfigurationDocument.object(document.get("files"));
            assertEquals(Map.of("bestie.service", "").keySet(), files.keySet());
            assertTrue(((String) files.get("bestie.service")).contains("\"bestie\" \"serve\""));
            assertNotNull(document.get("warnings"));
            assertFalse(Files.exists(directory.resolve("launcher.ran")), "Preview must not execute the launcher");
            assertFalse(Files.exists(home.resolve("bestie.service")));
            assertFalse(Files.exists(home.resolve("sessions")));
            assertFalse(Files.exists(home.resolve("state")));
            assertEquals("{}", Files.readString(home.resolve("configuration.json")));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Unit-preview process termination not confirmed");
            }
        }
    }
}
