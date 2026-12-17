/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.FunctionalBean;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Awaiter;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.AgentWorkerRuntime;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerCommand;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerObservationBridge;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

/** Synthetic, model-free runtime in an actual child JVM running the production WorkerCommand. */
public final class WorkerReportFixtureModule implements FusionModule {
    public WorkerReportFixtureModule() {
        final var diagnostic = System.getProperty("bestie.report.fixture.diagnostic");
        if (diagnostic != null) {
            Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> {
                final var text = new StringBuilder();
                final var failures = new java.util.ArrayDeque<Throwable>();
                final var seen =
                        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
                failures.add(failure);
                while (!failures.isEmpty() && seen.size() < 32) {
                    final var cause = failures.removeFirst();
                    if (!seen.add(cause)) {
                        continue;
                    }
                    text.append(cause.getClass().getName()).append('\n');
                    if (cause.getMessage() != null
                            && cause.getMessage().startsWith("Worker permission denied: ")
                            && cause.getMessage().length() < 80) {
                        text.append(cause.getMessage()).append('\n');
                    }
                    java.util.Arrays.stream(cause.getStackTrace())
                            .limit(20)
                            .forEach(frame -> text.append(frame).append('\n'));
                    if (cause.getCause() != null) {
                        failures.add(cause.getCause());
                    }
                    java.util.Arrays.stream(cause.getSuppressed()).limit(8).forEach(failures::addLast);
                }
                try {
                    final var path = java.nio.file.Path.of(diagnostic);
                    java.nio.file.Files.createFile(
                            path,
                            java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
                    java.nio.file.Files.writeString(path, text);
                } catch (final java.io.IOException ignored) {
                    // Test-only, best-effort class/frame diagnostics; never capture launch data.
                }
            });
        }
    }

    @Override
    public Stream<FusionBean<?>> beans() {
        return Stream.of(
                new FunctionalBean<Awaiter>(
                        Awaiter.class,
                        DefaultScoped.class,
                        10000,
                        0,
                        Map.of(),
                        (container, dependencies) -> () -> new Entry().run(container),
                        null,
                        null,
                        null,
                        false),
                new ProvidedInstanceBean<>(
                        DefaultScoped.class,
                        io.yupiik.fusion.framework.api.configuration.Configuration.class,
                        () -> key -> java.util.Optional.empty()),
                new ProvidedInstanceBean<>(
                        DefaultScoped.class, WorkerRuntime.class, () -> (spec, checkpoints, control) -> {
                            final var mode = spec.pins().get("fixture");
                            final var scope = new ReportOnlyScope();
                            try {
                                try (scope) {
                                    control.onCancellation(scope::cancel);
                                    if (!mode.equals("no-report")) {
                                        final var submission = new WorkerReportProtocol.Submission(
                                                "result",
                                                "<p>Private result<script>unsafe()</script></p>",
                                                "Result",
                                                "Summary",
                                                60000L);
                                        final var first = control.submitReport(submission);
                                        if (mode.equals("missing")) {
                                            check(
                                                    first.status() == WorkerReportProtocol.Status.UNAVAILABLE,
                                                    "Missing support allowed");
                                            control.reserveTool();
                                        } else {
                                            check(
                                                    first.status() == WorkerReportProtocol.Status.COMMITTED,
                                                    "Report not committed");
                                            check(
                                                    first.projectionReady() != mode.equals("projection"),
                                                    "Projection status incorrect");
                                            if (mode.equals("hold")) {
                                                while (!control.cancelled()) {
                                                    try {
                                                        Thread.sleep(20);
                                                    } catch (final InterruptedException interrupted) {
                                                        Thread.currentThread().interrupt();
                                                        throw new IllegalStateException(interrupted);
                                                    }
                                                }
                                                throw new IllegalStateException("Fixture authority ended");
                                            }
                                            final var duplicate = control.submitReport(submission);
                                            check(
                                                    first.report().equals(duplicate.report()),
                                                    "Retry changed immutable receipt");
                                            check(
                                                    control.submitReport(new WorkerReportProtocol.Submission(
                                                                            "result", "Changed", "Result", "Summary",
                                                                            null))
                                                                    .status()
                                                            == WorkerReportProtocol.Status.REJECTED,
                                                    "Conflicting ID allowed");
                                            check(
                                                    control.submitReport(new WorkerReportProtocol.Submission(
                                                                    "big",
                                                                    "x".repeat(65537),
                                                                    "Result",
                                                                    "Summary",
                                                                    null))
                                                            .failureCode()
                                                            .equals("report-too-large"),
                                                    "Unbounded report allowed");
                                            awaitReportHeartbeat(control);
                                            control.reserveTool();
                                            check(
                                                    control.submitReport(submission)
                                                            .report()
                                                            .equals(first.report()),
                                                    "Heartbeat invalidated report attempt");
                                        }
                                    }
                                }
                            } finally {
                                if (!mode.equals("missing-cleanup")) {
                                    control.resourcesClosed(scope);
                                }
                            }
                            return new WorkerProtocol.Completion(
                                    new TaskOutcome(
                                            TaskOutcome.Status.COMPLETED,
                                            "Report fixture completed",
                                            List.of(),
                                            List.of(),
                                            null,
                                            null,
                                            null),
                                    Map.of(),
                                    scope.terminationQualified(),
                                    scope.effectsResolved());
                        }));
    }

