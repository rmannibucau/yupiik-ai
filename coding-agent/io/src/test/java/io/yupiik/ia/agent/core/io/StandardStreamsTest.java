/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class StandardStreamsTest {
    @Test
    void defaultBoundaryBorrowsTheProcessStreams() {
        final var producer = new StandardStreamsProducer();
        assertSame(System.out, producer.stdout().stream());
        assertSame(System.err, producer.stderr().stream());
        assertThrows(NullPointerException.class, () -> new Stdout(null));
        assertThrows(NullPointerException.class, () -> new Stderr(null));
    }

    @Test
    void independentContainersOverrideDefaultsWithoutReplacingGlobalStreamsOrClosingBorrowedOutputs() throws Exception {
        final var globalOut = System.out;
        final var globalErr = System.err;
        final var first = new ByteArrayOutputStream();
        final var second = new ByteArrayOutputStream();
        try (final var out = new TrackingStream(first);
                final var err = new TrackingStream(second);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try (final var one = container(new Stdout(out), new Stderr(err));
                    final var two = container(new Stdout(err), new Stderr(out));
                    final var oneOut = one.lookup(Stdout.class);
                    final var oneErr = one.lookup(Stderr.class);
                    final var twoOut = two.lookup(Stdout.class);
                    final var twoErr = two.lookup(Stderr.class)) {
                assertSame(out, oneOut.instance().stream());
                assertSame(err, twoOut.instance().stream());
                final var a = executor.submit(() -> oneOut.instance().stream().print("one-out;"));
                final var b = executor.submit(() -> twoOut.instance().stream().print("two-out;"));
                a.get();
                b.get();
                oneErr.instance().stream().print("one-err;");
                twoErr.instance().stream().print("two-err;");
            }
            assertFalse(out.closed);
            assertFalse(err.closed);
            assertEquals("one-out;two-err;", first.toString(StandardCharsets.UTF_8));
            assertEquals("two-out;one-err;", second.toString(StandardCharsets.UTF_8));
            assertSame(globalOut, System.out);
            assertSame(globalErr, System.err);
        }
    }

    private RuntimeContainer container(final Stdout out, final Stderr err) {
        return ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (container, bean) -> bean.type() == Stdout.class
                                || bean.type() == Stderr.class
                                || bean.type() == StandardStreamsProducer.class;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (container, listener) -> false;
                    }
                })
                .register(new ProvidedInstanceBean<>(ApplicationScoped.class, Stdout.class, () -> out))
                .register(new ProvidedInstanceBean<>(ApplicationScoped.class, Stderr.class, () -> err))
                .start();
    }

    private static final class TrackingStream extends PrintStream {
        private boolean closed;

        private TrackingStream(final ByteArrayOutputStream output) {
            super(output, true, StandardCharsets.UTF_8);
        }

        @Override
        public void close() {
            closed = true;
            super.close();
        }
    }
}
