/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.location.ViewerLocationAuthority;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** Explicit owner-controlled separate viewer. It owns no run, report store or management capability. */
public final class BestieReportViewer implements AutoCloseable {
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final BestieAccessCapabilities capabilities;
    private final ReportHttpService http;
    private volatile ViewerLocationAuthority.Registration registration;
    private boolean closed;

    public BestieReportViewer(
            final ReportHttpService.Configuration configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock) {
        Objects.requireNonNull(owner, "Trusted private-home owner required");
        capabilities = new BestieAccessCapabilities(clock, Set.of("reports.read"));
        final var pairing = new BestieWebSecurity(capabilities, List.of(), mapper);
        http = new ReportHttpService(
                configuration,
                reports,
                mapper,
                new ReportHttpService.OwnerAccess() {
                    private final ReentrantLock attemptsLock = new ReentrantLock();
                    private long observedBucket = Math.floorDiv(clock.millis(), 60000);
                    private int attempts;

                    @Override
                    public Response reject(final Request request, final String capability) {
                        return "reports.read".equals(capability)
                                        && capabilities.permits(request.header("authorization"), capability)
                                ? null
                                : denial(401, "owner-authentication-required");
                    }

                    @Override
                    public Response pair(final Request request) {
                        final var rejection = pairing.reject(request);
                        if (rejection != null) {
                            return rejection;
                        }
                        attemptsLock.lock();
                        try {
                            final var bucket = Math.floorDiv(clock.millis(), 60000);
                            if (bucket > observedBucket) {
                                observedBucket = bucket;
                                attempts = 0;
                            }
                            if (++attempts > 32) {
                                attempts = 33;
                                return denial(429, "pairing-rate-limited");
                            }
                        } finally {
                            attemptsLock.unlock();
                        }
                        try {
                            return pairing.endpoints()
                                    .getFirst()
                                    .handle(request)
                                    .toCompletableFuture()
                                    .join();
                        } catch (final RuntimeException unavailable) {
                            return denial(503, "pairing-unavailable");
                        }
                    }
                },
                new ReportHttpService.Viewer() {
                    @Override
                    public String emptyShell() {
                        return resources.emptyShell();
                    }

                    @Override
                    public String contentSecurityPolicy() {
                        return resources.contentSecurityPolicy();
                    }

                    @Override
                    public Response locationProof(final Request request) {
                        final var current = registration;
                        return current == null ? null : current.reply(request);
                    }
                });
    }

    /** Configuration alone does not call this method. Failed/closed instances cannot restart. */
    public void start() {
        startInternal(null);
    }

    /** Explicit standalone lifecycle with private-home cross-process location publication. */
    public void start(final ViewerLocationAuthority locations) {
        startInternal(Objects.requireNonNull(locations));
    }

    private void startInternal(final ViewerLocationAuthority locations) {
        lifecycle.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Report viewer is closed");
            }
            try {
                http.start();
                if (!http.ready()) {
                    throw new IllegalStateException("Report HTTP must be explicitly enabled before viewer startup");
                }
                if (locations != null && registration == null) {
                    final var actual = URI.create(http.location("probe").viewerUrl());
                    registration = locations.publish(URI.create(actual.getScheme() + "://" + actual.getRawAuthority()));
                }
            } catch (final RuntimeException failure) {
                close();
                throw failure;
            }
        } finally {
            lifecycle.unlock();
        }
    }

    /** Deliberate local terminal control output only, never a report URL, query or persisted receipt. */
    public String createPairing() {
        lifecycle.lock();
        try {
            if (closed || !http.ready()) {
                throw new IllegalStateException("Report viewer is not ready");
            }
            return capabilities.createPairing();
        } finally {
            lifecycle.unlock();
        }
    }

    public ReportHttpService.Location location(final String reportId) {
        return http.location(reportId);
    }

    @Override
    public void close() {
        lifecycle.lock();
        try {
            closed = true;
            try {
                final var current = registration;
                registration = null;
                if (current != null) {
                    current.close();
                }
                http.close();
            } finally {
                capabilities.close();
            }
        } finally {
            lifecycle.unlock();
        }
    }

    private static Response denial(final int status, final String code) {
        return Response.of()
                .status(status)
                .header("Cache-Control", "no-store")
                .header("Content-Type", "application/json")
                .body("{\"error\":\"" + code + "\"}")
                .build();
    }
}
