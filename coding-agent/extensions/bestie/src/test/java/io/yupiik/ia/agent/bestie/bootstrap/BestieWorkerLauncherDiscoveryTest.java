/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.event.EventSender;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the discovered generated bean, never a manually constructed launcher or binding. */
class BestieWorkerLauncherDiscoveryTest {
    @TempDir
    private Path root;

    @AutoClose
    private ArtifactTestSupport artifacts;

    @BeforeEach
    void artifacts() {
        artifacts = new ArtifactTestSupport(root);
    }

    @Test
    void lookupAndContainerCloseDoNotConstructLauncherDependencies() {
        final var emitters = new AtomicInteger();
        final var profiles = new AtomicInteger();
        final var commandReads = new AtomicInteger();
        try (final var container = container(emitters, profiles, commandReads);
                final var workers = container.lookup(WorkerLauncher.class);
                final var allWorkers = container.lookups(WorkerLauncher.class)) {
            assertEquals(1, allWorkers.instance().size(), "No producer alias or duplicate launcher bean");
            assertSame(workers.instance(), allWorkers.instance().getFirst());
            assertNotEquals(WorkerLauncher.class, workers.instance().getClass(), "Must use Fusion's lazy subclass");
            assertEquals(WorkerLauncher.class, workers.instance().getClass().getSuperclass());
            assertEquals(0, emitters.get(), "Lookup must not construct the injected EventSender");
            assertEquals(0, profiles.get(), "Lookup must not construct the injected profile");
            assertEquals(0, commandReads.get());
            assertFalse(Files.exists(root.resolve("bestie/control")));
        }
        assertEquals(0, emitters.get(), "Closing an unused lazy bean must not initialize it");
        assertEquals(0, profiles.get());
        assertEquals(0, commandReads.get());
        assertFalse(Files.exists(root.resolve("bestie/control")));
    }

    @Test
    void firstMethodConstructsOneRealLauncherButDoesNotStartControlOrResolveCommand() {
        final var emitters = new AtomicInteger();
        final var profiles = new AtomicInteger();
        final var commandReads = new AtomicInteger();
        try (final var container = container(emitters, profiles, commandReads);
                final var workers = container.lookup(WorkerLauncher.class)) {
            assertEquals(0, emitters.get());
            assertEquals(root.resolve("bestie"), workers.instance().home());
            assertEquals(1, emitters.get());
            assertEquals(1, profiles.get());
            assertEquals(workers.instance().boot(), workers.instance().boot());
            assertEquals(1, emitters.get(), "The same application-scoped instance is reused");
            assertEquals(0, commandReads.get(), "Worker argv must still be resolved only at explicit launch");
            assertFalse(Files.exists(root.resolve("bestie/control")));
        }
        assertEquals(1, emitters.get());
        assertEquals(0, commandReads.get());
        assertFalse(Files.exists(root.resolve("bestie/control")));
    }

    @Test
    void containerClosesAnInitializedLauncher() {
        final var emitters = new AtomicInteger();
        final var profiles = new AtomicInteger();
        final var commandReads = new AtomicInteger();
        final WorkerLauncher initialized;
        try (final var container = container(emitters, profiles, commandReads);
                final var workers = container.lookup(WorkerLauncher.class)) {
            initialized = workers.instance();
            assertEquals(root.resolve("bestie"), initialized.home());
        }
        // The real instance must have been closed without ever binding a socket.
        assertEquals(
                "Worker launcher closed",
                assertThrows(IllegalStateException.class, () -> initialized.start(request -> null))
                        .getMessage());
        assertEquals(1, emitters.get());
        assertEquals(0, commandReads.get());
        assertFalse(Files.exists(root.resolve("bestie/control")));
    }

    private RuntimeContainer container(
            final AtomicInteger emitters, final AtomicInteger profiles, final AtomicInteger commandReads) {
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class,
                        DiagnosticService.class,
                        () -> new DiagnosticService(
                                artifacts.journal(),
                                artifacts.mapper(),
                                artifacts.clock(),
                                artifacts.scanner(),
                                Duration.ofDays(1),
                                8192,
                                16384)))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, BestieProductProfile.class, () -> {
                    profiles.incrementAndGet();
                    return new BestieProductProfile(
                            root,
                            root.resolve("configuration.json"),
                            root.resolve("bestie"),
                            root.resolve("bestie/configuration.json"));
                }))
                .register(
                        new ProvidedInstanceBean<>(DefaultScoped.class, EventSender.class, () -> {
                            emitters.incrementAndGet();
                            return TestBestieEmitter.DISCARD;
                        }) {
                            @Override
                            public int priority() {
                                return 2000;
                            }
                        })
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Configuration.class, () -> key -> {
                    if ("yca.bestie.vault.credentialFile".equals(key)) {
                        commandReads.incrementAndGet();
                        throw new AssertionError("Inspection must not resolve worker credentials or argv");
                    }
                    return Optional.empty();
                }))
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> bean.type() == WorkerLauncher.class
                                || bean.type() == JsonMapper.class
                                || bean.type()
                                        .getTypeName()
                                        .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                || bean instanceof ProvidedInstanceBean<?>;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start();
    }
}
