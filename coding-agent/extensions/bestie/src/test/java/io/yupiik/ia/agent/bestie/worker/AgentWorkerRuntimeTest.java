/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.framework.JsonModule;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentWorkerRuntimeTest {
    @TempDir
    Path directory;

    @Test
    void revokedControlCannotConstructASession() throws Exception {
        withControl((mapper, control) -> {
            control.close();
            final var runtime = new AgentWorkerRuntime(
                    (spec, owner) -> {
                        throw new AssertionError("Revoked worker constructed a session");
                    },
                    mapper);
            assertThrows(IllegalStateException.class, () -> runtime.execute(null, Map.of(), control));
        });
    }

    @Test
    void revocationDuringConstructionCancelsAndClosesScopeBeforeAccessingRuntime() throws Exception {
        withControl((mapper, control) -> {
            final var cancelled = new AtomicInteger();
            final var closed = new AtomicInteger();
            final var runtime = new AgentWorkerRuntime(
                    (spec, owner) -> {
                        owner.close();
                        return new AgentWorkerRuntime.Scope() {
                            @Override
                            public SessionRuntime runtime() {
                                throw new AssertionError("Revoked worker accessed its runtime");
                            }

                            @Override
                            public String sessionId() {
                                throw new AssertionError("Revoked worker accessed its session");
                            }

                            @Override
                            public String prompt(final Map<String, String> previousCheckpoints) {
                                throw new AssertionError("Revoked worker built a prompt");
                            }

                            @Override
                            public Map<String, String> checkpoints() {
                                throw new AssertionError("Revoked worker returned checkpoints");
                            }

                            @Override
                            public void cancel() {
                                cancelled.incrementAndGet();
                            }

                            @Override
                            public boolean terminationQualified() {
                                return false; // Closure evidence is queried even on cancellation.
                            }

                            @Override
                            public boolean effectsResolved() {
                                throw new AssertionError("Revoked worker claimed resolved effects");
                            }

                            @Override
                            public void close() {
                                closed.incrementAndGet();
                            }
                        };
                    },
                    mapper);
            assertThrows(IllegalStateException.class, () -> runtime.execute(null, Map.of(), control));
            assertEquals(1, cancelled.get());
            assertEquals(1, closed.get());
        });
    }

    private void withControl(final BiConsumer<JsonMapper, WorkerControl> test) throws Exception {
        final var socket = directory.resolve("control.sock");
        try (final var container = ConfiguringContainer.of()
                        .disableAutoDiscovery(true)
                        .register(new JsonModule())
                        .start();
                final var mapper = container.lookup(JsonMapper.class);
                final var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            try (final var control = new WorkerControl(
                    mapper.instance(),
                    new WorkerProtocol.Launch(1, socket.toString(), "credential", "boot", "run", "attempt", 1, 0),
                    Clock.systemUTC())) {
                test.accept(mapper.instance(), control);
            }
        } finally {
            Files.deleteIfExists(socket);
        }
    }
}