    private static void awaitReportHeartbeat(final WorkerControl control) {
        final var signals = Path.of(System.getProperty("bestie.report.heartbeat-signals"));
        final var workerId = BestieEvents.id(control.invocationIdentity().attempt());
        final var renewed = signals.resolve(workerId + ".renewed");
        try {
            // Registration is already complete. The parent signals the next renewal for this attempt.
            Files.createFile(signals.resolve(workerId + ".ready"));
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (Files.notExists(renewed) && !control.cancelled() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            check(Files.exists(renewed), "No worker heartbeat observed after report submissions");
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    /** The raw peer needs protocol codecs and its own PID, not the application container. */
    public static void main(final String[] args) {
        new WorkerReportFixtureModule(); // Install the same child failure reporter as the Fusion fixture.
        try (final var mapper = FixtureJsonMappers.forRecords(
                WorkerProtocol.Launch.class,
                WorkerProtocol.Request.class,
                WorkerProtocol.Reply.class,
                WorkerReportProtocol.Submission.class)) {
            adversary(mapper, args[0]);
        }
    }

    private static void adversary(final JsonMapper mapper, final String mode) {
        try (final var launchInput = new java.io.DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, launchInput);
            try (final var channel = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
                channel.connect(java.net.UnixDomainSocketAddress.of(launch.socket()));
                try (final var input = new java.io.DataInputStream(java.nio.channels.Channels.newInputStream(channel));
                        final var output =
                                new java.io.DataOutputStream(java.nio.channels.Channels.newOutputStream(channel))) {
                    final var process = ProcessHandle.current();
                    final var start =
                            process.info().startInstant().map(Object::toString).orElse("");
                    var revision = launch.revision();
                    if (!mode.equals("unregistered")) {
                        WorkerProtocol.write(
                                mapper,
                                new WorkerProtocol.Request(
                                        1,
                                        launch.credential(),
                                        launch.boot(),
                                        launch.runId(),
                                        launch.attempt(),
                                        launch.generation(),
                                        revision,
                                        1,
                                        "register",
                                        WorkerProtocol.Operation.REGISTER,
                                        process.pid(),
                                        start,
                                        null,
                                        0,
                                        0,
                                        null,
                                        null),
                                output);
                        final var registered = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                        check(registered.allowed(), "Adversary registration failed");
                        revision = registered.revision();
                    }
                    WorkerProtocol.write(
                            mapper,
                            new WorkerProtocol.Request(
                                    1,
                                    mode.equals("credential") ? "0".repeat(64) : launch.credential(),
                                    launch.boot(),
                                    launch.runId(),
                                    launch.attempt(),
                                    launch.generation() + (mode.equals("generation") ? 1 : 0),
                                    revision + (mode.equals("revision") ? 1 : 0),
                                    mode.equals("replay") ? 1 : 2,
                                    "report",
                                    WorkerReportProtocol.OPERATION,
                                    process.pid() + (mode.equals("pid") ? 1 : 0),
                                    start,
                                    null,
                                    0,
                                    0,
                                    null,
                                    new WorkerReportProtocol.Submission("report", "Private", "Title", "Summary", 100L)),
                            output);
                    try {
                        WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                        throw new IllegalStateException("Forged frame did not close the authenticated transport");
                    } catch (final java.io.EOFException denied) {
                        // The existing authenticated transport closes invalid peer/sequence frames.
                    }
                }
            }
            final var receipt =
                    java.nio.file.Path.of(System.getProperty("bestie.report.fixture.diagnostic") + ".denial-observed");
            java.nio.file.Files.createFile(
                    receipt,
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            java.nio.file.Files.writeString(receipt, mode);
        } catch (final java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private static void check(final boolean condition, final String cause) {
        if (!condition) {
            throw new IllegalStateException(cause);
        }
    }

    /** No agent, tools, threads or backend are created; reports commit synchronously in the parent. */
    private static final class ReportOnlyScope implements AgentWorkerRuntime.Scope {
        private boolean closed;

        @Override
        public SessionRuntime runtime() {
            throw new UnsupportedOperationException("Report-only fixture has no agent runtime");
        }

        @Override
        public String sessionId() {
            return "report-only-fixture";
        }

        @Override
        public String prompt(final Map<String, String> previousCheckpoints) {
            throw new UnsupportedOperationException("Report-only fixture has no prompt");
        }

        @Override
        public Map<String, String> checkpoints() {
            return Map.of();
        }

        @Override
        public void cancel() {
            // No asynchronous work to interrupt; the synchronous body observes control.cancelled().
        }

        @Override
        public boolean terminationQualified() {
            return closed;
        }

        @Override
        public boolean effectsResolved() {
            // All output is acknowledged by submitReport before returning; no external effects exist.
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Override
    public Stream<FusionListener<?>> listeners() {
        return Stream.empty();
    }

    @Override
    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
        // The fixture runs through an Awaiter; dependency startup/shutdown listeners stay disabled.
        return (container, listener) -> false;
    }

    @Override
    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
        return (container, bean) -> bean.type() == Awaiter.class && bean instanceof FunctionalBean<?>
                || bean.type() == WorkerRuntime.class && bean instanceof ProvidedInstanceBean<?>
                || bean.type() == WorkerObservationBridge.class
                || bean.type() == io.yupiik.fusion.framework.api.configuration.Configuration.class
                        && bean instanceof ProvidedInstanceBean<?>
                || bean.type() == JsonMapper.class
                || bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<");
    }

    private static final class Entry {
        private void run(final RuntimeContainer container) {
            try (final var mapper = container.lookup(JsonMapper.class)) {
                final var gate = System.getProperty("bestie.report.registration-gate", "");
                if (!gate.isEmpty()) {
                    final var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                    while (!java.nio.file.Files.exists(java.nio.file.Path.of(gate))) {
                        check(System.nanoTime() < deadline, "Registration fixture gate was not released");
                        try {
                            Thread.sleep(10);
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                }
                new WorkerCommand(new WorkerCommand.Conf(), mapper.instance(), container).run();
            }
        }
    }
}
