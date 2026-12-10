/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.runtime.WorkerDispatchBudget;
import io.yupiik.ia.agent.bestie.runtime.WorkerRouteQualification;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget.ReservationDenied;
import io.yupiik.llm.client.model.Usage;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Local synthetic provider receipt only: never opens a provider transport. */
public final class LateSettlementProcess {
    public static void main(final String[] args) throws Exception {
        // A cancellation sends real SIGTERM. Keep this fixture's main thread alive just long
        // enough to deliver the already-reserved receipt; this is NOT termination evidence.
        final var finished = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                finished.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }));
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class,
                        WorkerProtocol.Request.class,
                        WorkerProtocol.Reply.class,
                        ProviderConfiguration.class);
                final var launchInput = new DataInputStream(System.in);
                final var barrier = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, launchInput);
            barrier.connect(UnixDomainSocketAddress.of(args[1]));
            try (final var input = new DataInputStream(Channels.newInputStream(barrier));
                    final var output = new DataOutputStream(Channels.newOutputStream(barrier))) {
                if (args[3].startsWith("raw-")) {
                    forgedReceipt(mapper, launch, args[3], input, output);
                    return;
                }
                final var now = new AtomicReference<>(Instant.parse(args[2]));
                final var clock = new Clock() {
                    @Override
                    public ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    @Override
                    public Clock withZone(final ZoneId zone) {
                        return this;
                    }

                    @Override
                    public Instant instant() {
                        return now.get();
                    }
                };
                try (final var control = new WorkerControl(mapper, launch, clock)) {
                    control.register();
                    final var provider = mapper.fromString(
                            ProviderConfiguration.class,
                            "{\"id\":\"p\",\"baseUrl\":\"https://example.invalid/v1\",\"model\":\"m\"}");
                    final var pin = new WorkerSessionPin(
                            "p",
                            "m",
                            provider.baseUrl(),
                            "digest",
                            "digest",
                            "system",
                            "profile",
                            "/task",
                            "/workspace",
                            null,
                            List.of(),
                            List.of(),
                            List.of(),
                            100,
                            20,
                            false);
                    final var budget = new WorkerDispatchBudget(
                            provider,
                            pin,
                            control,
                            () -> {},
                            (p, r, a, body) -> new WorkerRouteQualification.Bounds(
                                    "synthetic-only",
                                    100,
                                    20,
                                    WorkerRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL));
                    final var request = new ChatCompletionRequest(
                            "m",
                            List.of(Message.user("task")),
                            null,
                            null,
                            false,
                            null,
                            null,
                            20,
                            null,
                            Map.of(),
                            "session",
                            new ChatSettings("p", "m", null, null));
                    final var operation = budget.reserveWire(request, provider, ApiFlavor.COMPLETIONS, new byte[] {1});
                    output.writeUTF(operation);
                    output.flush();
                    final var mode = input.readUTF();
                    if (mode.equals("local-expiry")) {
                        now.set(now.get().plusSeconds(3600));
                        assertTrue(control.cancelled());
                    }
                    // A controller denial is typed; local expiry or a rejected heartbeat can fence work first.
                    final var denial = assertThrows(RuntimeException.class, () -> control.reserveRequest(1, 1));
                    if (!(denial instanceof ReservationDenied)) {
                        assertInstanceOf(IllegalStateException.class, denial);
                        assertEquals("Worker authority revoked", denial.getMessage());
                    }
                    assertTrue(control.cancelled());
                    assertThrows(IllegalStateException.class, control::reserveTool);
                    assertThrows(
                            IllegalStateException.class,
                            () -> control.submitReport(
                                    new WorkerReportProtocol.Submission("report", "<p>no</p>", "No", "No", 1L)));
                    assertThrows(IllegalStateException.class, () -> control.complete(null));
                    // Missing, partial and malformed usage cannot become a refund after revocation.
                    assertThrows(IllegalStateException.class, () -> budget.settle(operation, new Usage(null, 5L, 15L)));
                    assertThrows(IllegalStateException.class, () -> budget.settle(operation, new Usage(10L, 5L, 14L)));
                    assertFalse(budget.resolved());
                    budget.revoke();
                    budget.settle(operation, new Usage(10L, 5L, 15L));
                    assertTrue(budget.resolved());
                    assertThrows(IllegalStateException.class, () -> budget.settle(operation, new Usage(10L, 5L, 15L)));
                    // Authenticated retransmission with a fresh control sequence is idempotent in the ledger.
                    control.settleRequest(operation, 10, 5);
                    assertThrows(IllegalStateException.class, () -> control.settleRequest(operation, 9, 5));
                    assertThrows(IllegalStateException.class, () -> control.settleRequest("unknown-operation", 0, 0));
                    assertThrows(IllegalStateException.class, control::reserveTool);
                    output.writeUTF("settled-without-authority");
                    output.flush();
                }
            }
        } finally {
            finished.countDown();
        }
    }

    private static void forgedReceipt(
            final JsonMapper mapper,
            final WorkerProtocol.Launch launch,
            final String mode,
            final DataInputStream barrierInput,
            final DataOutputStream barrierOutput)
            throws Exception {
        try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(launch.socket()));
            try (final var input = new DataInputStream(Channels.newInputStream(channel));
                    final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                WorkerProtocol.write(
                        mapper,
                        packet(launch, "normal", WorkerProtocol.Operation.REGISTER, launch.revision(), 1, null, 0, 0),
                        output);
                final var registration = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                assertTrue(registration.allowed());
                WorkerProtocol.write(
                        mapper,
                        packet(
                                launch,
                                "normal",
                                WorkerProtocol.Operation.REQUEST,
                                registration.revision(),
                                2,
                                "owned",
                                100,
                                20),
                        output);
                final var reservation = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                assertTrue(reservation.allowed());
                barrierOutput.writeUTF("owned");
                barrierOutput.flush();
                barrierInput.readUTF();
                WorkerProtocol.write(
                        mapper,
                        packet(
                                launch,
                                "normal",
                                WorkerProtocol.Operation.REQUEST,
                                reservation.revision(),
                                3,
                                "denied-new",
                                1,
                                1),
                        output);
                final var denial = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                assertFalse(denial.allowed());
                if (mode.equals("raw-resume-work")) {
                    barrierOutput.writeUTF("dispatch-denied");
                    barrierOutput.flush();
                    barrierInput.readUTF();
                }
                try {
                    WorkerProtocol.write(
                            mapper,
                            packet(
                                    launch,
                                    mode,
                                    mode.equals("raw-resume-work")
                                            ? WorkerProtocol.Operation.TOOL
                                            : WorkerProtocol.Operation.SETTLE,
                                    denial.revision(),
                                    4,
                                    "owned",
                                    10,
                                    5),
                            output);
                    assertFalse(WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input)
                            .allowed());
                } catch (final IOException closed) {
                    // Invalid channel identity/sequence closes the channel, never refunds.
                }
                barrierOutput.writeUTF("denied-with-full-debt");
                barrierOutput.flush();
            }
        }
    }

    private static WorkerProtocol.Request packet(
            final WorkerProtocol.Launch launch,
            final String mode,
            final WorkerProtocol.Operation operation,
            final long revision,
            final long sequence,
            final String operationId,
            final long input,
            final long output) {
        final var process = ProcessHandle.current();
        return new WorkerProtocol.Request(
                1,
                mode.equals("raw-credential") ? "forged" : launch.credential(),
                launch.boot(),
                launch.runId(),
                mode.equals("raw-attempt") ? "other-attempt" : launch.attempt(),
                launch.generation() + (mode.equals("raw-generation") ? 1 : 0),
                revision - (mode.equals("raw-revision") ? 1 : 0),
                sequence - (mode.equals("raw-sequence") ? 1 : 0),
                "packet-" + sequence,
                operation,
                process.pid() + (mode.equals("raw-process") ? 1 : 0),
                process.info().startInstant().orElseThrow().toString(),
                mode.equals("raw-unknown") ? "unreserved" : operationId,
                mode.equals("raw-overbound") ? 101 : mode.equals("raw-negative") ? -1 : input,
                output,
                mode.equals("raw-payload") ? new WorkerProtocol.Completion(null, Map.of(), true, true) : null,
                null);
    }
}
