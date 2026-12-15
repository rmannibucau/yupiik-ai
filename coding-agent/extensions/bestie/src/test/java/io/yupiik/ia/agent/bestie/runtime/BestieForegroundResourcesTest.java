/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The exchange extension point needs no session graph or generated container to own its transport. */
class BestieForegroundResourcesTest {
    @Test
    void childReferenceSpellingCannotSelectAnotherProviderOrAnImplicitDefault() {
        assertEquals("m", BestieForegroundRoutes.literalModel(new ChatSettings("p", "$p/m", null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundRoutes.literalModel(new ChatSettings("p", "$other/m", null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundRoutes.literalModel(new ChatSettings(null, "$p/m", null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundRoutes.literalModel(new ChatSettings("p", "$p/", null, null)));
    }

    @Test
    void privateExchangeDelegatesToManagedFactoryAndOwnsOnlyItsDerivedClientAndTransport() {
        final var borrowed = new AtomicReference<HttpClient>();
        final var derivedClosed = new AtomicBoolean();
        final var sourceClosed = new AtomicBoolean();
        final var derived = new ChatClient() {
            @Override
            public void close() {
                assertFalse(borrowed.get().isTerminated(), "Derived client borrows the live transport");
                derivedClosed.set(true);
                super.close();
            }
        };
        try (final var source = new ChatClient() {
            @Override
            public ChatClient forForegroundClient(final ExtendedHttpClient transport) {
                assertTrue(borrowed.compareAndSet(null, transport.delegate()));
                return derived;
            }

            @Override
            public void close() {
                sourceClosed.set(true);
                super.close();
            }
        }) {
            final var resources = new BestieForegroundResources(source, null, null, null, null, null, null);
            final var exchange = resources.openExchange();
            try (exchange) {
                assertSame(derived, exchange.client());
                assertFalse(exchange.terminated());
                final var transport = borrowed.get();
                assertEquals(HttpClient.Redirect.NEVER, transport.followRedirects());
                assertEquals(
                        List.of(Proxy.NO_PROXY),
                        transport.proxy().orElseThrow().select(URI.create("https://example.com")));
                assertTrue(transport.cookieHandler().isEmpty());
                assertTrue(transport.authenticator().isEmpty());
            }
            assertTrue(derivedClosed.get());
            assertTrue(exchange.terminated());
            assertTrue(borrowed.get().isTerminated());
            assertFalse(sourceClosed.get(), "The managed application client remains borrowed");
        }
    }

    @Test
    void privateFactoryFailureDrainsTransportAndPreservesInterruption() {
        final var borrowed = new AtomicReference<HttpClient>();
        final var failure = new IllegalStateException("factory failed");
        try (final var source = new ChatClient() {
            @Override
            public ChatClient forForegroundClient(final ExtendedHttpClient transport) {
                borrowed.set(transport.delegate());
                throw failure;
            }
        }) {
            final var resources = new BestieForegroundResources(source, null, null, null, null, null, null);
            Thread.currentThread().interrupt();
            try {
                assertSame(failure, assertThrows(IllegalStateException.class, resources::openExchange));
                assertTrue(Thread.currentThread().isInterrupted());
                assertTrue(borrowed.get().isTerminated(), "A failed factory cannot leave untracked transport debt");
            } finally {
                Thread.interrupted();
            }
        }
    }
}
