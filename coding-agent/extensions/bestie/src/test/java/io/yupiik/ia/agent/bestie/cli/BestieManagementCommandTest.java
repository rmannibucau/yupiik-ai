/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieManagementCommandTest {
    private final TestStandardStreams streams = new TestStandardStreams();

    @Test
    void actualFusionParsingStartsOnlyManagementAndPairsWithSharedCapabilities(@TempDir final Path home)
            throws Exception {
        for (final var prefixed : List.of(false, true)) {
            streams.reset();
            final var args = arguments(home);
            args.addAll(List.of(
                    prefixed ? "--bestie-management-host" : "--host", "127.0.0.1",
                    prefixed ? "--bestie-management-port" : "--port", "0"));
            final var resources = resources();
            final var owner = new BestieManagement.Owner("canonical-owner");
            // Test-only unavailable ports prove this command never discovers ordinary YCA RPC.
            final var management = new BestieManagement(Map.of());
            try (final var capabilities =
                            new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage", "rpc", "stream"));
                    final var container = ConfiguringContainer.of()
                            .register(streams)
                            .register(overrides(
                                    BestieManagement.class,
                                    BestieManagement.Owner.class,
                                    BestieAccessCapabilities.class,
                                    BestieUiResources.class))
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, BestieManagement.class, () -> management))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, BestieManagement.Owner.class, () -> owner))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, BestieAccessCapabilities.class, () -> capabilities))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, BestieUiResources.class, () -> resources))
                            .start();
                    final var awaiter = container.lookup(CliAwaiter.class);
                    final var mapper = container.lookup(JsonMapper.class);
                    final var client = HttpClient.newHttpClient()) {
                final var failure = new AtomicReference<Throwable>();
                final var thread = Thread.ofVirtual().start(() -> {
                    try {
                        awaiter.instance().await();
                    } catch (final Throwable error) {
                        failure.set(error);
                    }
                });
                URI origin = null;
                try {
                    final var deadline =
                            System.nanoTime() + Duration.ofSeconds(10).toNanos();
                    while (!streams.output().contains("Single-use pairing credential")
                            && failure.get() == null
                            && System.nanoTime() < deadline) {
                        Thread.sleep(10);
                    }
                    assertNull(failure.get(), () -> String.valueOf(failure.get()));
                    final var lines = streams.output().lines().toList();
                    assertEquals(2, lines.size(), streams.output());
                    origin = URI.create(lines.getFirst().substring("Bestie management listening on ".length()));
                    assertNotEquals(0, origin.getPort());
                    final var icon = get(client, origin, "/bestie.svg", null);
                    assertEquals(200, icon.statusCode());
                    assertEquals(
                            "image/svg+xml",
                            icon.headers().firstValue("content-type").orElseThrow());
                    assertTrue(icon.body().startsWith("<svg"));
                    assertEquals(
                            404, get(client, origin, "/static/other.svg", null).statusCode());
                    final var credential =
                            lines.getLast().substring(lines.getLast().lastIndexOf(": ") + 2);
                    assertEquals(
                            401, get(client, origin, "/api/bestie/tasks", null).statusCode());
                    assertEquals(
                            401,
                            get(client, origin, "/api/bestie/tasks", owner.id()).statusCode());
                    final var paired = client.send(
                            HttpRequest.newBuilder(origin.resolve("/api/pair"))
                                    .header(
                                            "Origin",
                                            origin.toString()
                                                    .substring(
                                                            0, origin.toString().length() - 1))
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(
                                            "{\"credential\":\"" + credential + "\"}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, paired.statusCode(), paired.body());
                    final var token =
                            (String) parse(mapper.instance(), paired.body()).get("accessCapability");
                    assertNotNull(token, paired.body());
                    assertTrue(capabilities.permits("Bearer " + token, "manage"));
                    assertThrows(SecurityException.class, () -> capabilities.pair(credential));
                    final var tasks = get(client, origin, "/api/bestie/tasks", token);
                    assertEquals(200, tasks.statusCode(), tasks.body());
                    assertEquals(
                            "unavailable",
                            parse(mapper.instance(), tasks.body()).get("status"));
                    final var rpc = client.send(
                            HttpRequest.newBuilder(origin.resolve("/api/rpc"))
                                    .header("Content-Type", "application/json")
                                    .header("Authorization", "Bearer " + token)
                                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(404, rpc.statusCode(), rpc.body());
                    assertEquals(
                            404, get(client, origin, "/api/sessions", token).statusCode());
                    assertEquals(404, get(client, origin, "/api/events", token).statusCode());
                } finally {
                    thread.interrupt();
                    thread.join(Duration.ofSeconds(10));
                    assertFalse(thread.isAlive(), "Command must release its listener on interruption");
                }
                assertNull(failure.get(), () -> String.valueOf(failure.get()));
                if (origin != null) {
                    final var stopped = origin;
                    assertThrows(IOException.class, () -> get(client, stopped, "/", null));
                }
                assertNotNull(capabilities.createPairing(), "Command must not close caller-owned authority");
            }
            noWork(home);
        }
    }

    @Test
    void producerUsesSharedServicesWithoutStartingViewerOrWork(@TempDir final Path home) throws Exception {
        final var args = arguments(home);
        Files.createDirectory(
                home.resolve("bestie"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var support = new ArtifactTestSupport(home)) {
            final var inbox = new InboxService(
                    support.journal(), support.mapper(), support.clock(), support.scanner(), Duration.ofDays(7));
            inbox.put(
                    "seed",
                    0,
                    "item",
                    0,
                    new InboxService.Content("run", "Shared result", "blocked", true, List.of(), List.of()),
                    null);
            final var reports = support.reports(home.resolve("reports"), ArtifactTestSupport.budget());
            final var resources = resources();
            final var diagnostics = new DiagnosticService(
                    support.journal(),
                    support.mapper(),
                    support.clock(),
                    support.scanner(),
                    Duration.ofDays(7),
                    4096,
                    8192);
            try (final var viewer = new ReportHttpService(
                            new ReportHttpService.Configuration(false, "127.0.0.1", 0, null, "http://127.0.0.1:6061"),
                            reports,
                            support.mapper(),
                            new ReportHttpService.OwnerAccess() {
                                @Override
                                public Response reject(final Request request, final String capability) {
                                    throw new AssertionError("Inspection must not start report authentication");
                                }

                                @Override
                                public Response pair(final Request request) {
                                    throw new AssertionError("Inspection must not pair report viewers");
                                }
                            },
                            resources);
                    final var container = ConfiguringContainer.of()
                            .register(streams)
                            .register(overrides(
                                    BestieJournal.class,
                                    InboxService.class,
                                    ReportService.class,
                                    ReportHttpService.class,
                                    DiagnosticService.class))
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, BestieJournal.class, support::journal))
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, InboxService.class, () -> inbox))
                            .register(
                                    new ProvidedInstanceBean<>(DefaultScoped.class, ReportService.class, () -> reports))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ReportHttpService.class, () -> viewer))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, DiagnosticService.class, () -> diagnostics))
                            .start();
                    final var management = container.lookup(BestieManagement.class);
                    final var ownerHandle = container.lookup(BestieManagement.Owner.class)) {
                final var before = support.journal().snapshot();
                final var owner = ownerHandle.instance();
                for (final var page : BestieManagement.PAGES) {
                    final var view = management
                            .instance()
                            .read(owner, page, "")
                            .toCompletableFuture()
                            .join();
                    assertEquals(
                            List.of("tasks", "automations", "settings").contains(page),
                            view.actions().contains(BestieManagement.Action.SAVE),
                            page);
                }
                final var view = management
                        .instance()
                        .read(owner, "inbox", "")
                        .toCompletableFuture()
                        .join();
                assertEquals("item", view.rows().getFirst().id());
                assertTrue(view.rows().getFirst().actions().contains(BestieManagement.Action.ACKNOWLEDGE));
                assertTrue(view.json().toString().contains("Shared result"));
                assertEquals(before, support.journal().snapshot());
                assertFalse(viewer.ready());
                noWork(home);
            }
        }
    }

    @Test
    void invalidBindingFailsBeforeIssuingPairing(@TempDir final Path home) {
        try (final var support = new ArtifactTestSupport(home);
                final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"));
                final var container =
                        ConfiguringContainer.of().disableAutoDiscovery(true).start()) {
            for (final var host : List.of("0.0.0.0", "localhost", "192.0.2.1")) {
                try (final var command = new BestieManagementCommand(
                        new BestieManagementCommand.Conf(host, 0),
                        new BestieManagement(Map.of()),
                        new BestieManagement.Owner("owner"),
                        capabilities,
                        resources(),
                        container,
                        streams.stdout(),
                        support.mapper())) {
                    assertThrows(IllegalArgumentException.class, command::run);
                }
            }
        }
    }

    @Test
    void missingCanonicalOwnerFailsClosedDuringFusionCommandCreation(@TempDir final Path home) {
        final var args = arguments(home);
        args.addAll(List.of("--port", "0"));
        try (final var capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"));
                final var container = ConfiguringContainer.of()
                        .register(streams)
                        .register(overrides(
                                BestieManagement.class, BestieAccessCapabilities.class, BestieUiResources.class))
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, BestieManagement.class, () -> new BestieManagement(Map.of())))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, BestieAccessCapabilities.class, () -> capabilities))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, BestieUiResources.class, this::resources))
                        .start();
                final var awaiter = container.lookup(CliAwaiter.class)) {
            final var failure = assertThrows(
                    RuntimeException.class, () -> awaiter.instance().await());
            assertTrue(failure.getMessage().contains("Owner"), failure::toString);
            noWork(home);
        }
    }

    private List<String> arguments(final Path home) {
        return new ArrayList<>(List.of(
                "bestie",
                "management",
                "--storageHome",
                home.toString(),
                "--bestie-execution-tempRoot",
                home.resolve("scratch").toString()));
    }

    private FusionModule overrides(final Class<?>... types) {
        final var replaced = Set.of(types);
        return new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (container, bean) -> !replaced.contains(bean.type()) || bean instanceof ProvidedInstanceBean<?>;
            }
        };
    }

    private BestieUiResources resources() {
        // Trusted test-only build output. These wiring tests do not depend on frontend packaging.
        return new BestieUiResources(new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(final String name) {
                return switch (name) {
                    case "META-INF/bestie/ui/index.html", "META-INF/bestie/ui/viewer.html" ->
                        new ByteArrayInputStream(
                                "<!doctype html><title>Bestie test</title>".getBytes(StandardCharsets.UTF_8));
                    case "META-INF/bestie/ui/bestie.svg" ->
                        new ByteArrayInputStream(
                                "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes(StandardCharsets.UTF_8));
                    default -> null;
                };
            }
        });
    }

    private HttpResponse<String> get(final HttpClient client, final URI origin, final String path, final String token)
            throws Exception {
        final var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(5));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void noWork(final Path home) {
        assertFalse(Files.exists(home.resolve("bestie/state/journal")));
        assertFalse(Files.exists(home.resolve("bestie/sessions")));
        assertFalse(Files.exists(home.resolve("bestie/configuration.json")));
    }
}
