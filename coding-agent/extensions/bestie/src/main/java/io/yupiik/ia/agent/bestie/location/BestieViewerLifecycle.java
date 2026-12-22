/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.bootstrap.BestieVaultService;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieManagementEndpoints;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieForegroundEndpoints;
import io.yupiik.ia.agent.bestie.web.BestieManagementChatEndpoints;
import io.yupiik.ia.agent.bestie.web.BestieReportViewer;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** Shared, lazy viewer ownership; construction never unlocks the vault or opens a listener. */
@ApplicationScoped
public class BestieViewerLifecycle implements AutoCloseable {
    private final BestieConfigurationService configuration;
    private final ReportService reports;
    private final JsonMapper mapper;
    private final BestieManagement.Owner owner;
    private final BestieUiResources resources;
    private final Clock clock;
    private final ViewerLocationAuthority locations;
    private final BestieVaultService vaults;
    private final RuntimeContainer container;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private BestieReportViewer viewer;
    private boolean started;
    private boolean closed;

    public BestieViewerLifecycle(
            final BestieConfigurationService configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock,
            final ViewerLocationAuthority locations,
            final BestieVaultService vaults,
            final RuntimeContainer container) {
        this.configuration = configuration;
        this.reports = reports;
        this.mapper = mapper;
        this.owner = owner;
        this.resources = resources;
        this.clock = clock;
        this.locations = locations;
        this.vaults = vaults;
        this.container = container;
    }

    /** Called only by the explicit daemon command, after controller ownership is acquired. */
    public void startDaemon() {
        start(null, true);
    }

    /** The standalone command retains its exact management origin and single-use pairing flow. */
    public void startStandalone(final String managementOrigin) {
        start(exactManagementOrigin(managementOrigin), false);
    }

    private void start(final String managementOrigin, final boolean daemon) {
        lifecycle.lock();
        try {
            if (closed || started) {
                throw new IllegalStateException("Report viewer already started or closed");
            }
            started = true;
            try {
                final var resolved = configuration.resolve();
                final var settings = resolved.settings().reports();
                final var http = settings == null ? null : settings.http();
                if (http == null || !Boolean.TRUE.equals(http.enabled())) {
                    if (daemon) {
                        return;
                    }
                    throw new IllegalStateException(
                            "Report HTTP is disabled; explicit owner configuration is required");
                }
                // Fail startup if the daemon's configured unattended unlock backend is unavailable.
                // Standalone pairing remains independent of vault availability.
                final var vault = daemon ? vaults.vault() : null;
                if (vault != null) {
                    vault.unlock().toCompletableFuture().join();
                    if (!vault.isUnlocked()) {
                        throw new SecurityException("Report viewer vault is locked");
                    }
                }
                viewer = new BestieReportViewer(
                        new ReportHttpService.Configuration(
                                true,
                                http.host() == null ? "127.0.0.1" : "[::1]".equals(http.host()) ? "::1" : http.host(),
                                http.port() == null ? 6062 : http.port(),
                                null,
                                managementOrigin,
                                daemon,
                                http.maxFailedAuthChecksPerMinute() == null
                                        ? ReportHttpService.Configuration.DEFAULT_MAX_FAILED_AUTH_CHECKS_PER_MINUTE
                                        : http.maxFailedAuthChecksPerMinute(),
                                http.maxConcurrentAuthChecks() == null
                                        ? ReportHttpService.Configuration.DEFAULT_MAX_CONCURRENT_AUTH_CHECKS
                                        : http.maxConcurrentAuthChecks()),
                        reports,
                        mapper,
                        owner,
                        resources,
                        clock,
                        vault,
                        daemon && Boolean.TRUE.equals(http.managementEnabled()),
                        (permits, revoke) -> {
                            try (final var foreground = container.lookup(BestieForegroundEndpoints.class);
                                    final var management = container.lookup(BestieManagement.class)) {
                                final var routes = new ArrayList<Endpoint>();
                                routes.add(foreground.instance().forListener(permits));
                                routes.addAll(new BestieManagementEndpoints(
                                                management.instance(),
                                                owner,
                                                mapper,
                                                () -> configuration,
                                                permits,
                                                revoke,
                                                () -> {
                                                    try (final var profile =
                                                            container.lookup(BestieProductProfile.class)) {
                                                        return profile.instance()
                                                                .home();
                                                    }
                                                })
                                        .endpoints());
                                return List.copyOf(routes);
                            }
                        },
                        permits -> {
                            try (final var management = container.lookup(BestieManagement.class)) {
                                return BestieManagementChatEndpoints.forListener(
                                        mapper,
                                        permits,
                                        configuration,
                                        container,
                                        management.instance(),
                                        owner,
                                        reports,
                                        locations::location);
                            }
                        },
                        resolved.jwt());
                viewer.start(locations);
            } catch (final RuntimeException failure) {
                close();
                throw failure;
            }
        } finally {
            lifecycle.unlock();
        }
    }

    /** Literal, verified discovery is not replaced with the browser's localhost alias. */
    public ReportHttpService.Location location(final String reportId) {
        return locations.location(reportId);
    }

    public URI origin() {
        lifecycle.lock();
        try {
            requireViewer();
            return URI.create(viewer.location("probe").viewerUrl()).resolve("/");
        } finally {
            lifecycle.unlock();
        }
    }

    public String createPairing() {
        lifecycle.lock();
        try {
            requireViewer();
            return viewer.createPairing();
        } finally {
            lifecycle.unlock();
        }
    }

    private void requireViewer() {
        if (closed || viewer == null) {
            throw new IllegalStateException("Report viewer is not ready");
        }
    }

    @Override
    @Destroy
    public void close() {
        lifecycle.lock();
        try {
            closed = true;
            if (viewer != null) {
                viewer.close();
                viewer = null;
            }
        } finally {
            lifecycle.unlock();
        }
    }

    private static String exactManagementOrigin(final String value) {
        if (value == null) {
            throw new IllegalArgumentException("Exact loopback management origin is required");
        }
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
}
