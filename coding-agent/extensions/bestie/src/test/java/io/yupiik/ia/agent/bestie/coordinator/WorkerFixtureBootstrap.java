/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Direct child entry point only for fixtures which do not exercise WorkerCommand. */
public final class WorkerFixtureBootstrap {
    private WorkerFixtureBootstrap() {}

    public static void main(final String[] args) {
        final var fixture = System.getProperty("bestie.worker.fixture", "");
        if (fixture.equals("startup-crash")) {
            // Fail before mapper construction or any DI startup, as an early child startup failure.
            Runtime.getRuntime().halt(7);
            return;
        }
        try (final var mapper = FixtureJsonMappers.forRecords(
                WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class)) {
            switch (fixture) {
                case "late-settlement", "late-settlement-unknown", "late-settlement-generation" ->
                    new LateSettlementFixture().run(mapper, fixture);
                case "bad-credential", "stale-generation" -> forgedCredential(mapper, fixture);
                case "waiting-capacity" -> waitingCapacity(mapper);
                default -> throw new IllegalArgumentException("Not a direct child fixture: " + fixture);
            }
        }
    }

    private static void waitingCapacity(final JsonMapper mapper) {
        try (final var launchInput = new DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, launchInput);
            final var directory = Path.of(launch.socket()).getParent();
            try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                    final var barrier = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.connect(UnixDomainSocketAddress.of(launch.socket()));
                barrier.connect(UnixDomainSocketAddress.of(directory.resolve("capacity-barrier")));
                try (final var input = new DataInputStream(Channels.newInputStream(channel));
                        final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                    var reply = capacityExchange(
                            mapper,
                            launch,
                            input,
                            output,
                            launch.revision(),
                            1,
                            WorkerProtocol.Operation.REGISTER,
                            null);
                    final var nextEvaluation = Instant.parse(reply.spec().admittedAt())
                            .plusSeconds(120)
                            .toString();
                    // This is the entire model-free fixture resource scope: an actual child-owned lock.
                    try (final var resource = FileChannel.open(
                                    directory.resolve("capacity-resource-" + launch.runId()),
                                    StandardOpenOption.CREATE,
                                    StandardOpenOption.WRITE);
                            final var lock = resource.lock()) {
                        if (!lock.isValid()) {
                            throw new IOException("Fixture resource lock unavailable");
                        }
                        barrier.write(ByteBuffer.wrap(new byte[] {1}));
                        capacityRelease(barrier);
                    }
                    // No provider, tool or external effect is started by this fixture.
                    reply = capacityExchange(
                            mapper,
                            launch,
                            input,
                            output,
                            reply.revision(),
                            2,
                            WorkerProtocol.Operation.RESOURCES_CLOSED,
                            new WorkerProtocol.Completion(null, Map.of(), true, true));
                    final var waiting = new TaskOutcome(
                            TaskOutcome.Status.WAITING,
                            "Waiting for a condition",
                            List.of(),
                            List.of(),
                            "checkpoint",
                            "not-yet",
                            nextEvaluation);
                    capacityExchange(
                            mapper,
                            launch,
                            input,
                            output,
                            reply.revision(),
                            3,
                            WorkerProtocol.Operation.COMPLETE,
                            new WorkerProtocol.Completion(
                                    waiting, Map.of("checkpoint", "PRIVATE-CHECKPOINT"), true, true));
                    barrier.write(ByteBuffer.wrap(new byte[] {2}));
                    capacityRelease(barrier); // Cleanup is acknowledged, but the actual child is still alive.
                }
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static WorkerProtocol.Reply capacityExchange(
            final JsonMapper mapper,
            final WorkerProtocol.Launch launch,
            final DataInputStream input,
            final DataOutputStream output,
            final long revision,
            final long sequence,
            final WorkerProtocol.Operation operation,
            final WorkerProtocol.Completion completion)
            throws IOException {
        final var process = ProcessHandle.current();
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
                        sequence,
                        "capacity-" + sequence,
                        operation,
                        process.pid(),
                        process.info().startInstant().orElseThrow().toString(),
                        operation == WorkerProtocol.Operation.RESOURCES_CLOSED ? "capacity-scope" : null,
                        0,
                        0,
                        completion,
                        null),
                output);
        final var reply = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
        if (!reply.allowed()) {
            throw new IOException("Capacity fixture exchange denied: " + reply.code());
        }
        return reply;
    }

    private static void capacityRelease(final SocketChannel barrier) throws IOException {
        barrier.configureBlocking(false);
        try (final var selector = Selector.open()) {
            barrier.register(selector, SelectionKey.OP_READ);
            final var value = ByteBuffer.allocate(1);
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (value.hasRemaining()) {
                if (barrier.read(value) < 0) {
                    return; // Parent failure/closure releases both barriers unconditionally.
                }
                if (value.hasRemaining()) {
                    if (System.nanoTime() >= deadline) {
                        throw new IOException("Capacity fixture release did not arrive");
                    }
                    selector.select(100);
                    selector.selectedKeys().clear();
                }
            }
        }
        barrier.configureBlocking(true);
    }

    private static void forgedCredential(final JsonMapper mapper, final String fixture) {
        try (final var input = new DataInputStream(System.in)) {
            final var packet = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
            final var forged = new WorkerProtocol.Launch(
                    packet.version(),
                    packet.socket(),
                    fixture.equals("bad-credential") ? "0".repeat(64) : packet.credential(),
                    packet.boot(),
                    packet.runId(),
                    packet.attempt(),
                    packet.generation() + (fixture.equals("stale-generation") ? 1 : 0),
                    packet.revision());
            try (final var control = new WorkerControl(mapper, forged, Clock.systemUTC())) {
                control.register();
                throw new AssertionError("Forged launch was authorized");
            } catch (final UncheckedIOException denied) {
                return;
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
