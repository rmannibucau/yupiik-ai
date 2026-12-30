/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.ia.agent.bestie.bootstrap.BestieDomainProducer;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.report.ReportService.Context;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieReportPage;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieReportViewer;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ViewerLocationAuthorityTest {
    @TempDir
    private Path home;

    @Test
    void actualStandaloneViewerJoinsProductionLocationBeanAndOwnerReportPortWithoutSharingReadCredentials()
            throws Exception {
        privateHome();
        final var profile = new BestieProductProfile(
                home.resolve("ordinary"), home.resolve("base.json"), home, home.resolve("overlay.json"));
        final var authority = new BestieDomainProducer().viewerLocations(profile);
        final var otherProcess = new ViewerLocationAuthority(home);
        assertNull(otherProcess.location("report").viewerUrl());
        assertFalse(Files.exists(home.resolve("viewer-control")), "Read and construction do not publish");
        try (final var support = new ArtifactTestSupport(home);
                final var client = HttpClient.newHttpClient()) {
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var report = reports.publish(
                    "publish",
                    0,
                    new Context("task", "run", "invocation", "attempt", "v1"),
                    "Title",
                    "Summary",
                    Duration.ofSeconds(1),
                    "<p>Private output</p>".getBytes(US_ASCII));
            final var owner = new BestieManagement.Owner("owner");
            final var page = new BestieReportPage(
                    owner,
                    support.journal(),
                    reports,
                    ReportPrivacyTestSupport.privacy(support, reports, home),
                    authority::location);
            try (final var viewer = viewer(support, reports, 0)) {
                assertNull(otherProcess.location(report.reportId()).viewerUrl());
                viewer.start(authority);
                final var location = otherProcess.location(report.reportId());
                assertEquals("ready", location.servingStatus());
                assertEquals(viewer.location(report.reportId()), location);
                final var row =
                        page.read(owner, "").toCompletableFuture().join().rows().getFirst();
                final var shown = (Map<?, ?>) row.fields().get("location");
                assertEquals(report.reportId(), shown.get("reportId"));
                assertEquals(location.viewerUrl(), shown.get("viewerUrl"));
                final var origin = URI.create(location.viewerUrl()).resolve("/");
                assertEquals(
                        401,
                        client.send(
                                        HttpRequest.newBuilder(origin.resolve("api/reports"))
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode());
                assertEquals(
                        403,
                        client.send(
                                        HttpRequest.newBuilder(origin.resolve("api/viewer-location"))
                                                .POST(HttpRequest.BodyPublishers.noBody())
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode());
                assertEquals(
                        401,
                        client.send(
                                        HttpRequest.newBuilder(origin.resolve("api/bestie/tasks"))
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode());
                final var metadata = Files.readString(home.resolve("viewer-control/location"));
                final var document = support.mapper().toString(row.fields());
                for (final var line : metadata.split("\n")) {
                    if (line.length() == 64) {
                        assertFalse(document.contains(line), "Control credentials never enter owner snapshots");
                        assertEquals(
                                401,
                                client.send(
                                                HttpRequest.newBuilder(origin.resolve("api/reports"))
                                                        .header("Authorization", "Bearer " + line)
                                                        .build(),
                                                HttpResponse.BodyHandlers.discarding())
                                        .statusCode());
                    }
                }
                support.clock().set(2001);
                assertTrue(
                        page.read(owner, "").toCompletableFuture().join().rows().isEmpty(),
                        "Expired reports are hidden even with current viewer readiness");
            }
            assertFalse(Files.exists(home.resolve("viewer-control/location")));
            assertNull(otherProcess.location(report.reportId()).viewerUrl());
        }
    }

    @Test
    @SuppressWarnings("try") // Deliberately close the old generation before the replacement.
    void replacementFencesOldListenerAndOldCloseCannotRemoveNewGeneration() throws Exception {
        privateHome();
        final var authority = new ViewerLocationAuthority(home);
        try (final var support = new ArtifactTestSupport(home)) {
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            try (final var old = viewer(support, reports, 0);
                    final var current = viewer(support, reports, 0)) {
                old.start(authority);
                final var previous = authority.location("report").viewerUrl();
                current.start(new ViewerLocationAuthority(home));
                final var expected = current.location("report");
                assertNotEquals(previous, expected.viewerUrl());
                assertEquals(expected, authority.location("report"));
                old.close();
                assertEquals(expected, authority.location("report"));
            }
        }
    }

    @Test
    @SuppressWarnings("try") // Publication is held open solely for its scoped lifecycle.
    void offlineAndReboundPortNeverTrustFileOrReachableListener() throws Exception {
        privateHome();
        final var authority = new ViewerLocationAuthority(home);
        final String saved;
        final URI origin;
        try (final var server =
                server(0, request -> Response.of().status(200).body("").build())) {
            server.start();
            origin = URI.create("http://127.0.0.1:" + server.port());
            try (final var registration = authority.publish(origin)) {
                saved = Files.readString(home.resolve("viewer-control/location"));
                assertNull(authority.location("report").viewerUrl());
            }
        }
        restore(saved);
        assertNull(authority.location("report").viewerUrl(), "Offline saved metadata is not readiness");
        final var seen = new AtomicInteger();
        try (final var rebound = server(origin.getPort(), request -> {
            seen.incrementAndGet();
            assertNull(request.header("authorization"));
            assertFalse(request.header("x-bestie-location-proof").equals(saved.split("\n")[2]));
            return Response.of()
                    .status(200)
                    .header("X-Bestie-Location-Proof", "0".repeat(64))
                    .body("")
                    .build();
        })) {
            rebound.start();
            assertNull(authority.location("report").viewerUrl());
            assertEquals(1, seen.get());
        }
    }

    @Test
    @SuppressWarnings("try") // Publication is held open solely for its scoped lifecycle.
    void forgedStaleNonceWrongReportAndSourceInodeOrPermissionsChangesFailClosed() throws Exception {
        privateHome();
        final var authority = new ViewerLocationAuthority(home);
        final var mode = new AtomicInteger();
        final var recorded = new AtomicReference<String>();
        try (final var server = server(0, request -> {
            try {
                final var source = home.resolve("viewer-control/location");
                final var lines = Files.readString(source).split("\n");
                final var nonce = mode.get() == 1 ? "0".repeat(64) : request.header("x-bestie-location-nonce");
                final var id = mode.get() == 2 ? "wrong-report" : request.header("x-bestie-location-report");
                final var instance = mode.get() == 6 ? "0".repeat(64) : lines[1];
                final var origin = mode.get() == 7 ? "http://127.0.0.1:1" : lines[3];
                final var mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(HexFormat.of().parseHex(lines[2]), "HmacSHA256"));
                final var proof = mode.get() == 3
                        ? "0".repeat(64)
                        : HexFormat.of()
                                .formatHex(mac.doFinal(("bestie-location-v1\nreply\n" + instance + "\n" + nonce + "\n"
                                                + id + "\n" + origin)
                                        .getBytes(US_ASCII)));
                if (mode.get() == 0) {
                    recorded.set(proof);
                }
                if (mode.get() == 4) {
                    final var replacement = home.resolve("viewer-control/replacement");
                    Files.writeString(replacement, Files.readString(source));
                    Files.setPosixFilePermissions(replacement, PosixFilePermissions.fromString("rw-------"));
                    Files.move(
                            replacement, source, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else if (mode.get() == 5) {
                    Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rw-r-----"));
                }
                return Response.of()
                        .status(200)
                        .header("X-Bestie-Location-Proof", mode.get() == 8 ? recorded.get() : proof)
                        .body("")
                        .build();
            } catch (final Exception failure) {
                throw new IllegalStateException("Fixture failed");
            }
        })) {
            server.start();
            try (final var registration = authority.publish(URI.create("http://127.0.0.1:" + server.port()))) {
                // A cold loopback server can miss the 500 ms exchange deadline under parallel CI load.
                // Retry only the valid control, never the fail-closed checks below.
                var control = authority.location("report");
                for (var attempt = 1; attempt < 3 && "readiness-unknown".equals(control.servingStatus()); attempt++) {
                    control = authority.location("report");
                }
                assertEquals("ready", control.servingStatus());
                for (var i = 1; i <= 8; i++) {
                    mode.set(i);
                    assertNull(authority.location("report").viewerUrl(), "Invalid proof/source mode " + i);
                    Files.setPosixFilePermissions(
                            home.resolve("viewer-control/location"), PosixFilePermissions.fromString("rw-------"));
                }
            }
        }
    }

    @Test
    @SuppressWarnings("try") // Publication is held open solely for its scoped lifecycle.
    void unsafeMetadataHomeAndSymlinksAreNotDiscoveryAuthority() throws Exception {
        privateHome();
        final var authority = new ViewerLocationAuthority(home);
        try (final var server =
                server(0, request -> Response.of().status(200).body("").build())) {
            server.start();
            try (final var registration = authority.publish(URI.create("http://127.0.0.1:" + server.port()))) {
                final var source = home.resolve("viewer-control/location");
                final var saved = Files.readString(source);
                Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-x---"));
                assertNull(authority.location("report").viewerUrl());
                Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
                Files.delete(source);
                final var outside = home.resolve("outside");
                Files.writeString(outside, saved);
                Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("rw-------"));
                Files.createSymbolicLink(source, outside);
                assertNull(authority.location("report").viewerUrl());
                assertThrows(
                        IllegalStateException.class,
                        () -> authority.publish(URI.create("http://127.0.0.1:" + server.port())));
                Files.delete(source);
                Files.createLink(source, outside);
                assertNull(authority.location("report").viewerUrl());
            }
        }
    }

    private BestieReportViewer viewer(final ArtifactTestSupport support, final ReportService reports, final int port) {
        return new BestieReportViewer(
                new ReportHttpService.Configuration(true, "127.0.0.1", port, null, "http://127.0.0.1:1"),
                reports,
                support.mapper(),
                new BestieManagement.Owner("owner"),
                new BestieUiResources(new ClassLoader() {
                    @Override
                    public InputStream getResourceAsStream(final String name) {
                        return name.startsWith("META-INF/bestie/ui/")
                                ? new ByteArrayInputStream("<!doctype html><title>Viewer</title>".getBytes(US_ASCII))
                                : null;
                    }
                }),
                support.clock());
    }

    private JreHttpServer server(final int port, final Function<Request, Response> reply) {
        return new JreHttpServer(
                new JreHttpServerConfiguration("127.0.0.1", port, true),
                List.of(Endpoint.of(request -> true, request -> completedFuture(reply.apply(request)))));
    }

    private void privateHome() throws Exception {
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
    }

    private void restore(final String value) throws Exception {
        final var source = home.resolve("viewer-control/location");
        Files.writeString(source, value);
        Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rw-------"));
    }
}
