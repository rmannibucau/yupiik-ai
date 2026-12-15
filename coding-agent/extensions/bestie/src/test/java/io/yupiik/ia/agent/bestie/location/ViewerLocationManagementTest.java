/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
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
import io.yupiik.fusion.json.JsonMapper;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ViewerLocationManagementTest {
    @Test
    void generatedManagementJoinsFreshStandaloneProofThroughRealHttpWithoutModelLookup(@TempDir final Path root)
            throws Exception {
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
            final var report = reports.publish(
                    "seed-location",
                    0,
                    new ReportService.Context("task", "run", "invocation", "attempt", "v1"),
                    "Title",
                    "Summary",
                    Duration.ofSeconds(1),
                    "<p>Private output</p>".getBytes(US_ASCII));
            try (final var container = ConfiguringContainer.of()
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                            .register(new FusionModule() {
                                @Override
                                public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                                    return (runtime, bean) -> {
                                        // Seed an already published report; all management/location composition stays
                                        // generated.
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
                                                                "Location discovery looked up ChatClient");
                                                    });
                                        }
                                        if (bean.type() == ProviderManager.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ProviderManager.class, () -> {
                                                        throw new AssertionError(
                                                                "Location discovery looked up ProviderManager");
                                                    });
                                        }
                                        return bean;
                                    };
                                }
                            })
                            .start();
                    final var management = container.lookup(BestieManagement.class);
                    final var identity = container.lookup(BestieManagement.Owner.class);
                    final var locations = container.lookup(ViewerLocationAuthority.class);
                    final var capabilities =
                            new BestieAccessCapabilities(support.clock(), Set.of("manage", "rpc", "stream"));
                    final var server = new BestieManagementHttpServer(
                            "127.0.0.1",
                            0,
                            management.instance(),
                            identity.instance(),
                            capabilities,
                            resources(),
                            support.mapper());
                    final var client = HttpClient.newHttpClient()) {
                assertFalse(Files.exists(home.resolve("viewer-control")));
                assertEquals(
                        "readiness-unknown",
                        locations.instance().location(report.reportId()).servingStatus());
                server.start();
                final var base = "http://127.0.0.1:" + server.port();
                final var paired = send(
                        client,
                        base,
                        "/api/pair",
                        null,
                        support.mapper().toString(Map.of("credential", capabilities.createPairing())));
                assertEquals(200, paired.statusCode(), paired.body());
                final var token =
                        (String) parse(support.mapper(), paired.body()).get("accessCapability");
                assertNull(location(support.mapper(), send(client, base, "/api/bestie/reports", token, null))
                        .get("viewerUrl"));
                final var revision = support.journal().snapshot().revision();
                try (final var viewer = new BestieReportViewer(
                        new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, base),
                        reports,
                        support.mapper(),
                        identity.instance(),
                        resources(),
                        support.clock())) {
                    viewer.start(new ViewerLocationAuthority(home));
                    final var shown =
                            location(support.mapper(), send(client, base, "/api/bestie/reports", token, null));
                    assertEquals(report.reportId(), shown.get("reportId"));
                    assertEquals("ready", shown.get("servingStatus"));
                    assertEquals(viewer.location(report.reportId()).viewerUrl(), shown.get("viewerUrl"));
                    assertEquals(
                            revision, support.journal().snapshot().revision(), "Discovery is not journal authority");
                    assertEquals(
                            404,
                            send(
                                            client,
                                            base,
                                            "/api/rpc",
                                            token,
                                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"sessions.create\"}")
                                    .statusCode());
                    for (final var path : List.of("/api/sessions", "/api/sessions/session/events")) {
                        assertEquals(404, send(client, base, path, token, null).statusCode(), path);
                    }
                }
                final var offline = location(support.mapper(), send(client, base, "/api/bestie/reports", token, null));
                assertEquals(report.reportId(), offline.get("reportId"));
                assertEquals("readiness-unknown", offline.get("servingStatus"));
                assertNull(offline.get("viewerUrl"));
                assertFalse(Files.exists(home.resolve("viewer-control/location")));
            }
        }
    }

    private Map<?, ?> location(final JsonMapper mapper, final HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        final var document = (Map<?, ?>) mapper.fromString(Object.class, response.body());
        final var row = (Map<?, ?>) ((List<?>) document.get("rows")).getFirst();
        return (Map<?, ?>) ((Map<?, ?>) row.get("fields")).get("location");
    }

    private HttpResponse<String> send(
            final HttpClient client, final String base, final String path, final String token, final String body)
            throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(5))
                .header("origin", base);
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
