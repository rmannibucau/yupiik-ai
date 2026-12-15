/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Controller-owned, opt-in isolated listener using the shared Fusion HTTP stack. No launcher/loop.
 * Authentication is scoped to this viewer: browser Basic for the daemon, explicit pairing for
 * standalone use. Neither mode accepts management credentials.
 */
public final class ReportHttpService implements AutoCloseable {
    private final Configuration configuration;
    private final ReportService reports;
    private final JsonMapper mapper;
    private final OwnerAccess access;
    private final Viewer viewer;
    private final ReentrantLock lock = new ReentrantLock();
    private JreHttpServer server;
    private volatile URI readyOrigin;

    public ReportHttpService(
            final Configuration configuration,
            final ReportService reports,
            final JsonMapper mapper,
            final OwnerAccess access,
            final Viewer viewer) {
        this.configuration = Objects.requireNonNull(configuration);
        this.reports = Objects.requireNonNull(reports);
        this.mapper = Objects.requireNonNull(mapper);
        this.access = Objects.requireNonNull(access);
        this.viewer = Objects.requireNonNull(viewer);
        validate(configuration);
    }

    /** Disabled configuration never binds. Conflicts propagate to the controller. */
    public void start() {
        lock.lock();
        try {
            if (!configuration.enabled() || server != null) {
                return;
            }
            reports.recover();
            final var listener = new JreHttpServer(
                    new JreHttpServerConfiguration(configuration.host(), configuration.port(), true),
                    List.of(new Handler()));
            try {
                listener.start();
                final var actual =
                        origin(configuration.localhostBrowser() ? "localhost" : configuration.host(), listener.port());
                if (configuration.managementOrigin() != null
                        && effectivePort(URI.create(configuration.managementOrigin())) == listener.port()) {
                    throw new IllegalArgumentException(
                            "Effective report listener must remain separate from management");
                }
                if (configuration.advertisedBase() != null
                        && !configuration.advertisedBase().equals(actual.toString())
                        && !configuration
                                .advertisedBase()
                                .equals(origin(configuration.host(), listener.port())
                                        .toString())) {
                    throw new IllegalArgumentException(
                            "Advertised report URL differs from the effective listener origin");
                }
                server = listener;
                readyOrigin = actual;
            } catch (final RuntimeException error) {
                listener.close();
                throw error;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Stable local identity is always returned; an offline configuration never becomes a clickable URL. */
    public Location location(final String reportId) {
        PrivateArtifacts.identifier(reportId);
        final var ready = readyOrigin;
        return new Location(
                reportId,
                ready == null ? null : ready + "/reports/" + reportId,
                ready == null ? configuration.enabled() ? "configured-but-offline" : "http-disabled" : "ready",
                true);
    }

    public boolean ready() {
        return readyOrigin != null;
    }

    public URI probeOrigin() {
        final var current = readyOrigin;
        return current == null ? null : origin(configuration.host(), current.getPort());
    }

    @Override
    public void close() {
        lock.lock();
        try {
            readyOrigin = null;
            if (server != null) {
                final var closing = server;
                server = null;
                closing.close();
            }
        } finally {
            lock.unlock();
        }
    }

    private void validate(final Configuration conf) {
        try {
            // Literal addresses only: do not resolve an attacker-controlled DNS name to decide loopback.
            if (!(conf.host().equals("::1")
                            || conf.host().equals("0:0:0:0:0:0:0:1")
                            || conf.host().startsWith("127.")
                                    && conf.host().chars().allMatch(c -> c == '.' || c >= '0' && c <= '9'))
                    || !InetAddress.getByName(conf.host()).isLoopbackAddress()
                    || conf.port() < 0
                    || conf.port() > 65535) {
                throw new IllegalArgumentException(
                        "Report listener requires a literal loopback address and valid port");
            }
            final var expected = origin(conf.host(), conf.port());
            if (conf.advertisedBase() != null
                    && !conf.advertisedBase().equals(expected.toString())
                    && !(conf.localhostBrowser()
                            && conf.advertisedBase()
                                    .equals(origin("localhost", conf.port()).toString()))) {
                throw new IllegalArgumentException(
                        "Report advertised base must exactly match its loopback listener origin");
            }
            if (conf.managementOrigin() == null
                    ? !conf.localhostBrowser()
                    : URI.create(conf.managementOrigin()).getHost() == null
                            || effectivePort(URI.create(conf.managementOrigin())) == conf.port() && conf.port() != 0) {
                throw new IllegalArgumentException("Report origin must be separate from the management origin");
            }
        } catch (final java.net.UnknownHostException error) {
            throw new IllegalArgumentException("Invalid literal report loopback address");
        }
    }

    private static URI origin(final String host, final int port) {
        return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port);
    }

    private static int effectivePort(final URI uri) {
        return uri.getPort() < 0 ? "https".equals(uri.getScheme()) ? 443 : 80 : uri.getPort();
    }

    private Response response(final int status, final String type, final String body, final boolean raw) {
        final var builder = Response.of()
                .status(status)
                .header("content-type", type)
                .header("Cache-Control", "private, no-store, max-age=0")
                .header("Pragma", "no-cache")
                .header("Expires", "0")
                .header("X-Content-Type-Options", "nosniff")
                .header("Referrer-Policy", "no-referrer")
                .header("Cross-Origin-Resource-Policy", "same-origin")
                .header("Content-Security-Policy", raw ? StaticReportSanitizer.CSP : viewer.contentSecurityPolicy());
        if (configuration.localhostBrowser() && !viewer.accountApp() && status == 401) {
            builder.header("WWW-Authenticate", "Basic realm=\"Bestie reports\", charset=\"UTF-8\"");
        }
        if (status == 429) {
            builder.header("Retry-After", "60");
        }
        return builder.body(body).build();
    }

    private final class Handler implements Endpoint {
        @Override
        public boolean matches(final Request request) {
            return true;
        }

        @Override
        public CompletionStage<Response> handle(final Request request) {
            final var current = readyOrigin;
            if (current == null) {
                return CompletableFuture.completedFuture(response(503, "text/plain", "offline", false));
            }
            // Guard ALL requests, including pairing, unknown paths, the empty shell and errors.
            final var host = request.header("host");
            final var browserOrigin = request.header("origin");
            final var probe = origin(configuration.host(), current.getPort());
            final var literalProof = request.path().equals("/api/viewer-location")
                    && browserOrigin == null
                    && Objects.equals(host, probe.getRawAuthority());
            final var fetchSite = request.header("sec-fetch-site");
            if ((!literalProof && !Objects.equals(host, current.getRawAuthority()))
                    || browserOrigin != null && !browserOrigin.equals(current.toString())
                    || configuration.localhostBrowser()
                            && fetchSite != null
                            && !fetchSite.equals("same-origin")
                            && !fetchSite.equals("none")
                            // A deliberate link click may open the trusted shell, never a report API resource.
                            && !(shellRequest(request)
                                    && "navigate".equals(request.header("sec-fetch-mode"))
                                    && "document".equals(request.header("sec-fetch-dest"))
                                    && "?1".equals(request.header("sec-fetch-user")))) {
                return CompletableFuture.completedFuture(response(403, "text/plain", "forbidden", false));
            }
            try {
                final var result = dispatch(request);
                return CompletableFuture.completedFuture(result);
            } catch (final JournalException error) {
                final var status =
                        switch (error.code()) {
                            case "expired", "revoked" -> 410;
                            case "not-found" -> 404;
                            case "invalid-definition" -> 400;
                            default -> 503;
                        };
                return CompletableFuture.completedFuture(response(status, "text/plain", "report-unavailable", false));
            } catch (final RuntimeException error) {
                return CompletableFuture.completedFuture(response(503, "text/plain", "report-unavailable", false));
            }
        }

        private boolean shellRequest(final Request request) {
            final var path = request.path();
            return request.method().equals("GET")
                    && (configuration.localhostBrowser() && path.equals("/")
                            || path.startsWith("/reports/")
                                    && !path.substring(9).contains("/"));
        }

        private Response dispatch(final Request request) {
            final var path = request.path();
            final var app = viewer.appRoute(request);
            if (app != null) {
                return app;
            }
            if (request.query() != null && !request.query().isEmpty()) {
                return response(400, "text/plain", "query-targets-and-credentials-not-supported", false);
            }
            if (path.equals("/api/viewer-location")) {
                final var proof = viewer.locationProof(request);
                final var secured =
                        response(proof != null && proof.status() == 200 ? 200 : 403, "text/plain", "", false);
                final var result = Response.of().status(secured.status()).body(secured.body());
                secured.headers().forEach((key, values) -> values.forEach(value -> result.header(key, value)));
                if (proof != null && proof.status() == 200) {
                    final var value = proof.headers().get("X-Bestie-Location-Proof");
                    if (value != null && value.size() == 1) {
                        result.header("X-Bestie-Location-Proof", value.getFirst());
                    }
                }
                return result.build();
            }
            // Never put report metadata/content in the shell, including for an unknown/expired ID.
            final var shell = shellRequest(request);
            if (shell && !configuration.localhostBrowser()) {
                return response(200, "text/html; charset=utf-8", viewer.emptyShell(), false);
            }
            if (path.equals("/api/pair")) {
                if (configuration.localhostBrowser()) {
                    return response(404, "text/plain", "not-found", false);
                }
                if (!request.method().equals("POST")) {
                    return response(405, "text/plain", "method-not-allowed", false);
                }
                // Parent performs bounded body parsing, explicit bootstrap, rate limit and credential issuance.
                final var paired = access.pair(request);
                if (paired.status() < 200 || paired.status() >= 300 && paired.status() < 400) {
                    return response(503, "text/plain", "pairing-unavailable", false);
                }
                final var secured = Response.of().status(paired.status()).body(paired.body());
                // Never forward cookies, redirects, CORS or caching headers from an auth adapter.
                response(paired.status(), "application/json", "", false)
                        .headers()
                        .forEach((key, values) -> values.forEach(value -> secured.header(key, value)));
                return secured.build();
            }
            final var authStarted = System.nanoTime();
            final var rejection = access.reject(request, "reports.read");
            final var authorizedAt = System.nanoTime();
            if (rejection != null) {
                return switch (rejection.status()) {
                    case 429 -> response(429, "text/plain", "report-authentication-rate-limited", false);
                    case 503 -> response(503, "text/plain", "report-authentication-unavailable", false);
                    case 403 -> response(403, "text/plain", "forbidden", false);
                    default -> response(401, "text/plain", "report-authentication-required", false);
                };
            }
            if (!request.method().equals("GET")) {
                return response(405, "text/plain", "method-not-allowed", false);
            }
            if (shell) {
                return timed(
                        response(200, "text/html; charset=utf-8", viewer.basicShell(), false),
                        authStarted,
                        authorizedAt);
            }
            if (path.equals("/api/reports")) {
                return timed(
                        response(
                                200,
                                "application/json",
                                mapper.toString(
                                        configuration.localhostBrowser()
                                                ? reports.browserIndex()
                                                : reports.listByRunStart("")),
                                false),
                        authStarted,
                        authorizedAt);
            }
            final var prefix = "/api/reports/";
            final var suffix = "/content";
            if (path.startsWith(prefix) && path.endsWith(suffix)) {
                final var id = path.substring(prefix.length(), path.length() - suffix.length());
                final var report = reports.readContent(id);
                final var secured = response(
                        200,
                        viewer.accountApp() ? "text/plain; charset=utf-8" : ReportService.MEDIA_TYPE,
                        StaticReportSanitizer.forDelivery(report.html()),
                        true);
                final var content = Response.of()
                        .status(200)
                        .body(secured.body())
                        .header("X-Bestie-Report-Expires-At", Long.toString(report.expiresAt()));
                secured.headers().forEach((key, values) -> values.forEach(value -> content.header(key, value)));
                return timed(content.build(), authStarted, authorizedAt);
            }

            if (path.startsWith(prefix) && path.endsWith("/status")) {
                final var id = path.substring(prefix.length(), path.length() - "/status".length());
                final var metadata = reports.status(id);
                if (configuration.localhostBrowser() && !metadata.status().equals("published")) {
                    return response(410, "text/plain", "report-unavailable", false);
                }
                final var status = response(
                        metadata.status().equals("published") ? 200 : 410,
                        "application/json",
                        mapper.toString(metadata),
                        false);
                return status.status() == 200 ? timed(status, authStarted, authorizedAt) : status;
            }
            return response(404, "text/plain", "not-found", false);
        }

        private Response timed(final Response response, final long authStarted, final long authorizedAt) {
            final var builder = Response.of().status(response.status()).body(response.body());
            response.headers().forEach((key, values) -> values.forEach(value -> builder.header(key, value)));
            return builder.header(
                            "Server-Timing",
                            "auth;dur=" + (authorizedAt - authStarted) / 1_000_000 + ", report;dur="
                                    + (System.nanoTime() - authorizedAt) / 1_000_000)
                    .build();
        }
    }

    public interface OwnerAccess {
        /** Return null only for an authenticated owner session with the named server-side capability. */
        Response reject(Request request, String capability);
        /** Shared explicit pairing protocol; credentials in response body only, never URL/cookie/storage. */
        Response pair(Request request);
    }

    public interface Viewer {
        default boolean accountApp() {
            return false;
        }

        /** Additional trusted application routes, reached only after the listener's origin checks. */
        default Response appRoute(final Request request) {
            return null;
        }
        /** Trusted empty paired viewer shell. Paired reports use a sandbox iframe without any allow flags. */
        String emptyShell();

        default String basicShell() {
            return emptyShell().replaceFirst("(?i)<html(?=[\\s>])", "<html data-bestie-report-auth=\"basic\"");
        }

        String contentSecurityPolicy();

        /** Optional location-only challenge protocol, never report authentication. */
        default Response locationProof(final Request request) {
            return null;
        }
    }

    @JsonModel
    public record Configuration(
            boolean enabled,
            String host,
            int port,
            String advertisedBase,
            String managementOrigin,
            boolean localhostBrowser,
            int maxFailedAuthChecksPerMinute,
            int maxConcurrentAuthChecks) {
        public static final int DEFAULT_MAX_FAILED_AUTH_CHECKS_PER_MINUTE = 60;
        public static final int DEFAULT_MAX_CONCURRENT_AUTH_CHECKS = 60;

        public Configuration {
            if (maxFailedAuthChecksPerMinute < 1 || maxConcurrentAuthChecks < 1) {
                throw new IllegalArgumentException("Report HTTP authentication limits must be positive");
            }
        }

        public Configuration(
                final boolean enabled,
                final String host,
                final int port,
                final String advertisedBase,
                final String managementOrigin,
                final boolean localhostBrowser) {
            this(
                    enabled,
                    host,
                    port,
                    advertisedBase,
                    managementOrigin,
                    localhostBrowser,
                    DEFAULT_MAX_FAILED_AUTH_CHECKS_PER_MINUTE,
                    DEFAULT_MAX_CONCURRENT_AUTH_CHECKS);
        }

        public Configuration(
                final boolean enabled,
                final String host,
                final int port,
                final String advertisedBase,
                final String managementOrigin) {
            this(enabled, host, port, advertisedBase, managementOrigin, false);
        }
    }

    @JsonModel
    public record Location(String reportId, String viewerUrl, String servingStatus, boolean localOnly) {}
}
