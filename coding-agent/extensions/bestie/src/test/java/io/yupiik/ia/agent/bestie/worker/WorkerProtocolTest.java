/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.event.EventSender;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class WorkerProtocolTest {
    @Test
    void frameBoundsRejectNegativeOversizedAndTruncatedInputBeforeDecoding() throws Exception {
        for (final var length : new int[] {-1, 0, WorkerProtocol.MAX_FRAME + 1, Integer.MAX_VALUE, 10}) {
            final var bytes = new ByteArrayOutputStream();
            try (final var output = new DataOutputStream(bytes)) {
                output.writeInt(length);
                output.writeByte(1);
            }
            try (final var input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                assertThrows(IOException.class, () -> WorkerProtocol.read(null, WorkerProtocol.Launch.class, input));
            }
        }
    }

    @Test
    void deterministicLeaseExpiryCancelsAndPreventsAnyToolDispatch() throws Exception {
        final var codecs = new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (runtime, bean) ->
                        bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                        && bean.type().getTypeName().contains("io.yupiik.ia.agent.bestie.")
                                || bean.type() == JsonMapper.class
                                || bean.type() == Configuration.class
                                || bean.type() == RuntimeContainer.class
                                || bean.type() == EventSender.class
                                || bean instanceof ProvidedInstanceBean<?>;
            }

            @Override
            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                return (runtime, listener) -> false;
            }
        };
        final var directory = Files.createTempDirectory("bestie-lease-");
        final var socket = directory.resolve("control.sock");
        final var instant = new AtomicReference<>(Instant.now());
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
                return instant.get();
            }
        };
        try (final var container = ConfiguringContainer.of().register(codecs).start();
                final var mapperHandle = container.lookup(JsonMapper.class);
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            final var mapper = mapperHandle.instance();
            server.bind(UnixDomainSocketAddress.of(socket));
            final var observed = executor.submit(() -> {
                try (final var channel = server.accept();
                        final var input = new DataInputStream(Channels.newInputStream(channel));
                        final var output = new DataOutputStream(Channels.newOutputStream(channel))) {
                    final var request = WorkerProtocol.read(mapper, WorkerProtocol.Request.class, input);
                    assertEquals(WorkerProtocol.Operation.REGISTER, request.operation());
                    assertEquals(1, request.sequence());
                    WorkerProtocol.write(
                            mapper,
                            new WorkerProtocol.Reply(
                                    1,
                                    true,
                                    "permitted",
                                    2,
                                    instant.get().plusSeconds(10).toString(),
                                    null,
                                    Map.of(),
                                    null,
                                    null),
                            output);
                    assertThrows(EOFException.class, input::readInt);
                    return true;
                }
            });
            final var cancelled = new AtomicBoolean();
            try (final var control = new WorkerControl(
                    mapper,
                    new WorkerProtocol.Launch(1, socket.toString(), "a".repeat(64), "boot", "run", "attempt", 1, 1),
                    clock)) {
                control.onCancellation(() -> cancelled.set(true));
                control.register();
                instant.updateAndGet(now -> now.plusSeconds(11));
                assertThrows(IllegalStateException.class, control::reserveTool);
                assertTrue(cancelled.get());
                assertTrue(control.cancelled());
            }
            assertTrue(observed.get(5, TimeUnit.SECONDS));
        } finally {
            Files.deleteIfExists(socket);
            Files.delete(directory);
        }
    }
}
