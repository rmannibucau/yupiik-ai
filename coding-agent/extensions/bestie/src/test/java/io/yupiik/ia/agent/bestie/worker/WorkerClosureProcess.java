/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Fixed local fixture workload, not a production process-containment backend. */
public final class WorkerClosureProcess {
    @SuppressWarnings("try") // The control receipt must observe the scope after explicit closure.
    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
            try {
                final var text = new StringWriter();
                failure.printStackTrace(new PrintWriter(text));
                Files.writeString(home.resolve("fixture-error"), text.toString());
            } catch (final IOException ignored) {
                // Test diagnostics only.
            }
        });
        if (args[1].equals("resource")) {
            try (final var channel = FileChannel.open(home.resolve("resource"), StandardOpenOption.WRITE);
                    final var lock = channel.lock();
                    final var input = new BufferedReader(new InputStreamReader(System.in))) {
                if (!lock.isValid()) {
                    throw new IllegalStateException("Missing physical resource");
                }
                System.out.println("locked");
                if (input.readLine() == null) {
                    new CountDownLatch(1).await(); // parent crash does NOT discharge resource ownership
                }
            }
            return;
        }
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);
                final var input = new DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
            final var child = new ProcessBuilder(command(home, "resource"))
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            try (final var output = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                if (!"locked".equals(output.readLine())) {
                    throw new IllegalStateException("Descendant did not acquire resource");
                }
                final var descendant = home.resolve("descendant.pending");
                Files.writeString(descendant, Long.toString(child.pid()));
                Files.move(descendant, home.resolve("descendant"), StandardCopyOption.ATOMIC_MOVE);
                if (args[1].equals("crash")) {
                    Runtime.getRuntime().halt(7);
                }
                final var packet = args[1].equals("forged")
                        ? new WorkerProtocol.Launch(
                                1,
                                launch.socket(),
                                "0".repeat(64),
                                launch.boot(),
                                launch.runId(),
                                launch.attempt(),
                                launch.generation(),
                                launch.revision())
                        : launch;
                if (List.of("stale-generation", "stale-process", "replay", "truncated")
                        .contains(args[1])) {
                    child.getOutputStream().write('\n');
                    child.getOutputStream().flush();
                    if (!child.waitFor(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Resource close timed out");
                    }
                    replay(mapper, launch, args[1]);
                    return;
                }
                try (final var control = new WorkerControl(mapper, packet, Clock.systemUTC())) {
                    control.register();
                    if (args[1].equals("wait")) {
                        new CountDownLatch(1).await();
                    }
                    if (!args[1].equals("orphan")) {
                        child.getOutputStream().write('\n');
                        child.getOutputStream().flush();
                        if (!child.waitFor(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Resource close timed out");
                        }
                    }
                    if (args[1].equals("cancel-clean")) {
                        try {
                            control.reserveTool();
                            throw new AssertionError("Cancellation must deny execution");
                        } catch (final IllegalStateException denied) {
                            if (!control.cancelled()) {
                                throw denied;
                            }
                        }
                    }
                    // A scope-qualified receipt is deliberately distinct from a completion boolean.
                    if (!args[1].equals("status-only")) {
                        try (final var scope = new ClosedScope(home)) {
                            scope.close();
                            control.resourcesClosed(scope);
                        }
                    }
                    if (args[1].equals("cancel-clean")) {
                        return;
                    }
                    if (args[1].equals("failed-clean")) {
                        throw new IllegalStateException("Failure after YCA resource drainage");
                    }
                    control.complete(new WorkerProtocol.Completion(
                            new TaskOutcome(
                                    TaskOutcome.Status.COMPLETED, "fixture", List.of(), List.of(), null, null, null),
                            Map.of(),
                            true,
                            !args[1].equals("effects-unknown")));
                }
            } finally {
                if (!args[1].equals("orphan") && child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    public static List<String> command(final Path home, final String mode) {
        return List.of(
                Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-XX:TieredStopAtLevel=1",
                "-XX:ActiveProcessorCount=2",
                "-XX:+UseSerialGC",
                "-cp",
                System.getProperty("java.class.path"),
                WorkerClosureProcess.class.getName(),
                home.toString(),
                mode);
    }

    private static void replay(final JsonMapper mapper, final WorkerProtocol.Launch launch, final String mode)
            throws Exception {
        try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(launch.socket()));
            try (final var output = new DataOutputStream(Channels.newOutputStream(channel));
                    final var input = new DataInputStream(Channels.newInputStream(channel))) {
                WorkerProtocol.write(
                        mapper,
                        new WorkerProtocol.Request(
                                1,
                                launch.credential(),
                                launch.boot(),
                                launch.runId(),
                                launch.attempt(),
                                launch.generation(),
                                launch.revision(),
                                1,
                                "register",
                                WorkerProtocol.Operation.REGISTER,
                                ProcessHandle.current().pid(),
                                ProcessHandle.current()
                                        .info()
                                        .startInstant()
                                        .orElseThrow()
                                        .toString(),
                                null,
                                0,
                                0,
                                null,
                                null),
                        output);
                final var admission = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                if (!admission.allowed()) {
                    throw new IllegalStateException("Fixture registration denied");
                }
                if (mode.equals("truncated")) {
                    output.writeInt(512);
                    output.writeByte('{');
                    output.flush();
                    return;
                }
                WorkerProtocol.write(
                        mapper,
                        new WorkerProtocol.Request(
                                1,
                                launch.credential(),
                                launch.boot(),
                                launch.runId(),
                                launch.attempt(),
                                launch.generation() + (mode.equals("stale-generation") ? 1 : 0),
                                admission.revision(),
                                mode.equals("replay") ? 1 : 2,
                                "replayed",
                                WorkerProtocol.Operation.RESOURCES_CLOSED,
                                ProcessHandle.current().pid() + (mode.equals("stale-process") ? 1 : 0),
                                ProcessHandle.current()
                                        .info()
                                        .startInstant()
                                        .orElseThrow()
                                        .toString(),
                                "physical-scope",
                                0,
                                0,
                                null,
                                null),
                        output);
                try {
                    WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                    throw new IllegalStateException("Invalid scope receipt was acknowledged");
                } catch (final EOFException expected) {
                    // The authenticated channel rejected the invalid sequence/process/generation.
                }
            }
        }
    }

    private static final class ClosedScope implements AgentWorkerRuntime.Scope {
        private final FileChannel resource;

        private ClosedScope(final Path home) throws java.io.IOException {
            resource = FileChannel.open(home.resolve("scope"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        }

        @Override
        public SessionRuntime runtime() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String sessionId() {
            return "physical-scope";
        }

        @Override
        public String prompt(final Map<String, String> previous) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, String> checkpoints() {
            return Map.of();
        }

        @Override
        public void cancel() {}

        @Override
        public boolean terminationQualified() {
            return !resource.isOpen();
        }

        @Override
        public boolean effectsResolved() {
            return !resource.isOpen();
        }

        @Override
        public void close() {
            try {
                resource.close();
            } catch (final java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
    }
}
