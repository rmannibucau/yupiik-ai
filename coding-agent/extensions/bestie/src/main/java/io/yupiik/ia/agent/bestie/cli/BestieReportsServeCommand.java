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
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.location.ViewerLocationAuthority;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieReportViewer;
import io.yupiik.ia.agent.core.io.Stdout;
import java.net.URI;
import java.time.Clock;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;

/** Explicit local owner action; stored HTTP enablement alone never creates this listener. */
@DefaultScoped
@Command(
        name = {"bestie", "reports", "serve"},
        description = "Explicitly serve private static reports on their separately paired loopback origin.")
public class BestieReportsServeCommand implements Runnable, AutoCloseable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieConfigurationService configuration;
    private final ReportService reports;
    private final JsonMapper mapper;
    private final BestieManagement.Owner owner;
    private final BestieUiResources resources;
    private final Clock clock;
    private final ViewerLocationAuthority locations;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private BestieReportViewer viewer;
    private boolean closed;

    public BestieReportsServeCommand(
            final Conf options,
            final BestieConfigurationService configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock,
            final ViewerLocationAuthority locations,
            final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.configuration = configuration;
        this.reports = reports;
        this.mapper = mapper;
        this.owner = owner;
        this.resources = resources;
        this.clock = clock;
        this.locations = locations;
    }

    @Override
    public void run() {
        final var hook = new Thread(this::close, "bestie-report-viewer-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            lifecycle.lock();
            try {
                if (closed || viewer != null) {
                    throw new IllegalStateException("Report viewer command already started or closed");
                }
                final var origin = managementOrigin(options.managementOrigin());
                final var settings = configuration.resolve().settings().reports();
                final var http = settings == null ? null : settings.http();
                if (http == null || !Boolean.TRUE.equals(http.enabled())) {
                    throw new IllegalStateException(
                            "Report HTTP is disabled; explicit owner configuration is required");
                }
                viewer = new BestieReportViewer(
                        new ReportHttpService.Configuration(
                                true,
                                http.host() == null ? "127.0.0.1" : http.host(),
                                http.port() == null ? 6062 : http.port(),
                                null,
                                origin),
                        reports,
                        mapper,
                        owner,
                        resources,
                        clock);
                viewer.start(locations);
                final var serving =
                        URI.create(viewer.location("probe").viewerUrl()).resolve("/");
                stdout.stream().println("Bestie report viewer listening on " + serving);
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
                if (viewer != null) {
                    viewer.close();
                }
            } finally {
                stopped.countDown();
            }
        } finally {
            lifecycle.unlock();
        }
    }

    private String managementOrigin(final String value) {
        final var origin = URI.create(value);
        if (!"http".equals(origin.getScheme())
                || !Set.of("127.0.0.1", "::1", "[::1]").contains(origin.getHost())
                || origin.getPort() < 1
                || origin.getPort() > 65535
                || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null
                || origin.getRawFragment() != null
                || !origin.getRawPath().isEmpty()) {
            throw new IllegalArgumentException("Exact loopback management origin, without a path, is required");
        }
        return origin.toString();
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
