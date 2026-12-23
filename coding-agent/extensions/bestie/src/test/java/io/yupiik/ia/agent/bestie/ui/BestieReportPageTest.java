/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieWebSecurity;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportPageTest {
    @Test
    void exactLocationReportIdentityIsRequiredAndWrongUrlNeverLinks(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = ReportPrivacyTestSupport.publish(support, reports, home, "publish-location");
            final var owner = new BestieManagement.Owner("owner");
            for (final var location : List.of(
                    new ReportHttpService.Location(
                            "other-report", "http://127.0.0.1:1234/reports/other-report", "ready", true),
                    new ReportHttpService.Location(
                            report.reportId(), "http://127.0.0.1:1234/reports/other-report", "ready", true),
                    new ReportHttpService.Location(
                            report.reportId(),
                            "http://127.0.0.1:1234/reports/" + report.reportId() + "?credential=not-allowed",
                            "ready",
                            true),
                    new ReportHttpService.Location(
                            report.reportId(),
                            "http://example.invalid:1234/reports/" + report.reportId(),
                            "ready",
                            true))) {
                final var adapter = new BestieReportPage(
                        owner,
                        support.journal(),
                        reports,
                        ReportPrivacyTestSupport.privacy(support, reports, home),
                        id -> location);
                final var serving = (Map<?, ?>) adapter.read(owner, "")
                        .toCompletableFuture()
                        .join()
                        .rows()
                        .getFirst()
                        .fields()
                        .get("location");
                assertNull(serving.get("viewerUrl"));
                if (!report.reportId().equals(location.reportId())) {
                    assertEquals("readiness-unknown", serving.get("servingStatus"));
                    assertNull(serving.get("reportId"));
                }
            }
            final var adapter = new BestieReportPage(
                    owner,
                    support.journal(),
                    reports,
                    ReportPrivacyTestSupport.privacy(support, reports, home),
                    id -> new ReportHttpService.Location(id, "http://127.0.0.1:1234/reports/" + id, "ready", true));
            final var serving = (Map<?, ?>) adapter.read(owner, "")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst()
                    .fields()
                    .get("location");
            assertEquals(report.reportId(), serving.get("reportId"));
            assertEquals("http://127.0.0.1:1234/reports/" + report.reportId(), serving.get("viewerUrl"));
        }
    }

    @Test
    void authenticatedProductionPortDeletesWithCasAndExactDurableReplay(@TempDir final Path home) throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage"));
                final var client = HttpClient.newHttpClient()) {
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = ReportPrivacyTestSupport.publish(support, reports, home, "publish-one");
            final var owner = new BestieManagement.Owner("owner");
            final var adapter = new BestieReportPage(
                    owner,
                    support.journal(),
                    reports,
                    ReportPrivacyTestSupport.privacy(support, reports, home),
                    id -> new ReportHttpService.Location(id, null, "offline", true));
            assertThrows(SecurityException.class, () -> adapter.read(new BestieManagement.Owner("forged"), ""));
            final var management = new BestieManagement(Map.of("reports", adapter));
            final var endpoints = new BestieManagementEndpoints(management, capabilities, owner, support.mapper());
            final var security = new BestieWebSecurity(capabilities, endpoints.endpoints(), support.mapper());
            final var port = new AtomicInteger();
            final var dispatcher =
                    new WebEndpointDispatcher(security.endpoints(), "127.0.0.1", Optional.of(security), port::get);
            try (final var server =
                    new JreHttpServer(new JreHttpServerConfiguration("127.0.0.1", 0, true), List.of(dispatcher))) {
                server.start();
                port.set(server.port());
                final var base = "http://127.0.0.1:" + port.get();
                final var token = capabilities.pair(capabilities.createPairing());
                assertEquals(
                        401,
                        send(client, base, "/api/bestie/reports", null, null, base)
                                .statusCode());
                final var response = send(client, base, "/api/bestie/reports", token, null, base);
                assertEquals(200, response.statusCode());
                assertFalse(response.body().contains("renderer-only-payload"));
                assertFalse(response.body().contains(token));
                assertTrue(response.body().contains("offline"));
                assertTrue(response.body().contains("DELETE"));
                final var shown = management
                        .read(owner, "reports", "")
                        .toCompletableFuture()
                        .join();
                final var row = shown.rows().getFirst();
                final var command = new LinkedHashMap<String, Object>(Map.of(
                        "target",
                        report.reportId(),
                        "expectedRevision",
                        shown.revision(),
                        "targetRevision",
                        row.revision(),
                        "requestId",
                        "delete-owner",
                        "consent",
                        true,
                        "input",
                        Map.of()));
                final var path = "/api/bestie/reports/actions/DELETE";
                final var revision = support.journal().snapshot().revision();
                assertEquals(
                        403,
                        send(client, base, path, token, support.mapper().toString(command), "http://forged.test")
                                .statusCode());
                assertEquals(revision, support.journal().snapshot().revision());
                assertTrue(new String(reports.content(report.reportId()), UTF_8).contains("renderer-only-payload"));
                final var stale = new LinkedHashMap<>(command);
                stale.put("expectedRevision", "0");
                assertEquals(
                        409,
                        send(client, base, path, token, support.mapper().toString(stale), base)
                                .statusCode());
                final var wrongTarget = new LinkedHashMap<>(command);
                wrongTarget.put("targetRevision", "999");
                assertEquals(
                        409,
                        send(client, base, path, token, support.mapper().toString(wrongTarget), base)
                                .statusCode());
                final var noConsent = new LinkedHashMap<>(command);
                noConsent.put("consent", false);
                assertEquals(
                        403,
                        send(client, base, path, token, support.mapper().toString(noConsent), base)
                                .statusCode());
                final var deleted =
                        send(client, base, path, token, support.mapper().toString(command), base);
                assertEquals(200, deleted.statusCode(), deleted.body());
                assertEquals("deleted", parse(support.mapper(), deleted.body()).get("status"));
                final var committed = support.journal().snapshot().revision();
                assertEquals(
                        deleted.body(),
                        send(client, base, path, token, support.mapper().toString(command), base)
                                .body());
                assertEquals(committed, support.journal().snapshot().revision());
                // A recreated adapter recovers the receipt, not a process-local duplicate cache.
                final var restarted = new BestieReportPage(
                        owner,
                        support.journal(),
                        reports,
                        ReportPrivacyTestSupport.privacy(support, reports, home),
                        id -> new ReportHttpService.Location(id, null, "offline", true));
                assertEquals(
                        "deleted",
                        restarted
                                .mutate(
                                        owner,
                                        new BestieManagement.Command(
                                                "reports",
                                                BestieManagement.Action.DELETE,
                                                report.reportId(),
                                                shown.revision(),
                                                row.revision(),
                                                "delete-owner",
                                                true,
                                                Map.of()))
                                .toCompletableFuture()
                                .join()
                                .status());
                assertThrows(BestieJournal.JournalException.class, () -> reports.content(report.reportId()));
                final var projection = home.resolve("reports/tasks/task/runs/run/" + report.reportId() + "/index.html");
                assertFalse(Files.exists(projection));
                assertEquals(
                        400,
                        send(
                                        client,
                                        base,
                                        "/api/bestie/reports/actions/PURGE",
                                        token,
                                        support.mapper().toString(command),
                                        base)
                                .statusCode(),
                        "A reused identity cannot change the exact action");
                assertEquals("deleted", reports.list().getFirst().status());
                final var privateReport =
                        ReportPrivacyTestSupport.publish(support, reports, home, "publish-http-purge");
                final var purgeView = management
                        .read(owner, "reports", privateReport.reportId())
                        .toCompletableFuture()
                        .join();
                final var purge = support.mapper()
                        .toString(Map.of(
                                "target",
                                privateReport.reportId(),
                                "expectedRevision",
                                purgeView.revision(),
                                "targetRevision",
                                purgeView.rows().getFirst().revision(),
                                "requestId",
                                "http-privacy-purge",
                                "consent",
                                true,
                                "input",
                                Map.of()));
                final var purged = send(client, base, "/api/bestie/reports/actions/PURGE", token, purge, base);
                assertEquals(200, purged.statusCode(), purged.body());
                assertEquals("pending", parse(support.mapper(), purged.body()).get("status"));
                // Durable PURGE progress preserves JSON values, not object member serialization order.
                final var purgeReplay = send(client, base, "/api/bestie/reports/actions/PURGE", token, purge, base);
                assertEquals(200, purgeReplay.statusCode(), purgeReplay.body());
                assertEquals(parse(support.mapper(), purged.body()), parse(support.mapper(), purgeReplay.body()));
                ReportPrivacyTestSupport.publish(support, reports, home, "publish-http-expiry");
                support.clock().set(2001);
                final var expired = send(client, base, "/api/bestie/reports", token, null, base);
                assertEquals(200, expired.statusCode());
                assertFalse(expired.body().contains("\"expired\""));
                assertTrue(expired.body().contains("Pending privacy cleanup"));
                assertFalse(expired.body().contains("renderer-only-payload"));
            }
        }
    }

    @Test
    void purgeExcludesDependentJournalCopiesButReportsActualParticipantDebtAndExpiry(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = ReportPrivacyTestSupport.publish(support, reports, home, "publish-purge");
            final var journal = support.journal();
            final var publication = journal.snapshot().entries().stream()
                    .filter(e -> e.kind().equals("report"))
                    .findFirst()
                    .orElseThrow();
            final var dependent = journal.commitDependent(
                    "dependent",
                    journal.snapshot().revision(),
                    "test-projection",
                    "dependent",
                    "controlled-dependent-copy".getBytes(UTF_8),
                    Set.copyOf(publication.digests()));
            final var owner = new BestieManagement.Owner("owner");
            final var adapter = new BestieReportPage(
                    owner,
                    journal,
                    reports,
                    ReportPrivacyTestSupport.privacy(support, reports, home),
                    id -> new ReportHttpService.Location(id, "http://127.0.0.1:6062/reports/" + id, "ready", true));
            final var shown = adapter.read(owner, "").toCompletableFuture().join();
            assertNotNull(((Map<?, ?>) shown.rows().getFirst().fields().get("location")).get("viewerUrl"));
            final var command = new BestieManagement.Command(
                    "reports",
                    BestieManagement.Action.PURGE,
                    report.reportId(),
                    shown.revision(),
                    shown.rows().getFirst().revision(),
                    "privacy-purge",
                    true,
                    Map.of());
            final var result =
                    adapter.mutate(owner, command).toCompletableFuture().join();
            assertEquals("pending", result.status());
            assertEquals(
                    result, adapter.mutate(owner, command).toCompletableFuture().join());
            assertEquals("not-established", result.data().get("termination"));
            assertEquals("OWNER_UNAVAILABLE", ((Map<?, ?>) result.data().get("participants")).get("cancellation"));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> journal.readBlob(dependent.digests().getFirst()));
            final var after =
                    adapter.read(owner, "").toCompletableFuture().join().rows().getFirst();
            assertEquals(List.of(BestieManagement.Action.PURGE), after.actions());
            assertNull(((Map<?, ?>) after.fields().get("location")).get("viewerUrl"));
            ReportPrivacyTestSupport.publish(support, reports, home, "publish-expiry");
            support.clock().set(2001);
            final var expired = adapter.read(owner, "").toCompletableFuture().join();
            assertEquals(1, expired.rows().size());
            assertEquals("Pending privacy cleanup", expired.rows().getFirst().title());
            assertEquals(
                    List.of(BestieManagement.Action.PURGE),
                    expired.rows().getFirst().actions());
            assertEquals(Long.toString(journal.snapshot().revision()), expired.revision());
        }
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final String base,
            final String path,
            final String token,
            final String body,
            final String origin)
            throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).header("origin", origin);
        if (token != null) {
            builder.header("authorization", "Bearer " + token);
        }
        if (body != null) {
            builder.header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
