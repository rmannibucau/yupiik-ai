/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Separate JVM fixture: real controller, worker lifetime lock, gate, journal and private channel. */
public final class ServiceControllerProcess {
    @SuppressWarnings("try") // The busy fixture deliberately holds the gate without invoking it.
    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        final var journal = new BestieJournal(home.resolve("state/journal"));
        try (final var mapper =
                        switch (args[1]) {
                            case "admission", "foreground", "busy", "try-gate" ->
                                new JsonMapperImpl(List.of(), key -> Optional.empty());
                            default -> FixtureJsonMappers.forRecords(CoordinatorRecords.SeparatedCommit.class);
                        };
                final var input = new BufferedReader(new InputStreamReader(System.in))) {
            final var gate = new ServiceAdmissionGate(home, journal, mapper);
            if ("admission".equals(args[1])) {
                System.out.println("ready");
                input.readLine();
                try {
                    System.out.println(gate.admitted(() -> "admitted"));
                } catch (final RuntimeException fenced) {
                    System.out.println("refused");
                }
                return;
            }
            if ("foreground".equals(args[1])) {
                try (final var owner = new BestieForegroundOwnership(home, journal, mapper).attach("remote")) {
                    System.out.println("ready");
                    input.readLine();
                    owner.closeVerified((id, generation) -> true);
                }
                return;
            }
            if ("busy".equals(args[1])) {
                try (final var ignored = gate.exclusive()) {
                    System.out.println("ready");
                    input.readLine();
                }
                return;
            }
            if ("try-gate".equals(args[1])) {
                System.out.println("ready");
                input.readLine();
                try (final var lease = gate.tryExclusive()) {
                    lease.verify();
                    System.out.println("acquired");
                } catch (final RuntimeException busy) {
                    System.out.println("busy");
                }
                return;
            }
            {
                final var clock = Clock.systemUTC();
                final var authority = new AdmissionAuthority() {
                    @Override
                    public Pin authorize(
                            final CoordinatorModels.Catalog catalog,
                            final String task,
                            final TaskDefinition definition,
                            final Map<String, TaskDefinition.Value> inputs) {
                        throw new AssertionError("Fixture must never authorize a paid task");
                    }

                    @Override
                    public void revalidate(final CoordinatorModels.RunSpec spec) {
                        throw new AssertionError("No task may dispatch");
                    }
                };
                final var workers = WorkerLauncher.create(
                        home.resolve("control"),
                        mapper,
                        () -> {
                            throw new AssertionError("No executable authorized");
                        },
                        TestBestieEmitter.DISCARD);
                final var coordinator = new BestieCoordinator(
                        journal,
                        mapper,
                        clock,
                        () -> new CoordinatorModels.Catalog("v1", Map.of(), Map.of()),
                        authority,
                        workers,
                        new ResultSanitizer(
                                new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                        1,
                        32,
                        null,
                        TestBestieEmitter.DISCARD);
                final var inbox = new InboxService(
                        journal, mapper, clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
                final var iterationEntered = new CountDownLatch(1);
                final var iterationRelease = new CountDownLatch(1);
                try (final var controller = new BestieController(
                        coordinator,
                        new BestieRunDelivery(journal, mapper, inbox, clock, TestBestieEmitter.DISCARD),
                        8,
                        () -> {
                            if ("close-pending".equals(args[1])) {
                                iterationEntered.countDown();
                                try {
                                    if (!iterationRelease.await(15, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Iteration fixture was not released");
                                    }
                                } catch (final InterruptedException failure) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException(failure);
                                }
                            }
                            if ("learning-pending".equals(args[1])) {
                                System.out.println("ready");
                                try {
                                    input.readLine();
                                } catch (final IOException failure) {
                                    throw new UncheckedIOException(failure);
                                }
                            }
                            return new BestieController.LearningObservation("disabled", 0, 0);
                        },
                        () -> {},
                        new ServiceControlServer(
                                gate,
                                coordinator::drainService,
                                coordinator::serviceWorkersKnownEmpty,
                                coordinator::verifyServiceOwnership))) {
                    if ("worker-debt".equals(args[1])) {
                        gate.workerHandoff("unknown-attempt", 1);
                    }
                    if ("verified".equals(args[1]) || "unconfirmed".equals(args[1])) {
                        final var owner = new BestieForegroundOwnership(home, journal, mapper).attach("local");
                        final var verifier = new BestieForegroundOwnership.TerminationVerifier() {
                            private boolean retired;

                            @Override
                            public void retire(final String id, final long generation) {
                                retired = true;
                            }

                            @Override
                            public boolean allResourcesTerminated(final String id, final long generation) {
                                return retired && "verified".equals(args[1]) && owner.generation() == generation;
                            }
                        };
                        owner.onDrain(() -> owner.closeVerified(verifier));
                    }
                    controller.startServing();
                    if ("close-pending".equals(args[1])) {
                        final var iteration = new FutureTask<>(controller::tick);
                        final var thread = Thread.ofVirtual().start(iteration);
                        try {
                            if (!iterationEntered.await(15, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Iteration fixture did not start");
                            }
                            System.out.println("ready");
                            input.readLine();
                            try {
                                controller.close();
                                throw new AssertionError("Active iteration must prevent resource closure");
                            } catch (final IllegalStateException pending) {
                                if (!pending.getMessage().contains("iteration remains pending")) {
                                    throw pending;
                                }
                                coordinator.verifyServiceOwnership();
                                System.out.println("close-pending");
                            }
                            input.readLine();
                            iterationRelease.countDown();
                            iteration.get(15, TimeUnit.SECONDS);
                            controller.close();
                            System.out.println("iteration-returned");
                            input.readLine();
                        } finally {
                            iterationRelease.countDown();
                            thread.join(15000);
                        }
                        return;
                    }
                    // Wire and gate tests need a live serving owner, not a preliminary run/delivery scan.
                    // The known-empty removal journey still exercises a completed controller iteration.
                    if (!"empty".equals(args[1])) {
                        controller.tick();
                    }
                    System.out.println("learning-pending".equals(args[1]) ? "iteration-returned" : "ready");
                    input.readLine();
                }
            }
        }
    }
}
