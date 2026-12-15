/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.session.SessionCreated;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Fixed authenticated fixture: it exercises the real launcher ticket checks, not a mock authority. */
public final class WorkerObservationProcess {
    public static void main(final String[] args) throws Exception {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);
                final var input = new DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, input);
            final var process = ProcessHandle.current();
            final var auth = new WorkerObservations.Auth(
                    launch.attempt(),
                    launch.boot(),
                    launch.generation(),
                    launch.credential(),
                    process.pid(),
                    process.info().startInstant().map(Object::toString).orElse(""));
            reject(launch, auth); // A launch ticket is not registration/admission.
            try (final var control = new WorkerControl(mapper, launch, Clock.systemUTC())) {
                control.register();
                for (final var forged : List.of(
                        new WorkerObservations.Auth(
                                "other",
                                auth.boot(),
                                auth.generation(),
                                auth.credential(),
                                auth.pid(),
                                auth.processStart()),
                        new WorkerObservations.Auth(
                                auth.attempt(),
                                "other",
                                auth.generation(),
                                auth.credential(),
                                auth.pid(),
                                auth.processStart()),
                        new WorkerObservations.Auth(
                                auth.attempt(),
                                auth.boot(),
                                auth.generation() + 1,
                                auth.credential(),
                                auth.pid(),
                                auth.processStart()),
                        new WorkerObservations.Auth(
                                auth.attempt(),
                                auth.boot(),
                                auth.generation(),
                                "0".repeat(64),
                                auth.pid(),
                                auth.processStart()),
                        new WorkerObservations.Auth(
                                auth.attempt(),
                                auth.boot(),
                                auth.generation(),
                                auth.credential(),
                                auth.pid() + 1,
                                auth.processStart()),
                        new WorkerObservations.Auth(
                                auth.attempt(),
                                auth.boot(),
                                auth.generation(),
                                auth.credential(),
                                auth.pid(),
                                "other"))) {
                    reject(launch, forged);
                }
                final var bridge = new WorkerObservationBridge();
                try (final var scope = bridge.attach(launch)) {
                    Objects.requireNonNull(scope, "Attachment must supply a task-owned lifecycle scope");
                    bridge.created(new SessionCreated("sabcdef"));
                    bridge.opened(new SessionStartedEvent(null, "sabcdef", "private-key"));
                    if (args.length > 1) {
                        final var receipt = Path.of(args[1]);
                        while (!Files.exists(receipt) && System.nanoTime() < deadline) {
                            Thread.sleep(10);
                        }
                        if (!Files.exists(receipt)) {
                            throw new IllegalStateException("Parent did not receive the fixture observations");
                        }
                    } else {
                        // The launcher recovery fixture has no observation receiver assertion.
                        Thread.sleep(150); // Allow the sender to claim its one permitted connection.
                    }
                }
                reject(launch, auth); // Observation reconnect/replay is never permitted.
                final var operation = control.reserveRequest(10, 5);
                control.settleRequest(operation, 2, 1);
                control.reserveTool(); // None of the rejected observation channels revoked control.
            }
        }
    }

    private static void reject(final WorkerProtocol.Launch launch, final WorkerObservations.Auth auth)
            throws Exception {
        try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(Path.of(launch.socket()).resolveSibling("obs.sock")));
            final var bytes = new ByteArrayOutputStream();
            try (final var out = new DataOutputStream(bytes)) {
                out.writeByte(1);
                out.writeUTF(auth.attempt());
                out.writeUTF(auth.boot());
                out.writeLong(auth.generation());
                out.writeUTF(auth.credential());
                out.writeLong(auth.pid());
                out.writeUTF(auth.processStart());
            }
            WorkerObservations.writeFrame(new DataOutputStream(Channels.newOutputStream(channel)), bytes.toByteArray());
            channel.configureBlocking(false);
            final var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            final var response = ByteBuffer.allocate(1);
            while (System.nanoTime() < until) {
                final var read = channel.read(response);
                if (read == -1) {
                    return;
                }
                if (read > 0) {
                    throw new IllegalStateException("Observation channel must never grant authority");
                }
                Thread.sleep(5);
            }
            throw new IllegalStateException("Rejected observation channel retained resources");
        }
    }
}
