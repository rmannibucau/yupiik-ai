/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieJwtConfiguration;
import io.yupiik.ia.agent.bestie.location.ViewerLocationAuthority;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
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
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;

/** Explicit owner-controlled separate viewer. It owns no run, report store or management capability. */
public final class BestieReportViewer implements AutoCloseable {
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final BestieAccessCapabilities capabilities;
    private final ReportHttpService http;
    private final BestieVaultSessions sessions;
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
        this(
                configuration,
                reports,
                mapper,
                owner,
                resources,
                clock,
                verifier,
                null,
                false,
                null,
                null,
                new BestieJwtConfiguration());
    }

    public BestieReportViewer(
            final ReportHttpService.Configuration configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock,
            final Pkcs12Vault vault,
            final boolean managementEnabled,
            final BiFunction<BestieSessionAuthority, Consumer<String>, List<Endpoint>> management) {
        this(configuration, reports, mapper, owner, resources, clock, vault, managementEnabled, management, null);
    }

    public BestieReportViewer(
            final ReportHttpService.Configuration configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock,
            final Pkcs12Vault vault,
            final boolean managementEnabled,
            final BiFunction<BestieSessionAuthority, Consumer<String>, List<Endpoint>> management,
            final Function<BestieSessionAuthority, Endpoint> managementChat) {
        this(
                configuration,
                reports,
                mapper,
                owner,
                resources,
                clock,
                vault,
                managementEnabled,
                management,
                managementChat,
                new BestieJwtConfiguration());
    }

    public BestieReportViewer(
            final ReportHttpService.Configuration configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock,
            final Pkcs12Vault vault,
            final boolean managementEnabled,
            final BiFunction<BestieSessionAuthority, Consumer<String>, List<Endpoint>> management,
            final Function<BestieSessionAuthority, Endpoint> managementChat,
            final BestieJwtConfiguration jwt) {
        this(
                configuration,
                reports,
                mapper,
                owner,
                resources,
                clock,
                vault == null ? null : vault::verifyReportUser,
                vault,
                managementEnabled,
                management,
                managementChat,
                jwt);
    }

    private BestieReportViewer(
            final ReportHttpService.Configuration configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final BestieManagement.Owner owner,
            final BestieUiResources resources,
            final Clock clock,
            final BiPredicate<String, String> verifier,
            final Pkcs12Vault vault,
            final boolean managementEnabled,
            final BiFunction<BestieSessionAuthority, Consumer<String>, List<Endpoint>> management,
            final Function<BestieSessionAuthority, Endpoint> managementChat,
            final BestieJwtConfiguration jwt) {
        Objects.requireNonNull(owner, "Trusted private-home owner required");
        if (configuration.localhostBrowser() != (verifier != null)) {
            throw new IllegalArgumentException("Daemon report viewer requires report accounts");
        }
        capabilities =
                verifier == null ? new BestieAccessCapabilities(clock, Set.of("reports.read"), false, jwt) : null;
        sessions = vault == null ? null : new BestieVaultSessions(clock, vault, managementEnabled, jwt);
        final var basic = verifier == null ? null : new BasicAccess(verifier, clock, configuration);
        final var authority =
                managementEnabled ? new BestieSessionAuthority(sessions::permits, sessions::sessionId) : null;
        final var routes = managementEnabled ? management.apply(authority, sessions::revoke) : List.<Endpoint>of();
        final var chatRoute = managementEnabled && managementChat != null ? managementChat.apply(authority) : null;
        http = new ReportHttpService(
                configuration,
                reports,
                mapper,
                verifier == null
                        ? pairingAccess(mapper, clock)
                        : sessions == null
                                ? basic
                                : new ReportHttpService.OwnerAccess() {
                                    @Override
                                    public Response reject(final Request request, final String capability) {
                                        final var header = request.header("authorization");
                                        if (header != null && header.regionMatches(true, 0, "Basic ", 0, 6)) {
                                            return basic.reject(request, capability);
                                        }
                                        return sessions.permits(header, capability)
                                                ? null
                                                : denial(401, "report-authentication-required");
                                    }

                                    @Override
                                    public Response pair(final Request request) {
                                        return denial(404, "not-found");
                                    }
                                },
                new ReportHttpService.Viewer() {
                    @Override
                    public String emptyShell() {
                        return resources.emptyShell();
                    }

                    @Override
                    public String basicShell() {
                        return resources.basicShell();
                    }

                    @Override
                    public String contentSecurityPolicy() {
                        return sessions == null ? resources.contentSecurityPolicy() : resources.appPolicy();
                    }

                    @Override
                    public boolean accountApp() {
                        return sessions != null;
                    }

                    @Override
                    public Response appRoute(final Request request) {
                        if (sessions == null) {
                            return null;
                        }
                        if (request.path().equals("/api/bestie-session")) {
                            return session(request, basic, vault, mapper);
                        }
                        if (BestieWebSecurity.REFRESH_PATH.equals(request.path())) {
                            return refresh(request, mapper);
                        }
                        if (request.path().startsWith("/api/bestie/")) {
                            if (!managementEnabled) {
                                return denial(404, "management-disabled");
                            }
                            if (chatRoute != null && BestieManagementChatEndpoints.matches(request)) {
                                return chatRoute
                                        .handle(request)
                                        .toCompletableFuture()
                                        .join();
                            }
                            if (!sessions.permits(request.header("authorization"), "manage")) {
                                return denial(401, "management-authentication-required");
                            }
                            return routes.stream()
                                    .filter(route -> route.matches(request))
                                    .findFirst()
                                    .map(route -> route.handle(request)
                                            .toCompletableFuture()
                                            .join())
                                    .orElseGet(() -> denial(404, "not-found"));
                        }
                        if (request.query() != null && !request.query().isEmpty()) {
                            return denial(400, "query-not-supported");
                        }
                        return request.path().startsWith("/api/") ? null : resources.serveApp(request);
                    }

                    @Override
                    public Response locationProof(final Request request) {
                        final var current = registration;
                        return current == null ? null : current.reply(request);
                    }
                });
    }

    private Response session(
            final Request request, final BasicAccess basic, final Pkcs12Vault vault, final JsonMapper mapper) {
        if (request.query() != null && !request.query().isEmpty()) {
            return denial(400, "query-not-supported");
        }
        final var authorization = request.header("authorization");
        return switch (request.method()) {
            case "POST" -> {
                final var checked = basic.check(authorization, vault::authenticateReportUser);
                yield checked.rejection() != null
                        ? checked.rejection()
                        : sessionResponse(mapper, sessions.issue(checked.identity()));
            }
            case "GET" -> {
                final var identity = sessions.current(authorization);
                yield identity == null
                        ? denial(401, "report-authentication-required")
                        : sessionResponse(mapper, java.util.Map.of("management", sessions.canManage(identity)));
            }
            case "DELETE" -> {
                sessions.revoke(authorization);
                yield sessionResponse(mapper, java.util.Map.of("status", "revoked"));
            }
            default -> denial(405, "method-not-allowed");
        };
    }

    private Response refresh(final Request request, final JsonMapper mapper) {
        if (request.query() != null && !request.query().isEmpty()) {
            return denial(400, "query-not-supported");
        }
        final var authorization = request.header("authorization");
        return switch (request.method()) {
            case "POST" -> {
                final var issued = sessions.refresh(authorization);
                yield issued == null ? denial(401, "invalid-or-expired-refresh") : sessionResponse(mapper, issued);
            }
            case "DELETE" ->
                sessions.revokeRefresh(authorization)
                        ? sessionResponse(mapper, java.util.Map.of("status", "revoked"))
                        : denial(401, "invalid-or-expired-refresh");
            default -> denial(405, "method-not-allowed");
        };
    }

    private Response sessionResponse(
            final JsonMapper mapper, final BestieJwtSessions.Issued<Pkcs12Vault.ReportIdentity> issued) {
        return sessionResponse(
                mapper,
                java.util.Map.of(
                        "token", issued.access(),
                        "management", sessions.canManage(issued.identity()),
                        "refreshToken", issued.refresh()));
    }

    private Response sessionResponse(final JsonMapper mapper, final java.util.Map<String, ?> body) {
        return Response.of()
                .status(200)
                .header("Content-Type", "application/json")
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(mapper.toString(body))
                .build();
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
                if (sessions != null) {
                    sessions.clear();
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
        private final int maxFailedAuthChecksPerMinute;
        private final Semaphore verificationSlots;
        private long window;
        private int failures;

        private BasicAccess(
                final BiPredicate<String, String> verifier,
                final Clock clock,
                final ReportHttpService.Configuration configuration) {
            this.verifier = verifier;
            this.clock = clock;
            maxFailedAuthChecksPerMinute = configuration.maxFailedAuthChecksPerMinute();
            verificationSlots = new Semaphore(configuration.maxConcurrentAuthChecks());
            window = Math.floorDiv(clock.millis(), 60000);
        }

        private synchronized boolean limited(final boolean failed) {
            final var now = Math.floorDiv(clock.millis(), 60000);
            if (now > window) {
                window = now;
                failures = 0;
            }
            if (failed && failures < maxFailedAuthChecksPerMinute) {
                failures++;
            }
            return failures >= maxFailedAuthChecksPerMinute;
        }

        @Override
        public Response reject(final Request request, final String capability) {
            return !"reports.read".equals(capability)
                    ? denial(401, "report-authentication-required")
                    : check(
                                    request.header("authorization"),
                                    (name, password) -> verifier.test(name, password) ? Boolean.TRUE : null)
                            .rejection();
        }

        private record Check<T>(T identity, Response rejection) {}

        private <T> Check<T> check(final String header, final BiFunction<String, String, T> authenticate) {
            if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
                return new Check<>(null, denial(401, "report-authentication-required"));
            }
            if (limited(false) || !verificationSlots.tryAcquire()) {
                return new Check<>(null, denial(429, "report-authentication-rate-limited"));
            }
            try {
                final var identity = verify(header, authenticate);
                if (identity != null) {
                    return new Check<>(identity, null);
                }
                limited(true);
                return new Check<>(null, denial(401, "report-authentication-required"));
            } finally {
                verificationSlots.release();
            }
        }

        private <T> T verify(final String header, final BiFunction<String, String, T> authenticate) {
            // 1024 UTF-16 password units, up to three UTF-8 bytes per unit, plus username and Base64 overhead.
            if (header.length() > 4352) {
                return null;
            }
            final byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(header.substring(6));
            } catch (final IllegalArgumentException malformed) {
                return null;
            }
            try {
                final var value = StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(bytes))
                        .toString();
                final var separator = value.indexOf(':');
                return separator > 0
                        ? authenticate.apply(value.substring(0, separator), value.substring(separator + 1))
                        : null;
            } catch (final CharacterCodingException malformed) {
                return null;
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
