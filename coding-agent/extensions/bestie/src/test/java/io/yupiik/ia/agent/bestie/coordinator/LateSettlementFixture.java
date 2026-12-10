/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;

/** Raw authenticated fixture: no heartbeat may renew the deliberately expired lease. */
public final class LateSettlementFixture {
    private long sequence;
    private long revision;

    public void run(final JsonMapper mapper, final String variant) {
        try (final var launchInput = new DataInputStream(System.in)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, launchInput);
            revision = launch.revision();
            final var directory = Path.of(launch.socket()).getParent();
            try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.connect(UnixDomainSocketAddress.of(launch.socket()));
                try (final var input = new DataInputStream(Channels.newInputStream(channel));
                        final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                    exchange(mapper, launch, input, output, WorkerProtocol.Operation.REGISTER, null, 0, 0, false);
                    exchange(
                            mapper,
                            launch,
                            input,
                            output,
                            WorkerProtocol.Operation.REQUEST,
                            "reserved",
                            100,
                            20,
                            false);
                    try (final var handshake = new Socket(
                            InetAddress.getLoopbackAddress(),
                            Integer.parseInt(Files.readString(directory.resolve("receipt-port"))))) {
                        handshake.setSoTimeout(10000);
                        handshake.getOutputStream().write(1);
                        if (handshake.getInputStream().read() != 1) {
                            throw new IOException("Receipt fixture was not released");
                        }
                    }
                    final WorkerProtocol.Reply receipt;
                    try {
                        receipt = exchange(
                                mapper,
                                launch,
                                input,
                                output,
                                WorkerProtocol.Operation.SETTLE,
                                variant.endsWith("unknown") ? "unreserved" : "reserved",
                                10,
                                5,
                                variant.endsWith("generation"));
                    } catch (final IOException rejectedEnvelope) {
                        if (!variant.endsWith("generation")) {
                            throw rejectedEnvelope;
                        }
                        Files.writeString(directory.resolve("receipt-result"), "denied");
                        return;
                    }
                    if (!variant.equals("late-settlement")) {
                        if (receipt.allowed()) {
                            throw new IOException("Invalid receipt accepted");
                        }
                        Files.writeString(directory.resolve("receipt-result"), "denied");
                        return;
                    }
                    if (!receipt.allowed() || !"settled".equals(receipt.code()) || receipt.leaseUntil() != null) {
                        throw new IOException("Receipt did not settle without an execution lease");
                    }
                    final var duplicate = exchange(
                            mapper, launch, input, output, WorkerProtocol.Operation.SETTLE, "reserved", 10, 5, false);
                    if (!duplicate.allowed() || duplicate.leaseUntil() != null) {
                        throw new IOException("Exact receipt replay failed");
                    }
                    final var dispatch = exchange(
                            mapper, launch, input, output, WorkerProtocol.Operation.REQUEST, "new", 1, 1, false);
                    if (dispatch.allowed()) {
                        throw new IOException("Receipt revived dispatch authority");
                    }
                    Files.writeString(directory.resolve("receipt-result"), "settled-without-authority");
                }
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private WorkerProtocol.Reply exchange(
            final JsonMapper mapper,
            final WorkerProtocol.Launch launch,
            final DataInputStream input,
            final DataOutputStream output,
            final WorkerProtocol.Operation operation,
            final String operationId,
            final long in,
            final long out,
            final boolean wrongGeneration)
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
                        launch.generation() + (wrongGeneration ? 1 : 0),
                        revision,
                        ++sequence,
                        "receipt-" + sequence,
                        operation,
                        process.pid(),
                        process.info().startInstant().orElseThrow().toString(),
                        operationId,
                        in,
                        out,
                        null,
                        null),
                output);
        final var reply = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
        revision = reply.revision();
        return reply;
    }
}
