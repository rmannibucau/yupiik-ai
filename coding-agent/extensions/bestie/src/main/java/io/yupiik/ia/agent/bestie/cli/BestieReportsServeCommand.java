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
import io.yupiik.ia.agent.bestie.location.BestieViewerLifecycle;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;

/** Explicit standalone viewer, sharing startup and shutdown with the daemon. */
@DefaultScoped
@Command(
        name = {"bestie", "reports", "serve"},
        description = "Explicitly serve private static reports on their separately paired loopback origin.")
public class BestieReportsServeCommand implements Runnable, AutoCloseable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieViewerLifecycle viewer;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private boolean started;
    private boolean closed;

    public BestieReportsServeCommand(final Conf options, final BestieViewerLifecycle viewer, final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.viewer = viewer;
    }

    @Override
    public void run() {
        final var hook = new Thread(this::close, "bestie-report-viewer-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            lifecycle.lock();
            try {
                if (closed || started) {
                    throw new IllegalStateException("Report viewer command already started or closed");
                }
                started = true;
                viewer.startStandalone(options.managementOrigin());
                stdout.stream().println("Bestie report viewer listening on " + viewer.origin());
                stdout.stream()
                        .println("Single-use viewer pairing credential (valid for five minutes): "
                                + viewer.createPairing());
            } finally {
                lifecycle.unlock();
            }
            stopped.await();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            close();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (final IllegalStateException ignored) {
                // JVM already shutting down.
            }
        }
    }

    @Override
    public void close() {
        lifecycle.lock();
        try {
            closed = true;
            try {
                viewer.close();
            } finally {
                stopped.countDown();
            }
        } finally {
            lifecycle.unlock();
        }
    }

    @RootConfiguration("bestie.reports.serve")
    public record Conf(
            @Property(
                    required = true,
                    documentation =
                            "Actual loopback management origin, for example http://127.0.0.1:6061; never an authority"
                                    + " credential.")
            String managementOrigin) {}
}
