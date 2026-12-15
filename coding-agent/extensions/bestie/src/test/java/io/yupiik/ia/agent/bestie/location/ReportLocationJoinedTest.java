/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieManagementHttpServer;
import io.yupiik.ia.agent.bestie.web.BestieReportViewer;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportLocationJoinedTest {
    @Test
    @SuppressWarnings("try") // Close the replaced and final generations explicitly to test their fences.
    void generatedManagementJoinsOnlyFreshLocationWhileReportAccessAndRetentionRemainIndependent(
            @TempDir final Path root) throws Exception {
        final var home = root.resolve("bestie");
        Files.createDirectory(home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.writeString(root.resolve("configuration.json"), "{}");
        final var args = List.of(
                "bestie",
                "management",
                "--storageHome",
                root.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString());
        try (final var support = new ArtifactTestSupport(home)) {
            final var reports = support.reports(home, ArtifactTestSupport.budget());
            final var retained = publish(support, reports, "retained", Duration.ofSeconds(1));
            final var expiring = publish(support, reports, "expiring", Duration.ofMillis(100));
            final var deleting = publish(support, reports, "deleting", Duration.ofSeconds(1));
            // Only publication storage/budget is a fixture. Fusion owns discovery and creation of the
            // management ports, owner and location binding; no generated module is manually enumerated.
            try (final var container = ConfiguringContainer.of()
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                            .register(new FusionModule() {
                                @Override
                                public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                                    return (runtime, bean) -> {
                                        if (bean.type() == ReportService.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ReportService.class, () -> reports);
                                        }
                                        if (bean.type() == BestieJournal.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, BestieJournal.class, support::journal);
                                        }
                                        if (bean.type() == ChatClient.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ChatClient.class, () -> {
                                                        throw new AssertionError(
                                                                "Report location read resolved ChatClient");
                                                    });
                                        }
                                        if (bean.type() == ProviderManager.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ProviderManager.class, () -> {
                                                        throw new AssertionError(
                                                                "Report location read resolved ProviderManager");
                                                    });
                                        }
                                        return bean;
                                    };
                                }
                            })
                            .start();
                    final var management = container.lookup(BestieManagement.class);
                    final var owner = container.lookup(BestieManagement.Owner.class);
                    final var locations = container.lookup(ViewerLocationAuthority.class);
                    final var capabilities = new BestieAccessCapabilities(support.clock(), Set.of("manage"));
                    final var server = new BestieManagementHttpServer(
                            "127.0.0.1",
                            0,
                            management.instance(),
                            owner.instance(),
                            capabilities,
                            resources(),
                            support.mapper());
                    final var client = HttpClient.newBuilder()
                            .proxy(ProxySelector.of(null))
                            .connectTimeout(Duration.ofSeconds(3))
                            .build()) {
                final var source = home.resolve("viewer-control/location");
                final var before = support.journal().snapshot();
                assertNull(locations.instance().location(retained.reportId()).viewerUrl());
                assertNull(location(read(management.instance(), owner.instance()), retained.reportId())
                        .get("viewerUrl"));
                assertFalse(Files.exists(home.resolve("viewer-control")), "Reads cannot activate or publish a viewer");
                assertEquals(before, support.journal().snapshot());
                server.start();
                final var managementOrigin = URI.create("http://127.0.0.1:" + server.port());
                final var managementToken = capabilities.pair(capabilities.createPairing());
                assertEquals(
                        401,
                        send(client, managementOrigin, "/api/bestie/reports", null, null, null)
                                .statusCode());
                try (final var old = viewer(support, reports, owner.instance(), managementOrigin);
                        final var current = viewer(support, reports, owner.instance(), managementOrigin)) {
                    old.start(new ViewerLocationAuthority(home));
                    final var oldUrl =
                            (String) location(read(management.instance(), owner.instance()), retained.reportId())
                                    .get("viewerUrl");
                    assertEquals(old.location(retained.reportId()).viewerUrl(), oldUrl);
                    final var stale = Files.readString(source);
                    // Reserve the old registration's inode as well, so replacing the hint with its
                    // stale bytes cannot accidentally give it the original file identity.
                    Files.move(source, source.resolveSibling("old-viewer-location"));
                    current.start(new ViewerLocationAuthority(home));
                    final var fresh = Files.readString(source);
                    final var expected = current.location(retained.reportId()).viewerUrl();
                    assertNotEquals(oldUrl, expected);
                    assertEquals(
                            expected,
                            location(read(management.instance(), owner.instance()), retained.reportId())
                                    .get("viewerUrl"));
                    final var origin = URI.create(expected).resolve("/");
                    final var managementView =
                            send(client, managementOrigin, "/api/bestie/reports", managementToken, null, null);
                    assertEquals(200, managementView.statusCode(), managementView.body());
                    assertTrue(managementView.body().contains(expected));
                    assertFalse(managementView.body().contains("retained content"));
                    assertNotEquals(managementOrigin.getPort(), origin.getPort());
                    assertEquals(
                            "/reports/" + retained.reportId(),
                            URI.create(expected).getRawPath());
                    assertNull(URI.create(expected).getRawQuery());
                    assertNull(URI.create(expected).getRawFragment());
                    assertNull(URI.create(expected).getRawUserInfo());
                    final var contentPath = "/api/reports/" + retained.reportId() + "/content";
                    assertEquals(
                            401,
                            send(client, origin, contentPath, null, null, null).statusCode());
                    assertEquals(
                            401,
                            send(client, origin, contentPath, managementToken, null, null)
                                    .statusCode());
                    // Both private metadata values are control-only, never report-read capabilities.
                    for (final var control : List.of(fresh.split("\n")[1], fresh.split("\n")[2])) {
                        assertEquals(
                                401,
                                send(client, origin, contentPath, control, null, null)
                                        .statusCode());
                        assertFalse(support.mapper()
                                .toString(read(management.instance(), owner.instance())
                                        .json())
                                .contains(control));
                    }
                    final var pairing = support.mapper().toString(Map.of("credential", current.createPairing()));
                    final var paired = send(client, origin, "/api/pair", null, pairing, null);
                    assertEquals(200, paired.statusCode(), paired.body());
                    final var token = (String) ((Map<?, ?>) support.mapper().fromString(Object.class, paired.body()))
                            .get("accessCapability");
                    assertEquals(
                            401,
                            send(client, managementOrigin, "/api/bestie/reports", token, null, null)
                                    .statusCode());
                    assertEquals(
                            403,
                            send(client, origin, contentPath, token, null, managementOrigin.toString())
                                    .statusCode());
                    final var content = send(client, origin, contentPath, token, null, null);
                    assertEquals(200, content.statusCode(), content.body());
                    assertTrue(content.body().contains("retained content"));
                    assertTrue(content.headers()
                            .firstValue("cache-control")
                            .orElseThrow()
                            .contains("no-store"));
                    assertEquals(
                            404,
                            send(client, origin, "/api/reports/missing/content", token, null, null)
                                    .statusCode());
                    assertEquals(
                            before,
                            support.journal().snapshot(),
                            "Discovery and authorized inspection are not execution authority");

                    // Keep the original inode allocated so the filesystem cannot reuse it for the second replacement.
                    Files.move(source, source.resolveSibling("original-configuration.json"));
                    replace(source, stale);
                    assertNull(location(read(management.instance(), owner.instance()), retained.reportId())
                            .get("viewerUrl"));
                    replace(source, fresh);
                    assertNull(
                            location(read(management.instance(), owner.instance()), retained.reportId())
                                    .get("viewerUrl"),
                            "Identical bytes on a replaced inode cannot revive the current registration");
                    // Explicit fresh startup is required to recover publication after source replacement.
                    try (final var replacement = viewer(support, reports, owner.instance(), managementOrigin)) {
                        replacement.start(new ViewerLocationAuthority(home));
                        old.close();
                        current.close();
                        final var ready =
                                replacement.location(retained.reportId()).viewerUrl();
                        assertEquals(
                                ready,
                                location(read(management.instance(), owner.instance()), retained.reportId())
                                        .get("viewerUrl"));
                        final var replacementOrigin = URI.create(ready).resolve("/");
                        final var replacementPair = send(
                                client,
                                replacementOrigin,
                                "/api/pair",
                                null,
                                support.mapper().toString(Map.of("credential", replacement.createPairing())),
                                null);
                        assertEquals(200, replacementPair.statusCode(), replacementPair.body());
                        final var replacementToken =
                                (String) ((Map<?, ?>) support.mapper().fromString(Object.class, replacementPair.body()))
                                        .get("accessCapability");
                        final var view = read(management.instance(), owner.instance());
                        final var row = view.rows().stream()
                                .filter(item -> item.id().equals(deleting.reportId()))
                                .findFirst()
                                .orElseThrow();
                        assertEquals(
                                "deleted",
                                management
                                        .instance()
                                        .mutate(
                                                owner.instance(),
                                                new BestieManagement.Command(
                                                        "reports",
                                                        BestieManagement.Action.DELETE,
                                                        deleting.reportId(),
                                                        view.revision(),
                                                        row.revision(),
                                                        "delete-joined",
                                                        true,
                                                        Map.of()))
                                        .toCompletableFuture()
                                        .join()
                                        .status());
                        assertNoNavigation(read(management.instance(), owner.instance()), deleting.reportId());
                        assertEquals(
                                410,
                                send(
                                                client,
                                                replacementOrigin,
                                                "/api/reports/" + deleting.reportId() + "/content",
                                                replacementToken,
                                                null,
                                                null)
                                        .statusCode());
                        assertEquals(
                                "ready",
                                locations
                                        .instance()
                                        .location(deleting.reportId())
                                        .servingStatus(),
                                "Location proof authenticates a listener, not existence or read permission");
                        support.clock().set(expiring.expiresAt());
                        assertNoNavigation(read(management.instance(), owner.instance()), expiring.reportId());
                        assertEquals(
                                410,
                                send(
                                                client,
                                                replacementOrigin,
                                                "/api/reports/" + expiring.reportId() + "/content",
                                                replacementToken,
                                                null,
                                                null)
                                        .statusCode());
                        assertEquals(
                                ready,
                                location(read(management.instance(), owner.instance()), retained.reportId())
                                        .get("viewerUrl"));
                        final var saved = Files.readString(source);
                        replacement.close();
                        assertThrows(IllegalStateException.class, replacement::createPairing);
                        assertThrows(
                                IllegalStateException.class,
                                () -> replacement.start(new ViewerLocationAuthority(home)));
                        assertFalse(Files.exists(source));
                        replace(source, saved);
                        assertNull(
                                location(read(management.instance(), owner.instance()), retained.reportId())
                                        .get("viewerUrl"),
                                "Saved metadata cannot revive a closed viewer");
                    }
                }
            }
        }
    }

    private ReportService.Reference publish(
            final ArtifactTestSupport support, final ReportService reports, final String id, final Duration retention) {
        return reports.publish(
                id,
                support.journal().snapshot().revision(),
                new ReportService.Context("task", "run", "invocation", "attempt", "v1"),
                id,
                "Summary",
                retention,
                ("<p>" + id + " content</p>").getBytes(US_ASCII));
    }

    private BestieManagement.View read(final BestieManagement management, final BestieManagement.Owner owner) {
        return management.read(owner, "reports", "").toCompletableFuture().join();
    }

    private Map<?, ?> location(final BestieManagement.View view, final String reportId) {
        return (Map<?, ?>) view.rows().stream()
                .filter(row -> row.id().equals(reportId))
                .findFirst()
                .orElseThrow()
                .fields()
                .get("location");
    }

    private void assertNoNavigation(final BestieManagement.View view, final String reportId) {
        view.rows().stream().filter(row -> row.id().equals(reportId)).forEach(row -> {
            assertNotEquals("published", row.fields().get("status"));
            assertNull(((Map<?, ?>) row.fields().get("location")).get("viewerUrl"));
        });
    }

    private void replace(final Path source, final String document) throws Exception {
        final var temporary = Files.createTempFile(
                source.getParent(),
                "joined-",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(temporary, document);
        Files.move(temporary, source, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private BestieReportViewer viewer(
            final ArtifactTestSupport support,
            final ReportService reports,
            final BestieManagement.Owner owner,
            final URI managementOrigin) {
        return new BestieReportViewer(
                new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, managementOrigin.toString()),
                reports,
                support.mapper(),
                owner,
                resources(),
                support.clock());
    }

    private HttpResponse<String> send(
            final HttpClient client,
            final URI origin,
            final String path,
            final String token,
            final String body,
            final String browserOrigin)
            throws Exception {
        final var request = HttpRequest.newBuilder(origin.resolve(path))
                .timeout(Duration.ofSeconds(5))
                .header(
                        "origin",
                        browserOrigin == null ? origin.getScheme() + "://" + origin.getRawAuthority() : browserOrigin);
        if (token != null) {
            request.header("authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private BestieUiResources resources() {
        return new BestieUiResources(new ClassLoader() {
            @Override
            public InputStream getResourceAsStream(final String name) {
                return name.startsWith("META-INF/bestie/ui/")
                        ? new ByteArrayInputStream("<!doctype html><title>Viewer</title>".getBytes(US_ASCII))
                        : null;
            }
        });
    }
}
