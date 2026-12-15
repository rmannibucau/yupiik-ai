/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.core.llm.ChatClient;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real product discovery and generated HTTP routing, with forbidden services failing on creation. */
class BestieForegroundManagedHttpTest {
    private static final String INPUT = """
        {"requestId":"managed-http","prompt":"human prompt","send":true,"resume":null,
         "project":null,"workingDir":null,"provider":null,"model":null,"remember":null,"profile":null}
        """;

    @TempDir
    private Path home;

    @Test
    void onlyTaggedGeneratedEndpointIsMountedAndItsLookupLivesWithListener() throws Exception {
        final var creates = new AtomicInteger();
        final var destroys = new AtomicInteger();
        final var forbidden = new AtomicInteger();
        Files.writeString(home.resolve("configuration.json"), """
                {
                  "provider": {
                    "defaultProvider": "provider",
                    "providers": [
                      {"id":"unused", "model":"no-policy"},
                      {"id":"provider", "model":"model", "apiKey":"private-api-key",
                       "baseUrl":"https://private-endpoint.invalid/v1",
                       "models":[{"model":"tuning-pattern-only"}]},
                      {"id":"another", "model":"vendor/second"}
                    ]
                  },
                  "agents": [
                    {"name":"reviewer", "prompt":"private-persona-prose"},
                    {"name":"helper", "prompt":"private-persona-file", "tools":[]},
                    {"name":"duplicate", "prompt":"one"},
                    {"name":"duplicate", "prompt":"two", "tools":["bash"]},
                    {"name":"with-tools", "prompt":"no", "tools":["bash"]},
                    {"name":"with-sampling", "prompt":"no", "model":{"temperature":0.5}},
                    {"name":"with-model", "prompt":"no", "model":{"name":"model"}}
                  ]
                }
                """);
        final var args = List.of(
                "bestie",
                "learning",
                "status",
                "--storageHome",
                home.toString(),
                "--bestie-execution-tempRoot",
                home.resolve("scratch").toString());
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .register(new FusionModule() {
                            @Override
                            public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                                return (runtime, bean) -> {
                                    final var tagged = BestieForegroundEndpoints.ENDPOINT_GROUP.equals(
                                            bean.data().get(BestieForegroundEndpoints.ENDPOINT_GROUP_KEY));
                                    final var endpoint = bean.type() instanceof Class<?> type
                                            && Endpoint.class.isAssignableFrom(type);
                                    if (tagged
                                            || endpoint
                                            || bean.type() == BestieForegroundFrontend.class
                                            || bean.type() == BestieForegroundCommand.EntryAuthority.class
                                            || bean.type() == ChatClient.class) {
                                        return track(bean, tagged, creates, destroys, forbidden);
                                    }
                                    return bean;
                                };
                            }
                        })
                        .start();
                final var capabilities = container.lookup(BestieAccessCapabilities.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var journal = container.lookup(BestieJournal.class);
                final var http = HttpClient.newHttpClient()) {
            final var credentials = capabilities.instance();
            final var revision = journal.instance().snapshot().revision();
            final var server = BestieManagementHttpServer.managed(
                    "127.0.0.1",
                    0,
                    new BestieManagement(Map.of()),
                    new BestieManagement.Owner("local-owner"),
                    credentials,
                    resources(),
                    container,
                    mapper.instance());
            try (server) {
                assertEquals(1, creates.get());
                assertEquals(0, destroys.get());
                assertEquals(0, forbidden.get());
                server.start();
                final var origin = "http://127.0.0.1:" + server.port();
                final var token = "Bearer " + credentials.pair(credentials.createPairing());
                final var projectsPath = "/api/bestie/foreground/projects";
                final var legacy = assertStatus(http, origin, projectsPath, "GET", token, "", origin, 200);
                assertEquals(
                        Map.of("mode", "legacy", "providers", List.of(), "personas", List.of("helper", "reviewer")),
                        mapper.instance().fromString(Object.class, legacy.body()));
                assertEquals(
                        "private, no-store",
                        legacy.headers().firstValue("cache-control").orElseThrow());

                final var project =
                        Files.createDirectory(home.resolve("my-project")).toRealPath();
                final var taskOnly =
                        Files.createDirectory(home.resolve("task-only")).toRealPath();
                try (final var profile = container.lookup(BestieProductProfile.class)) {
                    final var overlay = profile.instance().overlay();
                    assertTrue(overlay.startsWith(home));
                    Files.createDirectories(overlay.getParent());
                    Files.writeString(
                            overlay,
                            mapper.instance()
                                    .toString(Map.of(
                                            "bestie",
                                            Map.of(
                                                    "dataPolicies",
                                                            Map.of(
                                                                    "local",
                                                                    Map.of(
                                                                            "allowedModelRefs",
                                                                            List.of(
                                                                                    "$provider/z-extra",
                                                                                    "$another/vendor/second",
                                                                                    "$provider/model",
                                                                                    "$unknown/other"))),
                                                    "foreground",
                                                            Map.of(
                                                                    "dataPolicy",
                                                                    "local",
                                                                    "defaultProject",
                                                                    "work",
                                                                    "allowCustomProjectDir",
                                                                    true),
                                                    "projects",
                                                            Map.of(
                                                                    "work",
                                                                            Map.of(
                                                                                    "path",
                                                                                    project.toString(),
                                                                                    "foreground",
                                                                                    true),
                                                                    "hidden", Map.of("path", taskOnly.toString()))))));
                }
                final var modern = assertStatus(http, origin, projectsPath, "GET", token, "", origin, 200);
                assertEquals(
                        Map.of(
                                "mode",
                                "catalog",
                                "defaultProject",
                                "work",
                                "defaultWorkingDir",
                                ".",
                                "defaultProvider",
                                "provider",
                                "defaultModel",
                                "model",
                                "providers",
                                List.of(
                                        Map.of("id", "another", "models", List.of("vendor/second")),
                                        Map.of("id", "provider", "models", List.of("model", "z-extra"))),
                                "personas",
                                List.of("helper", "reviewer"),
                                "allowCustomProjectDir",
                                true,
                                "projects",
                                List.of(Map.of("id", "work", "path", project.toString()))),
                        mapper.instance().fromString(Object.class, modern.body()));
                try (final var profile = container.lookup(BestieProductProfile.class)) {
                    final var overlay = profile.instance().overlay();
                    Files.writeString(
                            overlay,
                            Files.readString(overlay).replace("\"$provider/model\"", "\"$provider/replacement\""));
                }
                final var withoutAllowedDefault =
                        assertStatus(http, origin, projectsPath, "GET", token, "", origin, 200);
                final var metadata = mapper.instance().fromString(Map.class, withoutAllowedDefault.body());
                assertFalse(metadata.containsKey("defaultProvider"));
                assertFalse(metadata.containsKey("defaultModel"));
                assertEquals("work", metadata.get("defaultProject"));
                assertStatus(http, origin, projectsPath, "GET", null, "", origin, 401);
                assertStatus(http, origin, projectsPath, "GET", token, "", "http://foreign.invalid", 403);
                assertStatus(http, origin, projectsPath + "?token=x", "GET", token, "", origin, 400);
                assertStatus(http, origin, projectsPath, "POST", token, "{}", origin, 405);
                try (final var viewer = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("reports.read"))) {
                    final var viewerToken = "Bearer " + viewer.pair(viewer.createPairing());
                    final var denied = assertStatus(http, origin, projectsPath, "GET", viewerToken, "", origin, 401);
                    assertFalse(denied.body().contains(project.toString()));
                }
                assertStatus(http, origin, "/api/bestie/foreground/send", "GET", token, "", origin, 405);
                assertStatus(http, origin, "/api/bestie/foreground/missing", "GET", token, "", origin, 404);
                assertStatus(http, origin, "/api/bestie/foreground/send", "POST", null, INPUT, origin, 401);
                assertStatus(http, origin, "/api/bestie/foreground/receipt", "POST", token, INPUT, origin, 200);
                assertStatus(http, origin, "/api/bestie/foreground/receipt?token=x", "POST", token, INPUT, origin, 400);
                assertStatus(
                        http,
                        origin,
                        "/api/bestie/foreground/send",
                        "POST",
                        token,
                        INPUT,
                        "http://foreign.invalid",
                        403);
                assertStatus(http, origin, "/api/bestie/foreground/send", "POST", token, "{}", origin, 400);
                for (final var path : List.of("/rpc", "/jsonrpc", "/api/sessions", "/api/events", "/sse")) {
                    assertStatus(http, origin, path, "GET", token, "", origin, 404);
                }
                assertEquals(revision, journal.instance().snapshot().revision());
                assertEquals(
                        0,
                        forbidden.get(),
                        "Mount/inspection/invalid input must not create runtime or other endpoints");
                assertEquals(0, destroys.get(), "Lookup must not be released while listener is alive");
            }
            assertEquals(1, destroys.get());
            server.close();
            assertEquals(1, destroys.get());
            try (final var unstarted = BestieManagementHttpServer.managed(
                    "127.0.0.1",
                    0,
                    new BestieManagement(Map.of()),
                    new BestieManagement.Owner("local-owner"),
                    credentials,
                    resources(),
                    container,
                    mapper.instance())) {
                assertEquals(2, creates.get());
                assertEquals(1, destroys.get());
                assertThrows(IllegalStateException.class, unstarted::port);
            }
            assertEquals(2, destroys.get(), "Close before start also releases the lookup");
            try (final var occupied = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"));
                    final var failed = BestieManagementHttpServer.managed(
                            "127.0.0.1",
                            occupied.getLocalPort(),
                            new BestieManagement(Map.of()),
                            new BestieManagement.Owner("local-owner"),
                            credentials,
                            resources(),
                            container,
                            mapper.instance())) {
                assertThrows(IllegalStateException.class, failed::start);
                assertEquals(3, destroys.get(), "Failed start releases the lookup immediately");
            }
            assertEquals(3, destroys.get());
            assertTrue(
                    credentials.permits("Bearer " + credentials.pair(credentials.createPairing()), "manage"),
                    "Listener does not own capabilities");
        }
    }

    @Test
    void emptyAndDuplicateGroupsFailBeforeAnyInstantiation() {
        final var creates = new AtomicInteger();
        for (final var count : List.of(0, 2)) {
            final var configuring = ConfiguringContainer.of().disableAutoDiscovery(true);
            for (int i = 0; i < count; i++) {
                configuring.register(new FusionBean<Endpoint>() {
                    @Override
                    public Type type() {
                        return Endpoint.class;
                    }

                    @Override
                    public Map<String, Object> data() {
                        return Map.of(
                                BestieForegroundEndpoints.ENDPOINT_GROUP_KEY, BestieForegroundEndpoints.ENDPOINT_GROUP);
                    }

                    @Override
                    public Endpoint create(final RuntimeContainer container, final List<Instance<?>> dependents) {
                        creates.incrementAndGet();
                        throw new AssertionError("Ambiguous groups must be rejected before lookup");
                    }
                });
            }
            try (final var container = configuring.start()) {
                assertThrows(
                        IllegalStateException.class,
                        () -> BestieManagementHttpServer.managed(
                                "127.0.0.1", 0, null, null, null, null, container, null));
            }
        }
        assertEquals(0, creates.get());
    }

    private BestieUiResources resources() {
        // Trusted build output fixture; HTTP discovery does not require running a frontend build.
        return new BestieUiResources(new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(final String name) {
                return switch (name) {
                    case "META-INF/bestie/ui/index.html", "META-INF/bestie/ui/viewer.html" ->
                        new ByteArrayInputStream(
                                "<!doctype html><title>Bestie</title>".getBytes(StandardCharsets.UTF_8));
                    default -> null;
                };
            }
        });
    }

    private <T> FusionBean<T> track(
            final FusionBean<T> delegate,
            final boolean tagged,
            final AtomicInteger creates,
            final AtomicInteger destroys,
            final AtomicInteger forbidden) {
        return new FusionBean<>() {
            @Override
            public Type type() {
                return delegate.type();
            }

            @Override
            public Class<?> scope() {
                return delegate.scope();
            }

            @Override
            public int priority() {
                return delegate.priority();
            }

            @Override
            public Map<String, Object> data() {
                return delegate.data();
            }

            @Override
            public T create(final RuntimeContainer container, final List<Instance<?>> dependents) {
                if (!tagged) {
                    forbidden.incrementAndGet();
                    throw new AssertionError("Unselected endpoint/runtime must not be instantiated: " + type());
                }
                creates.incrementAndGet();
                return delegate.create(container, dependents);
            }

            @Override
            public void destroy(final RuntimeContainer container, final T instance) {
                destroys.incrementAndGet();
                delegate.destroy(container, instance);
            }
        };
    }

    private HttpResponse<String> assertStatus(
            final HttpClient http,
            final String origin,
            final String path,
            final String method,
            final String token,
            final String body,
            final String requestOrigin,
            final int expected)
            throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(origin + path))
                .header("origin", requestOrigin)
                .header("content-type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("authorization", token);
        }
        final var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), path + ": " + response.body());
        return response;
    }
}
