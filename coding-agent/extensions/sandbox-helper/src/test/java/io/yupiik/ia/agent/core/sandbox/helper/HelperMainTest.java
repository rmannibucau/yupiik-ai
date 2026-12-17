/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox.helper;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ia.agent.core.io.StandardStreamsProducer;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

@Timeout(30)
@ResourceLock("sandbox-bridge-loopback-3128")
class HelperMainTest {
    // Always emits output if started, even with an empty command environment.
    private static final List<String> REJECTION_COMMAND = List.of("--", "/bin/sh", "-c", "printf 'command started\\n'");

    @AutoClose
    private final PrintStream output = new PrintStream(OutputStream.nullOutputStream());

    private final Stdout stdout = new Stdout(output);

    @TempDir
    Path root;

    @BeforeEach
    void linux() {
        assumeTrue("Linux".equals(System.getProperty("os.name")));
        assumeTrue(List.of("amd64", "x86_64", "aarch64").contains(System.getProperty("os.arch")));
    }

    @Test
    void finalEnvironmentNeverBecomesHelperOrBridgeStartupEnvironment() throws Exception {
        final var file = root.resolve("environment.bin");
        Files.write(
                file,
                environment(
                        5,
                        "JAVA_TOOL_OPTIONS",
                        "-XX:DefinitelyNotARealOption",
                        "JDK_JAVA_OPTIONS",
                        "--definitely-not-a-real-option",
                        "_JAVA_OPTIONS",
                        "-XX:DefinitelyNotARealOption",
                        "FINAL_ONLY",
                        "complete=value",
                        "UTF_VALUE",
                        "line1\nline2\u00e9"));
        final var result = execute(
                List.of(
                        root.resolve("policy.sock").toString(),
                        "--command-environment",
                        file.toString(),
                        "--",
                        "/usr/bin/env"),
                true);
        assertEquals(0, result, Files.readString(root.resolve("stderr")));
        final var output = Files.readString(root.resolve("stdout"));
        assertEquals(5, output.lines().filter(line -> line.contains("=")).count(), output);
        assertTrue(output.contains("FINAL_ONLY=complete=value\n"), output);
        assertTrue(output.contains("UTF_VALUE=line1\nline2\u00e9\n"), output);
        assertTrue(output.contains("JAVA_TOOL_OPTIONS=-XX:DefinitelyNotARealOption\n"), output);
        assertFalse(output.contains("INHERITED_ONLY="), output);
        // Both JVMs must have started successfully. If any final JVM options entered
        // the trusted bridge's environment, it would fail before READY and exec.
        assertFalse(Files.readString(root.resolve("stderr")).contains("Picked up"));
    }

    @Test
    void omittedFileUsesInheritedEnvironmentAndEmptyFileMeansEmptyEnvironment() throws Exception {
        assertEquals(0, execute(List.of(root.resolve("policy.sock").toString(), "--", "/usr/bin/env"), true));
        assertTrue(Files.readString(root.resolve("stdout")).contains("INHERITED_ONLY=present\n"));
        final var file = root.resolve("empty.bin");
        Files.write(file, environment(0));
        assertEquals(
                0,
                execute(
                        List.of(
                                root.resolve("policy.sock").toString(),
                                "--command-environment",
                                file.toString(),
                                "--",
                                "/usr/bin/env"),
                        true));
        assertEquals("", Files.readString(root.resolve("stdout")));
    }

