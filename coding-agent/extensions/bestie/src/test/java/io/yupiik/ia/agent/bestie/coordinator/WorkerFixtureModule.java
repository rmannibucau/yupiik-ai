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
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerCommand;
import io.yupiik.ia.agent.bestie.worker.WorkerObservationBridge;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.ParameterizedType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

/** Loaded ONLY in the explicit fixture subprocess via a temporary service-loader root. No main. */
public final class WorkerFixtureModule implements FusionModule {
    private static final Set<Class<?>> MODELS = FixtureJsonMappers.modelTypes(
            WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);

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
                            if (spec.pins().getOrDefault("fixture", "complete").equals("crash")) {
                                Runtime.getRuntime().halt(7);
                            }
                            if (!spec.task().prompt().equals("PRIVATE-PINNED-PROMPT")) {
                                throw new IllegalStateException("Immutable pin changed");
                            }
                            final var request = control.reserveRequest(100, 20);
                            final var fixture = spec.pins().getOrDefault("fixture", "complete");
                            if (fixture.equals("drain-exit-unsettled")) {
                                resourcesClosed(control, false);
                                throw new IllegalStateException("Fixture stops with an unsettled reservation");
                            }
                            if (spec.pins().getOrDefault("fixture", "complete").equals("crash-after-reservation")) {
                                Runtime.getRuntime().halt(7);
                            }
                            control.settleRequest(request, 10, 5);
                            control.reserveTool();
                            if (fixture.equals("interrupted-cleanup")) {
                                final var run = control.invocationIdentity().run();
                                final var directory = Path.of(spec.pins().get("fixture-cleanup-directory"));
                                final var resource = directory.resolve(run + ".open");
                                final var release = directory.resolve(run + ".release");
                                final boolean qualified;
                                try {
                                    Files.createFile(resource);
                                    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                                    while (!Files.exists(release) && System.nanoTime() < deadline) {
                                        Thread.sleep(10);
                                    }
                                    qualified = Files.readString(release).equals("closed");
                                    if (qualified) {
                                        Files.delete(resource);
                                    }
                                } catch (final InterruptedException failure) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException("Fixture cleanup failed", failure);
                                } catch (final IOException failure) {
                                    throw new UncheckedIOException("Fixture cleanup failed", failure);
                                }
                                // Model the interrupt flag left by a failed/cancelled turn after unwind.
                                Thread.currentThread().interrupt();
                                if (qualified) {
                                    resourcesClosed(control, false);
                                    if (Thread.interrupted()) {
                                        try {
                                            Files.createFile(directory.resolve(run + ".interrupt-restored"));
                                        } catch (final IOException failure) {
                                            throw new UncheckedIOException(failure);
                                        }
                                    }
                                }
                                throw new IllegalStateException("Fixture failed without a model result");
                            }
                            if (fixture.startsWith("report")) {
                                final var submission =
                                        new io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol.Submission(
                                                "report-one",
                                                "<html><body><p>Audit result</p></body></html>",
                                                "Audit",
                                                "Bounded result",
                                                null);
                                final var first = control.submitReport(submission);
                                if (fixture.equals("reports")) {
                                    if (first.status()
                                                    != io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol.Status
                                                            .COMMITTED
                                            || !first.report()
                                                    .equals(control.submitReport(submission)
                                                            .report())) {
                                        throw new IllegalStateException(
                                                "Report publication/replay did not commit once");
                                    }
                                } else if (first.status()
                                        != io.yupiik.ia.agent.bestie.worker.WorkerReportProtocol.Status.UNAVAILABLE) {
                                    throw new IllegalStateException("Unsupported reports did not fail closed");
                                }
                            }
                            if (fixture.startsWith("drain-exit-")) {
                                resourcesClosed(control, fixture.equals("drain-exit-resolved"));
                                throw new IllegalStateException(
                                        "Fixture stops after resource closure without completing");
                            }
                            resourcesClosed(control);
                            if (List.of("oversized-checkpoint", "invalid-checkpoint", "empty-checkpoint")
                                    .contains(fixture)) {
                                return new WorkerProtocol.Completion(
                                        new TaskOutcome(
                                                TaskOutcome.Status.COMPLETED,
                                                "Unreferenced checkpoint",
                                                List.of(),
                                                List.of(),
                                                null,
                                                null,
                                                null),
                                        Map.of(
                                                fixture.equals("invalid-checkpoint") ? "../checkpoint" : "checkpoint",
                                                fixture.equals("empty-checkpoint")
                                                        ? ""
                                                        : fixture.equals("oversized-checkpoint")
                                                                ? "x".repeat(65537)
                                                                : "checkpoint"),
                                        true,
                                        true);
                            }
                            if (spec.pins().getOrDefault("fixture", "complete").equals("waiting")
                                    && checkpoints.isEmpty()) {
                                return new WorkerProtocol.Completion(
                                        new TaskOutcome(
                                                TaskOutcome.Status.WAITING,
                                                "Waiting for a condition",
                                                List.of(),
                                                List.of(),
                                                "checkpoint",
                                                "not-yet",
                                                Instant.parse(spec.admittedAt())
                                                        .plusSeconds(120)
                                                        .toString()),
                                        Map.of("checkpoint", "PRIVATE-CHECKPOINT"),
                                        true,
                                        true);
                            }
                            if (!checkpoints.isEmpty()
                                    && !checkpoints.get("checkpoint").equals("PRIVATE-CHECKPOINT")) {
                                throw new IllegalStateException("Checkpoint was not pinned");
                            }
                            return new WorkerProtocol.Completion(
                                    new TaskOutcome(
                                            TaskOutcome.Status.COMPLETED,
                                            "Model-free fixture",
                                            List.of(),
                                            List.of(),
                                            null,
                                            null,
                                            null),
                                    Map.of(),
                                    true,
                                    !fixture.equals("uncertain-effects"));
                        }));
    }

    /** This fixture has no runtime resources; the receipt is still distinct from model completion. */
    public static void resourcesClosed(final io.yupiik.ia.agent.bestie.worker.WorkerControl control) {
        resourcesClosed(control, true);
    }

    private static void resourcesClosed(
            final io.yupiik.ia.agent.bestie.worker.WorkerControl control, final boolean effectsResolved) {
        control.resourcesClosed(new io.yupiik.ia.agent.bestie.worker.AgentWorkerRuntime.Scope() {
            @Override
            public io.yupiik.ia.agent.core.shell.SessionRuntime runtime() {
                throw new UnsupportedOperationException();
            }

            @Override
            public String sessionId() {
                return "fixture-scope";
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
                return true;
            }

            @Override
            public boolean effectsResolved() {
                return effectsResolved;
            }

            @Override
            public void close() {}
        });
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
                || (bean.type() == io.yupiik.fusion.framework.api.configuration.Configuration.class
                        && bean instanceof ProvidedInstanceBean<?>)
                || (bean.type() == WorkerRuntime.class && bean instanceof ProvidedInstanceBean<?>)
                || bean.type() == WorkerObservationBridge.class
                || bean.type() == JsonMapper.class
                || bean.type() instanceof ParameterizedType type
                        && type.getRawType() == JsonCodec.class
                        && MODELS.contains(type.getActualTypeArguments()[0]);
    }

    private static final class Entry {
        private void run(final RuntimeContainer container) {
            try (final var lookup = container.lookup(JsonMapper.class)) {
                new WorkerCommand(new WorkerCommand.Conf(), lookup.instance(), container).run();
            }
        }
    }
}
