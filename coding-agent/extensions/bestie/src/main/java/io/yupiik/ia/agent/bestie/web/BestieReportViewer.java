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
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;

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
        this(configuration, reports, mapper, owner, resources, clock, null);
    }

    public BestieReportViewer(
            final ReportHttpService.Configuration configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock,
            final BiPredicate<String, String> verifier) {
        Objects.requireNonNull(owner, "Trusted private-home owner required");
        if (configuration.localhostBrowser() != (verifier != null)) {
            throw new IllegalArgumentException("Daemon report viewer requires report accounts");
        }
        capabilities = verifier == null ? new BestieAccessCapabilities(clock, Set.of("reports.read")) : null;
        http = new ReportHttpService(
                configuration,
                reports,
                mapper,
                verifier == null ? pairingAccess(mapper, clock) : new BasicAccess(verifier, clock),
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

    private ReportHttpService.OwnerAccess pairingAccess(final JsonMapper mapper, final Clock clock) {
        final var pairing = new BestieWebSecurity(capabilities, List.of(), mapper);
        return new ReportHttpService.OwnerAccess() {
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
        };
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
                    registration = locations.publish(http.probeOrigin(), capabilities == null);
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
            if (closed || !http.ready() || capabilities == null) {
                throw new IllegalStateException("Report viewer pairing is not available");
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
                if (capabilities != null) {
                    capabilities.close();
                }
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

    private static final class BasicAccess implements ReportHttpService.OwnerAccess {
        private final BiPredicate<String, String> verifier;
        private final Clock clock;
        private final Semaphore verificationSlots = new Semaphore(2);
        private long window;
        private int failures;

        private BasicAccess(final BiPredicate<String, String> verifier, final Clock clock) {
            this.verifier = verifier;
            this.clock = clock;
            window = Math.floorDiv(clock.millis(), 60000);
        }

        private synchronized boolean limited(final boolean failed) {
            final var now = Math.floorDiv(clock.millis(), 60000);
            if (now > window) {
                window = now;
                failures = 0;
            }
            if (failed && failures < 16) {
                failures++;
            }
            return failures >= 16;
        }

        @Override
        public Response reject(final Request request, final String capability) {
            final var header = request.header("authorization");
            if (!"reports.read".equals(capability)
                    || header == null
                    || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
                return denial(401, "report-authentication-required");
            }
            if (limited(false) || !verificationSlots.tryAcquire()) {
                return denial(429, "report-authentication-rate-limited");
            }
            try {
                if (verify(header)) {
                    return null;
                }
                limited(true);
                return denial(401, "report-authentication-required");
            } finally {
                verificationSlots.release();
            }
        }

        private boolean verify(final String header) {
            // 1024 UTF-16 password units, up to three UTF-8 bytes per unit, plus username and Base64 overhead.
            if (header.length() > 4352) {
                return false;
            }
            final byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(header.substring(6));
            } catch (final IllegalArgumentException malformed) {
                return false;
            }
            try {
                final var value = StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(bytes))
                        .toString();
                final var separator = value.indexOf(':');
                return separator > 0 && verifier.test(value.substring(0, separator), value.substring(separator + 1));
            } catch (final CharacterCodingException malformed) {
                return false;
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }

        @Override
        public Response pair(final Request request) {
            return denial(404, "not-found");
        }
    }
}
