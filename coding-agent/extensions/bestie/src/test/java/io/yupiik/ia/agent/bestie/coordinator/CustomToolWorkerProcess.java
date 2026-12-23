/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Actual child process for controller transport tests; no model, executable or environment config. */
public final class CustomToolWorkerProcess {
    private CustomToolWorkerProcess() {}

    public static void main(final String[] args) throws Exception {
        try {
            run(args);
        } catch (final Exception failure) {
            Files.writeString(Path.of(args[0]).resolve("fixture-failure"), failure.toString());
            throw failure;
        }
    }

    private static void run(final String[] args) throws Exception {
        final var root = Path.of(args[0]);
        final var mode = args[1];
        // Bound startup, blocking transport and codec shutdown too. A timeout is a fixture
        // failure, never evidence of rejection; only a fully closed fixture writes observed.
        final var finished = new CountDownLatch(1);
        Thread.ofPlatform().daemon().start(() -> {
            try {
                if (!finished.await(30, TimeUnit.SECONDS)) {
                    Runtime.getRuntime().halt(124);
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        final String observed;
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class,
                        WorkerProtocol.Request.class,
                        WorkerProtocol.Reply.class,
                        BestieCustomTools.Selection.class);
                final var launchInput = new DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, launchInput);
            final var unpolled = "long-cancel-unpolled".equals(mode);
            if (mode.startsWith("long-") && !unpolled) {
                final var fenced =
                        List.of("long-cancel", "long-deadline", "long-expiry").contains(mode);
                try (final var control = new WorkerControl(mapper, launch, Clock.systemUTC())) {
                    final var registration = control.register();
                    final var descriptor = BestieCustomTools.selection(registration.spec(), mapper)
                            .descriptors()
                            .getFirst();
                    final var invocation = new WorkerCustomToolProtocol.Invocation(
                            "long", descriptor.name(), descriptor.revision(), Map.of());
                    control.reserveTool();
                    String outcome;
                    try {
                        final var result = control.invokeCustom(invocation);
                        if (fenced) {
                            throw new IllegalStateException(
                                    "Revoked invocation received a final result: " + result.code());
                        }
                        if (!"long".equals(result.invocationId()) && "long-success".equals(mode)) {
                            throw new IllegalStateException("Long result lost invocation identity");
                        }
                        if ("long-success".equals(mode)) {
                            if (!result.success() || result.code() != null || !"Done".equals(result.output())) {
                                throw new IllegalStateException("Healthy long invocation failed: " + result.code());
                            }
                            outcome = "Done";
                        } else {
                            if (result.success() || !"TIMEOUT".equals(result.code()) || result.output() != null) {
                                throw new IllegalStateException(
                                        "Core deadline did not return TIMEOUT: " + result.code());
                            }
                            outcome = "TIMEOUT";
                        }
                    } catch (final IllegalStateException revoked) {
                        if (!fenced
                                || !control.cancelled()
                                || revoked.getMessage().startsWith("Revoked invocation received")) {
                            throw revoked;
                        }
                        outcome = "revoked";
                    }
                    // The parent checks durable acceptance after the final response, but before
                    // permitting any duplicate probe or child shutdown.
                    Files.writeString(root.resolve("ready"), "ready");
                    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!Files.exists(root.resolve("continue"))) {
                        if (System.nanoTime() >= deadline) {
                            throw new IllegalStateException("Long fixture parent handoff timed out");
                        }
                        Thread.sleep(10);
                    }
                    if (fenced) {
                        try {
                            control.invokeCustom(invocation);
                            throw new IllegalStateException("Revoked invocation could be replayed");
                        } catch (final IllegalStateException denied) {
                            if (!control.cancelled()
                                    || "Revoked invocation could be replayed".equals(denied.getMessage())) {
                                throw denied;
                            }
                        }
                    } else {
                        // No second reservation: the exact consumed ID must be rejected before
                        // dispatch, without charging again or borrowing another tool's reservation.
                        final var duplicate = control.invokeCustom(invocation);
                        if (!"DUPLICATE".equals(duplicate.code())
                                || duplicate.success()
                                || duplicate.output() != null) {
                            throw new IllegalStateException("Consumed invocation was not rejected as duplicate");
                        }
                        outcome += ",DUPLICATE";
                    }
                    observed = outcome;
                }
            } else if (mode.startsWith("effects-")) {
                try (final var control = new WorkerControl(mapper, launch, Clock.systemUTC())) {
                    final var registration = control.register();
                    final var executable = List.of(
                                    "effects-executable",
                                    "effects-business-failure",
                                    "effects-failed-previous",
                                    "effects-snap-failure")
                            .contains(mode);
                    final var revision = executable
                            ? BestieCustomTools.selection(registration.spec(), mapper)
                                    .descriptors()
                                    .getFirst()
                                    .revision()
                            : "wrong";
                    for (final var id : List.of("first", "second")) {
                        control.reserveTool();
                        final var result = control.invokeCustom(
                                new WorkerCustomToolProtocol.Invocation(id, "mail", revision, Map.of()));
                        if ("effects-snap-failure".equals(mode) && "first".equals(id)) {
                            if (!"SNAP_CONFINEMENT".equals(result.code())
                                    || !Integer.valueOf(27).equals(result.exitCode())
                                    || result.output() != null
                                    || result.success()) {
                                throw new IllegalStateException("Fixture must receive only the bounded launcher hint");
                            }
                        } else if (executable) {
                            final var success = !"effects-business-failure".equals(mode)
                                    && !("effects-failed-previous".equals(mode) && "first".equals(id));
                            if (result.code() != null
                                    || result.output() == null
                                    || result.success() != success
                                    || !result.output().contains(success ? "Done" : "Business failure")
                                    || !result.output()
                                            .contains("```json\n"
                                                    + mapper.toString(mapper.fromString(Object.class, "{\"value\":42}"))
                                                    + "\n```")
                                    || !success && !result.output().contains("Mailbox access denied")
                                    || !id.equals(result.invocationId())) {
                                throw new IllegalStateException(
                                        "Fixture must receive invocation-bound synchronous outcome: " + result.code());
                            }
                        } else if (!"REVOKED".equals(result.code())) {
                            throw new IllegalStateException("Fixture must create two consumed unresolved calls");
                        }
                    }
                    Files.writeString(root.resolve("ready"), "ready");
                    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!Files.exists(root.resolve("continue"))) {
                        if (System.nanoTime() >= deadline) {
                            throw new IllegalStateException("Fixture receipt setup timed out");
                        }
                        Thread.sleep(10);
                    }
                    var completion = "accepted";
                    try {
                        // Deliberately spoof worker completion. Only controller receipts
                        // may close the consumed calls, regardless of this assertion.
                        control.complete(new WorkerProtocol.Completion(
                                new TaskOutcome(
                                        TaskOutcome.Status.COMPLETED, "Done", List.of(), List.of(), null, null, null),
                                Map.of(),
                                true,
                                true));
                    } catch (final IllegalStateException denied) {
                        if (!"Worker permission denied: reconciliation-required".equals(denied.getMessage())) {
                            throw denied;
                        }
                        completion = "held";
                    }
                    observed = completion;
                }
            } else if (!"normal".equals(mode)) {
                try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                    channel.connect(UnixDomainSocketAddress.of(launch.socket()));
                    try (final var input = new DataInputStream(Channels.newInputStream(channel));
                            final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                        final var process = ProcessHandle.current();
                        final var start =
                                process.info().startInstant().orElseThrow().toString();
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
                                        process.pid(),
                                        start,
                                        null,
                                        0,
                                        0,
                                        null,
                                        null),
                                output);
                        final var registered = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                        if (!registered.allowed()) {
                            throw new IllegalStateException("Fixture registration failed");
                        }
                        // Give the forged invocation a real charged reservation so a semantic
                        // budget denial cannot mask a transport authentication regression.
                        WorkerProtocol.write(
                                mapper,
                                new WorkerProtocol.Request(
                                        1,
                                        launch.credential(),
                                        launch.boot(),
                                        launch.runId(),
                                        launch.attempt(),
                                        launch.generation(),
                                        registered.revision(),
                                        2,
                                        "reserve",
                                        WorkerProtocol.Operation.TOOL,
                                        process.pid(),
                                        start,
                                        "owned",
                                        0,
                                        0,
                                        null,
                                        null),
                                output);
                        final var reserved = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                        if (!reserved.allowed()) {
                            throw new IllegalStateException("Fixture reservation failed");
                        }
                        final var descriptor = unpolled
                                ? BestieCustomTools.selection(registered.spec(), mapper)
                                        .descriptors()
                                        .getFirst()
                                : null;
                        WorkerProtocol.write(
                                mapper,
                                new WorkerProtocol.Request(
                                        1,
                                        "credential".equals(mode) ? "wrong" : launch.credential(),
                                        launch.boot(),
                                        launch.runId(),
                                        launch.attempt(),
                                        launch.generation() + ("generation".equals(mode) ? 1 : 0),
                                        reserved.revision(),
                                        "replay".equals(mode) ? 2 : 3,
                                        unpolled ? "reserve" : "custom",
                                        WorkerProtocol.Operation.CUSTOM_INVOKE,
                                        process.pid() + ("pid".equals(mode) ? 1 : 0),
                                        start,
                                        "owned",
                                        0,
                                        0,
                                        null,
                                        null,
                                        unpolled
                                                ? new WorkerCustomToolProtocol.Invocation(
                                                        "private-invocation-id",
                                                        descriptor.name(),
                                                        descriptor.revision(),
                                                        Map.of())
                                                : new WorkerCustomToolProtocol.Invocation(
                                                        "forged", "mail", "wrong", Map.of())),
                                output);
                        if (unpolled) {
                            final var running = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                            if (!running.allowed()
                                    || !"RUNNING".equals(running.custom().code())) {
                                throw new IllegalStateException("Unpolled invocation was not dispatched");
                            }
                            // Remain alive for controller cancellation, without sending any poll.
                            Thread.sleep(10000);
                        } else if (input.read() != -1) {
                            // WorkerLauncher closes forged envelopes before controller dispatch.
                            throw new IllegalStateException("Forged invocation received a response");
                        }
                    }
                }
                observed = "rejected";
            } else {
                try (final var control = new WorkerControl(mapper, launch, Clock.systemUTC())) {
                    control.register();
                    final var results = new ArrayList<String>();
                    results.add(control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("unreserved", "mail", "wrong", Map.of()))
                            .code());
                    control.reserveTool();
                    results.add(control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("once", "mail", "wrong", Map.of()))
                            .code());
                    control.reserveTool();
                    results.add(control.invokeCustom(
                                    new WorkerCustomToolProtocol.Invocation("once", "mail", "wrong", Map.of()))
                            .code());
                    // The replay consumed the worker's thread-local reservation even though
                    // the controller rejected its duplicate ID. Isolation needs its own charge.
                    control.reserveTool();
                    results.add(control.invokeCustom(new WorkerCustomToolProtocol.Invocation(
                                    "isolation", "not-admitted", "wrong", Map.of()))
                            .code());
                    try {
                        control.reserveTool();
                        throw new IllegalStateException("Tool limit was not enforced");
                    } catch (final IllegalStateException exhausted) {
                        if (!control.cancelled()) {
                            throw exhausted;
                        }
                        results.add("LIMIT");
                    }
                    observed = String.join(",", results);
                }
            }
        }
        Files.writeString(root.resolve("observed"), observed);
        finished.countDown();
    }
}
