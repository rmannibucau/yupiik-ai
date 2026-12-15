/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieControllerWorkerCommandTest {
    @TempDir
    private Path root;

    @Test
    void jvmInvocationKeepsAllExistingStartupFlagsAndOnlyTrustedProfileLocations() {
        final var profile = profile(root);
        assertEquals(
                List.of(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:ActiveProcessorCount=8",
                        "-Djava.util.concurrent.ForkJoinPool.common.parallelism=16",
                        "-Djdk.httpclient.disableRetryConnect=true",
                        "-Djdk.httpclient.enableAllMethodRetry=false",
                        "-Duser.home=" + System.getProperty("user.home"),
                        "-Dyca.storageHome=" + profile.baseHome(),
                        "-Dyca.configuration.json=" + profile.baseConfiguration(),
                        "-Dyca.bestie.home=" + profile.home(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        "io.yupiik.fusion.framework.api.main.CliLauncher",
                        "bestie",
                        "worker",
                        "--interactive",
                        "false"),
                BestieControllerProducer.workerCommand(profile));
    }

    @Test
    void nativeBranchUsesOnlyTheVerifiedExecutablePropertiesAndWorkerSubcommand() throws Exception {
        // A child JVM simulates only image-mode selection. It prints argv; it never launches a native worker.
        final var command = probe("runtime", "command");
        final var profile = profile(root);
        assertEquals(
                List.of(
                        Path.of("/proc/self/exe").toRealPath().toString(),
                        "-Djdk.httpclient.disableRetryConnect=true",
                        "-Djdk.httpclient.enableAllMethodRetry=false",
                        "-Duser.home=" + root.resolve("user home"),
                        "-Dyca.storageHome=" + profile.baseHome(),
                        "-Dyca.configuration.json=" + profile.baseConfiguration(),
                        "-Dyca.bestie.home=" + profile.home(),
                        "bestie",
                        "worker",
                        "--interactive",
                        "false"),
                command);
        assertFalse(command.contains("-cp"));
        assertFalse(command.stream().anyMatch(value -> value.contains("not-forwarded")));
    }

    @Test
    void nonRuntimeImageModesNeverFallBackToTheAvailableJvm() throws Exception {
        for (final var mode : List.of("buildtime", "", "unknown")) {
            assertEquals(
                    List.of("unsupported-capability: native worker launch requires runtime evidence"),
                    probe(mode, "command"));
        }
    }

    @Test
    void creatingTheLauncherIsInertEvenWhenLaunchEvidenceIsUnsupported() throws Exception {
        assertEquals(List.of("inert"), probe("buildtime", "inspect"));
        assertFalse(Files.exists(root.resolve("bestie home/control")));
    }

    private List<String> probe(final String imageCode, final String operation) throws Exception {
        final var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Dorg.graalvm.nativeimage.imagecode=" + imageCode);
        command.add("-Duser.home=" + root.resolve("user home"));
        command.add("-Dnot-forwarded=ambient-secret");
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(Probe.class.getName());
        command.add(root.toString());
        command.add(operation);
        final var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().clear();
        final var process = builder.start();
        try (final var input = process.getInputStream()) {
            final var output = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), output);
            return output.lines().toList();
        } finally {
            process.destroyForcibly();
        }
    }

    private static BestieProductProfile profile(final Path root) {
        return new BestieProductProfile(
                root.resolve("base home"),
                root.resolve("base config.json"),
                root.resolve("bestie home"),
                root.resolve("bestie home/configuration.json"));
    }

    public static final class Probe {
        public static void main(final String[] args) {
            final var profile = profile(Path.of(args[0]));
            if ("inspect".equals(args[1])) {
                try (final var workers =
                        new WorkerLauncher(profile, null, TestBestieEmitter.DISCARD, ignored -> Optional.empty())) {
                    assertEquals(profile.home(), workers.home());
                    System.out.println("inert");
                }
                return;
            }
            try {
                BestieControllerProducer.workerCommand(profile).forEach(System.out::println);
            } catch (final IllegalStateException failure) {
                System.out.println(failure.getMessage());
            }
        }
    }
}