    @Test
    void helperForwardsMultipleBridgesButNotEnvironmentFile() throws Exception {
        final var file = root.resolve("environment.bin");
        Files.write(file, environment(2, "FINAL_ONLY", "ready", "JAVA_TOOL_OPTIONS", "-XX:InvalidStartupOption"));
        final var firstSocket = root.resolve("first.sock");
        final var secondSocket = root.resolve("second.sock");
        try (final var first = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var second = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            first.bind(UnixDomainSocketAddress.of(firstSocket));
            second.bind(UnixDomainSocketAddress.of(secondSocket));
            final var process = process(
                            List.of(
                                    root.resolve("policy.sock").toString(),
                                    "--socket-bridge",
                                    "18371",
                                    firstSocket.toString(),
                                    "--socket-bridge",
                                    "18372",
                                    secondSocket.toString(),
                                    "--command-environment",
                                    file.toString(),
                                    "--",
                                    "/bin/sh",
                                    "-c",
                                    "printf '%s\\n' \"$FINAL_ONLY\"; read line"),
                            HelperMain.class)
                    .redirectError(root.resolve("stderr").toFile())
                    .start();
            try (final var reader =
                    new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals("ready", reader.readLine()));
                // Readiness of the final command implies the bridge accepted its arguments.
                // Passing the environment-file option to --bridge would have failed startup.
                for (final var port : List.of(18371, 18372)) {
                    try (final var client = new Socket()) {
                        client.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                        client.setSoTimeout(5000);
                        final var listener = port == 18371 ? first : second;
                        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                            try (final var upstream = listener.accept()) {
                                upstream.write(ByteBuffer.wrap(new byte[] {42}));
                                assertEquals(42, client.getInputStream().read());
                            }
                        });
                    }
                }
                process.getOutputStream().close();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                awaitBridgeClosed();
            }
        }
    }

    @Test
    void acceptsMaximumEntryCount() throws Exception {
        final var pairs = new ArrayList<String>();
        for (var i = 0; i < 4096; i++) {
            pairs.add("KEY_" + i);
            pairs.add("value");
        }
        final var file = root.resolve("max.bin");
        Files.write(file, environment(4096, pairs.toArray(String[]::new)));
        assertEquals(
                0,
                execute(
                        List.of(
                                root.resolve("policy.sock").toString(),
                                "--command-environment",
                                file.toString(),
                                "--",
                                "/usr/bin/env"),
                        true));
        assertEquals(4096, Files.readAllLines(root.resolve("stdout")).size());
    }

    @Test
    void rejectsMalformedEnvironmentBeforeStartingCommand() throws Exception {
        final var file = root.resolve("negative-count.bin");
        Files.write(file, environment(-1));
        final var status = execute(environmentArguments(root, file), false);
        final var stderr = Files.readString(root.resolve("stderr"));
        assertEquals(125, status, stderr);
        assertTrue(stderr.contains("Invalid command environment entry count"), stderr);
        assertEquals("", Files.readString(root.resolve("stdout")));
    }

    @Test
    void rejectsInvalidEnvironmentAndOptionMatrices() throws Exception {
        final var status = execute(List.of(root.toString()), HelperMainTest.class, true);
        final var stderr = Files.readString(root.resolve("stderr"));
        assertEquals(0, status, stderr);
        assertEquals(List.of("REJECTIONS COMPLETE"), stderr.lines().toList());
        assertEquals("", Files.readString(root.resolve("stdout")));
    }

    private static List<String> environmentArguments(final Path root, final Path file) {
        final var args = new ArrayList<>(
                List.of(root.resolve("policy.sock").toString(), "--command-environment", file.toString()));
        args.addAll(REJECTION_COMMAND);
        return args;
    }

    private static void rejectEnvironments(final Path root, final Stdout stdout) throws Exception {
        final var invalidKey = "IllegalArgumentException: Invalid or duplicate command environment key";
        final var eof = "EOFException";
        for (final var rejected : List.of(
                new RejectedEnvironment(
                        "excess-count",
                        environment(4097),
                        "IllegalArgumentException: Invalid command environment entry count"),
                new RejectedEnvironment("duplicate", environment(2, "A", "one", "A", "two"), invalidKey),
                new RejectedEnvironment("empty-key", environment(1, "", "value"), invalidKey),
                new RejectedEnvironment("equals-key", environment(1, "A=B", "value"), invalidKey),
                new RejectedEnvironment("nul-key", environment(1, "A\0B", "value"), invalidKey),
                new RejectedEnvironment("invalid-key", environment(1, "1BAD", "value"), invalidKey),
                new RejectedEnvironment("nul-value", environment(1, "A", "a\0b"), invalidKey),
                new RejectedEnvironment(
                        "trailing",
                        new byte[] {0, 0, 0, 0, 1},
                        "IllegalArgumentException: Trailing command environment bytes"),
                new RejectedEnvironment("truncated", environment(1, "A"), eof),
                new RejectedEnvironment("truncated-count", new byte[] {0, 0}, eof),
                new RejectedEnvironment(
                        "malformed-utf", new byte[] {0, 0, 0, 1, 0, 1, (byte) 0xff}, "UTFDataFormatException"),
                new RejectedEnvironment(
                        "oversize",
                        new byte[1024 * 1024 + 1],
                        "IllegalArgumentException: Command environment exceeds 1 MiB"))) {
            final var file = root.resolve(rejected.name() + ".bin");
            Files.write(file, rejected.bytes());
            expectRejection(environmentArguments(root, file), rejected.diagnostic(), stdout);
        }
    }

    private static void rejectOptions(final Path root, final Stdout stdout) {
        final var policy = root.resolve("policy.sock").toString();
        final var socket = root.resolve("socket").toString();
        final var invalidBridge = "IllegalArgumentException: Invalid or duplicate socket bridge";
        final var invalidPort = "NumberFormatException";
        final var missingBridge = "IllegalArgumentException: Missing socket bridge port or path";
        final var invalidBridgeOption = "IllegalArgumentException: Invalid bridge option";
        for (final var rejected : List.of(
                new RejectedOptions(invalidBridge, invalidBridge, "--socket-bridge", "1023", socket),
                new RejectedOptions(invalidBridge, invalidBridge, "--socket-bridge", "65536", socket),
                new RejectedOptions(invalidBridge, invalidBridge, "--socket-bridge", "3128", socket),
                new RejectedOptions(invalidPort, invalidPort, "--socket-bridge", "not-a-port", socket),
                new RejectedOptions(invalidBridge, invalidBridge, "--socket-bridge", "18371", "relative.sock"),
                new RejectedOptions(
                        invalidBridge,
                        invalidBridge,
                        "--socket-bridge",
                        "18371",
                        socket,
                        "--socket-bridge",
                        "18371",
                        root.resolve("second.sock").toString()),
                // In helper mode the command delimiter and executable are still present as tokens.
                new RejectedOptions(invalidPort, missingBridge, "--socket-bridge"),
                new RejectedOptions(invalidBridge, missingBridge, "--socket-bridge", "18371"),
                new RejectedOptions(
                        "IllegalArgumentException: Command environment file must be absolute",
                        invalidBridgeOption,
                        "--command-environment",
                        "relative.bin"),
                new RejectedOptions(
                        "NoSuchFileException",
                        invalidBridgeOption,
                        "--command-environment",
                        root.resolve("never-forward-this.bin").toString()))) {
            final var helper = new ArrayList<>(List.of(policy));
            helper.addAll(List.of(rejected.options()));
            helper.addAll(REJECTION_COMMAND);
            expectRejection(helper, rejected.helperDiagnostic(), stdout);

            final var bridge = new ArrayList<>(List.of(
                    "--bridge", policy, Long.toString(ProcessHandle.current().pid())));
            bridge.addAll(List.of(rejected.options()));
            expectRejection(bridge, rejected.bridgeDiagnostic(), stdout);
        }
    }

    private static void expectRejection(final List<String> args, final String diagnostic, final Stdout stdout) {
        // Escape the failure handler just before System.exit(125), only in this disposable JVM.
        try (final var stderr = new PrintStream(OutputStream.nullOutputStream()) {
            @Override
            public void println(final String message) {
                throw new Rejection(message);
            }
        }) {
            HelperMain.run(args.toArray(String[]::new), stdout, new Stderr(stderr));
            throw new AssertionError("Helper returned instead of rejecting " + args);
        } catch (final Rejection rejection) {
            if (!rejection.getMessage().contains("." + diagnostic)) {
                throw new AssertionError("Expected " + diagnostic + " for " + args, rejection);
            }
        }
    }

    private record RejectedEnvironment(String name, byte[] bytes, String diagnostic) {}

    private record RejectedOptions(String helperDiagnostic, String bridgeDiagnostic, String... options) {}

    private static final class Rejection extends RuntimeException {
        private Rejection(final String message) {
            super(message);
        }
    }

    @Test
    void rejectsRelativePolicySocket() throws Exception {
        assertEquals(125, execute(List.of("relative.sock", "--", "/usr/bin/env"), false));
        assertEquals(
                125,
                execute(
                        List.of(
                                "--bridge",
                                "relative.sock",
                                Long.toString(ProcessHandle.current().pid())),
                        false));
        assertThrows(
                IllegalArgumentException.class,
                () -> SandboxBridge.run("relative.sock", ProcessHandle.current().pid(), Map.of(), stdout));
    }

    @Test
    void directBridgeApiRejectsInvalidPortsAndPaths() {
        for (final var port : List.of(-1, 0, 1023, 3128, 65536)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> SandboxBridge.run(
                            "/tmp/policy", ProcessHandle.current().pid(), Map.of(port, "/tmp/socket"), stdout));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> SandboxBridge.run(
                        "/tmp/policy", ProcessHandle.current().pid(), Map.of(18371, "relative"), stdout));
    }

    @Test
    void partialStartupFailureClosesEveryListenerBeforeReturningWithoutReady() throws Exception {
        try (final var occupied = ServerSocketChannel.open()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 18372));
            final var builder = process(List.of(), HelperMainTest.class);
            final var process =
                    builder.redirectError(root.resolve("stderr").toFile()).start();
            try (final var reader =
                    new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals("FAILED", reader.readLine()));
                assertTrue(process.isAlive(), "probe must remain alive to prove explicit listener closure");
                try (final var policy = ServerSocketChannel.open();
                        final var first = ServerSocketChannel.open()) {
                    policy.bind(new InetSocketAddress("127.0.0.1", 3128));
                    first.bind(new InetSocketAddress("127.0.0.1", 18371));
                }
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    /** Disposable JVM for rejection batches and the listener-cleanup probe. */
    public static void main(final String[] args) throws Exception {
        if (args.length == 1) {
            final var streams = new StandardStreamsProducer();
            final var root = Path.of(args[0]);
            rejectEnvironments(root, streams.stdout());
            rejectOptions(root, streams.stdout());
            // A successful exec replaces this JVM and cannot emit the completion line.
            streams.stderr().stream().println("REJECTIONS COMPLETE");
            return;
        }
        final var bridges = new LinkedHashMap<Integer, String>();
        bridges.put(18371, "/tmp/first.sock");
        bridges.put(18372, "/tmp/second.sock");
        final var stdout = new StandardStreamsProducer().stdout();
        try {
            SandboxBridge.run("/tmp/policy.sock", ProcessHandle.current().pid(), bridges, stdout);
            throw new IllegalStateException("Expected occupied-port failure");
        } catch (final BindException expected) {
            stdout.stream().println("FAILED");
            stdout.stream().flush();
            System.in.read();
        } catch (final Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    private int execute(final List<String> arguments, final boolean waitForBridge) throws Exception {
        return execute(arguments, HelperMain.class, waitForBridge);
    }

    private int execute(final List<String> arguments, final Class<?> entryPoint, final boolean waitForBridge)
            throws Exception {
        final var process = process(arguments, entryPoint)
                .redirectOutput(root.resolve("stdout").toFile())
                .redirectError(root.resolve("stderr").toFile())
                .start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "helper timed out");
            return process.exitValue();
        } finally {
            process.destroyForcibly();
            if (waitForBridge) {
                awaitBridgeClosed();
            }
        }
    }

    private void awaitBridgeClosed() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            while (true) {
                try (final var listener = ServerSocketChannel.open()) {
                    listener.bind(new InetSocketAddress("127.0.0.1", 3128));
                    break;
                } catch (final BindException stillRunning) {
                    Thread.sleep(25);
                }
            }
        });
    }

    private ProcessBuilder process(final List<String> arguments, final Class<?> entryPoint) throws Exception {
        final var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2",
                "-XX:TieredStopAtLevel=1",
                "-XX:+UseSerialGC",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                Path.of(HelperMain.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI())
                        + File.pathSeparator
                        + Path.of(HelperMainTest.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI())
                        + File.pathSeparator
                        + Path.of(Stdout.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI()),
                entryPoint.getName()));
        command.addAll(arguments);
        final var builder = new ProcessBuilder(command);
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("INHERITED_ONLY", "present");
        return builder;
    }

    private static byte[] environment(final int count, final String... strings) throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var output = new DataOutputStream(bytes)) {
            output.writeInt(count);
            for (final var string : strings) {
                output.writeUTF(string);
            }
        }
        return bytes.toByteArray();
    }
}
