/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.Usage;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.channels.ServerSocketChannel;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
@FusionSupport(modules = ConfigurationTestModule.class)
class ChatClientTaskTransportOwnershipTest {
    @Test
    @SuppressWarnings("try") // Early close is the behavior under test; try-with-resources is failure cleanup.
    void closeStopsActiveRequestWithoutClosingBorrowedApplicationTransport(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        try (final var listener = new ServerSocket();
                final var executor = Executors.newSingleThreadExecutor();
                final var delegate = HttpClient.newHttpClient();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(delegate))) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            listener.setSoTimeout(2000);
            final var budget = new Budget(() -> {});
            try (final var ordinary = ordinary(mapper, configuration, http, listener.getLocalPort());
                    final var task = ordinary.forTask(budget)) {
                assertTrue(new ChatClient$FusionSubclass(() -> task).isTaskScoped());
                final var result = executor.submit(() -> assertThrows(IOException.class, () -> task.chat(request())));
                try (final var peer = listener.accept()) {
                    peer.setSoTimeout(2000);
                    final var input = peer.getInputStream();
                    int end = 0;
                    while (end != 0x0d0a0d0a) {
                        final var value = input.read();
                        assertTrue(value >= 0);
                        end = (end << 8) | value;
                    }
                    task.close();
                    result.get(2, TimeUnit.SECONDS);
                    assertFalse(delegate.isTerminated(), "Task client must not close the application client");
                    assertThrows(IOException.class, () -> task.chat(request()));
                    assertEquals(1, budget.reserved.get());
                    assertEquals(0, budget.settled.get(), "Cancellation cannot release ambiguous remote effects");
                } finally {
                    task.close();
                }
            }
            assertFalse(delegate.isTerminated(), "Ordinary ChatClient also borrows its delegate");
        }
    }

    @Test
    @SuppressWarnings("try") // Close must race with reservation, before the resource scope exits.
    void closeDuringReservationFencesLaterAttemptRegistration(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        final var reserving = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var listener = ServerSocketChannel.open();
                final var executor = Executors.newSingleThreadExecutor();
                final var http = new ExtendedHttpClient(new ExtendedHttpClientConfiguration())) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            final var port = ((InetSocketAddress) listener.getLocalAddress()).getPort();
            final var budget = new Budget(() -> {
                reserving.countDown();
                try {
                    assertTrue(release.await(2, TimeUnit.SECONDS));
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            });
            try (final var ordinary = ordinary(mapper, configuration, http, port);
                    final var task = ordinary.forTask(budget)) {
                final var result = executor.submit(() -> assertThrows(IOException.class, () -> task.chat(request())));
                try {
                    assertTrue(reserving.await(2, TimeUnit.SECONDS));
                    task.close();
                } finally {
                    release.countDown();
                }
                result.get(2, TimeUnit.SECONDS);
                listener.configureBlocking(false);
                try (final var extra = listener.accept()) {
                    assertNull(extra, "A client closed before registration must never connect");
                }
                assertEquals(1, budget.reserved.get());
                assertEquals(0, budget.settled.get());
            }
        }
    }

    private ChatClient ordinary(
            final JsonMapper mapper,
            final CodingAgentConfiguration configuration,
            final ExtendedHttpClient http,
            final int port) {
        final var provider = mapper.fromString(
                ProviderConfiguration.class,
                "{\"id\":\"local\",\"model\":\"test\",\"api\":\"COMPLETIONS\",\"timeoutSeconds\":60,\"baseUrl\":\"http://127.0.0.1:"
                        + port + "/chat/completions\"}");
        final var manager = new ProviderManager(configuration, mapper) {
            @Override
            public ProviderConfiguration defaultProvider() {
                return provider;
            }

            @Override
            public List<ProviderConfiguration> providers() {
                return List.of(provider);
            }
        };
        return new ChatClient(configuration, mapper, manager, Clock.systemUTC(), http);
    }

    private ChatCompletionRequest request() {
        return new ChatCompletionRequest(
                "test", List.of(Message.user("hello")), null, null, false, null, null, null, null, null);
    }

    private static final class Budget implements TaskDispatchBudget {
        private final AtomicInteger reserved = new AtomicInteger();
        private final AtomicInteger settled = new AtomicInteger();
        private final Runnable onReserve;

        private Budget(final Runnable onReserve) {
            this.onReserve = onReserve;
        }

        @Override
        public long inputLimit() {
            return 4096;
        }

        @Override
        public int outputLimit() {
            return 7;
        }

        @Override
        public String reserve(
                final ChatCompletionRequest request, final ProviderConfiguration provider, final ApiFlavor flavor) {
            reserved.incrementAndGet();
            onReserve.run();
            return "operation";
        }

        @Override
        public void settle(final String operation, final Usage usage) {
            settled.incrementAndGet();
        }
    }
}
