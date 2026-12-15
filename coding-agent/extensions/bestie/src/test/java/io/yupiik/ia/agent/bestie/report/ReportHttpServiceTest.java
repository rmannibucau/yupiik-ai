/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportHttpServiceTest {
    private final ReportHttpService.OwnerAccess access = new ReportHttpService.OwnerAccess() {
        @Override
        public Response reject(final Request request, final String capability) {
            return "Bearer test-owner-capability".equals(request.header("authorization"))
                            && capability.equals("reports.read")
                    ? null
                    : Response.of().status(401).body("unauthorized").build();
        }

        @Override
        public Response pair(final Request request) {
            return Response.of()
                    .status(403)
                    .body("explicit-parent-pairing-required")
                    .build();
        }
    };
    private final ReportHttpService.Viewer viewer = new ReportHttpService.Viewer() {
        @Override
        public String emptyShell() {
            return "<html><body>Pair with this viewer origin to inspect reports.</body></html>";
        }

        @Override
        public String contentSecurityPolicy() {
            return "default-src 'none'; frame-ancestors 'none'";
        }
    };

    @Test
    void realHttpIsAuthenticatedIsolatedExpiringAndNoStore(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(3))
                        .build()) {
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var ref = reports.publish(
                    "p",
                    0,
                    new ReportService.Context("task", "run", "inv", "attempt", "v1"),
                    "Private title",
                    "Private summary",
                    null,
                    "<html><body><p>Private milestone</p></body></html>".getBytes(StandardCharsets.UTF_8));
            try (final var serving = new ReportHttpService(
                    new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, "http://127.0.0.1:6061"),
                    reports,
                    support.mapper(),
                    access,
                    viewer)) {
                assertNull(serving.location(ref.reportId()).viewerUrl());
                assertEquals(
                        "configured-but-offline",
                        serving.location(ref.reportId()).servingStatus());
                serving.start();
                final var location = serving.location(ref.reportId());
                assertEquals("ready", location.servingStatus());
                assertFalse(location.viewerUrl().contains("test-owner-capability"));
                final var origin = URI.create(location.viewerUrl()).resolve("/");
                final var shell = get(client, URI.create(location.viewerUrl()), false, null);
                assertEquals(200, shell.statusCode());
                assertFalse(shell.body().contains("Private"));
                assertEquals(
                        shell.body(),
                        get(client, origin.resolve("reports/unknown"), false, null)
                                .body());
                for (final var path : new String[] {
                    "api/reports",
                    "api/reports/unknown/content",
                    "api/reports/" + ref.reportId() + "/content",
                    "unknown"
                }) {
                    assertEquals(
                            401, get(client, origin.resolve(path), false, null).statusCode(), path);
                }
                final var contentUri = origin.resolve("api/reports/" + ref.reportId() + "/content");
                final var content = get(client, contentUri, true, null);
                assertEquals(200, content.statusCode());
                assertTrue(content.body().contains("Private milestone"));
                assertTrue(content.headers()
                        .firstValue("content-security-policy")
                        .orElseThrow()
                        .contains("sandbox; default-src 'none'"));
                assertEquals(
                        "nosniff",
                        content.headers().firstValue("x-content-type-options").orElseThrow());
                assertTrue(content.headers()
                        .firstValue("cache-control")
                        .orElseThrow()
                        .contains("no-store"));
                assertEquals(
                        "no-referrer",
                        content.headers().firstValue("referrer-policy").orElseThrow());
                assertTrue(content.headers()
                        .firstValue("access-control-allow-origin")
                        .isEmpty());
                assertEquals(
                        Long.toString(ref.expiresAt()),
                        content.headers()
                                .firstValue("x-bestie-report-expires-at")
                                .orElseThrow());
                final var statusUri = origin.resolve("api/reports/" + ref.reportId() + "/status");
                assertEquals(200, get(client, statusUri, true, null).statusCode());
                assertEquals(401, get(client, statusUri, false, null).statusCode());
                assertEquals(
                        400,
                        get(client, URI.create(contentUri + "?token=not-accepted"), true, null)
                                .statusCode());
                assertEquals(
                        403,
                        get(client, contentUri, true, "http://127.0.0.1:6061").statusCode());
                assertEquals(403, get(client, contentUri, true, "null").statusCode());
                support.clock().set(ref.expiresAt());
                assertEquals(410, get(client, contentUri, true, null).statusCode());
                assertEquals(401, get(client, contentUri, false, null).statusCode());
            }
        }
    }

    @Test
    void perReportReadsIgnoreUnrelatedReportBlobs(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var client = HttpClient.newHttpClient()) {
            final var journal = support.journal();
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            final var ref = reports.publish(
                    "target",
                    0,
                    new ReportService.Context("task", "run", "inv", "attempt", "v1"),
                    "Target title",
                    "Target summary",
                    null,
                    "<p>Target HTML</p>".getBytes(StandardCharsets.UTF_8));
            try (final var serving = new ReportHttpService(
                    new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, "http://127.0.0.1:6061"),
                    reports,
                    support.mapper(),
                    access,
                    viewer)) {
                serving.start();
                // A valid journal receipt with an invalid report envelope, after startup recovery.
                // The aggregate endpoint cannot decode it, but a different report is still readable.
                final var unrelated =
                        journal.commit("unrelated", journal.snapshot().revision(), "report", "unrelated", new byte[4]);
                final var origin = serving.probeOrigin();
                assertEquals(
                        503,
                        get(client, origin.resolve("/api/reports"), true, null).statusCode());
                final var content =
                        get(client, origin.resolve("/api/reports/" + ref.reportId() + "/content"), true, null);
                assertEquals(200, content.statusCode());
                assertTrue(content.body().contains("Target HTML"));
                final var statusUri = origin.resolve("/api/reports/" + ref.reportId() + "/status");
                final var status = get(client, statusUri, true, null);
                assertEquals(200, status.statusCode());
                assertEquals(ref, support.mapper().fromString(ReportService.Reference.class, status.body()));
                assertEquals(
                        404,
                        get(client, origin.resolve("/api/reports/unknown/status"), true, null)
                                .statusCode());
                assertEquals(
                        404,
                        get(client, origin.resolve("/api/reports/unknown/content"), true, null)
                                .statusCode());

                support.clock().set(ref.expiresAt());
                final var expired = get(client, statusUri, true, null);
                assertEquals(410, expired.statusCode());
                assertTrue(expired.body().contains("Target title")); // Standalone first expiry keeps the old shape.
                support.clock().set(ref.publishedAt());
                final var tombstone = get(client, statusUri, true, null);
                assertEquals(410, tombstone.statusCode());
                final var redacted = support.mapper().fromString(ReportService.Reference.class, tombstone.body());
                assertEquals("expired", redacted.status());
                assertNull(redacted.context());
                assertNull(redacted.title());
                assertEquals(0, redacted.expiresAt());
                assertFalse(journal.snapshot()
                        .exclusions()
                        .contains(unrelated.digests().getFirst()));
            }
        }
    }

    @Test
    void disabledNeverBindsAndInvalidOriginsAreRejected(@TempDir final Path directory) {
        try (final var support = new ArtifactTestSupport(directory)) {
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            try (final var disabled = new ReportHttpService(
                    new ReportHttpService.Configuration(false, "127.0.0.1", 6062, null, "http://127.0.0.1:6061"),
                    reports,
                    support.mapper(),
                    access,
                    viewer)) {
                disabled.start();
                assertFalse(disabled.ready());
                assertEquals("http-disabled", disabled.location("report").servingStatus());
                assertNull(disabled.location("report").viewerUrl());
            }
            for (final var host : new String[] {"0.0.0.0", "192.168.1.2", "localhost", "outside.test"}) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new ReportHttpService(
                                new ReportHttpService.Configuration(true, host, 6062, null, "http://127.0.0.1:6061"),
                                reports,
                                support.mapper(),
                                access,
                                viewer));
            }
            for (final var advertised : new String[] {
                "https://outside.test",
                "http://user@127.0.0.1:6062",
                "http://127.0.0.1:6062/?secret=x",
                "http://127.0.0.1:6062/#secret",
                "http://127.0.0.1:6062/wrong"
            }) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new ReportHttpService(
                                new ReportHttpService.Configuration(
                                        true, "127.0.0.1", 6062, advertised, "http://127.0.0.1:6061"),
                                reports,
                                support.mapper(),
                                access,
                                viewer));
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ReportHttpService(
                            new ReportHttpService.Configuration(true, "127.0.0.1", 6061, null, "http://127.0.0.1:6061"),
                            reports,
                            support.mapper(),
                            access,
                            viewer));
        }
    }

    @Test
    void bindConflictIsVisibleWithoutSilentPortSubstitution(@TempDir final Path directory) throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            final var reports = support.reports(directory.resolve("bestie"), ArtifactTestSupport.budget());
            try (final var serving = new ReportHttpService(
                    new ReportHttpService.Configuration(
                            true, "127.0.0.1", occupied.getLocalPort(), null, "http://127.0.0.1:6061"),
                    reports,
                    support.mapper(),
                    access,
                    viewer)) {
                assertThrows(RuntimeException.class, serving::start);
                assertFalse(serving.ready());
                assertNull(serving.location("id").viewerUrl());
            }
        }
    }

    private HttpResponse<String> get(
            final HttpClient client, final URI uri, final boolean authenticated, final String origin) throws Exception {
        final var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3));
        if (authenticated) {
            request.header("Authorization", "Bearer test-owner-capability");
        }
        if (origin != null) {
            request.header("Origin", origin);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
