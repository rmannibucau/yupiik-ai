/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.main.CliLauncher;
import io.yupiik.logging.jul.YupiikLogManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.logging.LogManager;
import java.util.logging.Logger;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Execution(ExecutionMode.CONCURRENT) // JUL's first use is process-global; keep independent homes and JVMs.
class BestieLoggingStartupTest {
    @ParameterizedTest
    @ValueSource(strings = {"serve", "worker"})
    void selectsInlineManagerBeforeJulStarts(final String command, @TempDir final Path root) throws Exception {
        final var output = root.resolve("startup.log");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin/java").toString(),
                        "-XX:ActiveProcessorCount=2",
                        "-XX:TieredStopAtLevel=1",
                        "-XX:+UseSerialGC",
                        "-Dyca.bestie.home=" + root.resolve("bestie"),
                        "-Dyca.bestie.execution.tempRoot=" + root.resolve("scratch"),
                        "-Duser.home=" + root,
                        "-cp",
                        System.getProperty("java.class.path"),
                        Peer.class.getName(),
                        "bestie",
                        command,
                        "--interactive",
                        "false")
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            final var logs = Files.readString(output);
            assertEquals(0, process.exitValue(), logs);
            assertEquals(
                    1,
                    logs.lines()
                            .filter(line -> line.contains("bestie logging probe"))
                            .count(),
                    logs);
            assertTrue(
                    logs.lines().anyMatch(line -> line.contains("WARNING") && line.contains("bestie logging probe")),
                    logs);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    public static final class Peer {
        public static void main(final String[] args) {
            try (final var _ = new CliLauncher(args)) {
                assertEquals(YupiikLogManager.class, LogManager.getLogManager().getClass());
                Logger.getLogger(Peer.class.getName()).warning("bestie logging probe");
            }
        }
    }
}
