/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.location.BestieViewerLifecycle;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/** One explicit foreground controller owner; systemd is optional and is never contacted here. */
@DefaultScoped
@Command(
        name = {"bestie", "serve"},
        description = "Run the authorized Bestie coordinator until stopped; can dispatch paid tasks.")
public class BestieServeCommand implements Runnable, AutoCloseable {
    private final Conf options;
    private final BestieController controller;
    private final BestieViewerLifecycle viewer;
    private final BestieServeWake wake;
    private final Clock clock;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    public BestieServeCommand(
            final Conf options,
            final BestieController controller,
            final BestieManagement.Owner owner,
            final BestieViewerLifecycle viewer,
            final BestieProductProfile profile,
            final BestieJournal storage,
            final Clock clock) {
        this.options = Objects.requireNonNull(options);
        this.controller = Objects.requireNonNull(controller);
        this.viewer = Objects.requireNonNull(viewer);
        this.clock = Objects.requireNonNull(clock);
        Objects.requireNonNull(owner); // creation validates private-home local owner authority
        final var journal = profile.home().resolve("state/journal");
        this.wake = new BestieServeWake(
                List.of(
                        profile.baseConfiguration(),
                        profile.overlay(),
                        profile.home().resolve(".configuration-pair.intent"),
                        journal.resolve("checkpoint.pending"),
                        journal.resolve("restore.pending"),
                        journal.resolve("journal.bin"),
                        journal.resolve("blobs")),
                storage::snapshot);
        if (options.intervalMillis() < 100 || options.intervalMillis() > 60000) {
            throw new IllegalArgumentException("Controller interval must be between 100 and 60000 milliseconds");
        }
    }

    @Override
    public void run() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            throw new IllegalStateException("Bestie serve already started or closed");
        }
        final var hook = new Thread(this::close, "bestie-controller-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            lifecycle.lock();
            try {
                if (closed.get()) {
                    throw new IllegalStateException("Bestie serve is closed");
                }
                controller.startServing();
                viewer.startDaemon();
            } finally {
                lifecycle.unlock();
            }
            while (!closed.get()) {
                final var now = clock.instant();
                wake.poll(now, System.nanoTime(), (changed, fallback) -> controller.daemonTick(now, changed, fallback));
                if (stopped.await(options.intervalMillis(), TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            close();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (final IllegalStateException ignored) {
                // JVM shutdown already owns the hook.
            }
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            controller.beginClose();
            stopped.countDown();
            lifecycle.lock();
            try {
                try {
                    viewer.close();
                } finally {
                    controller.close();
                }
            } finally {
                lifecycle.unlock();
            }
        }
    }

    @RootConfiguration("bestie.serve")
    public record Conf(
            @Property(defaultValue = "1000", documentation = "Bounded controller wake-probe interval in milliseconds.")
            long intervalMillis) {}
}
