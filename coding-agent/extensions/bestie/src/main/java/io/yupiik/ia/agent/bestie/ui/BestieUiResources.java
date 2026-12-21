/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Trusted build-time resources only. No task HTML, filenames, origins or model output are accepted here. */
public final class BestieUiResources implements ReportHttpService.Viewer {
    private static final String ROOT = "META-INF/bestie/ui/";
    private static final Pattern ASSET = Pattern.compile("/static/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_.-]+\\.(?:js|css)");
    private static final Pattern SCRIPTS = Pattern.compile("<script\\b[^>]*>(.*?)</script>", Pattern.DOTALL);
    private static final Pattern STYLES = Pattern.compile("<style\\b[^>]*>(.*?)</style>", Pattern.DOTALL);
    private final ClassLoader loader;
    private final String viewer;
    private final String accountApp;
    private final String viewerPolicy;
    private final String management;
    private final String managementPolicy;

    /** Fails visibly if the separate Bestie build has not been packaged. Never falls back to ordinary YCA. */
    public BestieUiResources(final ClassLoader loader) {
        this.loader = loader;
        management = text("index.html");
        viewer = shell("paired");
        accountApp = shell("session");
        viewerPolicy = "default-src 'none'; script-src " + hashes(SCRIPTS, viewer)
                + "; style-src " + hashes(STYLES, viewer)
                // srcdoc inherits this policy as well as the report's own policy. Allow sanitized
                // style attributes without granting inline stylesheet blocks in the viewer shell.
                + "; style-src-attr 'unsafe-inline'; img-src data:"
                + "; connect-src 'self'; frame-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors"
                + " 'none'; object-src 'none'";
        managementPolicy = "default-src 'self'; script-src 'self' " + hashes(SCRIPTS, management)
                + "; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src"
                + " 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'; object-src 'none'";
    }

    public List<Endpoint> managementEndpoints() {
        return List.of(Endpoint.of(
                request -> !request.path().startsWith("/api/"), request -> completedFuture(serve(request))));
    }

    @Override
    public String emptyShell() {
        return viewer;
    }

    @Override
    public String contentSecurityPolicy() {
        return viewerPolicy;
    }

    private Response serve(final Request request) {
        return serve(request, management);
    }

    @Override
    public String basicShell() {
        return shell("basic");
    }

    public String appPolicy() {
        return managementPolicy;
    }

    public Response serveApp(final Request request) {
        return serve(request, accountApp);
    }

    private String shell(final String mode) {
        return management.replaceFirst("(?i)<html(?=[\\s>])", "<html data-bestie-report-auth=\"" + mode + "\"");
    }

    private Response serve(final Request request, final String shell) {
        if (!List.of("GET", "HEAD").contains(request.method())) {
            return response(405, "text/plain", "method-not-allowed");
        }
        final var path = request.path();
        // Chat and Configuration are Bestie SPA routes that are not in the management page list.
        if (List.of("/", "/index.html", "/chat", "/chat/", "/code-graph", "/memory", "/mcp", "/tools")
                        .contains(path)
                || path.startsWith("/session/")
                || path.matches("/reports/[A-Za-z0-9_-]+")
                || managementRoute(path, "configuration")
                || managementRoute(path, "agents")
                || managementRoute(path, "projects")
                || managementRoute(path, "execution-policies")
                || BestieManagement.PAGES.stream()
                        .anyMatch(page -> path.equals("/" + page) || managementRoute(path, page))) {
            return response(200, "text/html; charset=utf-8", request.method().equals("HEAD") ? "" : shell);
        }

        if (path.equals("/bestie.svg") || (ASSET.matcher(path).matches() && !path.contains(".."))) {
            try {
                final var asset = text(path.substring(1));
                return response(
                        200,
                        path.equals("/bestie.svg")
                                ? "image/svg+xml"
                                : path.endsWith(".js") ? "text/javascript" : "text/css",
                        request.method().equals("HEAD") ? "" : asset);
            } catch (final IllegalStateException missing) {
                return response(404, "text/plain", "not-found");
            }
        }
        return response(404, "text/plain", "not-found");
    }

    private boolean managementRoute(final String path, final String page) {
        final var route = "/manage/" + page;
        return path.equals(route) || path.startsWith(route + '/');
    }

    private Response response(final int status, final String type, final String body) {
        return Response.of()
                .status(status)
                .header("content-type", type)
                .header("cache-control", "no-store")
                .header("content-security-policy", managementPolicy)
                .header("x-content-type-options", "nosniff")
                .header("referrer-policy", "no-referrer")
                .body(body)
                .build();
    }

    private String text(final String path) {
        try (final var stream = loader.getResourceAsStream(ROOT + path)) {
            if (stream == null) {
                throw new IllegalStateException("Bestie frontend resources unavailable");
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException failure) {
            throw new IllegalStateException("Bestie frontend resources unavailable");
        }
    }

    private String hashes(final Pattern pattern, final String html) {
        return pattern.matcher(html)
                .results()
                .map(match -> "'sha256-" + digest(match.group(1)) + "'")
                .collect(Collectors.joining(" "));
    }

    private String digest(final String content) {
        try {
            return Base64.getEncoder()
                    .encodeToString(
                            MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
