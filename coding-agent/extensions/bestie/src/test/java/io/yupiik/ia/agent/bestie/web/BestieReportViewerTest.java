/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportViewerTest {
    @TempDir
    private Path directory;

    @Test
    void separatelyPairedOwnerReadsSharedReportWithExactOriginExpiryAndNoManagementAuthority() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var client = client();
                final var management = new BestieAccessCapabilities(support.clock(), Set.of("manage"))) {
            final var reports = support.reports(directory.resolve("reports"), ArtifactTestSupport.budget());
            final var context = new ReportService.Context("task", "run", "invocation-1", "attempt", "definition-v1");
            final var reference = reports.publish(
                    "publish",
                    0,
                    context,
                    "Result",
                    "Summary",
                    Duration.ofMillis(500),
                    "<p>Bound report content</p>".getBytes(StandardCharsets.UTF_8));
            try (final var viewer = viewer(support, reports, true)) {
                assertNull(viewer.location(reference.reportId()).viewerUrl());
                assertThrows(IllegalStateException.class, viewer::createPairing);
                viewer.start();
                final var origin = URI.create(
                                viewer.location(reference.reportId()).viewerUrl())
                        .resolve("/");
                final var before = support.journal().snapshot();
                final var shell = send(client, origin, "reports/" + reference.reportId(), null, null, null);
                assertEquals(200, shell.statusCode());
                assertEquals(
                        "text/html; charset=utf-8",
                        shell.headers().firstValue("Content-Type").orElseThrow());
                assertFalse(shell.body().contains("Bound report content"));
                assertEquals(
                        401,
                        send(client, origin, "api/reports", null, null, null).statusCode());
                final var managementToken = management.pair(management.createPairing());
                assertEquals(
                        401,
                        send(client, origin, "api/reports", null, managementToken, null)
                                .statusCode());
                final var credential = viewer.createPairing();
                final var pairing = support.mapper().toString(Map.of("credential", credential));
                assertEquals(
                        403,
                        send(client, origin, "api/pair", pairing, null, "http://example.invalid")
                                .statusCode());
                assertEquals(
                        400,
                        send(client, origin, "api/pair?credential=" + credential, pairing, null, null)
                                .statusCode());
                final var paired = send(client, origin, "api/pair", pairing, null, null);
                assertEquals(200, paired.statusCode());
                final var pairedValue = support.mapper().fromString(Object.class, paired.body());
                if (!(pairedValue instanceof Map<?, ?> pairedDocument)) {
                    throw new AssertionError("Expected a pairing document");
                }
                final var token = (String) pairedDocument.get("accessCapability");
                assertFalse(management.permits("Bearer " + token, "manage"));
                assertEquals(
                        401,
                        send(client, origin, "api/pair", pairing, null, null).statusCode());
                assertEquals(
                        200,
                        send(client, origin, "api/reports", null, token, null).statusCode());
                final var content =
                        send(client, origin, "api/reports/" + reference.reportId() + "/content", null, token, null);
                assertEquals(200, content.statusCode());
                assertTrue(content.body().contains("Bound report content"));
                assertTrue(content.headers()
                        .firstValue("Cache-Control")
                        .orElseThrow()
                        .contains("no-store"));
                assertEquals(
                        "1500",
                        content.headers()
                                .firstValue("X-Bestie-Report-Expires-At")
                                .orElseThrow());
                assertEquals(before, support.journal().snapshot(), "Inspection never changes execution or usage");
                support.clock().set(1500);
                assertEquals(
                        410,
                        send(client, origin, "api/reports/" + reference.reportId() + "/content", null, token, null)
                                .statusCode());
                assertEquals(
                        410,
                        send(client, origin, "api/reports/" + reference.reportId() + "/status", null, token, null)
                                .statusCode());
            }
        }
    }

    @Test
    void pairingAttemptsAreBoundedAndClockRollbackCannotResetTheWindow() throws Exception {
        try (final var support = new ArtifactTestSupport(directory);
                final var client = client();
                final var viewer = viewer(
                        support, support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()), true)) {
            viewer.start();
            final var origin = URI.create(viewer.location("probe").viewerUrl()).resolve("/");
            final var credential = viewer.createPairing();
            for (var index = 0; index < 32; index++) {
                assertEquals(
                        401,
                        send(client, origin, "api/pair", "{\"credential\":\"invalid\"}", null, null)
                                .statusCode());
            }
            final var pairing = support.mapper().toString(Map.of("credential", credential));
            assertEquals(
                    429, send(client, origin, "api/pair", pairing, null, null).statusCode());
            support.clock().set(0);
            assertEquals(
                    429, send(client, origin, "api/pair", pairing, null, null).statusCode());
            support.clock().set(60001);
            assertEquals(
                    200, send(client, origin, "api/pair", pairing, null, null).statusCode());
        }
    }

    @Test
    void disabledViewerNeverBindsOrIssuesCredentialsAndCannotRestartAfterClose() {
        try (final var support = new ArtifactTestSupport(directory);
                final var viewer = viewer(
                        support, support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()), false)) {
            assertThrows(IllegalStateException.class, viewer::start);
            assertNull(viewer.location("probe").viewerUrl());
            assertThrows(IllegalStateException.class, viewer::createPairing);
            assertThrows(IllegalStateException.class, viewer::start);
        }
    }

    private BestieReportViewer viewer(
            final ArtifactTestSupport support, final ReportService reports, final boolean enabled) {
        return new BestieReportViewer(
                new ReportHttpService.Configuration(enabled, "127.0.0.1", 0, null, "http://127.0.0.1:1"),
                reports,
                support.mapper(),
                new BestieManagement.Owner("private-owner"),
                new BestieUiResources(new ClassLoader() {
                    @Override
                    public InputStream getResourceAsStream(final String name) {
                        return name.startsWith("META-INF/bestie/ui/")
                                ? new ByteArrayInputStream(
                                        "<!doctype html><title>Empty viewer</title>".getBytes(StandardCharsets.UTF_8))
                                : null;
                    }
                }),
                support.clock());
    }

    private HttpClient client() {
        return HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final URI origin,
            final String path,
            final String body,
            final String token,
            final String browserOrigin)
            throws Exception {
        final var request = HttpRequest.newBuilder(origin.resolve(path))
                .timeout(Duration.ofSeconds(5))
                .header(
                        "Origin",
                        browserOrigin == null ? origin.getScheme() + "://" + origin.getRawAuthority() : browserOrigin);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
